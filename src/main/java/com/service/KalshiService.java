package com.service;

import com.model.kalshi.*;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;

import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;

@Service
public class KalshiService {

    private final WebClient kalshiWebClient;

    @Value("${betting.baseurl}")
    private String bettingBaseUrl;

    @Value("${betting.getEvent}")
    private String bettingGetEvent;

    @Value("${betting.createOrder}")
    private String createOrderPath;

    @Value("${betting.accessKey}")
    private String apiKeyId;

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

    public String latestBtc15MinEventTicker() {
        // Kalshi uses US Eastern Time
        ZonedDateTime nowET = ZonedDateTime.now(ZoneId.of("America/New_York"));

        // Round DOWN to the nearest 15-minute window
        int minute = nowET.getMinute();
        int roundedMinute = (minute / 15) * 15;

        ZonedDateTime windowStart = nowET
                .withMinute(roundedMinute)
                .withSecond(0)
                .withNano(0);

        // Format: KXBTC15M-26MAY281345
        DateTimeFormatter formatter = DateTimeFormatter
                .ofPattern("yyMMMddHHmm")
                .withLocale(Locale.ENGLISH);

        String formattedDate = windowStart.format(formatter).toUpperCase();

        return String.format("KXBTC15M-%s", formattedDate);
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

    public Order getEventOrder(String orderId) {
        return kalshiWebClient.get()
                .uri("/portfolio/orders/{orderId}", orderId)
                .retrieve()
                .bodyToMono(GetOrderResponse.class)
                .map(GetOrderResponse::getOrder)
                .block();
    }


    public Order createOrder(CreateOrderRequest orderRequest) {
        return kalshiWebClient.post()
                .uri(createOrderPath)
                .bodyValue(orderRequest)
                .retrieve()
                .onStatus(HttpStatusCode::is4xxClientError,
                        res -> res.bodyToMono(String.class)
                                .map(body -> new RuntimeException("Order failed 4xx: " + body)))
                .bodyToMono(CreateOrderResponse.class)
                .map(CreateOrderResponse::getOrder)
                .block();
    }
}
