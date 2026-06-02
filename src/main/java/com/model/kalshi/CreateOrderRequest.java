package com.model.kalshi;


import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
@JsonInclude(JsonInclude.Include.NON_NULL)
public class CreateOrderRequest {

    @JsonProperty("ticker")
    private String ticker;                      // required

    @JsonProperty("side")
    private String side;                        // required: "yes" | "no"

    @JsonProperty("action")
    private String action;                      // required: "buy" | "sell"

    @JsonProperty("client_order_id")
    private String clientOrderId;

    @JsonProperty("count")
    private Integer count;                      // whole contracts only, >= 1

    @JsonProperty("yes_price")
    private Integer yesPrice;                   // 1–99 cents

    @JsonProperty("no_price")
    private Integer noPrice;                    // 1–99 cents

    @JsonProperty("time_in_force")
    private String timeInForce;                 // "fill_or_kill" | "good_till_canceled" | "immediate_or_cancel"

    @JsonProperty("expiration_ts")
    private Long expirationTs;

    @JsonProperty("buy_max_cost")
    private Integer buyMaxCost;                 // cents, triggers FoK behavior

    @JsonProperty("post_only")
    private Boolean postOnly;

    @JsonProperty("reduce_only")
    private Boolean reduceOnly;

    @JsonProperty("cancel_order_on_pause")
    private Boolean cancelOrderOnPause;

    @JsonProperty("self_trade_prevention_type")
    private String selfTradePreventionType; // "taker_at_cross" | "maker"

    @JsonProperty("yes_price_dollars")
    private String yesPriceDollars;             // e.g. "0.5600"

    @JsonProperty("no_price_dollars")
    private String noPriceDollars;


    public CreateOrderRequest(String ticker, String side, String action) {
        this.ticker = ticker;
        this.side = side;
        this.action = action;
    }
}