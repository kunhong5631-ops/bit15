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
 * toward that side (rising for YES, falling for NO), buy that side once, immediately-or-cancel.
 *
 * The market settles on the average of the final 60 BRTI ticks, not the last spot, so by T-30
 * half the result is already fixed. The buy also needs fair value (TwapSettlementModel: the
 * running final-minute average once it has started, else spot vs strike) to beat the ask plus
 * the taker fee by minEdge. Held to settlement.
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

    private final OrderExecutor orderExecutor;
    private final KalshiOrderBookStream bookStream;
    private final FifteenMinMarketTracker marketTracker;
    private final BrtiIndexStream brti;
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
    @Value("${strat.yoloPriceRange}")
    private int yoloPriceRange;
    @Value("${strat.yoloMultiplier}")
    private double yoloMultiplier;
    @Value("${strat.yoloPriceToSpend}")
    private int yoloPriceToSpend;
    @Value("${strat.slippageCents}")
    private double slippageCents;
    @Value("${strat.minEdge}")
    private double minEdge;
    @Value("${strat.takerFeeRate}")
    private double takerFeeRate;
    @Value("${strat.volWindowSeconds}")
    private long volWindowSeconds;
    @Value("${strat.minVolReturns}")
    private int minVolReturns;
    @Value("${strat.volMultiplier}")
    private double volMultiplier;
    // ─── State ────────────────────────────────────────────────────────────────
    private volatile Market currentMarket;
    /** One buy attempt per market, whether it filled, missed or failed. */
    private volatile boolean bought = false;
    /** BRTI ticks older than maxPriceAgeSeconds aren't traded on (feed died). */
    private boolean warnedStalePrice;
    /** The side bought this market, and the contracts / cost written to the trade ledger. */
    private String positionSide;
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
        Double strike = market.getFloor_strike();
        KalshiOrderBook book = bookStream.getBook(market.getTicker());
        BrtiIndexStream.Tick spot = brti.latest();
        if (!windowOpenLogged) {
            windowOpenLogged = true;
            log.info("Yolo window open — {}s left | strike ${} | BRTI {} | {}",
                    secondsLeft, strike, spot == null ? "not received yet" : "$" + spot.value(), book);
        }
        if (spot == null || strike == null || book == null || bought) {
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
        yolo(book, spot.value(), strike);
    }

    /** Fresh market: reset per-market state. */
    private void onNewMarket(Market market) {
        if (positionSide != null && currentMarket != null) {
            holdToSettlement(currentMarket);
        }
        bought = false;
        windowOpenLogged = false;
        log.info("New market {} — strike: ${}", market.getTicker(), market.getFloor_strike());
    }

    // ─── Strat ───────────────────────────────────────────────────────────────
    private void yolo(KalshiOrderBook book, double price, double strike) {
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
        double yesPayoutRatio = payoutRatio(yesAsk);
        double noPayoutRatio = payoutRatio(noAsk);
        double priceDelta = Math.abs(price - strike);
        // Evaluated on every book change, so the routine checks are DEBUG
        String trendText = String.format("%+.2f over %ds", trend, yoloTrendWindowSeconds);
        log.debug("Yolo — BRTI {} | delta: {} | trend {} | yes ask: {} - yes: {}x | no ask: {} - no: {}x",
                price, priceDelta, trendText, yesAsk, yesPayoutRatio, noAsk, noPayoutRatio);
        if (priceDelta > yoloPriceRange) {
            log.debug("Yolo skipped — price delta {} exceeds range {}", priceDelta, yoloPriceRange);
            return;
        }
        // Buy the high-multiplier side only when the last minute of BRTI is reversing toward it:
        // rising for YES (price heading above the strike), falling for NO
        String side;
        BigDecimal ask;
        if (yesPayoutRatio > yoloMultiplier && trend >= yoloMinTrend) {
            side = "yes";
            ask = yesAskDollars;
        } else if (noPayoutRatio > yoloMultiplier && -trend >= yoloMinTrend) {
            side = "no";
            ask = noAskDollars;
        } else {
            return;
        }
        Double fairYes = fairProbYes(price, strike);
        if (fairYes == null) {
            return;
        }
        double fair = side.equals("yes") ? fairYes : 1 - fairYes;
        double edge = fair - ask.doubleValue() - TwapSettlementModel.takerFee(ask.doubleValue(), takerFeeRate);
        if (edge < minEdge) {
            log.debug("Yolo skipped — {} trend {} but fair {} vs ask {} (edge {} < {})", side, trendText,
                    String.format("%.4f", fair), ask, String.format("%.4f", edge), minEdge);
            return;
        }
        log.info("Yolo — BUY {} | delta: {} | trend {} toward {} | ask: {} ({}x) | fair {} (edge {}) | {}",
                side, String.format("%.2f", priceDelta), trendText, side.toUpperCase(), ask,
                String.format("%.1f", payoutRatio(ask.doubleValue())), String.format("%.4f", fair),
                String.format("%.4f", edge), book);
        buy(currentMarket, side, (int) Math.floor(yoloPriceToSpend / PriceUtils.withSlippage(ask.doubleValue(), slippageCents)), ask);
    }

    /**
     * P(YES) from TwapSettlementModel, or null without the data for it. Inside the final minute it uses
     * the running average of the ticks already in (they're locked into the result); before it, spot.
     */
    private Double fairProbYes(double spot, double strike) {
        Double sigmaLog = brti.sigmaLogPerSecond(volWindowSeconds, minVolReturns);
        if (sigmaLog == null) {
            return null;
        }
        double sigma = spot * sigmaLog * volMultiplier;
        long closeMs = currentMarket.getClose_time().toInstant().toEpochMilli();
        long msLeft = closeMs - System.currentTimeMillis();
        if (msLeft > TwapSettlementModel.WINDOW_TICKS * 1000L) {
            return TwapSettlementModel.probYesBeforeFinalMinute(spot, strike, sigma,
                    (msLeft - TwapSettlementModel.WINDOW_TICKS * 1000L) / 1000.0);
        }
        BrtiIndexStream.FinalMinute fm = brti.finalMinute();
        // The running average must belong to THIS market's final minute: (close - 60s, close]
        if (fm == null || fm.count() < 1 || fm.tickTimeMs() <= closeMs - 60_000 || fm.tickTimeMs() > closeMs) {
            return null;
        }
        return TwapSettlementModel.probYes(fm.avg(), fm.count(), spot, strike, sigma);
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

    // ─── Orders ───────────────────────────────────────────────────────────────

    /**
     * Immediate-or-cancel at the ask, so nothing rests (a resting longshot bid mostly fills when it's
     * losing). One attempt per market: after an error it's unknown whether the order reached the
     * exchange, and an exception must not reach the subscription, which would stop Strat1 for good.
     */
    private void buy(Market market, String side, int count, BigDecimal price) {
        bought = true;
        if (count < 1) {
            return;
        }
        CreateOrderV2Response response;
        try {
            response = orderExecutor.submit(market.getTicker(), side, "buy", count, price,
                    OrderExecutor.IMMEDIATE_OR_CANCEL);
        } catch (Exception e) {
            log.error("Strat1 — BUY {} {} x{} @ {} failed, skipping this market: {}", side, market.getTicker(),
                    count, price, e.getMessage());
            return;
        }
        int filled = response == null || response.getFillCount() == null
                ? 0 : (int) Math.floor(Double.parseDouble(response.getFillCount()));
        if (filled == 0) {
            log.info("Strat1 — BUY {} x{} @ {} got no fill", side, count, price);
            return;
        }
        BigDecimal fillPrice = OrderExecutor.fillPrice(side, response);
        BigDecimal paid = fillPrice == null ? price : fillPrice;
        positionSide = side;
        bookedContracts = filled;
        bookedCost = paid.multiply(BigDecimal.valueOf(filled));
        log.info("Strat1 — BOUGHT {} {} x{} @ {}", side.toUpperCase(), market.getTicker(), filled, paid);
        ledger.buy("Strat1", market.getTicker(), side, filled, paid, TradeLedger.fee(response, filled), "yolo");
    }

    /** The market rolled with the yolo position held (Strat1 never sells): the ledger books it at settlement. */
    private void holdToSettlement(Market closed) {
        ledger.holdToSettlement("Strat1", closed.getTicker(), positionSide, bookedContracts,
                bookedCost.divide(BigDecimal.valueOf(bookedContracts), 4, RoundingMode.HALF_UP),
                closed.getClose_time());
        positionSide = null;
        bookedContracts = 0;
        bookedCost = BigDecimal.ZERO;
    }
}
