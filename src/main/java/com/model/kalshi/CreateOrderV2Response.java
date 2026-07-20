package com.model.kalshi;

import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
public class CreateOrderV2Response {
    @JsonProperty("order_id")            private String orderId;
    @JsonProperty("client_order_id")     private String clientOrderId;
    @JsonProperty("fill_count")          private String fillCount;
    @JsonProperty("remaining_count")     private String remainingCount;
    @JsonProperty("average_fill_price")  private String averageFillPrice; // null if fill_count == 0
    @JsonProperty("average_fee_paid")    private String averageFeePaid;   // null if fill_count == 0
    @JsonProperty("ts_ms")               private Long tsMs;
}