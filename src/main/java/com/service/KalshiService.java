package com.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.model.kalshi.*;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;

import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;

@Service
public class KalshiService {
    private final WebClient kalshiWebClient;
    @Value("${betting.getEvent}")
    private String bettingGetEvent;
    @Value("${betting.createOrder}")
    private String createOrderPath;

    public KalshiService(@Qualifier("kalshiWebClient") WebClient kalshiWebClient) {
        this.kalshiWebClient = kalshiWebClient;
    }

    public GetEventResponse getBTCEvent(String eventTicker) {
        return kalshiWebClient.get()
                .uri(bettingGetEvent + eventTicker)
                .retrieve()
                .onStatus(HttpStatusCode::is4xxClientError,
                        res -> res.bodyToMono(String.class)
                                .map(body -> new RuntimeException("Kalshi 4xx: " + body)))
                .onStatus(HttpStatusCode::is5xxServerError,
                        res -> res.bodyToMono(String.class)
                                .map(body -> new RuntimeException("Kalshi 5xx: " + body)))
                .bodyToMono(GetEventResponse.class)
                .block();
    }

    /** Markets in an event, or an empty list if Kalshi returned none. */
    public List<Market> getEventMarkets(String eventTicker) {
        GetEventResponse res = getBTCEvent(eventTicker);
        return res == null || res.getMarkets() == null ? List.of() : res.getMarkets();
    }

    /** Event ticker of the currently open 15-min market, e.g. KXBTC15M-25OCT191215 (named by its close time). */
    public String latestBtc15MinEventTicker() {
        ZonedDateTime nowET = ZonedDateTime.now(ZoneId.of("America/New_York"));
        int nextQuarter = ((nowET.getMinute() / 15) + 1) * 15;
        ZonedDateTime close = nowET.truncatedTo(ChronoUnit.HOURS).plusMinutes(nextQuarter);
        return "KXBTC15M-" + formatTickerTime(close, "yyMMMddHHmm");
    }

    /** Event ticker of the currently open hourly market, e.g. KXBTCD-25OCT1913 (named by its close time). */
    public String latestBtc1HourEventTicker() {
        ZonedDateTime nowET = ZonedDateTime.now(ZoneId.of("America/New_York"));
        ZonedDateTime close = nowET.truncatedTo(ChronoUnit.HOURS).plusHours(1);
        return "KXBTCD-" + formatTickerTime(close, "yyMMMddHH");
    }

    private static String formatTickerTime(ZonedDateTime time, String pattern) {
        return time.format(DateTimeFormatter.ofPattern(pattern).withLocale(Locale.ENGLISH)).toUpperCase();
    }

    public List<Market> getLastTenBtc15MinResults() {
        return kalshiWebClient.get()
                .uri(uriBuilder -> uriBuilder
                        .path("/markets")
                        .queryParam("series_ticker", "KXBTC15M")
                        .queryParam("status", "settled")
                        .queryParam("limit", 10)
                        .build())
                .retrieve()
                .bodyToMono(GetMarketsResponse.class)
                .map(GetMarketsResponse::getMarkets)
                .block();
    }

    /** Current state of an order: status resting|canceled|executed, fill_count_fp, remaining_count_fp. */
    public Order getEventOrder(String orderId) {
        return kalshiWebClient.get()
                .uri("/trade-api/v2/portfolio/orders/{orderId}", orderId)
                .retrieve()
                .bodyToMono(GetOrderResponse.class)
                .map(GetOrderResponse::getOrder)
                .block();
    }

    /** The order sent with this client order id, or null if Kalshi has none for that market. */
    public Order findOrder(String marketTicker, String clientOrderId) {
        GetOrdersResponse response = kalshiWebClient.get()
                .uri(uriBuilder -> uriBuilder
                        .path("/trade-api/v2/portfolio/orders")
                        .queryParam("ticker", marketTicker)
                        .queryParam("limit", 1000)
                        .build())
                .retrieve()
                .bodyToMono(GetOrdersResponse.class)
                .block();
        if (response == null || response.getOrders() == null) {
            throw new IllegalStateException("Kalshi returned no order list for " + marketTicker);
        }
        return response.getOrders().stream()
                .filter(o -> clientOrderId.equals(o.getClientOrderId()))
                .findFirst().orElse(null);
    }

    /**
     * Cancels a resting order (V2, auto-routed to the market's shard by ticker).
     * Returns the number of contracts that were still resting and got canceled.
     */
    public double cancelOrder(String orderId, String marketTicker) {
        JsonNode response = kalshiWebClient.delete()
                .uri(uriBuilder -> uriBuilder
                        .path("/trade-api/v2/portfolio/events/orders/{orderId}")
                        .queryParam("market_ticker", marketTicker)
                        .build(orderId))
                .retrieve()
                .onStatus(HttpStatusCode::is4xxClientError,
                        res -> res.bodyToMono(String.class)
                                .map(body -> new RuntimeException("Cancel failed 4xx: " + body)))
                .bodyToMono(JsonNode.class)
                .block();
        return response == null ? 0 : response.path("reduced_by").asDouble();
    }

    public CreateOrderV2Response createOrder(CreateOrderV2Request orderRequest) {
        return kalshiWebClient.post()
                .uri(createOrderPath)
                .bodyValue(orderRequest)
                .retrieve()
                .onStatus(HttpStatusCode::is4xxClientError,
                        res -> res.bodyToMono(String.class)
                                .map(body -> new OrderRejectedException("Order failed 4xx: " + body)))
                .bodyToMono(CreateOrderV2Response.class)
                .block();
    }
}
