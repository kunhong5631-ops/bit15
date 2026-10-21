package com.model.kalshi;

import java.math.BigDecimal;
import java.util.NavigableMap;
import java.util.TreeMap;

/**
 * Local copy of one market's order book, kept in sync by KalshiOrderBookStream.
 * Kalshi only publishes bids: a YES ask at p is the same as a NO bid at (1 - p).
 * Prices are in dollars (0.01 - 0.99), sizes are contract counts.
 */
public class KalshiOrderBook {

    private final String ticker;
    private final NavigableMap<BigDecimal, BigDecimal> yesBids = new TreeMap<>();
    private final NavigableMap<BigDecimal, BigDecimal> noBids  = new TreeMap<>();

    public KalshiOrderBook(String ticker) {
        this.ticker = ticker;
    }

    public String getTicker() {
        return ticker;
    }

    public synchronized void setLevel(String side, BigDecimal price, BigDecimal size) {
        book(side).put(price, size);
    }

    public synchronized void applyDelta(String side, BigDecimal price, BigDecimal delta) {
        NavigableMap<BigDecimal, BigDecimal> book = book(side);
        BigDecimal size = book.getOrDefault(price, BigDecimal.ZERO).add(delta);
        if (size.signum() <= 0) {
            book.remove(price);
        } else {
            book.put(price, size);
        }
    }

    /** Highest price someone will pay for YES, or null if no YES bids. */
    public synchronized BigDecimal bestYesBid() {
        return yesBids.isEmpty() ? null : yesBids.lastKey();
    }

    /** Cheapest price you can buy YES at right now, or null if no NO bids. */
    public synchronized BigDecimal bestYesAsk() {
        return noBids.isEmpty() ? null : BigDecimal.ONE.subtract(noBids.lastKey());
    }

    /** Highest price someone will pay for NO, or null if no NO bids. */
    public synchronized BigDecimal bestNoBid() {
        return noBids.isEmpty() ? null : noBids.lastKey();
    }

    /** Cheapest price you can buy NO at right now, or null if no YES bids. */
    public synchronized BigDecimal bestNoAsk() {
        return yesBids.isEmpty() ? null : BigDecimal.ONE.subtract(yesBids.lastKey());
    }

    /** Contracts available at bestYesAsk(). */
    public synchronized BigDecimal yesAskSize() {
        return noBids.isEmpty() ? BigDecimal.ZERO : noBids.lastEntry().getValue();
    }

    /** Contracts available at bestNoAsk(). */
    public synchronized BigDecimal noAskSize() {
        return yesBids.isEmpty() ? BigDecimal.ZERO : yesBids.lastEntry().getValue();
    }

    /** Cheapest price to buy "yes" / "no" right now, or null if nobody is offering. */
    public synchronized BigDecimal bestAsk(String side) {
        return side.equals("yes") ? bestYesAsk() : bestNoAsk();
    }

    /** Highest bid for "yes" / "no", or null if that side has no bids. */
    public synchronized BigDecimal bestBid(String side) {
        NavigableMap<BigDecimal, BigDecimal> bids = book(side);
        return bids.isEmpty() ? null : bids.lastKey();
    }

    /** Lowest bid for "yes" / "no" — a sell limited here sweeps every bid level. Null if no bids. */
    public synchronized BigDecimal lowestBid(String side) {
        NavigableMap<BigDecimal, BigDecimal> bids = book(side);
        return bids.isEmpty() ? null : bids.firstKey();
    }

    /** Copy of the YES bids, best (highest) price first. */
    public synchronized NavigableMap<BigDecimal, BigDecimal> yesBids() {
        return new TreeMap<>(yesBids).descendingMap();
    }

    /** Copy of the NO bids, best (highest) price first. */
    public synchronized NavigableMap<BigDecimal, BigDecimal> noBids() {
        return new TreeMap<>(noBids).descendingMap();
    }

    private NavigableMap<BigDecimal, BigDecimal> book(String side) {
        return switch (side) {
            case "yes" -> yesBids;
            case "no"  -> noBids;
            default    -> throw new IllegalArgumentException("Unknown side: " + side);
        };
    }

    @Override
    public synchronized String toString() {
        return ticker + " YES " + bestYesBid() + "/" + bestYesAsk()
                + " NO " + bestNoBid() + "/" + bestNoAsk();
    }
}
