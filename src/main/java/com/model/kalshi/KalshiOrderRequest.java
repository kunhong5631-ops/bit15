package com.model.kalshi;

import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
public class KalshiOrderRequest {

    @JsonProperty("ticker")
    private String ticker;

    @JsonProperty("client_order_id")
    private String clientOrderId;

    @JsonProperty("count")
    private Integer count;

    @JsonProperty("yes_price")
    private Integer yesPrice;

    @JsonProperty("no_price")
    private Integer noPrice;

    @JsonProperty("post_only")
    private Boolean postOnly;

    @JsonProperty("reduce_only")
    private Boolean reduceOnly;

    // Constructor
    public KalshiOrderRequest(String ticker, String clientOrderId,
                              Integer count, Integer yesPrice, Integer noPrice) {
        this.ticker = ticker;
        this.clientOrderId = clientOrderId;
        this.count = count;
        this.yesPrice = yesPrice;
        this.noPrice = noPrice;
        this.postOnly = false;
        this.reduceOnly = false;
    }
}