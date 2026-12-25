package com.service;

import com.model.kalshi.CreateOrderV2Response;
import com.model.kalshi.Market;
import com.model.kalshi.Order;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;

/**
 * Kalshi's daily BTC ladder: the 5pm ET event of the hourly series, e.g. KXBTCD-26NOV0917, listed at 4pm ET
 * the day before. Friday's 5pm event is the weekly (listed a week ahead), which Strat7 skips.
 */
class KalshiDailyVenue implements DailyVenue {
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("yyMMMdd", Locale.ENGLISH);

    private final KalshiService kalshi;
    private final OrderExecutor orders;
    private final String side;

    KalshiDailyVenue(KalshiService kalshi, OrderExecutor orders, String side) {
        this.kalshi = kalshi;
        this.orders = orders;
        this.side = side;
    }

    @Override
    public String name() {
        return "Kalshi";
    }

    @Override
    public String strategyName() {
        return "Strat7";
    }

    @Override
    public String side() {
        return side;
    }

    @Override
    public String eventId(LocalDate closeDate) {
        return "KXBTCD-" + closeDate.format(DATE).toUpperCase(Locale.ENGLISH) + "17";
    }

    @Override
    public List<DailyStrike> ladder(String eventId) {
        List<Market> markets;
        try {
            markets = kalshi.getEventMarkets(eventId);
        } catch (RuntimeException e) {
            if (String.valueOf(e.getMessage()).contains("not_found")) {
                throw new NotListedException(eventId);
            }
            throw e;
        }
        return toStrikes(markets, side);
    }

    static List<DailyStrike> toStrikes(List<Market> markets, String side) {
        boolean yes = side.equals("yes");
        return markets.stream()
                .filter(m -> "greater".equals(m.getStrike_type()) && m.getFloor_strike() != null)
                .map(m -> new DailyStrike(m.getTicker(), m.getFloor_strike(),
                        decimal(yes ? m.getYes_ask_dollars() : m.getNo_ask_dollars()),
                        decimal(yes ? m.getYes_bid_dollars() : m.getNo_bid_dollars()),
                        // Kalshi reports YES sizes only; the NO ask is the other side of the YES bid
                        yes ? m.getYes_ask_size_fp() : m.getYes_bid_size_fp(),
                        m.getOpen_time(), m.getClose_time()))
                .toList();
    }

    @Override
    public Quote bestAsk(DailyStrike strike) {
        // The ladder read this scan is current enough for a simulated fill
        return strike.ask() == null ? null : new Quote(strike.ask(), wholeSize(strike.askSize()));
    }

    @Override
    public Fill buy(DailyStrike strike, int qty, BigDecimal limit) {
        return fill(orders.submit(strike.marketId(), side, "buy", qty, limit, OrderExecutor.IMMEDIATE_OR_CANCEL));
    }

    @Override
    public Fill sell(String marketId, int qty, BigDecimal limit) {
        return fill(orders.submit(marketId, side, "sell", qty, limit, OrderExecutor.IMMEDIATE_OR_CANCEL));
    }

    @Override
    public String restSell(String marketId, int qty, BigDecimal price) {
        CreateOrderV2Response res = orders.submitMaker(marketId, side, "sell", qty, price);
        if (res == null || res.getOrderId() == null) {
            throw new IllegalStateException("Kalshi returned no order id");
        }
        return res.getOrderId();
    }

    @Override
    public OrderState order(String orderId) {
        Order o = kalshi.getEventOrder(orderId);
        if (o == null) {
            return null;
        }
        int filled = o.getFillCountFp() == null ? 0 : (int) Math.round(Double.parseDouble(o.getFillCountFp()));
        BigDecimal fees = add(decimal(o.getMakerFeesDollars()), decimal(o.getTakerFeesDollars()));
        return new OrderState(filled, fees, !"resting".equals(o.getStatus()), o.getStatus());
    }

    @Override
    public boolean canTrade() {
        return true; // Kalshi keys are required for the app to start at all
    }

    private Fill fill(CreateOrderV2Response res) {
        int filled = res == null || res.getFillCount() == null ? 0 : (int) Math.floor(Double.parseDouble(res.getFillCount()));
        return new Fill(filled, filled > 0 ? OrderExecutor.fillPrice(side, res) : null, TradeLedger.fee(res, filled));
    }

    private static BigDecimal decimal(String s) {
        return s == null || s.isBlank() ? null : new BigDecimal(s);
    }

    private static BigDecimal add(BigDecimal a, BigDecimal b) {
        return (a == null ? BigDecimal.ZERO : a).add(b == null ? BigDecimal.ZERO : b);
    }

    private static int wholeSize(String size) {
        return size == null || size.isBlank() ? 0 : (int) Math.floor(Double.parseDouble(size));
    }
}
