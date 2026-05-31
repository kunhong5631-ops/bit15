package com.model;

import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
public class BitstampTickerResponse {

    private String last;
    private String bid;
    private String ask;
    private String high;
    private String low;
    private String volume;
    private String timestamp;

}