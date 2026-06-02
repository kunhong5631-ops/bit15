package com.model;

import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
public class BitcoinDataPoint {
    private long timestamp;
    private double price;
    private double marketCap;
    private double volume;


}