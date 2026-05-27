package com.model.kalshi;

import com.fasterxml.jackson.annotation.JsonProperty;

public class Order {

    @JsonProperty("order_id")           private String orderId;
    @JsonProperty("user_id")            private String userId;
    @JsonProperty("client_order_id")    private String clientOrderId;
    @JsonProperty("ticker")             private String ticker;
    @JsonProperty("outcome_side")       private String outcomeSide;   // "yes" | "no"
    @JsonProperty("book_side")          private String bookSide;      // "bid" | "ask"
    @JsonProperty("type")               private String type;          // "limit" | "market"
    @JsonProperty("status")             private String status;        // "resting" | "canceled" | "executed"
    @JsonProperty("yes_price_dollars")  private String yesPriceDollars;
    @JsonProperty("no_price_dollars")   private String noPriceDollars;
    @JsonProperty("fill_count_fp")      private String fillCountFp;
    @JsonProperty("remaining_count_fp") private String remainingCountFp;
    @JsonProperty("initial_count_fp")   private String initialCountFp;
    @JsonProperty("taker_fill_cost_dollars")  private String takerFillCostDollars;
    @JsonProperty("maker_fill_cost_dollars")  private String makerFillCostDollars;
    @JsonProperty("taker_fees_dollars") private String takerFeesDollars;
    @JsonProperty("maker_fees_dollars") private String makerFeesDollars;
    @JsonProperty("expiration_time")    private String expirationTime;
    @JsonProperty("created_time")       private String createdTime;
    @JsonProperty("last_update_time")   private String lastUpdateTime;

    // Getters
    public String getOrderId()               { return orderId; }
    public String getUserId()                { return userId; }
    public String getClientOrderId()         { return clientOrderId; }
    public String getTicker()                { return ticker; }
    public String getOutcomeSide()           { return outcomeSide; }
    public String getBookSide()              { return bookSide; }
    public String getType()                  { return type; }
    public String getStatus()                { return status; }
    public String getYesPriceDollars()       { return yesPriceDollars; }
    public String getNoPriceDollars()        { return noPriceDollars; }
    public String getFillCountFp()           { return fillCountFp; }
    public String getRemainingCountFp()      { return remainingCountFp; }
    public String getInitialCountFp()        { return initialCountFp; }
    public String getTakerFillCostDollars()  { return takerFillCostDollars; }
    public String getMakerFillCostDollars()  { return makerFillCostDollars; }
    public String getTakerFeesDollars()      { return takerFeesDollars; }
    public String getMakerFeesDollars()      { return makerFeesDollars; }
    public String getExpirationTime()        { return expirationTime; }
    public String getCreatedTime()           { return createdTime; }
    public String getLastUpdateTime()        { return lastUpdateTime; }
}