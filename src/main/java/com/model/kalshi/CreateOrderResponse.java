package com.model.kalshi;


import com.fasterxml.jackson.annotation.JsonProperty;

public class CreateOrderResponse {

    @JsonProperty("order")
    private Order order;

    public Order getOrder() { return order; }
    public void setOrder(Order order) { this.order = order; }
}