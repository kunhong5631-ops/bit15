package com.service;

import com.model.kalshi.*;
import com.util.PriceUtils;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.util.List;

import static com.util.PriceUtils.payoutRatio;

/**
 * Last-minute high-multiplier reversal play on the BTC 15-minute markets.
 *
 * While the market has between yoloWindowStartSecondsLeft and yoloWindowEndSecondsLeft
 * seconds remaining (e.g. 80 -> 15), if the official BRTI (BrtiIndexStream) is within
 * yoloPriceRange of the market's strike, one side pays more than yoloMultiplier x, and the
 * last yoloTrendWindowSeconds of BRTI ticks (T-60 -> T-1) moved at least yoloMinTrend dollars
 * toward that side (rising for YES, falling for NO), buy that side once, immediately.
 *
 * Driven by the live WebSocket order book, BRTI ticks and a 1-second timer rather than cron
 * jobs; the current market comes from FifteenMinMarketTracker.
 */
@Slf4j
@Service
@Profile("fifteen-min")
@ConditionalOnProperty(name = "strat1.enabled", havingValue = "true", matchIfMissing = true)
@RequiredArgsConstructor
public class ApplyStrat {
    /** Emitted every second so the time window is checked even when the book is quiet. */
    private static final String TIMER_TICK = "";

    private final FetchCrypto fetchCrypto;
    private final OrderExecutor orderExecutor;
    private final KalshiOrderBookStream bookStream;
    private final FifteenMinMarketTracker marketTracker;
    private final BrtiIndexStream brti;
    private final KalshiService kalshiService;
    private final TradeLedger ledger;
    // ─── Config ───────────────────────────────────────────────────────────────
    @Value("${strat.yoloTrendWindowSeconds}")
    private long yoloTrendWindowSeconds;
    @Value("${strat.yoloMinTrend}")
    private double yoloMinTrend;
    @Value("${strat.yoloWindowStartSecondsLeft}")
    private long yoloWindowStartSecondsLeft;
    @Value("${strat.yoloWindowEndSecondsLeft}")
    private long yoloWindowEndSecondsLeft;
    @Value("${strat.maxPriceAgeSeconds}")
    private long maxPriceAgeSeconds;
    @Value("${strat.buyPercentDiff}")
    private double buyPercentDiff;
    @Value("${strat.yoloPriceRange}")
    private int yoloPriceRange;
    @Value("${strat.yoloMultiplier}")
    private double yoloMultiplier;
    @Value("${strat.longestYesStreak}")
    private int longestYesStreak;
    @Value("${strat.longestNoStreak}")
    private int longestNoStreak;
    @Value("${strat.leaveOnGoodMultiplierTime}")
    private int leaveOnGoodMultiplierTime;
    @Value("${strat.leaveOnGoodMultiplier}")
    private double leaveOnGoodMultiplier;
    @Value("${strat.priceToLeaveWhenHighTime}")
    private double priceToLeaveWhenHighTime;
    @Value("${strat.leaveOnBadMultiplierTime}")
    private int leaveOnBadMultiplierTime;
    @Value("${strat.priceToLeaveWhenLowTime}")
    private double priceToLeaveWhenLowTime;
    @Value("${strat.stopLossPercent}")
    private double stopLossPercent;
    @Value("${strat.yoloPriceToSpend}")
    private int yoloPriceToSpend;
    @Value("${strat.priceToSpend}")
    private int priceToSpend;
    @Value("${strat.slippageCents}")
    private double slippageCents;
    @Value("${strat.tooLittleProfitToBeConsidered}")
    private double tooLittleProfitToBeConsidered;
    // ─── State ────────────────────────────────────────────────────────────────
    private volatile Double baselinePrice;
    private volatile Market currentMarket;
    private volatile Order currentOrder;
    private volatile boolean bought = false;
    /** BRTI ticks older than maxPriceAgeSeconds aren't traded on (feed died). */
    private boolean warnedStalePrice;
    private volatile boolean bitcoinPriceFetchedFromOtherSource = false;
    private volatile Double medianBitCoinPriceFromOtherSource;
    private OpenPosition currentPosition;
    /** The yolo buy's limit, and the contracts / cost from it already written to the trade ledger. */
    private BigDecimal positionLimit;
    private int bookedContracts;
    private BigDecimal bookedCost = BigDecimal.ZERO;
    /** Logged once per market so the window opening is visible without per-second spam. */
    private boolean windowOpenLogged;
    private Scheduler strategyThread;
    private Disposable signalSubscription;

