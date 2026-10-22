package com.service;

import com.Interface.PriceUpdatable;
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
import java.time.Duration;

import static com.util.PriceUtils.payoutRatio;

/**
 * Last-minute high-multiplier play on the BTC 15-minute markets.
 *
 * While the market has between yoloWindowStartSecondsLeft and yoloWindowEndSecondsLeft
 * seconds remaining (e.g. 80 -> 15), if BTC is within yoloPriceRange of the market's strike
 * and one side pays more than yoloMultiplier x, buy that side once.
 *
 * Driven by the live WebSocket order book and a 1-second tick rather than cron jobs;
 * the current market comes from FifteenMinMarketTracker.
 */
@Slf4j
@Service
@Profile("fifteen-min")
@ConditionalOnProperty(name = "strat1.enabled", havingValue = "true", matchIfMissing = true)
@RequiredArgsConstructor
public class ApplyStrat implements PriceUpdatable {
    /** Emitted every second so the time window is checked even when the book is quiet. */
    private static final String TIMER_TICK = "";

    private final FetchCrypto fetchCrypto;
    private final OrderExecutor orderExecutor;
    private final KalshiOrderBookStream bookStream;
    private final FifteenMinMarketTracker marketTracker;
    // ─── Config ───────────────────────────────────────────────────────────────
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
    private volatile Double brtPrice;
    private volatile boolean bought = false;
    private volatile boolean priceReceived = false;
    /** When the last BTC price arrived; prices older than maxPriceAgeSeconds aren't traded on. */
    private volatile long lastPriceMillis;
    private boolean warnedStalePrice;
    private volatile boolean bitcoinPriceFetchedFromOtherSource = false;
    private volatile Double medianBitCoinPriceFromOtherSource;
    private OpenPosition currentPosition;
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
        if (!windowOpenLogged) {
            windowOpenLogged = true;
            log.info("Yolo window open — {}s left | baseline ${} | BRTI {} | {}",
                    secondsLeft, baselinePrice, priceReceived ? "$" + brtPrice : "not received yet", book);
        }
        if (!priceReceived || baselinePrice == null || book == null) {
            return;
        }
        long priceAgeMs = System.currentTimeMillis() - lastPriceMillis;
        if (priceAgeMs > maxPriceAgeSeconds * 1000) {
            // the feed died (scraper and exchange fallback both quiet) — don't trade on an old price
            if (!warnedStalePrice) {
                warnedStalePrice = true;
                log.warn("Yolo paused — last BTC price ${} is {}s old (max {}s)", brtPrice, priceAgeMs / 1000, maxPriceAgeSeconds);
            }
            return;
        }
        warnedStalePrice = false;
        // if already bought, safeguard would handle the exit
        if (this.bought) {
//            safeGuard(book);
            return;
        }
        yolo(book);
    }

    /** Fresh market: reset per-market state; the strike is the new baseline. */
    private void onNewMarket(Market market) {
        baselinePrice = market.getFloor_strike();
        bought = false;
        priceReceived = false; // wait for a BRTI price from this market's period
        bitcoinPriceFetchedFromOtherSource = false;
        windowOpenLogged = false;
        log.info("New market {} — baseline: ${}", market.getTicker(), baselinePrice);
    }

    // ─── Strat ───────────────────────────────────────────────────────────────
    private void yolo(KalshiOrderBook book) {
        BigDecimal yesAskDollars = book.bestYesAsk();
        BigDecimal noAskDollars = book.bestNoAsk();
        if (yesAskDollars == null || noAskDollars == null) {
            return;
        }
        double price = this.brtPrice;
        double yesAsk = yesAskDollars.doubleValue();
        double noAsk = noAskDollars.doubleValue();
        double yesPriceWithSlippage = PriceUtils.withSlippage(yesAsk, slippageCents);
        double noPriceWithSlippage = PriceUtils.withSlippage(noAsk, slippageCents);
        double yesPayoutRatio = payoutRatio(yesAsk);
        double noPayoutRatio = payoutRatio(noAsk);
        double priceDelta = Math.abs(price - baselinePrice);
        // Evaluated on every book change, so the routine checks are DEBUG
        log.debug("Yolo — delta: {} | yes ask: {} - yes: {}x | no ask: {} - no: {}x", priceDelta, yesAsk, yesPayoutRatio, noAsk, noPayoutRatio);
        if (priceDelta > yoloPriceRange) {
            log.debug("Yolo skipped — price delta {} exceeds range {}", priceDelta, yoloPriceRange);
            return;
        }
        if (yesPayoutRatio > yoloMultiplier) {
            log.info("Yolo — BUY yes | delta: {} | yes ask: {} ({}x) | {}", priceDelta, yesAsk, yesPayoutRatio, book);
            buy(currentMarket, "yes", (int) Math.floor(yoloPriceToSpend / yesPriceWithSlippage), yesAskDollars);
            this.bought = true;
        } else if (noPayoutRatio > yoloMultiplier) {
            log.info("Yolo — BUY no | delta: {} | no ask: {} ({}x) | {}", priceDelta, noAsk, noPayoutRatio, book);
            buy(currentMarket, "no", (int) Math.floor(yoloPriceToSpend / noPriceWithSlippage), noAskDollars);
            this.bought = true;
        }
    }

    private double getMedianBitcoinPrice() {
        double[] prices = fetchCrypto.fetchAll();
        this.bitcoinPriceFetchedFromOtherSource = true;
        return PriceUtils.median(prices);
    }

    // ─── Orders ───────────────────────────────────────────────────────────────

    private void buy(Market market, String side, Integer count, BigDecimal price) {
        OpenPosition position = orderExecutor.buy(market.getTicker(), side, count, price);
        if (position != null) {
            currentPosition = position;
        }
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
        double price = this.brtPrice;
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

    // update Latest Price
    public void updateBrtiPrice(Double price) {
        this.brtPrice = price;
        this.lastPriceMillis = System.currentTimeMillis();
        this.priceReceived = true;
        log.debug("BRTI price updated: ${}", price); // ~1/s via BtcPriceHub (BRTI scraper, else exchange median)
    }

}
