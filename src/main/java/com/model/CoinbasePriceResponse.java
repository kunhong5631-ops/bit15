package com.model;

import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
public class CoinbasePriceResponse {
    private Data data;

    public void setData(Data data) {
        this.data = data;
    }

    @Getter
    @Setter
    public static class Data {
        private String amount;
        private String base;
        private String currency;
    }
}