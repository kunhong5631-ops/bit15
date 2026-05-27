package com.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.Map;

@JsonIgnoreProperties(ignoreUnknown = true)
public class CoinMarketCapResponse {

    private Map<String, CryptoData> data;

    public Map<String, CryptoData> getData() { return data; }
    public void setData(Map<String, CryptoData> data) { this.data = data; }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class CryptoData {
        private String name;
        private Quote quote;

        public String getName() { return name; }
        public void setName(String name) { this.name = name; }

        public Quote getQuote() { return quote; }
        public void setQuote(Quote quote) { this.quote = quote; }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Quote {
        @JsonProperty("USD")
        private UsdPrice USD;

        public UsdPrice getUSD() { return USD; }
        public void setUSD(UsdPrice USD) { this.USD = USD; }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class UsdPrice {
        private Double price;

        public Double getPrice() { return price; }
        public void setPrice(Double price) { this.price = price; }
    }
}