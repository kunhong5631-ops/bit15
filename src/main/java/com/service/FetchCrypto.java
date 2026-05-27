package com.service;

import com.model.BinancePriceResponse;
import com.model.CoinMarketCapResponse;
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;

@Service
public class FetchCrypto {

    private final WebClient webClient;
    @Value("${api.endpoint}")
    private String baseEndpoint;
    public FetchCrypto(@Qualifier("cmcWebClient") WebClient webClient) {
        this.webClient = webClient;
    }


    public Double getBitcoinPrice() {
        CoinMarketCapResponse response =
                webClient.get()
                        .uri(baseEndpoint)
                        .retrieve()
                        .bodyToMono(CoinMarketCapResponse.class)
                        .block();

        assert response != null;
        return response.getData().get("BTC").getQuote().getUSD().getPrice();
    }
}