    // ─── Lifecycle ────────────────────────────────────────────────────────────

    @PostConstruct
    public void start() {
        // Same model as ApplyStrat3: buy() blocks, so signals are handled on one
        // blocking-capable thread, newest signal only if an order call is slow.
        strategyThread = Schedulers.newBoundedElastic(1, Integer.MAX_VALUE, "strat1");
        signalSubscription = Flux.merge(
                        bookStream.updates(),
                        brti.updates().map(t -> TIMER_TICK),
                        Flux.interval(Duration.ofSeconds(1)).map(t -> TIMER_TICK))
                .onBackpressureLatest()
                .publishOn(strategyThread, 1)
                .subscribe(this::onSignal,
                        e -> log.error("Strat1 subscription died", e));
    }

    @PreDestroy
    public void stop() {
        signalSubscription.dispose();
        strategyThread.dispose();
    }

    // ─── Signals ──────────────────────────────────────────────────────────────

    private synchronized void onSignal(String ticker) {
        Market market = marketTracker.current();
        if (market == null) {
            return;
        }
        if (currentMarket == null || !market.getTicker().equals(currentMarket.getTicker())) {
            onNewMarket(market);
        }
        currentMarket = market; // picks up floor_strike once Kalshi publishes it
        if (!ticker.equals(TIMER_TICK) && !ticker.equals(market.getTicker())) {
            return;
        }
        long secondsLeft = PriceUtils.secondsUntil(market.getClose_time());
        if (secondsLeft > yoloWindowStartSecondsLeft || secondsLeft < yoloWindowEndSecondsLeft) {
            return;
        }
        if (baselinePrice == null && market.getFloor_strike() != null) {
            baselinePrice = market.getFloor_strike();
            log.info("Setting the baseline price to ${}", baselinePrice);
        }
        KalshiOrderBook book = bookStream.getBook(market.getTicker());
        BrtiIndexStream.Tick spot = brti.latest();
        if (!windowOpenLogged) {
            windowOpenLogged = true;
            log.info("Yolo window open — {}s left | baseline ${} | BRTI {} | {}",
                    secondsLeft, baselinePrice, spot == null ? "not received yet" : "$" + spot.value(), book);
        }
        if (spot == null || baselinePrice == null || book == null) {
            return;
        }
        long priceAgeMs = System.currentTimeMillis() - spot.timeMs();
        if (priceAgeMs > maxPriceAgeSeconds * 1000) {
            // the BRTI feed died — don't trade on an old price
            if (!warnedStalePrice) {
                warnedStalePrice = true;
                log.warn("Yolo paused — last BRTI ${} is {}s old (max {}s)", spot.value(), priceAgeMs / 1000, maxPriceAgeSeconds);
            }
            return;
        }
        warnedStalePrice = false;
        // if already bought, safeguard would handle the exit
        if (this.bought) {
//            safeGuard(book);
            return;
        }
        yolo(book, spot.value());
    }

    /** Fresh market: reset per-market state; the strike is the new baseline. */
    private void onNewMarket(Market market) {
        if (currentPosition != null && currentMarket != null) {
            holdToSettlement(currentMarket);
        }
        baselinePrice = market.getFloor_strike();
        bought = false;
        bitcoinPriceFetchedFromOtherSource = false;
        windowOpenLogged = false;
        log.info("New market {} — baseline: ${}", market.getTicker(), baselinePrice);
    }

