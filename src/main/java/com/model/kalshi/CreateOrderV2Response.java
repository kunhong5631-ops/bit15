package com.model.kalshi;


import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
public class CreateOrderResponse {

    @JsonProperty("order")
    private Order order;

}