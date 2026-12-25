package com.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.util.KalshiSigner;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.socket.WebSocketMessage;
import org.springframework.web.reactive.socket.client.ReactorNettyWebSocketClient;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.util.retry.Retry;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/**
 * Official BRTI from Kalshi's authenticated "cfbenchmarks_value" WebSocket channel (~1 tick/s).
 * Keeps about an hour of ticks for short-horizon volatility, and the latest final-minute running
 * average Kalshi publishes before each quarter-hour close (last_60s_windowed_average_15min) —
 * the same 60 ticks KXBTC15M settles on.
 */
@Slf4j
@Service
// strat1.enabled defaults to true like ApplyStrat's own condition (one-hour turns it off explicitly)
@ConditionalOnExpression("${strat1.enabled:true} or ${strat4.enabled:false} or ${strat5.enabled:false} or ${strat6.enabled:false} or ${recorder.enabled:false}")
public class BrtiIndexStream {
    private static final String INDEX_ID = "BRTI";
    private static final long BUFFER_MS = 62 * 60_000; // covers Strat1's 60-min volatility window
    private static final long DAY_MS = 24 * 3_600_000L;
    /** Ignore gaps longer than this when estimating volatility (feed outage, not a 1s move). */
    private static final long MAX_RETURN_GAP_MS = 5_000;

    /** One BRTI value at CF Benchmarks' source time. */
    public record Tick(long timeMs, double value) {}

    /** Running final-minute average: avg of the first `count` of the 60 settlement ticks. */
    public record FinalMinute(double avg, int count, long tickTimeMs) {}

    private final KalshiSigner kalshiSigner;
    private final ObjectMapper objectMapper;
    private final ReactorNettyWebSocketClient client = new ReactorNettyWebSocketClient();

    @Value("${betting.wsUrl}")
    private String wsUrl;
    @Value("${betting.accessKey}")
    private String apiKeyId;

    private final Deque<Tick> ticks = new ArrayDeque<>(); // guarded by itself
    /** One tick a minute for the last 24 hours, for quietness(); guarded by ticks. */
    private final Deque<Tick> minutes = new ArrayDeque<>();
    private volatile Tick latest;
    private volatile FinalMinute finalMinute;
    private final Sinks.Many<Tick> updates = Sinks.many().multicast().directBestEffort();
    private Disposable connection;
    private volatile boolean stopping;

    public BrtiIndexStream(KalshiSigner kalshiSigner, ObjectMapper objectMapper) {
        this.kalshiSigner = kalshiSigner;
        this.objectMapper = objectMapper;
    }

    @PostConstruct
    public void start() {
        connection = Mono.defer(this::connectOnce)
                .then(Mono.<Void>error(new IllegalStateException("Kalshi BRTI WebSocket closed by server")))
                .retryWhen(Retry.backoff(Long.MAX_VALUE, Duration.ofSeconds(1))
                        .maxBackoff(Duration.ofSeconds(10))
                        .filter(e -> !stopping) // a socket dropped by our own shutdown isn't worth reconnecting
                        .doBeforeRetry(s -> log.warn("BRTI stream reconnecting (attempt {}): {}",
                                s.totalRetries() + 1, s.failure().getMessage())))
                .subscribe(null, e -> {
                    if (!stopping) {
                        log.error("BRTI stream stopped reconnecting", e);
                    }
                });
    }

    /**
     * Runs as soon as the app starts shutting down (ContextClosedEvent), before Spring closes the shared
     * Reactor Netty resources: those drop this socket, and a still-running stream would reconnect mid-shutdown.
     */
    @EventListener(ContextClosedEvent.class)
    @PreDestroy
    public void stop() {
        stopping = true;
        if (connection != null) {
            connection.dispose();
        }
    }

    // ─── Public API ──────────────────────────────────────────────────────────

    /** Emits every new BRTI tick. */
    public Flux<Tick> updates() {
        return updates.asFlux();
    }

    public Tick latest() {
        return latest;
    }

