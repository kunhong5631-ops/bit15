package com.model;

public class BitcoinDataPoint {
    private long timestamp;
    private double price;
    private double marketCap;
    private double volume;

    public long getTimestamp() {
        return timestamp;
    }
    public double getPrice() {
        return price;
    }
    public double getMarketCap() {
        return marketCap;
    }
    public double getVolume() {
        return volume;
    }

    public void setTimestamp(long timestamp) {
        this.timestamp = timestamp;
    }
    public void setPrice(double price) {
        this.price = price;
    }
    public void setMarketCap(double marketCap) {
        this.marketCap = marketCap;
    }
    public void setVolume(double volume) {
        this.volume = volume;
    }

}