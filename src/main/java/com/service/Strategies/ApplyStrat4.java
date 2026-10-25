package com.service;

import com.model.kalshi.CreateOrderV2Response;
import com.model.kalshi.KalshiOrderBook;
import com.model.kalshi.Market;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

import java.math.BigDecimal;
import java.time.Duration;

/**
 * Final-minute TWAP "lock-in" on the BTC 15-minute markets.
 *
 * KXBTC15M settles on the average of the 60 one-second BRTI values before close. During that
 * final minute Kalshi streams the running average of the ticks so far (BrtiIndexStream), so
 * after t ticks only the remaining 60 - t are uncertain. TwapSettlementModel turns that, the
 * current BRTI and its recent one-second volatility into P(YES). When a side can be bought
 * below P - taker fee - minEdge, buy it immediate-or-cancel with that as the limit (so every
 * fill keeps the edge), up to maxSpendPerMarket on one side, and hold to settlement.
 *
 * dryRun=true (default) only logs what it would buy, plus each market's actual result, so the
 * model can be checked against outcomes before risking money.
 */
@Slf4j
@Service
@Profile("fifteen-min")
@ConditionalOnProperty(name = "strat4.enabled", havingValue = "true")
@RequiredArgsConstructor
public class ApplyStrat4 {
    private static final String TIMER_TICK = "";
    private static final long RETRY_BACKOFF_MS = 1_000;

    private final FifteenMinMarketTracker marketTracker;
    private final KalshiOrderBookStream bookStream;
    private final BrtiIndexStream brti;
    private final OrderExecutor orderExecutor;
    private final TradeLedger ledger;
    // ─── Config ───────────────────────────────────────────────────────────────
    @Value("${strat4.dryRun}")
    private boolean dryRun;
    @Value("${strat4.minKnownTicks}")
    private int minKnownTicks;
    @Value("${strat4.stopSecondsLeft}")
    private long stopSecondsLeft;
    @Value("${strat4.volWindowSeconds}")
    private long volWindowSeconds;
    @Value("${strat4.minVolReturns}")
    private int minVolReturns;
    @Value("${strat4.volMultiplier}")
    private double volMultiplier;
    @Value("${strat4.minEdge}")
    private double minEdge;
    @Value("${strat4.takerFeeRate}")
    private double takerFeeRate;
    @Value("${strat4.maxPrice}")
    private double maxPrice;
    @Value("${strat4.maxSpendPerMarket}")
    private double maxSpendPerMarket;
    @Value("${strat4.minProb}")
    private double minProb;
    // ─── Per-market state (guarded by "this") ─────────────────────────────────
    private Market active;
    private String ticker;
    /** Side bought this market ("yes"/"no"), or null. One side only. */
    private String side;
    private int contracts;
    private double spent;
    private boolean stopped;
    private boolean resultLogged;
    private Double lastProbYes;
    private BigDecimal unfilledAtAsk;
    private long unfilledAtMillis;
    private boolean warnedNoVol;

    private Scheduler strategyThread;
    private Disposable subscription;

    @PostConstruct
    public void start() {
        log.info("ApplyStrat4 (final-minute TWAP) {} | from {}/60 ticks known until {}s left | edge >= {} after {} fee | vol x{} over {}s | max ${}/market @ <= {}",
                dryRun ? "DRY RUN — no orders" : "LIVE", minKnownTicks, stopSecondsLeft, minEdge, takerFeeRate,
                volMultiplier, volWindowSeconds, maxSpendPerMarket, maxPrice);
        strategyThread = Schedulers.newBoundedElastic(1, Integer.MAX_VALUE, "strat4");
        subscription = Flux.merge(
                        brti.updates().map(t -> TIMER_TICK),
                        bookStream.updates(),
                        Flux.interval(Duration.ofSeconds(1)).map(t -> TIMER_TICK))
                .onBackpressureLatest()
                .publishOn(strategyThread, 1)
                .subscribe(s -> evaluate(), e -> log.error("Strat4 subscription died", e));
    }

