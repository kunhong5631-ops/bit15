package com.recorder;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.socket.WebSocketMessage;
import org.springframework.web.reactive.socket.client.ReactorNettyWebSocketClient;
import reactor.core.Disposable;
import reactor.core.publisher.Mono;
import reactor.util.retry.Retry;

import java.net.URI;
import java.time.Duration;

/**
 * Every BTC-USD trade on Coinbase, for the recorder only: BRTI has no volume, so this is where the recorded
 * volume comes from. No strategy reads it.
 */
@Slf4j
@Service
@ConditionalOnProperty(name = "recorder.enabled", havingValue = "true")
public class CoinbaseTradeFeed {
    private static final String SUBSCRIBE =
            "{\"type\":\"subscribe\",\"product_ids\":[\"BTC-USD\"],\"channels\":[\"matches\",\"heartbeat\"]}";
    /** Coinbase sends a heartbeat every second, so this long without any message means the feed is down. */
    private static final long SILENT_MS = 5_000;

    /** Trades since the previous drain. volume and buyVolume are in BTC; buyVolume = the buyer took the offer. */
    public record Trades(Double lastPrice, double volume, double buyVolume) {}

    private final ObjectMapper objectMapper;
    private final ReactorNettyWebSocketClient client = new ReactorNettyWebSocketClient();
    @Value("${api.coinbaseWsUrl}")
    private String url;

    private Disposable connection;
    private volatile boolean stopping;

    // Guarded by this
    private long lastMessageMs;
    private boolean interrupted = true; // the first, partial second after a (re)connect isn't a full second
    private Double lastPrice;
    private double volume;
    private double buyVolume;

    public CoinbaseTradeFeed(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @PostConstruct
    public void start() {
        connection = Mono.defer(() -> client.execute(URI.create(url), session ->
                        session.send(Mono.just(session.textMessage(SUBSCRIBE)))
                                .thenMany(session.receive()
                                        .map(WebSocketMessage::getPayloadAsText)
                                        .timeout(Duration.ofSeconds(30)) // a dead socket can stay open silently
                                        .doOnNext(text -> onMessage(text, System.currentTimeMillis())))
                                .then()))
                .then(Mono.<Void>error(new IllegalStateException("Coinbase WebSocket closed by server")))
                .doOnError(e -> onDisconnected())
                .retryWhen(Retry.backoff(Long.MAX_VALUE, Duration.ofSeconds(1))
                        .maxBackoff(Duration.ofSeconds(30))
                        .filter(e -> !stopping)
                        .doBeforeRetry(s -> log.warn("Recorder — Coinbase trades reconnecting (attempt {}): {}",
                                s.totalRetries() + 1, s.failure().getMessage())))
                .subscribe(null, e -> {
                    if (!stopping) {
                        log.error("Recorder — Coinbase trades stopped reconnecting", e);
                    }
                });
    }

    @EventListener(ContextClosedEvent.class)
    @PreDestroy
    public void stop() {
        stopping = true;
        if (connection != null) {
            connection.dispose();
        }
    }

    /** What traded since the last call, or null if the feed was down for any part of that time. */
    public synchronized Trades drain(long nowMs) {
        boolean live = !interrupted && nowMs - lastMessageMs <= SILENT_MS;
        Trades trades = live ? new Trades(lastPrice, volume, buyVolume) : null;
        interrupted = nowMs - lastMessageMs > SILENT_MS;
        volume = 0;
        buyVolume = 0;
        return trades;
    }

    private synchronized void onDisconnected() {
        interrupted = true;
        lastMessageMs = 0;
    }

    void onMessage(String text, long nowMs) {
        JsonNode root;
        try {
            root = objectMapper.readTree(text);
        } catch (Exception e) {
            log.debug("Recorder — unparseable Coinbase message: {}", text);
            return;
        }
        String type = root.path("type").asText();
        if ("error".equals(type)) {
            log.warn("Recorder — Coinbase error: {}", text);
            return;
        }
        synchronized (this) {
            lastMessageMs = nowMs;
            if (!"match".equals(type)) {
                return; // heartbeat, subscriptions, or last_match (a trade from before we connected)
            }
            double size = root.path("size").asDouble();
            lastPrice = root.path("price").asDouble();
            volume += size;
            if ("sell".equals(root.path("side").asText())) { // side is the maker's: a resting sell was bought
                buyVolume += size;
            }
        }
    }
}
