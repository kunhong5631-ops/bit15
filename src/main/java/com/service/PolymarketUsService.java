package com.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.model.polymarket.PmBook;
import com.model.polymarket.PmEventResponse;
import com.model.polymarket.PmMarket;
import com.model.polymarket.PmOrder;
import com.util.PolymarketUsSigner;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.core.publisher.Mono;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Polymarket US (the CFTC-regulated US exchange, docs.polymarket.us): public market data from the gateway
 * and, with an API key, orders on the authenticated API.
 *
 * Single instrument per market: prices are always the YES price. To buy NO at p, send
 * ORDER_INTENT_BUY_SHORT with price 1 - p; to sell NO at p, ORDER_INTENT_SELL_SHORT with price 1 - p.
 */
@Slf4j
@Service
public class PolymarketUsService {
    public static final ZoneId ET = ZoneId.of("America/New_York");
    public static final String BUY_NO = "ORDER_INTENT_BUY_SHORT";
    public static final String SELL_NO = "ORDER_INTENT_SELL_SHORT";
    public static final String GOOD_TILL_CANCEL = "TIME_IN_FORCE_GOOD_TILL_CANCEL";
    public static final String IMMEDIATE_OR_CANCEL = "TIME_IN_FORCE_IMMEDIATE_OR_CANCEL";
    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    private final WebClient gateway;
    private final WebClient api;
    private final String keyId;
    /** Null when no API key is configured: market data still works, trading doesn't. */
    private final PolymarketUsSigner signer;

    /** Thrown when an event or market isn't listed (404), e.g. tomorrow's ladder before 4pm. */
    public static class NotListedException extends RuntimeException {
        public NotListedException(String what) {
            super(what + " not listed");
        }
    }

    public PolymarketUsService(WebClient.Builder builder,
                               @Value("${polymarket.us.gatewayUrl}") String gatewayUrl,
                               @Value("${polymarket.us.apiUrl}") String apiUrl,
                               @Value("${polymarket.us.keyId:}") String keyId,
                               @Value("${polymarket.us.secretKey:}") String secretKey) {
        this.gateway = builder.clone().baseUrl(gatewayUrl).build();
        this.api = builder.clone().baseUrl(apiUrl)
                .defaultHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                .build();
        this.keyId = keyId;
        this.signer = keyId.isBlank() || secretKey.isBlank() ? null : new PolymarketUsSigner(secretKey);
    }

    /** True when an API key is configured, so orders can be placed. */
    public boolean canTrade() {
        return signer != null;
    }

    // ─── Daily BTC ladder ─────────────────────────────────────────────────────

    /**
     * Close date of the newest daily ladder ("BTC Price Today at 5PM ET", event btc-above-day-YYYY-MM-DD).
     * Each daily ladder is listed at 4pm ET the day before and settles at 5pm ET. This is the first 5pm
     * close more than 65 minutes away, so it moves to tomorrow's at 3:55pm, 5 minutes before the listing.
     */
    public static LocalDate dailyCloseDate(ZonedDateTime now) {
        ZonedDateTime nowET = now.withZoneSameInstant(ET);
        ZonedDateTime close = dailyClose(nowET.toLocalDate());
        if (!close.isAfter(nowET.plusMinutes(65))) {
            close = close.plusDays(1);
        }
        return close.toLocalDate();
    }

    /** 5pm ET on that date: when the daily ladder settles and trading stops. */
    public static ZonedDateTime dailyClose(LocalDate closeDate) {
        return closeDate.atTime(17, 0).atZone(ET);
    }

    public static String dailyEventSlug(LocalDate closeDate) {
        return "btc-above-day-" + closeDate;
    }

    // ─── Public market data ───────────────────────────────────────────────────

    /** Every market of an event with its best YES bid/ask. Throws NotListedException if it isn't listed. */
    public List<PmMarket> getEventMarkets(String eventSlug) {
        try {
            PmEventResponse res = gateway.get().uri("/v1/events/slug/{slug}", eventSlug)
                    .retrieve()
                    .bodyToMono(PmEventResponse.class)
                    .block(TIMEOUT);
            return res == null || res.getEvent() == null || res.getEvent().getMarkets() == null
                    ? List.of() : res.getEvent().getMarkets();
        } catch (WebClientResponseException.NotFound e) {
            throw new NotListedException(eventSlug);
        }
    }