    @PreDestroy
    public void stop() {
        subscription.dispose();
        strategyThread.dispose();
    }

    // ─── Strategy ─────────────────────────────────────────────────────────────

    synchronized void evaluate() {
        Market current = marketTracker.current();
        // The 60th tick lands right at close, when the tracker may already have rolled to the next
        // market — stay on the finishing market until its result is logged (or 5s after close).
        boolean canSwitch = active == null || resultLogged || System.currentTimeMillis() > closeMs(active) + 5_000;
        if (current != null && current.getFloor_strike() != null && !current.getTicker().equals(ticker) && canSwitch) {
            onNewMarket(current);
        }
        if (active == null) {
            return;
        }
        Market market = active;
        long closeMs = closeMs(market);
        long msLeft = closeMs - System.currentTimeMillis();
        if (msLeft > 60_000 || stopped) {
            return;
        }
        BrtiIndexStream.FinalMinute fm = brti.finalMinute();
        // The running average must belong to THIS market's final minute: (close - 60s, close]
        if (fm == null || fm.tickTimeMs() <= closeMs - 60_000 || fm.tickTimeMs() > closeMs) {
            return;
        }
        double strike = market.getFloor_strike();
        if (fm.count() >= TwapSettlementModel.WINDOW_TICKS) {
            logResult(market, fm, strike);
            return;
        }
        if (fm.count() < minKnownTicks || msLeft < stopSecondsLeft * 1000) {
            return;
        }
        BrtiIndexStream.Tick spot = brti.latest();
        Double sigmaLog = brti.sigmaLogPerSecond(volWindowSeconds, minVolReturns);
        if (spot == null || sigmaLog == null) {
            if (!warnedNoVol) {
                warnedNoVol = true;
                log.warn("Strat4 — not enough BRTI history for volatility yet (need {} one-second returns)", minVolReturns);
            }
            return;
        }
        double sigma = spot.value() * sigmaLog * volMultiplier;
        double pYes = TwapSettlementModel.probYes(fm.avg(), fm.count(), spot.value(), strike, sigma);
        lastProbYes = pYes;
        KalshiOrderBook book = bookStream.getBook(market.getTicker());
        if (book == null) {
            return;
        }
        String context = String.format("known %d/60 avg %.2f | strike %.2f | spot %.2f | need %.2f | sigma $%.2f/s",
                fm.count(), fm.avg(), strike, spot.value(),
                TwapSettlementModel.requiredRemainingAverage(fm.avg(), fm.count(), strike), sigma);
        log.debug("Strat4 — P(YES) {} | {} | {}", String.format("%.3f", pYes), context, book);
        if (side == null || side.equals("yes")) {
            tryBuy("yes", pYes, book.bestYesAsk(), context);
        }
        if (side == null || side.equals("no")) {
            tryBuy("no", 1 - pYes, book.bestNoAsk(), context);
        }
    }

