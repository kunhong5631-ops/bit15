package com.model;

import lombok.Data;
import lombok.Getter;
import lombok.Setter;

@Data
@Getter
@Setter
public class BtcPricePayload {
    private Double price;
    private String ticker;
    private String timestamp;
    private String source;
}