    // ─── Strat ───────────────────────────────────────────────────────────────
    private void yolo(KalshiOrderBook book, double price) {
        BigDecimal yesAskDollars = book.bestYesAsk();
        BigDecimal noAskDollars = book.bestNoAsk();
        if (yesAskDollars == null || noAskDollars == null) {
            return;
        }
        Double trend = trend();
        if (trend == null) {
            return;
        }
        double yesAsk = yesAskDollars.doubleValue();
        double noAsk = noAskDollars.doubleValue();
        double yesPriceWithSlippage = PriceUtils.withSlippage(yesAsk, slippageCents);
        double noPriceWithSlippage = PriceUtils.withSlippage(noAsk, slippageCents);
        double yesPayoutRatio = payoutRatio(yesAsk);
        double noPayoutRatio = payoutRatio(noAsk);
        double priceDelta = Math.abs(price - baselinePrice);
        // Evaluated on every book change, so the routine checks are DEBUG
        String trendText = String.format("%+.2f over %ds", trend, yoloTrendWindowSeconds);
        log.info("Yolo — BRTI {} | delta: {} | trend {} | yes ask: {} - yes: {}x | no ask: {} - no: {}x",
                price, priceDelta, trendText, yesAsk, yesPayoutRatio, noAsk, noPayoutRatio);
        if (priceDelta > yoloPriceRange) {
            log.info("Yolo skipped — price delta {} exceeds range {}", priceDelta, yoloPriceRange);
            return;
        }
        // Buy the high-multiplier side only when the last minute of BRTI is reversing toward it:
        // rising for YES (price heading above the strike), falling for NO
        if (yesPayoutRatio > yoloMultiplier && trend >= yoloMinTrend) {
            log.info("Yolo — BUY yes | delta: {} | trend {} toward YES | yes ask: {} ({}x) | {}",
                    priceDelta, trendText, yesAsk, yesPayoutRatio, book);
            buy(currentMarket, "yes", (int) Math.floor(yoloPriceToSpend / yesPriceWithSlippage), yesAskDollars);
            this.bought = true;
        } else if (noPayoutRatio > yoloMultiplier && -trend >= yoloMinTrend) {
            log.info("Yolo — BUY no | delta: {} | trend {} toward NO | no ask: {} ({}x) | {}",
                    priceDelta, trendText, noAsk, noPayoutRatio, book);
            buy(currentMarket, "no", (int) Math.floor(yoloPriceToSpend / noPriceWithSlippage), noAskDollars);
            this.bought = true;
        }
    }

    /**
     * BRTI change from the T-60 tick to the latest (T-1) tick, in dollars, or null without a full
     * window of history (fewer than yoloTrendWindowSeconds - 5 seconds of ticks, e.g. after a restart).
     */
    private Double trend() {
        List<BrtiIndexStream.Tick> ticks = brti.recentTicks(yoloTrendWindowSeconds);
        if (ticks.size() < 2) {
            return null;
        }
        BrtiIndexStream.Tick first = ticks.get(0);
        BrtiIndexStream.Tick last = ticks.get(ticks.size() - 1);
        if (last.timeMs() - first.timeMs() < (yoloTrendWindowSeconds - 5) * 1000) {
            log.debug("Yolo — only {}s of BRTI history, need {}s for the trend",
                    (last.timeMs() - first.timeMs()) / 1000, yoloTrendWindowSeconds);
            return null;
        }
        return last.value() - first.value();
    }

    private double getMedianBitcoinPrice() {
        double[] prices = fetchCrypto.fetchAll();
        this.bitcoinPriceFetchedFromOtherSource = true;
        return PriceUtils.median(prices);
    }

    // ─── Orders ───────────────────────────────────────────────────────────────

    private void buy(Market market, String side, Integer count, BigDecimal price) {
        OpenPosition position = orderExecutor.buy(market.getTicker(), side, count, price);
        if (position == null) {
            return;
        }
        currentPosition = position;
        positionLimit = price;
        bookedContracts = 0;
        bookedCost = BigDecimal.ZERO;
        CreateOrderV2Response response = position.getOrderResponse();
        int filled = response.getFillCount() == null ? 0 : (int) Math.floor(Double.parseDouble(response.getFillCount()));
        if (filled > 0) {
            BigDecimal fillPrice = OrderExecutor.fillPrice(side, response);
            bookFill(filled, fillPrice == null ? price : fillPrice, TradeLedger.fee(response, filled), "yolo");
        }
    }

    private void bookFill(int contracts, BigDecimal price, BigDecimal fee, String note) {
        ledger.buy("Strat1", currentPosition.getTicker(), currentPosition.getOutcomeSide(), contracts, price, fee, note);
        bookedContracts += contracts;
        bookedCost = bookedCost.add(price.multiply(BigDecimal.valueOf(contracts)));
    }

