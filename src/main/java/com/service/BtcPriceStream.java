package com.service;

import com.Interface.PriceUpdatable;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.util.PriceUtils;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.socket.WebSocketMessage;
import org.springframework.web.reactive.socket.client.ReactorNettyWebSocketClient;
import reactor.core.Disposable;
import reactor.core.Disposables;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.util.retry.Retry;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * Live BTC/USD price from public exchange WebSockets (Coinbase, Kraken, Bitstamp), used as a
 * fallback when the local BRTI scraper (ws /ws/btc-price) is not sending.
 *
 * Kalshi settles on CF Benchmarks' BRTI, which is built from these exchanges among others;
 * the median of their latest trades is a close, free proxy — not BRTI itself.
 * Every publishIntervalMs, the median of prices no older than maxAgeSeconds is handed to
 * BtcPriceHub every time (so a price is always fresh when it takes over), which forwards it to strategies only while no BRTI tick
 * has arrived from the local scraper — i.e. this is the fallback. Feeds reconnect on their own.
 * Does nothing if no active strategy needs a BTC price.
 */
@Slf4j
@Service
@ConditionalOnProperty(name = "btcPrice.stream.enabled", havingValue = "true", matchIfMissing = true)
public class BtcPriceStream {

    record Feed(String name, String url, String subscribe, Function<JsonNode, Double> parser) {}

    private record Quote(double price, long atMillis) {}

    private final ObjectProvider<PriceUpdatable> consumers;
    private final ObjectMapper objectMapper;
    private final BtcPriceHub priceHub;
    private final ReactorNettyWebSocketClient client = new ReactorNettyWebSocketClient();
    private final Map<String, Quote> latest = new ConcurrentHashMap<>();
    private final Disposable.Composite subscriptions = Disposables.composite();

    @Value("${btcPrice.publishIntervalMs}")
    private long publishIntervalMs;
    @Value("${btcPrice.maxAgeSeconds}")
    private long maxAgeSeconds;
    @Value("${api.coinbaseWsUrl}")
    private String coinbaseWsUrl;
    @Value("${api.krakenWsUrl}")
    private String krakenWsUrl;
    @Value("${api.bitstampWsUrl}")
    private String bitstampWsUrl;

    private volatile boolean warnedNoFreshPrice;

    public BtcPriceStream(ObjectProvider<PriceUpdatable> consumers, ObjectMapper objectMapper, BtcPriceHub priceHub) {
        this.consumers = consumers;
        this.objectMapper = objectMapper;
        this.priceHub = priceHub;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        if (consumers.stream().findAny().isEmpty()) {
            log.info("BTC price stream — no active strategy needs a BTC price, not connecting");
            return;
        }
        List<Feed> feeds = List.of(
                new Feed("coinbase", coinbaseWsUrl,
                        "{\"type\":\"subscribe\",\"product_ids\":[\"BTC-USD\"],\"channels\":[\"ticker\"]}",
                        BtcPriceStream::parseCoinbase),
                new Feed("kraken", krakenWsUrl,
                        "{\"method\":\"subscribe\",\"params\":{\"channel\":\"ticker\",\"symbol\":[\"BTC/USD\"]}}",
                        BtcPriceStream::parseKraken),
                new Feed("bitstamp", bitstampWsUrl,
                        "{\"event\":\"bts:subscribe\",\"data\":{\"channel\":\"live_trades_btcusd\"}}",
                        BtcPriceStream::parseBitstamp));
        feeds.forEach(feed -> subscriptions.add(connect(feed)));
        subscriptions.add(Flux.interval(Duration.ofMillis(publishIntervalMs)).subscribe(t -> publish()));
        log.info("BTC price stream — connecting to {}", feeds.stream().map(Feed::name).toList());
    }

    @PreDestroy
    public void stop() {
        subscriptions.dispose();
    }

    /** Median of the prices received within maxAgeSeconds, or null if none are fresh. */
    public Double currentPrice() {
        return currentPrice(System.currentTimeMillis());
    }

    Double currentPrice(long nowMillis) {
        double[] fresh = latest.values().stream()
                .filter(q -> nowMillis - q.atMillis() <= maxAgeSeconds * 1000)
                .mapToDouble(Quote::price)
                .toArray();
        return fresh.length == 0 ? null : PriceUtils.median(fresh);
    }

    void record(String feed, double price, long atMillis) {
        latest.put(feed, new Quote(price, atMillis));
    }

    // ─── Connections ──────────────────────────────────────────────────────────

    private Disposable connect(Feed feed) {
        return Mono.defer(() -> client.execute(URI.create(feed.url()), session ->
                        session.send(Mono.just(session.textMessage(feed.subscribe())))
                                .thenMany(session.receive()
                                        .map(WebSocketMessage::getPayloadAsText)
                                        .doOnNext(text -> onMessage(feed, text)))
                                .then()))
                .then(Mono.<Void>error(new IllegalStateException(feed.name() + " WebSocket closed by server")))
                .retryWhen(Retry.backoff(Long.MAX_VALUE, Duration.ofSeconds(1))
                        .maxBackoff(Duration.ofSeconds(30))
                        .doBeforeRetry(s -> log.warn("BTC price stream — {} reconnecting (attempt {}): {}",
                                feed.name(), s.totalRetries() + 1, s.failure().getMessage())))
                .subscribe();
    }

    private void onMessage(Feed feed, String text) {
        JsonNode root;
        try {
            root = objectMapper.readTree(text);
        } catch (Exception e) {
            log.debug("BTC price stream — unparseable {} message: {}", feed.name(), text);
            return;
        }
        if ("bts:request_reconnect".equals(root.path("event").asText())) {
            // Bitstamp asks clients to reconnect before maintenance; erroring triggers the retry loop
            throw new IllegalStateException("bitstamp requested reconnect");
        }
        Double price = feed.parser().apply(root);
        if (price != null && price > 0) {
            record(feed.name(), price, System.currentTimeMillis());
        }
    }

    private void publish() {
        Double price = currentPrice();
        if (price == null) {
            if (!warnedNoFreshPrice) {
                warnedNoFreshPrice = true;
                log.warn("BTC price stream — no exchange price in the last {}s, not publishing", maxAgeSeconds);
            }
            return;
        }
        warnedNoFreshPrice = false;
        log.debug("BTC price stream — {} from {}", price, latest);
        priceHub.onExchangeMedian(price); // only reaches strategies while BRTI is quiet
    }

    // ─── Parsers (formats checked against the live feeds) ─────────────────────

    /** {"type":"ticker","product_id":"BTC-USD","price":"82731.45",...} */
    static Double parseCoinbase(JsonNode root) {
        if (!"ticker".equals(root.path("type").asText()) || !root.hasNonNull("price")) {
            return null;
        }
        return Double.parseDouble(root.get("price").asText());
    }

    /** {"channel":"ticker","type":"snapshot"|"update","data":[{"symbol":"BTC/USD","last":82725.1,...}]} */
    static Double parseKraken(JsonNode root) {
        JsonNode last = root.path("data").path(0).path("last");
        if (!"ticker".equals(root.path("channel").asText()) || !last.isNumber()) {
            return null;
        }
        return last.asDouble();
    }

    /** {"event":"trade","channel":"live_trades_btcusd","data":{"price":82730.0,...}} */
    static Double parseBitstamp(JsonNode root) {
        JsonNode price = root.path("data").path("price");
        if (!"trade".equals(root.path("event").asText()) || !(price.isNumber() || price.isTextual())) {
            return null;
        }
        return price.asDouble(); // also parses "82730.0" if sent as a string
    }
}
