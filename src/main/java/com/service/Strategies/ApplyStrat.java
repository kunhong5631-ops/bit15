package com.service;

import com.model.kalshi.*;
import com.util.PriceUtils;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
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
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;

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
    private static final long CALIBRATION_SLACK_SECONDS = 10;
    /** Stop waiting for Kalshi's result of a market this long after its close. */
    private static final long RESULT_GIVE_UP_MS = 2 * 3_600_000L;

    private final OrderExecutor orderExecutor;
    private final KalshiOrderBookStream bookStream;
    private final FifteenMinMarketTracker marketTracker;
    private final BrtiIndexStream brti;
    private final TradeLedger ledger;
    private final KalshiService kalshiService;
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
    @Value("${strat.minSigmaPerSecond}")
    private double minSigmaPerSecond;
    @Value("${strat.maxChaseCents}")
    private double maxChaseCents;
    @Value("${strat.maxAttemptsPerMarket}")
    private int maxAttemptsPerMarket;
    @Value("${strat.retryDelayMs}")
    private long retryDelayMs;
    @Value("${strat.calibrationSecondsLeft}")
    private long[] calibrationSecondsLeft;
    // ─── State ────────────────────────────────────────────────────────────────
    private volatile Market currentMarket;
    /** One buy attempt per market, whether it filled, missed or failed. */
    private volatile boolean bought = false;
    /** IOC attempts this market, and when the next one may go out after a no-fill. */
    private int attempts;
    private long nextAttemptMillis;
    /** BRTI ticks older than maxPriceAgeSeconds aren't traded on (feed died). */
    private boolean warnedStalePrice;
    /** The side bought this market, and the contracts / cost written to the trade ledger. */
    private String positionSide;
    private int bookedContracts;
    private BigDecimal bookedCost = BigDecimal.ZERO;
    /** Logged once per market so the window opening is visible without per-second spam. */
    private boolean windowOpenLogged;
    /**
     * Every market, traded or not, logs fair value vs the asks at each calibrationSecondsLeft checkpoint
     * and then the result, so the model can be checked against ~96 markets a day instead of a handful of trades.
     */
    private final Map<Long, String> calibrations = new LinkedHashMap<>();
    private boolean resultLogged;
    /**
     * Markets whose final minute came in short of 60 BRTI ticks (~30% on Nov 8), so the result couldn't be
     * computed at the roll: their RESULT lines are written from Kalshi's settled result instead
     * (logPendingResults, on the Spring scheduler thread so the REST call never delays strat1).
     */
    private final Queue<PendingResult> pendingResults = new ConcurrentLinkedQueue<>();

    private record PendingResult(String ticker, long closeMs, List<String> calibrations, int ticks) {
    }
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
        Double strike = market.getFloor_strike();
        KalshiOrderBook book = bookStream.getBook(market.getTicker());
        BrtiIndexStream.Tick spot = brti.latest();
        calibrate(market, secondsLeft, strike, book, spot);
        if (secondsLeft > yoloWindowStartSecondsLeft || secondsLeft < yoloWindowEndSecondsLeft) {
            return;
        }
        if (!windowOpenLogged) {
            windowOpenLogged = true;
            log.info("Yolo window open — {}s left | strike ${} | BRTI {} | {}",
                    secondsLeft, strike, spot == null ? "not received yet" : "$" + spot.value(), book);
        }
        if (spot == null || strike == null || book == null || bought || System.currentTimeMillis() < nextAttemptMillis) {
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
        if (currentMarket != null) {
            logResult(currentMarket); // the closed market's last tick can arrive just before the roll
            if (!resultLogged && !calibrations.isEmpty()) {
                queueKalshiResult(currentMarket);
            }
        }
        if (positionSide != null && currentMarket != null) {
            holdToSettlement(currentMarket);
        }
        bought = false;
        attempts = 0;
        nextAttemptMillis = 0;
        windowOpenLogged = false;
        calibrations.clear();
        resultLogged = false;
        log.info("New market {} — strike: ${}", market.getTicker(), market.getFloor_strike());
    }

    // ─── Strat ───────────────────────────────────────────────────────────────
    private void yolo(KalshiOrderBook book, double price, double strike) {
        // Only the side being bought needs an ask: a 1c longshot often has no bids, i.e. no ask on the other side
        BigDecimal yesAskDollars = book.bestYesAsk();
        BigDecimal noAskDollars = book.bestNoAsk();
        if (yesAskDollars == null && noAskDollars == null) {
            return;
        }
        Double trend = trend();
        if (trend == null) {
            return;
        }
        double yesPayoutRatio = yesAskDollars == null ? 0 : payoutRatio(yesAskDollars.doubleValue());
        double noPayoutRatio = noAskDollars == null ? 0 : payoutRatio(noAskDollars.doubleValue());
        double priceDelta = Math.abs(price - strike);
        // Evaluated on every book change, so the routine checks are DEBUG
        String trendText = String.format("%+.2f over %ds", trend, yoloTrendWindowSeconds);
        log.debug("Yolo — BRTI {} | delta: {} | trend {} | yes ask: {} - yes: {}x | no ask: {} - no: {}x",
                price, priceDelta, trendText, yesAskDollars, yesPayoutRatio, noAskDollars, noPayoutRatio);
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
        FairValue fv = fairValue(price, strike);
        if (fv == null) {
            return;
        }
        if (fv.sigma() < minSigmaPerSecond) {
            // Only trade extreme (fast) markets: calm ones haven't paid
            log.debug("Yolo skipped — {} sigma ${}/s below the ${}/s minimum", side, String.format("%.2f", fv.sigma()),
                    minSigmaPerSecond);
            return;
        }
        double fair = side.equals("yes") ? fv.pYes() : 1 - fv.pYes();
        double edge = fair - ask.doubleValue() - TwapSettlementModel.takerFee(ask.doubleValue(), takerFeeRate);
        if (edge < minEdge) {
            log.debug("Yolo skipped — {} trend {} but fair {} vs ask {} (edge {} < {})", side, trendText,
                    String.format("%.4f", fair), ask, String.format("%.4f", edge), minEdge);
            return;
        }
        BigDecimal limit = limitPrice(ask, fair, yoloMultiplier, minEdge, takerFeeRate, maxChaseCents);
        BigDecimal askSize = side.equals("yes") ? book.yesAskSize() : book.noAskSize();
        log.info("Yolo — BUY {} | delta: {} | trend {} toward {} | ask: {} x{} ({}x) -> limit {} | fair {} (edge {}) | attempt {}/{} | {} | {}",
                side, String.format("%.2f", priceDelta), trendText, side.toUpperCase(), ask, askSize.stripTrailingZeros().toPlainString(),
                String.format("%.1f", payoutRatio(ask.doubleValue())), limit, String.format("%.4f", fair),
                String.format("%.4f", edge), attempts + 1, maxAttemptsPerMarket, fv.context(), book);
        buy(currentMarket, side, (int) Math.floor(yoloPriceToSpend / PriceUtils.withSlippage(limit.doubleValue(), slippageCents)), limit);
    }

    /**
     * The IOC limit: the highest price that still keeps `minEdge` after the taker fee, on Kalshi's grid
     * (0.1c steps below 10c, whole cents above), never below the ask, and no higher than the larger of the
     * multiplier's price (1/multiplier) and ask + `maxChase`. Signals fire the moment the ask first drops
     * under 1/multiplier, usually a small last offer that others take within the ~250ms the order needs; 14
     * of the first 26 signals got no fill, most within a cent of that price. The multiplier only decides
     * whether to buy; maxChase lets the order pay up to a little more so it still fills.
     */
    static BigDecimal limitPrice(BigDecimal ask, double fair, double multiplier, double minEdge, double feeRate,
                                 double maxChase) {
        int askMilli = ask.movePointRight(3).setScale(0, RoundingMode.CEILING).intValueExact();
        int capMilli = Math.max((int) Math.ceil(1000 / multiplier) - 1, askMilli + (int) Math.round(maxChase * 1000));
        for (int milli = capMilli; milli > askMilli; milli--) {
            if (milli >= 100 && milli % 10 != 0) {
                continue; // whole cents only from 10c up
            }
            double p = milli / 1000.0;
            if (fair - p - TwapSettlementModel.takerFee(p, feeRate) >= minEdge) {
                return milli >= 100 ? BigDecimal.valueOf(milli / 10, 2) : BigDecimal.valueOf(milli, 3);
            }
        }
        return ask;
    }

    /** P(YES), the BTC volatility it used ($/s), and the inputs it came from, for the logs. */
    private record FairValue(double pYes, double sigma, String context) {}

    /**
     * P(YES) from TwapSettlementModel, or null without the data for it. Inside the final minute it uses
     * the running average of the ticks already in (they're locked into the result); before it, spot.
     */
    private FairValue fairValue(double spot, double strike) {
        Double sigmaLog = brti.sigmaLogPerSecond(volWindowSeconds, minVolReturns);
        if (sigmaLog == null) {
            return null;
        }
        double sigma = spot * sigmaLog * volMultiplier;
        long closeMs = currentMarket.getClose_time().toInstant().toEpochMilli();
        long msLeft = closeMs - System.currentTimeMillis();
        if (msLeft > TwapSettlementModel.WINDOW_TICKS * 1000L) {
            return new FairValue(TwapSettlementModel.probYesBeforeFinalMinute(spot, strike, sigma,
                    (msLeft - TwapSettlementModel.WINDOW_TICKS * 1000L) / 1000.0), sigma,
                    String.format("before final minute | sigma $%.2f/s", sigma));
        }
        BrtiIndexStream.FinalMinute fm = thisMarketsFinalMinute(closeMs);
        if (fm == null || fm.count() < 1) {
            return null;
        }
        return new FairValue(TwapSettlementModel.probYes(fm.avg(), fm.count(), spot, strike, sigma), sigma,
                String.format("known %d/60 avg %.2f | need %.2f | sigma $%.2f/s", fm.count(), fm.avg(),
                        TwapSettlementModel.requiredRemainingAverage(fm.avg(), fm.count(), strike), sigma));
    }

    /** The running final-minute average if it belongs to the market closing at closeMs: (close - 60s, close]. */
    private BrtiIndexStream.FinalMinute thisMarketsFinalMinute(long closeMs) {
        BrtiIndexStream.FinalMinute fm = brti.finalMinute();
        return fm == null || fm.tickTimeMs() <= closeMs - 60_000 || fm.tickTimeMs() > closeMs ? null : fm;
    }

    // ─── Calibration ──────────────────────────────────────────────────────────

    /**
     * Once per market at each calibrationSecondsLeft checkpoint: fair value vs the asks, whether or not
     * anything is bought. A checkpoint more than CALIBRATION_SLACK_SECONDS late (e.g. just restarted) is
     * skipped rather than logged under the wrong time.
     */
    private void calibrate(Market market, long secondsLeft, Double strike, KalshiOrderBook book,
                           BrtiIndexStream.Tick spot) {
        if (secondsLeft > 0 && strike != null && book != null && spot != null) {
            for (long checkpoint : calibrationSecondsLeft) {
                if (calibrations.containsKey(checkpoint) || secondsLeft > checkpoint
                        || secondsLeft < checkpoint - CALIBRATION_SLACK_SECONDS) {
                    continue;
                }
                FairValue fv = fairValue(spot.value(), strike);
                if (fv != null) {
                    String calibration = String.format("fair YES %.4f at %ds | YES ask %s NO ask %s | spot %.2f strike %.2f | %s",
                            fv.pYes(), secondsLeft, book.bestYesAsk(), book.bestNoAsk(), spot.value(), strike, fv.context());
                    calibrations.put(checkpoint, calibration);
                    log.info("Yolo CALIBRATE {} | {}", market.getTicker(), calibration);
                }
            }
        }
        if (secondsLeft <= 0) {
            logResult(market);
        }
    }

    /** Once all 60 final-minute ticks are in, the result is known: one line per calibration checkpoint. */
    private void logResult(Market market) {
        if (calibrations.isEmpty() || resultLogged || market.getFloor_strike() == null) {
            return;
        }
        BrtiIndexStream.FinalMinute fm = thisMarketsFinalMinute(market.getClose_time().toInstant().toEpochMilli());
        if (fm == null || fm.count() < TwapSettlementModel.WINDOW_TICKS) {
            return;
        }
        resultLogged = true;
        double strike = market.getFloor_strike();
        boolean yes = TwapSettlementModel.probYes(fm.avg(), fm.count(), fm.avg(), strike, 0) == 1.0;
        for (String calibration : calibrations.values()) {
            log.info("Yolo RESULT {} -> {} | final avg {} vs strike {} | {}", market.getTicker(), yes ? "YES" : "NO",
                    String.format("%.2f", fm.avg()), String.format("%.2f", strike), calibration);
        }
    }

    /** The closed market's final minute was short of ticks: log its RESULT lines once Kalshi settles it. */
    private void queueKalshiResult(Market market) {
        long closeMs = market.getClose_time().toInstant().toEpochMilli();
        BrtiIndexStream.FinalMinute fm = thisMarketsFinalMinute(closeMs);
        int ticks = fm == null ? 0 : fm.count();
        pendingResults.add(new PendingResult(market.getTicker(), closeMs, List.copyOf(calibrations.values()), ticks));
        log.info("Yolo — {} final minute had {}/60 BRTI ticks; RESULT will come from Kalshi's settlement",
                market.getTicker(), ticks);
    }

    /** Writes RESULT lines from Kalshi's settled result for markets queued by queueKalshiResult. */
    @Scheduled(fixedDelay = 30_000, initialDelay = 30_000)
    public void logPendingResults() {
        long now = System.currentTimeMillis();
        Map<String, List<Market>> eventMarkets = new HashMap<>(); // one lookup per event per pass
        for (Iterator<PendingResult> it = pendingResults.iterator(); it.hasNext(); ) {
            PendingResult p = it.next();
            if (now < p.closeMs() + 30_000) {
                continue; // Kalshi settles a few seconds to a minute after the close
            }
            String result = kalshiResult(p.ticker(), eventMarkets);
            if ("yes".equals(result) || "no".equals(result)) {
                it.remove();
                for (String calibration : p.calibrations()) {
                    log.info("Yolo RESULT {} -> {} | Kalshi result ({}/60 final-minute BRTI ticks received) | {}",
                            p.ticker(), result.toUpperCase(), p.ticks(), calibration);
                }
            } else if (now > p.closeMs() + RESULT_GIVE_UP_MS) {
                it.remove();
                log.warn("Yolo — no Kalshi result for {} after {}h; its calibration has no RESULT line",
                        p.ticker(), RESULT_GIVE_UP_MS / 3_600_000);
            }
        }
    }

    /** "yes" / "no" once Kalshi has settled the market, else null. */
    private String kalshiResult(String ticker, Map<String, List<Market>> cache) {
        // KXBTC15M-26NOV081115-15 belongs to event KXBTC15M-26NOV081115
        String event = ticker.substring(0, ticker.lastIndexOf('-'));
        try {
            List<Market> markets = cache.computeIfAbsent(event, kalshiService::getEventMarkets);
            return markets.stream().filter(m -> ticker.equals(m.getTicker()))
                    .map(Market::getResult).findFirst().orElse(null);
        } catch (Exception e) {
            log.debug("Yolo — could not read the result of {}: {}", ticker, e.getMessage());
            return null;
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

    // ─── Orders ───────────────────────────────────────────────────────────────

    /**
     * Immediate-or-cancel at the ask, so nothing rests (a resting longshot bid mostly fills when it's
     * losing). One attempt per market: after an error it's unknown whether the order reached the
     * exchange, and an exception must not reach the subscription, which would stop Strat1 for good.
     */
    private void buy(Market market, String side, int count, BigDecimal price) {
        bought = true;
        attempts++;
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
            if (attempts < maxAttemptsPerMarket) {
                // A missed longshot offer often comes back within seconds: try again while the signal still passes
                bought = false;
                nextAttemptMillis = System.currentTimeMillis() + retryDelayMs;
                log.info("Strat1 — BUY {} x{} @ {} got no fill (attempt {}/{}), retrying in {}ms", side, count, price,
                        attempts, maxAttemptsPerMarket, retryDelayMs);
                return;
            }
            log.info("Strat1 — BUY {} x{} @ {} got no fill (attempt {}/{})", side, count, price, attempts, maxAttemptsPerMarket);
            ledger.missed("Strat1", market.getTicker(), side, count, price); // books what it would have made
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
