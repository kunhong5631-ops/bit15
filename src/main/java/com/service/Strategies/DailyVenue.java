package com.service;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;

/**
 * One exchange's daily BTC ladder ("BTC at or above $X at 5pm ET", one market per strike), as Strat7 needs
 * it. Every price here is for the side the venue trades (side()), in dollars.
 */
interface DailyVenue {

    /** For logs, e.g. "Kalshi". */
    String name();

    /** Strategy name in the trades CSV and stats, so each venue gets its own totals. */
    String strategyName();

    /** "yes" or "no". */
    String side();

    /** The daily event that closes at 5pm ET on closeDate. */
    String eventId(LocalDate closeDate);

    /** Strikes of the event. Throws NotListedException if the event isn't listed (yet). */
    List<DailyStrike> ladder(String eventId);

    /** Dry run only: the side's current best ask and its size, or null if there is none. */
    Quote bestAsk(DailyStrike strike);

    /** Immediate-or-cancel buy of up to qty at no more than limit. */
    Fill buy(DailyStrike strike, int qty, BigDecimal limit);

    /** Immediate-or-cancel sell of up to qty at no less than limit. */
    Fill sell(String marketId, int qty, BigDecimal limit);

    /** Post-only resting sell; returns the order ID. Throws if rejected (e.g. it would cross). */
    String restSell(String marketId, int qty, BigDecimal price);

    /** Fills and fees so far of an order placed by restSell. */
    OrderState order(String orderId);

    /** True when orders can be placed (API key configured). */
    boolean canTrade();

    /** ask/bid: best prices of the side, null if none. askSize: as the exchange reports it, for logs. */
    record DailyStrike(String marketId, double strike, BigDecimal ask, BigDecimal bid, String askSize,
                       OffsetDateTime openTime, OffsetDateTime closeTime) {
    }

    record Quote(BigDecimal price, int size) {
    }

    /** price: average fill price of the side, null if nothing filled. fee: total fees charged. */
    record Fill(int filled, BigDecimal price, BigDecimal fee) {
    }

    /** filledTotal and feesTotal are running totals; done = the order can't fill any more. */
    record OrderState(int filledTotal, BigDecimal feesTotal, boolean done, String status) {
    }

    class NotListedException extends RuntimeException {
        NotListedException(String eventId) {
            super(eventId + " not listed");
        }
    }
}