    /**
     * The market rolled with the yolo position held (Strat1 never sells). The buy was good-till-canceled,
     * so first book whatever filled while it rested (at our limit, as maker), then hand the whole
     * position to the ledger to book at $1 / $0 once Kalshi settles the market.
     */
    private void holdToSettlement(Market closed) {
        try {
            Order order = kalshiService.getEventOrder(currentPosition.getOrderResponse().getOrderId());
            int total = order == null ? bookedContracts : (int) Math.round(Double.parseDouble(order.getFillCountFp()));
            if (total > bookedContracts) {
                BigDecimal makerFees = order.getMakerFeesDollars() == null ? BigDecimal.ZERO : new BigDecimal(order.getMakerFeesDollars());
                bookFill(total - bookedContracts, positionLimit, makerFees, "yolo, resting part filled");
            }
        } catch (Exception e) {
            log.warn("Strat1 — could not read yolo order {} for late fills: {}",
                    currentPosition.getOrderResponse().getOrderId(), e.toString());
        }
        if (bookedContracts > 0) {
            ledger.holdToSettlement("Strat1", currentPosition.getTicker(), currentPosition.getOutcomeSide(),
                    bookedContracts, bookedCost.divide(BigDecimal.valueOf(bookedContracts), 4, RoundingMode.HALF_UP),
                    closed.getClose_time());
        }
        currentPosition = null;
    }

    private void sell() {
        if (currentPosition == null) {
            log.warn("SELL skipped - currentPosition is null");
            return;
        }
        // exits at your own fill price; could fetch the current market price instead
        orderExecutor.sell(currentPosition);
        currentPosition = null;
    }

    //leaveOnBadMultiplierTime is set to 0 and leaveOnGoodMultiplierTime is set to 99999 cuz they are not applicable for now
    private void safeGuard(KalshiOrderBook book) {
        if (currentMarket == null || currentOrder == null) return;
        BigDecimal yesAsk = book.bestYesAsk();
        BigDecimal noAsk = book.bestNoAsk();
        if (yesAsk == null || noAsk == null) return;
        BrtiIndexStream.Tick spot = brti.latest();
        if (spot == null) return;
        double price = spot.value();
        double priceDelta = Math.abs(price - baselinePrice);
        long secondsLeft = PriceUtils.secondsUntil(currentMarket.getClose_time());
        boolean isYes = "yes".equalsIgnoreCase(currentOrder.getOutcomeSide());
        double currentMarketPayout = isYes ? payoutRatio(yesAsk.doubleValue()) : payoutRatio(noAsk.doubleValue());
        double entryPrice = isYes
                ? Double.parseDouble(currentOrder.getYesPriceDollars())
                : Double.parseDouble(currentOrder.getNoPriceDollars());
        double myPayout = payoutRatio(entryPrice);
        log.info("SafeGuard — {}s left | ratio: {} | entry: {} | stopLoss: {}x",
                secondsLeft, currentMarketPayout, entryPrice, myPayout - currentMarketPayout);
        double percentReturn = ((currentMarketPayout - myPayout) / myPayout) * 100;
        log.info("Current P/L: {}%", String.format("%.2f", percentReturn));
        // If the time left is less than leaveOnBadMultiplierTime
        // And if the price difference from the baseline price is greater than the priceToLeveWhenLowTime
        // And my lost has exceeded the stopLostPercent
        // sell immediately
        if (secondsLeft < leaveOnBadMultiplierTime && priceDelta > priceToLeaveWhenLowTime && percentReturn < stopLossPercent) {
            log.warn("Cutting loss — {}s left | ratio: {} | lost: {}",
                    secondsLeft, currentMarketPayout, percentReturn);
            sell();
            return;
        }
        // If the time left is greater than leaveOnBadMultiplierTime
        // And if the price difference is less than priceToLeaveWhenHighTime
        // And my profit exceeded the leaveOnGoodMultiplier
        // sell immediately
        if (secondsLeft > leaveOnGoodMultiplierTime && priceDelta < priceToLeaveWhenHighTime && percentReturn > leaveOnGoodMultiplier) {
            log.info("Taking profit — {}s left | ratio: {} | profit: {}", secondsLeft, currentMarketPayout, percentReturn);
            sell();
        }
    }

}
