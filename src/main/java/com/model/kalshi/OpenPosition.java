package com.model.kalshi;

import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
public class OpenPosition {
    private final String ticker;
    private final String outcomeSide;   // "yes" | "no" — your domain concept
    private final CreateOrderV2Response orderResponse;

    public OpenPosition(String ticker, String outcomeSide, CreateOrderV2Response orderResponse) {
        this.ticker = ticker;
        this.outcomeSide = outcomeSide;
        this.orderResponse = orderResponse;
    }
    // getters
}