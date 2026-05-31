package com.service;

import com.model.*;
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;

@Service
public class FetchCrypto {

    private final WebClient cmcwebClient;
    private final WebClient coinbaseWebClient;
    private final WebClient krakenWebClient;
    private final WebClient bitstampWebClient;
    public FetchCrypto(@Qualifier("cmcWebClient") WebClient cmcwebClient,
                       @Qualifier("coinBaseWebClient") WebClient coinbaseWebClient,
                       @Qualifier("krakenWebClient") WebClient krakenWebClient,
                       @Qualifier("bitStampWebClient") WebClient bitstampWebClient) {
        this.cmcwebClient = cmcwebClient;
        this.coinbaseWebClient = coinbaseWebClient;
        this.krakenWebClient = krakenWebClient;
        this.bitstampWebClient = bitstampWebClient;
    }


    public Double getBitcoinPriceFromCoinMarketCap() {
        CoinMarketCapResponse response =
                cmcwebClient.get()
                        .retrieve()
                        .bodyToMono(CoinMarketCapResponse.class)
                        .block();

        assert response != null;
        return response.getData().get("BTC").getQuote().getUSD().getPrice();
    }

    public Double getBitcoinPriceFromCoinBase(){
        CoinbasePriceResponse response = coinbaseWebClient.get().retrieve().bodyToMono(CoinbasePriceResponse.class).block();
        assert response != null;
        return Double.parseDouble(response.getData().getAmount());
    }

    public Double getBitCoinPriceFromKraken(){
        KrakenTickerResponse response = krakenWebClient.get()
                .retrieve()
                .bodyToMono(KrakenTickerResponse.class)
                .block();
        assert response != null;
        return response.getResult()
                .values()
                .iterator()
                .next()
                .getPrice();
    }

    public Double getBitCoinPriceFromBitstamp(){
            BitstampTickerResponse response = bitstampWebClient.get()
                    .retrieve()
                    .bodyToMono(BitstampTickerResponse.class)
                    .block();

            if (response == null) {
                throw new RuntimeException("Failed to fetch Bitstamp BTC price");
            }

            return Double.parseDouble(response.getLast());
        }
    }

