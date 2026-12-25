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
 * Keeps ~10 minutes of ticks for short-horizon volatility, and the latest final-minute running
 * average Kalshi publishes before each quarter-hour close (last_60s_windowed_average_15min) —
 * the same 60 ticks KXBTC15M settles on.
 */
@Slf4j
@Service
// strat1.enabled defaults to true like ApplyStrat's own condition (one-hour turns it off explicitly)
@ConditionalOnExpression("${strat1.enabled:true} or ${strat4.enabled:false} or ${strat5.enabled:false} or ${strat6.enabled:false}")
public class BrtiIndexStream {
    private static final String INDEX_ID = "BRTI";
    private static final long BUFFER_MS = 20 * 60_000; // covers a 15-min volatility window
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
            while (!ticks.isEmpty() && ticks.peekFirst().timeMs() < tick.timeMs() - BUFFER_MS) {
                ticks.removeFirst();
            }
        }
        latest = tick;
    }
}
