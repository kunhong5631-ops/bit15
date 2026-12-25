package com.service;

import com.model.polymarket.PmAmount;
import com.model.polymarket.PmBook;
import com.model.polymarket.PmMarket;
import com.model.polymarket.PmOrder;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * Polymarket US's daily BTC ladder ("BTC Price Today at 5PM ET", event btc-above-day-YYYY-MM-DD, $250 strikes,
 * settled on the BRTI 60-second average like Kalshi's), listed ~4pm ET the day before. No daily ladder closes
 * on a Friday (the weekly owns that expiry).
 *
 * Polymarket US trades one instrument per market (YES) and every order price is the YES price: buying NO at p
 * is ORDER_INTENT_BUY_SHORT at 1 - p, the NO ask is 1 - the YES bid, and a fill's avgPx is the YES price.
 */
class PolymarketDailyVenue implements DailyVenue {
    private final PolymarketUsService pm;
    private final String side;
    private final boolean yes;

    PolymarketDailyVenue(PolymarketUsService pm, String side) {
        this.pm = pm;
        this.side = side;
        this.yes = side.equals("yes");
    }

    @Override
    public String name() {
        return "Polymarket US";
    }

    @Override
    public String strategyName() {
        return "Strat7PM";
    }

    @Override
    public String side() {
        return side;
    }

    @Override
    public String eventId(LocalDate closeDate) {
        return "btc-above-day-" + closeDate;
    }

    @Override
    public List<DailyStrike> ladder(String eventId) {
        try {
            return toStrikes(pm.getEventMarkets(eventId), side);
        } catch (PolymarketUsService.NotListedException e) {
            throw new NotListedException(eventId);
        }
    }

    static List<DailyStrike> toStrikes(List<PmMarket> markets, String side) {
        boolean yes = side.equals("yes");
        return markets.stream()
                .filter(m -> m.isAboveBelow() && m.strike() != null)
                .map(m -> new DailyStrike(m.getSlug(), m.strike(),
                        yes ? m.yesAsk() : m.noAsk(),
                        yes ? m.yesBid() : m.noBid(),
                        null, // the ladder carries no sizes; bestAsk reads the book
                        m.getStartDate(), m.settlementTime()))
                .toList();
    }

    @Override
    public Quote bestAsk(DailyStrike strike) {
        PmBook book = pm.getBook(strike.marketId());
        // The NO ask is the other side of the YES bid
        PmBook.Level level = yes ? book.bestOffer() : book.bestBid();
        if (level == null || level.getPx() == null || level.getPx().decimal() == null) {
            return null;
        }
        BigDecimal px = level.getPx().decimal();
        return new Quote(yes ? px : BigDecimal.ONE.subtract(px), PmBook.wholeQty(level));
    }

    @Override
    public Fill buy(DailyStrike strike, int qty, BigDecimal limit) {
        String id = pm.createOrder(strike.marketId(), yes ? "ORDER_INTENT_BUY_LONG" : PolymarketUsService.BUY_NO,
                instrumentPrice(limit), qty, PolymarketUsService.IMMEDIATE_OR_CANCEL, false);
        return fill(pm.getOrder(id));
    }

    @Override
    public Fill sell(String marketId, int qty, BigDecimal limit) {
        String id = pm.createOrder(marketId, yes ? "ORDER_INTENT_SELL_LONG" : PolymarketUsService.SELL_NO,
                instrumentPrice(limit), qty, PolymarketUsService.IMMEDIATE_OR_CANCEL, false);
        return fill(pm.getOrder(id));
    }

    @Override
    public String restSell(String marketId, int qty, BigDecimal price) {
        return pm.createOrder(marketId, yes ? "ORDER_INTENT_SELL_LONG" : PolymarketUsService.SELL_NO,
                instrumentPrice(price), qty, PolymarketUsService.GOOD_TILL_CANCEL, true);
    }

    @Override
    public OrderState order(String orderId) {
        PmOrder o = pm.getOrder(orderId);
        return o == null ? null : new OrderState(o.filledWhole(), fees(o), o.isDone(), o.getState());
    }

    @Override
    public boolean canTrade() {
        return pm.canTrade();
    }

    /** Our side's price as the YES instrument price Polymarket US expects. */
    private BigDecimal instrumentPrice(BigDecimal sidePrice) {
        return yes ? sidePrice : BigDecimal.ONE.subtract(sidePrice);
    }

    private Fill fill(PmOrder o) {
        int filled = o == null ? 0 : o.filledWhole();
        return new Fill(filled, filled > 0 ? sidePrice(o.getAvgPx(), yes) : null, fees(o));
    }

    /** Our side's fill price from avgPx (the YES price), or null if unknown. */
    static BigDecimal sidePrice(PmAmount avgPx, boolean yes) {
        BigDecimal px = avgPx == null ? null : avgPx.decimal();
        if (px == null || px.signum() <= 0) {
            return null;
        }
        return yes ? px : BigDecimal.ONE.subtract(px);
    }

    private static BigDecimal fees(PmOrder o) {
        BigDecimal fee = o == null || o.getCommissionNotionalTotalCollected() == null
                ? null : o.getCommissionNotionalTotalCollected().decimal();
        return fee == null ? BigDecimal.ZERO : fee;
    }
}
