package com.model.kalshi;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

@JsonIgnoreProperties(ignoreUnknown = true)
public class GetMarketsResponse {

    @JsonProperty("markets")
    private List<Market> markets;

    @JsonProperty("cursor")
    private String cursor;

    public List<Market> getMarkets() { return markets; }
    public String getCursor() { return cursor; }
}