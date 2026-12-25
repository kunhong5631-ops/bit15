package com.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.model.kalshi.KalshiOrderBook;
import com.util.KalshiSigner;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.socket.WebSocketMessage;
import org.springframework.web.reactive.socket.WebSocketSession;
import org.springframework.web.reactive.socket.client.ReactorNettyWebSocketClient;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.netty.http.client.HttpClient;
import reactor.netty.http.client.WebsocketClientSpec;
import reactor.util.retry.Retry;

import java.math.BigDecimal;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Keeps a live local order book for each tracked Kalshi market using the
 * authenticated WebSocket "orderbook_delta" channel, instead of polling REST.
 *
 * Usage:
 *   stream.track("KXBTC15M-...");          // start receiving the book
 *   stream.getBook("KXBTC15M-...");        // read current best bid/ask (null until snapshot arrives)
 *   stream.updates().subscribe(ticker -> ...) // react to every change
 *   stream.untrack("KXBTC15M-...");        // stop when the market closes
 *
 * Each market gets its own subscription (sid). If a sequence gap is detected or the
 * socket drops, it reconnects and resubscribes to everything, so books are rebuilt
 * from fresh snapshots. While disconnected, getBook() returns null rather than stale data.
 */
@Slf4j
@Service
public class KalshiOrderBookStream {

    private static final String CHANNEL = "orderbook_delta";

    private final KalshiSigner kalshiSigner;
    private final ObjectMapper objectMapper;
    private final ReactorNettyWebSocketClient client;

    @Value("${betting.wsUrl}")
    private String wsUrl;
    @Value("${betting.accessKey}")
    private String apiKeyId;

    /** Markets the app wants; survives reconnects. */
    private final Set<String> trackedTickers = ConcurrentHashMap.newKeySet();
    /** Books for the current connection; cleared on disconnect. */
    private final Map<String, KalshiOrderBook> books = new ConcurrentHashMap<>();

    // Per-connection state, guarded by "this"
    private Sinks.Many<String> outbound;
    private int nextCmdId = 1;
    private final Map<Integer, String> pendingSubscribes = new ConcurrentHashMap<>(); // cmd id -> ticker
    private final Map<Integer, String> sidToTicker = new ConcurrentHashMap<>();
    private final Map<String, Integer> tickerToSid = new ConcurrentHashMap<>();
    private final Map<Integer, Long> lastSeq = new ConcurrentHashMap<>();

    private final Sinks.Many<String> updates = Sinks.many().multicast().directBestEffort();
    private Disposable connection;
    private volatile boolean stopping;

    public KalshiOrderBookStream(KalshiSigner kalshiSigner, ObjectMapper objectMapper) {
        this.kalshiSigner = kalshiSigner;
        this.objectMapper = objectMapper;
        // Snapshots can exceed Netty's default 64KB frame limit
        this.client = new ReactorNettyWebSocketClient(HttpClient.create(),
                () -> WebsocketClientSpec.builder().maxFramePayloadLength(1024 * 1024));
    }

