package com.model.kalshi;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Getter;
import lombok.Setter;

import java.util.List;

@Getter
@Setter
@JsonIgnoreProperties(ignoreUnknown = true)
public class GetMarketsResponse {

    @JsonProperty("markets")
    private List<Market> markets;

    @JsonProperty("cursor")
    private String cursor;
}