    /** Ticks from the last windowSeconds before the latest tick (by source time), oldest first. */
    public List<Tick> recentTicks(long windowSeconds) {
        synchronized (ticks) {
            if (ticks.isEmpty()) {
                return List.of();
            }
            long cutoff = ticks.peekLast().timeMs() - windowSeconds * 1000;
            List<Tick> recent = new ArrayList<>();
            for (Tick t : ticks) {
                if (t.timeMs() >= cutoff) {
                    recent.add(t);
                }
            }
            return recent;
        }
    }

    /** Latest final-minute running average, or null if none received yet. */
    public FinalMinute finalMinute() {
        return finalMinute;
    }

    /**
     * Std of one-second log returns over the last windowSeconds (total squared log return /
     * total elapsed seconds, driftless), or null with fewer than minReturns returns.
     */
    public Double sigmaLogPerSecond(long windowSeconds, int minReturns) {
        double sumSq = 0;
        double sumSeconds = 0;
        int returns = 0;
        synchronized (ticks) {
            if (ticks.isEmpty()) {
                return null;
            }
            long cutoff = ticks.peekLast().timeMs() - windowSeconds * 1000;
            Tick prev = null;
            for (Tick t : ticks) {
                if (prev != null && t.timeMs() >= cutoff) {
                    long dt = t.timeMs() - prev.timeMs();
                    if (dt > 0 && dt <= MAX_RETURN_GAP_MS) {
                        double r = Math.log(t.value() / prev.value());
                        sumSq += r * r;
                        sumSeconds += dt / 1000.0;
                        returns++;
                    }
                }
                prev = t;
            }
        }
        return returns < minReturns || sumSeconds == 0 ? null : Math.sqrt(sumSq / sumSeconds);
    }

    /**
     * How quiet BTC is now against the last 24 hours: ln(24-hour volatility / geometric mean of the 5, 15 and
     * 60 minute volatility). 0 = as lively as usual, 0.6 = the day was 1.8x livelier than now. Null until the feed
     * has run for about 24 hours (a restart starts over).
     */
    public Double quietness() {
        List<Tick> recent;
        List<Tick> day;
        synchronized (ticks) {
            recent = new ArrayList<>(ticks);
            day = new ArrayList<>(minutes);
        }
        Double dayVariance = variancePerSecond(day, DAY_MS, 60_000, 20 * 3_600);
        if (dayVariance == null) {
            return null;
        }
        double logSigmaNow = 0;
        for (int minutesBack : new int[]{5, 15, 60}) {
            Double variance = variancePerSecond(recent, minutesBack * 60_000L, 5_000, minutesBack * 48); // 80% covered
            if (variance == null || variance == 0) {
                return null;
            }
            logSigmaNow += Math.log(variance) / 2 / 3;
        }
        return dayVariance == 0 ? null : Math.log(dayVariance) / 2 - logSigmaNow;
    }

    /**
     * Variance of the log price per second from overlapping moves of about `stepMs` that end inside the last
     * `windowMs`; null when those moves cover fewer than `minCoveredSeconds`.
     */
    private static Double variancePerSecond(List<Tick> series, long windowMs, long stepMs, long minCoveredSeconds) {
        if (series.isEmpty()) {
            return null;
        }
        long cutoff = series.get(series.size() - 1).timeMs() - windowMs;
        double sumSq = 0;
        double sumSeconds = 0;
        long coveredMs = 0;
        int from = 0;
        for (int to = 1; to < series.size(); to++) {
            Tick end = series.get(to);
            while (from + 1 < to && series.get(from + 1).timeMs() <= end.timeMs() - stepMs) {
                from++;
            }
            long dt = end.timeMs() - series.get(from).timeMs();
            if (end.timeMs() <= cutoff || dt < stepMs || dt > 2 * stepMs) {
                continue; // too old, or a gap in the feed
            }
            double r = Math.log(end.value() / series.get(from).value());
            sumSq += r * r;
            sumSeconds += dt / 1000.0;
            coveredMs += end.timeMs() - series.get(to - 1).timeMs();
        }
        return coveredMs < minCoveredSeconds * 1000 ? null : sumSq / sumSeconds;
    }

