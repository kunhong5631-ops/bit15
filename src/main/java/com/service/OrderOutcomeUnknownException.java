package com.service;

import lombok.Getter;

/**
 * An order request failed without an answer from Kalshi (timeout, dropped connection, 5xx), so the order may
 * or may not have gone through. Look it up by its client order id: KalshiService.findOrder.
 */
@Getter
public class OrderOutcomeUnknownException extends RuntimeException {
    private final String clientOrderId;

    public OrderOutcomeUnknownException(String clientOrderId, Throwable cause) {
        super(cause.getMessage(), cause);
        this.clientOrderId = clientOrderId;
    }
}
