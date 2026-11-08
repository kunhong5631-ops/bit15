package com.model.polymarket;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Getter;
import lombok.Setter;

import java.util.Set;

/** An order from GET /v1/order/{orderId} ({"order": {...}}). Prices are YES (instrument) prices. */
@Getter
@Setter
@JsonIgnoreProperties(ignoreUnknown = true)
public class PmOrder {
    /** States in which the order can't fill any more. */
    private static final Set<String> DONE = Set.of("ORDER_STATE_FILLED", "ORDER_STATE_CANCELED",
            "ORDER_STATE_REJECTED", "ORDER_STATE_EXPIRED");

    private String id;
    private String marketSlug;
    private String intent;
    private String state;
    private PmAmount price;
    private Double quantity;
    /** Filled so far (running total). */
    private Double cumQuantity;
    private Double leavesQuantity;
    /** Average fill price on the YES instrument. */
    private PmAmount avgPx;
    /** Total fees charged on this order. */
    private PmAmount commissionNotionalTotalCollected;

    /** Whole contracts filled so far. */
    public int filledWhole() {
        return cumQuantity == null ? 0 : (int) Math.floor(cumQuantity + 1e-9);
    }

    public boolean isDone() {
        return state != null && DONE.contains(state);
    }

    @Getter
    @Setter
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Response {
        private PmOrder order;
    }
}