    @PostConstruct
    public void start() {
        connection = Mono.defer(this::connectOnce)
                .then(Mono.<Void>error(new IllegalStateException("Kalshi WebSocket closed by server")))
                .retryWhen(Retry.backoff(Long.MAX_VALUE, Duration.ofSeconds(1))
                        .maxBackoff(Duration.ofSeconds(10))
                        .filter(e -> !stopping) // a socket dropped by our own shutdown isn't worth reconnecting
                        .doBeforeRetry(s -> log.warn("Kalshi WS reconnecting (attempt {}): {}",
                                s.totalRetries() + 1, s.failure().getMessage())))
                .subscribe(null, e -> {
                    if (!stopping) {
                        log.error("Kalshi WS stopped reconnecting", e);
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

    /** Start streaming the order book for a market. Safe to call repeatedly. */
    public void track(String marketTicker) {
        if (trackedTickers.add(marketTicker)) {
            subscribe(marketTicker);
        }
    }

    /** Stop streaming a market (e.g. after it closes). */
    public synchronized void untrack(String marketTicker) {
        if (!trackedTickers.remove(marketTicker)) {
            return;
        }
        books.remove(marketTicker);
        Integer sid = tickerToSid.remove(marketTicker);
        if (sid != null) {
            sidToTicker.remove(sid);
            lastSeq.remove(sid);
            send(Map.of("id", nextCmdId++, "cmd", "unsubscribe", "params", Map.of("sids", List.of(sid))));
        }
    }

    /** Current book for a tracked market, or null if no snapshot has arrived yet / disconnected. */
    public KalshiOrderBook getBook(String marketTicker) {
        return books.get(marketTicker);
    }

    /** Emits a market ticker every time its book changes. */
    public Flux<String> updates() {
        return updates.asFlux();
    }

    // ─── Connection ──────────────────────────────────────────────────────────

    private Mono<Void> connectOnce() {
        URI uri = URI.create(wsUrl);
        HttpHeaders headers = new HttpHeaders();
        try {
            // Signed exactly like REST: timestamp + "GET" + "/trade-api/ws/v2"
            var auth = kalshiSigner.generateAuthHeader(apiKeyId, "GET", uri.getPath());
            headers.add("KALSHI-ACCESS-KEY",       auth.getAccessKey());
            headers.add("KALSHI-ACCESS-SIGNATURE", auth.getSignature());
            headers.add("KALSHI-ACCESS-TIMESTAMP", auth.getTimestamp());
        } catch (Exception e) {
            return Mono.error(new RuntimeException("Failed to sign Kalshi WebSocket handshake", e));
        }
        return client.execute(uri, headers, this::handleSession);
    }

    private Mono<Void> handleSession(WebSocketSession session) {
        Sinks.Many<String> out = Sinks.many().unicast().onBackpressureBuffer();
        onConnected(out);
        log.info("Kalshi WS connected, tracking {}", trackedTickers);

        Mono<Void> sending = session.send(out.asFlux().map(session::textMessage));
        Mono<Void> receiving = session.receive()
                .map(WebSocketMessage::getPayloadAsText)
                .doOnNext(this::handleMessage)
                .doFinally(signal -> {
                    onDisconnected();
                    out.tryEmitComplete();
                })
                .then();
        return Mono.when(sending, receiving);
    }

    private synchronized void onConnected(Sinks.Many<String> out) {
        outbound = out;
        trackedTickers.forEach(this::subscribe);
    }

    private synchronized void onDisconnected() {
        outbound = null;
        books.clear();
        pendingSubscribes.clear();
        sidToTicker.clear();
        tickerToSid.clear();
        lastSeq.clear();
    }

    private synchronized void subscribe(String marketTicker) {
        if (outbound == null) {
            return; // will subscribe on (re)connect
        }
        int id = nextCmdId++;
        pendingSubscribes.put(id, marketTicker);
        send(Map.of("id", id, "cmd", "subscribe",
                "params", Map.of("channels", List.of(CHANNEL), "market_ticker", marketTicker)));
    }

    private synchronized void send(Object command) {
        if (outbound == null) {
            return;
        }
        try {
            outbound.tryEmitNext(objectMapper.writeValueAsString(command));
        } catch (Exception e) {
            log.error("Failed to send Kalshi WS command {}", command, e);
        }
    }

    // ─── Message handling ────────────────────────────────────────────────────

    private void handleMessage(String text) {
        JsonNode root;
        try {
            root = objectMapper.readTree(text);
        } catch (Exception e) {
            log.warn("Unparseable Kalshi WS message: {}", text);
            return;
        }
        String type = root.path("type").asText();
        JsonNode msg = root.path("msg");

        switch (type) {
            case "subscribed"         -> onSubscribed(root.path("id").asInt(), msg.path("sid").asInt());
            case "orderbook_snapshot" -> onSnapshot(root, msg);
            case "orderbook_delta"    -> onDelta(root, msg);
            case "error"              -> log.error("Kalshi WS error (cmd id {}): {}", root.path("id").asText(), msg);
            default                   -> log.debug("Kalshi WS {}", text);
        }
    }

    private synchronized void onSubscribed(int cmdId, int sid) {
        String ticker = pendingSubscribes.remove(cmdId);
        if (ticker == null) {
            return;
        }
        if (!trackedTickers.contains(ticker)) {
            // untracked while the subscribe was in flight
            send(Map.of("id", nextCmdId++, "cmd", "unsubscribe", "params", Map.of("sids", List.of(sid))));
            return;
        }
        sidToTicker.put(sid, ticker);
        tickerToSid.put(ticker, sid);
    }

    private void onSnapshot(JsonNode root, JsonNode msg) {
        String ticker = msg.path("market_ticker").asText();
        if (!trackedTickers.contains(ticker)) {
            return;
        }
        lastSeq.put(root.path("sid").asInt(), root.path("seq").asLong());

        KalshiOrderBook book = new KalshiOrderBook(ticker);
        loadSide(book, "yes", msg.path("yes_dollars_fp"));
        loadSide(book, "no",  msg.path("no_dollars_fp"));
        books.put(ticker, book);
        log.info("Kalshi book snapshot {}", book);
        updates.tryEmitNext(ticker);
    }

    private void onDelta(JsonNode root, JsonNode msg) {
        int sid = root.path("sid").asInt();
        long seq = root.path("seq").asLong();
        Long prev = lastSeq.put(sid, seq);
        if (prev != null && seq != prev + 1) {
            // Missed a message: the local book can no longer be trusted. Erroring here
            // tears down the socket and the retry loop rebuilds every book from a snapshot.
            throw new IllegalStateException("Kalshi WS sequence gap on sid " + sid + ": " + prev + " -> " + seq);
        }

        KalshiOrderBook book = books.get(msg.path("market_ticker").asText());
        if (book == null) {
            return;
        }
        String side = msg.path("side").asText();
        String price = msg.path("price_dollars").asText();
        String delta = msg.path("delta_fp").asText();
        // Deltas can arrive many times a second, so they're DEBUG-only.
        // Enable with logging.level.com.service.KalshiOrderBookStream=DEBUG
        String topBefore = log.isDebugEnabled() ? book.toString() : null;
        book.applyDelta(side, new BigDecimal(price), new BigDecimal(delta));
        if (log.isDebugEnabled()) {
            String topAfter = book.toString();
            log.debug("Kalshi delta {} {} @ {} {} (seq {}) | {}", book.getTicker(), side, price, delta, seq,
                    topAfter.equals(topBefore) ? "top unchanged" : topAfter);
        }
        updates.tryEmitNext(book.getTicker());
    }

    private void loadSide(KalshiOrderBook book, String side, JsonNode levels) {
        for (JsonNode level : levels) {
            book.setLevel(side, new BigDecimal(level.get(0).asText()), new BigDecimal(level.get(1).asText()));
        }
    }
}