    private void tryBuy(String buySide, double prob, BigDecimal ask, String context) {
        if (ask == null) {
            return;
        }
        double limit = TwapSettlementModel.maxPriceWithEdge(prob, minEdge, takerFeeRate, maxPrice);
        if (prob < minProb || limit <= 0 || ask.doubleValue() > limit) {
            return;
        }
        int count = (int) Math.floor((maxSpendPerMarket - spent) / limit);
        if (count < 1 || recentlyUnfilledAt(ask)) {
            return;
        }
        log.info("Strat4 — EDGE {} | P {} vs ask {} (limit {}) | {}", buySide.toUpperCase(),
                String.format("%.3f", prob), ask, limit, context);
        if (dryRun) {
            // Pretend it filled at the ask so the dry run tracks one side and the budget like live would
            side = buySide;
            contracts += count;
            spent += count * ask.doubleValue();
            log.info("Strat4 — DRY RUN would buy {} {} x{} @ <= {}", buySide.toUpperCase(), ticker, count, limit);
            ledger.buy(strategyName(), ticker, buySide, count, ask, BigDecimal.ZERO, String.format("P %.3f", prob));
            return;
        }
        CreateOrderV2Response response;
        try {
            response = orderExecutor.submit(ticker, buySide, "buy", count, BigDecimal.valueOf(limit),
                    OrderExecutor.IMMEDIATE_OR_CANCEL);
        } catch (Exception e) {
            // Unknown whether it reached the exchange — don't risk buying twice.
            log.error("Strat4 — BUY {} {} x{} @ <= {} failed, stopping this market", buySide, ticker, count, limit, e);
            stopped = true;
            return;
        }
        int filled = response == null || response.getFillCount() == null
                ? 0 : (int) Math.floor(Double.parseDouble(response.getFillCount()));
        if (filled == 0) {
            unfilledAtAsk = ask;
            unfilledAtMillis = System.currentTimeMillis();
            log.info("Strat4 — BUY {} x{} @ <= {} got no fill", buySide, count, limit);
            return;
        }
        BigDecimal fillPrice = OrderExecutor.fillPrice(buySide, response);
        side = buySide;
        contracts += filled;
        spent += filled * (fillPrice == null ? limit : fillPrice.doubleValue());
        log.info("Strat4 — BOUGHT {} {} | +{} @ {} | holding {} | spent ${}", buySide.toUpperCase(), ticker,
                filled, fillPrice, contracts, String.format("%.2f", spent));
        ledger.buy(strategyName(), ticker, buySide, filled, fillPrice == null ? BigDecimal.valueOf(limit) : fillPrice,
                TradeLedger.fee(response, filled), String.format("P %.3f", prob));
    }

    private boolean recentlyUnfilledAt(BigDecimal ask) {
        return unfilledAtAsk != null && unfilledAtAsk.compareTo(ask) == 0
                && System.currentTimeMillis() - unfilledAtMillis < RETRY_BACKOFF_MS;
    }

    /** Once all 60 ticks are in, the result is known: log it for checking the model (and dry runs). */
    private void logResult(Market market, BrtiIndexStream.FinalMinute fm, double strike) {
        if (resultLogged) {
            return;
        }
        resultLogged = true;
        boolean yes = TwapSettlementModel.probYes(fm.avg(), fm.count(), fm.avg(), strike, 0) == 1.0;
        String outcome = side == null ? "no position"
                : (side.equals("yes") == yes ? "WON" : "LOST") + " " + contracts + " " + side.toUpperCase()
                  + " costing $" + String.format("%.2f", spent) + (dryRun ? " (dry run)" : "");
        log.info("Strat4 — RESULT {} | final avg {} vs strike {} -> {} | last P(YES) {} | {}",
                market.getTicker(), String.format("%.2f", fm.avg()), String.format("%.2f", strike),
                yes ? "YES" : "NO", lastProbYes == null ? "n/a" : String.format("%.3f", lastProbYes), outcome);
    }

    private static long closeMs(Market market) {
        return market.getClose_time().toInstant().toEpochMilli();
    }

    private String strategyName() {
        return dryRun ? "Strat4 (dry run)" : "Strat4";
    }

    private void onNewMarket(Market market) {
        if (side != null && contracts > 0) {
            // Held to settlement; the ledger books it once Kalshi publishes the official result
            ledger.holdToSettlement(strategyName(), ticker, side, contracts,
                    BigDecimal.valueOf(spent / contracts), active.getClose_time());
        }
        active = market;
        ticker = market.getTicker();
        side = null;
        contracts = 0;
        spent = 0;
        stopped = false;
        resultLogged = false;
        lastProbYes = null;
        unfilledAtAsk = null;
        warnedNoVol = false;
    }
}