    // ─── Connection ──────────────────────────────────────────────────────────

    private Mono<Void> connectOnce() {
        URI uri = URI.create(wsUrl);
        HttpHeaders headers = new HttpHeaders();
        try {
            var auth = kalshiSigner.generateAuthHeader(apiKeyId, "GET", uri.getPath());
            headers.add("KALSHI-ACCESS-KEY", auth.getAccessKey());
            headers.add("KALSHI-ACCESS-SIGNATURE", auth.getSignature());
            headers.add("KALSHI-ACCESS-TIMESTAMP", auth.getTimestamp());
        } catch (Exception e) {
            return Mono.error(new RuntimeException("Failed to sign Kalshi BRTI WebSocket handshake", e));
        }
        String subscribe = "{\"id\":1,\"cmd\":\"subscribe\",\"params\":{\"channels\":[\"cfbenchmarks_value\"],"
                + "\"index_ids\":[\"" + INDEX_ID + "\"]}}";
        return client.execute(uri, headers, session -> {
            log.info("BRTI stream connected, subscribing to cfbenchmarks_value {}", INDEX_ID);
            return session.send(Mono.just(session.textMessage(subscribe)))
                    .thenMany(session.receive().map(WebSocketMessage::getPayloadAsText).doOnNext(this::onMessage))
                    .then();
        });
    }

    void onMessage(String text) {
        JsonNode root;
        try {
            root = objectMapper.readTree(text);
        } catch (Exception e) {
            log.debug("BRTI stream — unparseable message: {}", text);
            return;
        }
        String type = root.path("type").asText();
        if ("error".equals(type)) {
            log.error("BRTI stream — Kalshi error: {}", root.path("msg"));
            return;
        }
        if (!"cfbenchmarks_value".equals(type)) {
            return;
        }
        JsonNode msg = root.path("msg");
        if (!INDEX_ID.equals(msg.path("index_id").asText())) {
            return;
        }
        Tick tick;
        try {
            JsonNode frame = objectMapper.readTree(msg.path("data").asText());
            tick = new Tick(frame.path("time").asLong(), Double.parseDouble(frame.path("value").asText()));
        } catch (Exception e) {
            log.warn("BRTI stream — bad data frame: {}", msg.path("data").asText());
            return;
        }
        if (tick.value() <= 0 || tick.timeMs() <= 0) {
            return;
        }
        JsonNode fm = msg.path("last_60s_windowed_average_15min");
        if (fm.isObject()) {
            finalMinute = new FinalMinute(Double.parseDouble(fm.path("value").asText()),
                    fm.path("window_size").asInt(), tick.timeMs());
        }
        record(tick);
        updates.tryEmitNext(tick);
        if (log.isDebugEnabled() && tick.timeMs() / 60_000 != lastLoggedMinute) {
            lastLoggedMinute = tick.timeMs() / 60_000;
            log.debug("BRTI {} | {} ticks buffered | final-minute avg {}", tick.value(), bufferedTicks(), finalMinute);
        }
    }

    private long lastLoggedMinute;

    private int bufferedTicks() {
        synchronized (ticks) {
            return ticks.size();
        }
    }

    void record(Tick tick) {
        synchronized (ticks) {
            if (!ticks.isEmpty() && tick.timeMs() <= ticks.peekLast().timeMs()) {
                return; // duplicate or out of order
            }
            ticks.addLast(tick);
            if (minutes.isEmpty() || tick.timeMs() - minutes.peekLast().timeMs() >= 60_000) {
                minutes.addLast(tick);
                while (minutes.peekFirst().timeMs() < tick.timeMs() - DAY_MS - 60_000) {
                    minutes.removeFirst();
                }
            }
            while (!ticks.isEmpty() && ticks.peekFirst().timeMs() < tick.timeMs() - BUFFER_MS) {
                ticks.removeFirst();
            }
        }
        latest = tick;
    }
}
