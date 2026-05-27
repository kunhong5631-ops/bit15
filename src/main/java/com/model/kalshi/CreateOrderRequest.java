package com.model.kalshi;


import com.fasterxml.jackson.annotation.JsonProperty;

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
    private String selfTradePreventionType;     // "taker_at_cross" | "maker"

    // Fluent builder setters
    public CreateOrderRequest ticker(String ticker)                          { this.ticker = ticker;                             return this; }
    public CreateOrderRequest side(String side)                              { this.side = side;                                 return this; }
    public CreateOrderRequest action(String action)                          { this.action = action;                             return this; }
    public CreateOrderRequest clientOrderId(String id)                       { this.clientOrderId = id;                          return this; }
    public CreateOrderRequest count(int count)                               { this.count = count;                               return this; }
    public CreateOrderRequest yesPrice(int yesPrice)                        { this.yesPrice = yesPrice;                         return this; }
    public CreateOrderRequest noPrice(int noPrice)                          { this.noPrice = noPrice;                           return this; }
    public CreateOrderRequest timeInForce(String timeInForce)               { this.timeInForce = timeInForce;                   return this; }
    public CreateOrderRequest expirationTs(long expirationTs)               { this.expirationTs = expirationTs;                 return this; }
    public CreateOrderRequest buyMaxCost(int buyMaxCost)                    { this.buyMaxCost = buyMaxCost;                     return this; }
    public CreateOrderRequest postOnly(boolean postOnly)                    { this.postOnly = postOnly;                         return this; }
    public CreateOrderRequest reduceOnly(boolean reduceOnly)                { this.reduceOnly = reduceOnly;                     return this; }
    public CreateOrderRequest cancelOrderOnPause(boolean v)                 { this.cancelOrderOnPause = v;                      return this; }
    public CreateOrderRequest selfTradePreventionType(String type)          { this.selfTradePreventionType = type;              return this; }
}