package com.service;

/** Kalshi answered an order with a 4xx: it was not placed. */
public class OrderRejectedException extends RuntimeException {
    public OrderRejectedException(String message) {
        super(message);
    }
}