    /** Full order book of one market (YES prices, best first). */
    public PmBook getBook(String marketSlug) {
        return gateway.get().uri("/v1/markets/{slug}/book", marketSlug)
                .retrieve()
                .bodyToMono(PmBook.class)
                .block(TIMEOUT);
    }

    /** "yes" or "no" once the market has settled, else null (Polymarket answers 404 until then). */
    public String settlementResult(String marketSlug) {
        try {
            JsonNode res = gateway.get().uri("/v1/markets/{slug}/settlement", marketSlug)
                    .retrieve()
                    .bodyToMono(JsonNode.class)
                    .block(TIMEOUT);
            JsonNode settlement = res == null ? null : res.get("settlement");
            if (settlement == null || !settlement.isNumber()) {
                return null;
            }
            return settlement.asInt() == 1 ? "yes" : settlement.asInt() == 0 ? "no" : null;
        } catch (WebClientResponseException.NotFound e) {
            return null; // not settled yet
        }
    }

    // ─── Orders (API key required) ────────────────────────────────────────────

    /**
     * Places a limit order and returns its exchange order ID. yesPrice is the YES price (see class doc).
     * postOnly rests it as a maker or has it rejected. IOC orders wait for their result (synchronous
     * execution), so getOrder right after shows the final fill.
     */
    public String createOrder(String marketSlug, String intent, BigDecimal yesPrice, int quantity, String tif,
                              boolean postOnly) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("marketSlug", marketSlug);
        body.put("intent", intent);
        body.put("type", "ORDER_TYPE_LIMIT");
        body.put("price", Map.of("value", yesPrice.setScale(2, RoundingMode.HALF_UP).toPlainString(), "currency", "USD"));
        body.put("quantity", quantity);
        body.put("tif", tif);
        if (postOnly) {
            body.put("participateDontInitiate", true);
        }
        if (IMMEDIATE_OR_CANCEL.equals(tif)) {
            body.put("synchronousExecution", true);
            body.put("maxBlockTime", "5");
        }
        JsonNode res = signed(api.post().uri("/v1/orders"), "POST", "/v1/orders")
                .bodyValue(body)
                .retrieve()
                .onStatus(HttpStatusCode::isError, PolymarketUsService::error)
                .bodyToMono(JsonNode.class)
                .block(TIMEOUT);
        String id = res == null || res.get("id") == null ? null : res.get("id").asText();
        if (id == null || id.isBlank()) {
            throw new IllegalStateException("Polymarket US returned no order id: " + res);
        }
        return id;
    }

    public PmOrder getOrder(String orderId) {
        String path = "/v1/order/" + orderId;
        PmOrder.Response res = signed(api.get().uri(path), "GET", path)
                .retrieve()
                .onStatus(HttpStatusCode::isError, PolymarketUsService::error)
                .bodyToMono(PmOrder.Response.class)
                .block(TIMEOUT);
        return res == null ? null : res.getOrder();
    }

    public void cancelOrder(String orderId, String marketSlug) {
        String path = "/v1/order/" + orderId + "/cancel";
        signed(api.post().uri(path), "POST", path)
                .bodyValue(Map.of("marketSlug", marketSlug))
                .retrieve()
                .onStatus(HttpStatusCode::isError, PolymarketUsService::error)
                .toBodilessEntity()
                .block(TIMEOUT);
    }

    // ─── Helpers ──────────────────────────────────────────────────────────────

    private <S extends WebClient.RequestHeadersSpec<?>> S signed(S spec, String method, String path) {
        if (signer == null) {
            throw new IllegalStateException("No Polymarket US API key: set POLYMARKET_KEY_ID and POLYMARKET_SECRET_KEY");
        }
        String timestamp = String.valueOf(System.currentTimeMillis());
        spec.header("X-PM-Access-Key", keyId)
                .header("X-PM-Timestamp", timestamp)
                .header("X-PM-Signature", signer.sign(timestamp, method, path));
        return spec;
    }

    private static Mono<Throwable> error(org.springframework.web.reactive.function.client.ClientResponse res) {
        return res.bodyToMono(String.class).defaultIfEmpty("")
                .map(body -> new RuntimeException("Polymarket US " + res.statusCode().value() + ": " + body));
    }
}
