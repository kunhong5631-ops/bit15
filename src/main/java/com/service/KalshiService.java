package com.service;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.model.kalshi.*;
import org.springframework.beans.factory.annotation.Autowired;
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

    @Value("${betting.getEvent}")
    private String bettingGetEvent;

    @Value("${betting.createOrder}")
    private String createOrderPath;

    public KalshiService(@Qualifier("kalshiWebClient") WebClient kalshiWebClient) {
        this.kalshiWebClient = kalshiWebClient;
    }

    public GetEventResponse getBTCEvent(String eventTicker) {
        return kalshiWebClient.get()
                .uri(bettingGetEvent+ eventTicker)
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
        ZonedDateTime nowET = ZonedDateTime.now(ZoneId.of("America/New_York"));

        int minute = nowET.getMinute();
        int nextMinute = ((minute / 15) + 1) * 15;

        ZonedDateTime target;

        if (nextMinute == 60) {
            target = nowET.plusHours(1)
                    .withMinute(0)
                    .withSecond(0)
                    .withNano(0);
        } else {
            target = nowET.withMinute(nextMinute)
                    .withSecond(0)
                    .withNano(0);
        }

        String formattedDate = target.format(
                        DateTimeFormatter.ofPattern("yyMMMddHHmm")
                                .withLocale(Locale.ENGLISH))
                .toUpperCase();

        return "KXBTC15M-" + formattedDate;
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


//    public Order createOrder(CreateOrderRequest orderRequest) {
//        return kalshiWebClient.post()
//                .uri(createOrderPath)
//                .bodyValue(orderRequest)
//                .retrieve()
//                .onStatus(HttpStatusCode::is4xxClientError,
//                        res -> res.bodyToMono(String.class)
//                                .map(body -> new RuntimeException("Order failed 4xx: " + body)))
//                .bodyToMono(CreateOrderResponse.class)
//                .map(CreateOrderResponse::getOrder)
//                .block();
//    }
public Order createOrder(CreateOrderRequest orderRequest) {
    // 👇 add this
    try {
        ObjectMapper mapper = new ObjectMapper();
        mapper.setSerializationInclusion(JsonInclude.Include.NON_NULL);
        System.out.println("=== ORDER REQUEST JSON ===");
        System.out.println(mapper.writeValueAsString(orderRequest));
        System.out.println("==========================");
    } catch (Exception e) {
        System.out.println("Could not serialize order request");
    }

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
