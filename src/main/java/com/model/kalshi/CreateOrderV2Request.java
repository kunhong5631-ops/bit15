package com.model.kalshi;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
@JsonInclude(JsonInclude.Include.NON_NULL)
public class CreateOrderV2Request {

    @JsonProperty("ticker")
    private String ticker;                      // required

    @JsonProperty("client_order_id")
    private String clientOrderId;                // required, UUID — idempotency key

    @JsonProperty("side")
    private String side;                         // required: "bid" | "ask" (YES leg only)

    @JsonProperty("count")
    private String count;                        // required, fixed-point string e.g. "10.00"

    @JsonProperty("price")
    private String price;                        // required, fixed-point string e.g. "0.5600"

    @JsonProperty("time_in_force")
    private String timeInForce;                  // "good_till_canceled" | "fill_or_kill" | "immediate_or_cancel"

    @JsonProperty("expiration_time")
    private Long expirationTime;                 // used with good_till_canceled for a resting expiry

    @JsonProperty("self_trade_prevention_type")
    private String selfTradePreventionType;       // "taker_at_cross" | "maker"

    @JsonProperty("post_only")
    private Boolean postOnly;

    @JsonProperty("cancel_order_on_pause")
    private Boolean cancelOrderOnPause;

    @JsonProperty("reduce_only")
    private Boolean reduceOnly;

    @JsonProperty("subaccount")
    private Integer subaccount;

    @JsonProperty("exchange_index")
    private Integer exchangeIndex;

    public CreateOrderV2Request(String ticker, String side, String count, String price) {
        this.ticker = ticker;
        this.side = side;
        this.count = count;
        this.price = price;
    }
}