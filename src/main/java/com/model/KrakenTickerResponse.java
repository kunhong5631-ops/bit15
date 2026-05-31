package com.model;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;
import java.util.Map;

public class KrakenTickerResponse {

    private List<String> error;

    private Map<String, KrakenTicker> result;

    public List<String> getError() {
        return error;
    }

    public void setError(List<String> error) {
        this.error = error;
    }

    public Map<String, KrakenTicker> getResult() {
        return result;
    }

    public void setResult(Map<String, KrakenTicker> result) {
        this.result = result;
    }

    public static class KrakenTicker {

        @JsonProperty("c")
        private List<String> lastTrade;

        public List<String> getLastTrade() {
            return lastTrade;
        }

        public void setLastTrade(List<String> lastTrade) {
            this.lastTrade = lastTrade;
        }

        public double getPrice() {
            return Double.parseDouble(lastTrade.getFirst());
        }
    }
}