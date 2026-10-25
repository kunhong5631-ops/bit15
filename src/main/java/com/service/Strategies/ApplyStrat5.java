package com.service;

import com.model.kalshi.CreateOrderV2Response;
import com.model.kalshi.KalshiOrderBook;
import com.model.kalshi.Market;
import com.model.kalshi.Order;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayDeque;
import java.util.Deque;

/**
 * "Panic-fade" on the BTC 15-minute markets: fade sudden order-book overreactions.
 *
 * Fair value: P(YES) from the official BRTI, the strike and recent one-second BRTI volatility
 * (TwapSettlementModel.probYesBeforeFinalMinute). A panic is when the Kalshi mid sits at least
 * panicThreshold from fair AND moved at least minMove that way within panicWindowSeconds —
 * a sweep, not a slow drift. Then buy the other side immediate-or-cancel, limited at the highest
 * price that still keeps entryMinEdge vs fair after the taker fee, and immediately rest a
 * post-only (maker) sell at entry + revertTarget. If it hasn't reverted within maxHoldSeconds,
 * or by exitBySecondsLeft before close, cancel the resting sell and exit at the bid.
 * One trade per market. dryRun=true (default) only logs entries, exits and P&L.
 */
@Slf4j
@Service
@Profile("fifteen-min")
@ConditionalOnProperty(name = "strat5.enabled", havingValue = "true")
@RequiredArgsConstructor
public class ApplyStrat5 {
    private static final String TIMER_TICK = "";
    private static final long ORDER_POLL_MS = 1_000;

    private final FifteenMinMarketTracker marketTracker;
    private final KalshiOrderBookStream bookStream;
    private final BrtiIndexStream brti;
    private final OrderExecutor orderExecutor;
    private final KalshiService kalshiService;
    private final TradeLedger ledger;
    // ─── Config ───────────────────────────────────────────────────────────────
    @Value("${strat5.dryRun}")
    private boolean dryRun;
    @Value("${strat5.panicThreshold}")
    private double panicThreshold;
    @Value("${strat5.minMove}")
    private double minMove;
    @Value("${strat5.panicWindowSeconds}")
    private long panicWindowSeconds;
    @Value("${strat5.maxSpread}")
    private double maxSpread;
    @Value("${strat5.entryMinEdge}")
    private double entryMinEdge;
    @Value("${strat5.revertTarget}")
    private double revertTarget;
    @Value("${strat5.maxHoldSeconds}")
    private long maxHoldSeconds;
    @Value("${strat5.stopSlippage}")
    private double stopSlippage;
    @Value("${strat5.entryStopSecondsLeft}")
    private long entryStopSecondsLeft;
    @Value("${strat5.exitBySecondsLeft}")
    private long exitBySecondsLeft;
    @Value("${strat5.volWindowSeconds}")
    private long volWindowSeconds;
    @Value("${strat5.minVolReturns}")
    private int minVolReturns;
    @Value("${strat5.volMultiplier}")
    private double volMultiplier;
    @Value("${strat5.takerFeeRate}")
    private double takerFeeRate;
    @Value("${strat5.maxPrice}")
    private double maxPrice;
    @Value("${strat5.dollarsPerTrade}")
    private double dollarsPerTrade;
    // ─── State (guarded by "this") ────────────────────────────────────────────
    private String ticker;
    private OffsetDateTime closeTime;
    private boolean tradedThisMarket;
    private Position position;
    /** Recent Kalshi mids for spotting a sweep: [timeMs, mid]. */
    private final Deque<double[]> mids = new ArrayDeque<>();
    private Scheduler strategyThread;
    private Disposable subscription;

    private static final class Position {
        final String ticker;
        final String side;
        final double entryPrice;
        final long openedAtMillis;
        /** When the maker exit was placed; Kalshi can take a moment before a new order is readable. */
        long exitPlacedMillis;
        final double target;
        int remaining;
        /** Resting maker exit (live only), or null, and how many of its fills are already booked. */
        String exitOrderId;
        int makerSold;
        long lastPollMillis;
        double realizedPnl;

        Position(String ticker, String side, double entryPrice, int contracts, double target) {
            this.ticker = ticker;
            this.side = side;
            this.entryPrice = entryPrice;
            this.remaining = contracts;
            this.target = target;
            this.openedAtMillis = System.currentTimeMillis();
        }
    }

    @PostConstruct
    public void start() {
        log.info("ApplyStrat5 (panic-fade) {} | fade when mid >= {} from fair after a >= {} move in {}s | entry edge {} | exit +{} as maker, else after {}s or {}s before close | ${}/trade",
                dryRun ? "DRY RUN — no orders" : "LIVE", panicThreshold, minMove, panicWindowSeconds, entryMinEdge,
                revertTarget, maxHoldSeconds, exitBySecondsLeft, dollarsPerTrade);
        strategyThread = Schedulers.newBoundedElastic(1, Integer.MAX_VALUE, "strat5");
        subscription = Flux.merge(
                        bookStream.updates(),
                        brti.updates().map(t -> TIMER_TICK),
                        Flux.interval(Duration.ofSeconds(1)).map(t -> TIMER_TICK))
                .onBackpressureLatest()
                .publishOn(strategyThread, 1)
                .subscribe(s -> evaluate(), e -> log.error("Strat5 subscription died", e));
    }

    @PreDestroy
    public void stop() {
        subscription.dispose();
        strategyThread.dispose();
    }

    // ─── Signals ──────────────────────────────────────────────────────────────

    synchronized void evaluate() {
        Market market = marketTracker.current();
        if (market == null || market.getFloor_strike() == null) {
            return;
        }
        if (!market.getTicker().equals(ticker)) {
            onNewMarket(market);
        }
        KalshiOrderBook book = bookStream.getBook(ticker);
        if (book == null) {
            return;
        }
        long secondsLeft = (market.getClose_time().toInstant().toEpochMilli() - System.currentTimeMillis()) / 1000;
        if (position != null) {
            manage(book, secondsLeft);
            return;
        }
        Double mid = recordMid(book);
        if (mid == null || tradedThisMarket || secondsLeft < entryStopSecondsLeft) {
            return;
        }
        Double fair = fairProbYes(market, secondsLeft);
        if (fair == null) {
            return;
        }
        double deviation = mid - fair;
        double rose = mid - minMid();
        double fell = maxMid() - mid;
        if (deviation >= panicThreshold && rose >= minMove) {
            enter("no", 1 - fair, book.bestNoAsk(), String.format("YES panic-bought: mid %.3f vs fair %.3f, +%.3f in %ds",
                    mid, fair, rose, panicWindowSeconds));
        } else if (-deviation >= panicThreshold && fell >= minMove) {
            enter("yes", fair, book.bestYesAsk(), String.format("YES panic-sold: mid %.3f vs fair %.3f, -%.3f in %ds",
                    mid, fair, fell, panicWindowSeconds));
        }
    }

    /** P(YES) from BRTI vs strike with the remaining time, or null without enough history. */
    private Double fairProbYes(Market market, long secondsLeft) {
        BrtiIndexStream.Tick spot = brti.latest();
        Double sigmaLog = brti.sigmaLogPerSecond(volWindowSeconds, minVolReturns);
        if (spot == null || sigmaLog == null) {
            return null;
        }
        double sigma = spot.value() * sigmaLog * volMultiplier;
        return TwapSettlementModel.probYesBeforeFinalMinute(spot.value(), market.getFloor_strike(), sigma,
                secondsLeft - TwapSettlementModel.WINDOW_TICKS);
    }

    /** Records the YES mid if the book is two-sided and tight enough to trust; returns it or null. */
    private Double recordMid(KalshiOrderBook book) {
        BigDecimal bid = book.bestYesBid();
        BigDecimal ask = book.bestYesAsk();
        if (bid == null || ask == null || ask.subtract(bid).doubleValue() > maxSpread) {
            return null;
        }
        double mid = (bid.doubleValue() + ask.doubleValue()) / 2;
        long now = System.currentTimeMillis();
        mids.addLast(new double[]{now, mid});
        while (!mids.isEmpty() && mids.peekFirst()[0] < now - panicWindowSeconds * 1000) {
            mids.removeFirst();
        }
        return mid;
    }

    private double minMid() {
        return mids.stream().mapToDouble(m -> m[1]).min().orElse(Double.NaN);
    }

    private double maxMid() {
        return mids.stream().mapToDouble(m -> m[1]).max().orElse(Double.NaN);
    }

    // ─── Entry ────────────────────────────────────────────────────────────────

    private void enter(String side, double fairSide, BigDecimal ask, String reason) {
        if (ask == null) {
            return;
        }
        double limit = TwapSettlementModel.maxPriceWithEdge(fairSide, entryMinEdge, takerFeeRate, maxPrice);
        if (limit <= 0 || ask.doubleValue() > limit) {
            log.debug("Strat5 — {} but {} ask {} > limit {} (fair {})", reason, side, ask, limit, fairSide);
            return;
        }
        int count = (int) Math.floor(dollarsPerTrade / limit);
        if (count < 1) {
            return;
        }
        tradedThisMarket = true;
        log.info("Strat5 — FADE {} | buy {} x{} @ <= {} (ask {}, fair {})", reason, side.toUpperCase(), count,
                limit, ask, String.format("%.3f", fairSide));
        int filled;
        double entry;
        BigDecimal fee = BigDecimal.ZERO;
        if (dryRun) {
            filled = count;
            entry = ask.doubleValue();
        } else {
            CreateOrderV2Response response;
            try {
                response = orderExecutor.submit(ticker, side, "buy", count, BigDecimal.valueOf(limit),
                        OrderExecutor.IMMEDIATE_OR_CANCEL);
            } catch (Exception e) {
                log.error("Strat5 — BUY {} {} x{} failed, no more trades this market", side, ticker, count, e);
                return;
            }
            filled = response == null || response.getFillCount() == null
                    ? 0 : (int) Math.floor(Double.parseDouble(response.getFillCount()));
            if (filled == 0) {
                log.info("Strat5 — BUY {} got no fill, panic already faded", side);
                return;
            }
            BigDecimal fill = OrderExecutor.fillPrice(side, response);
            entry = fill == null ? limit : fill.doubleValue();
            fee = TradeLedger.fee(response, filled);
        }
        ledger.buy(strategyName(), ticker, side, filled, BigDecimal.valueOf(entry), fee, reason);
        double target = Math.min(0.99, Math.round((entry + revertTarget) * 100) / 100.0);
        position = new Position(ticker, side, entry, filled, target);
        log.info("Strat5 — {}BOUGHT {} {} x{} @ {} | exit target {}", dryRun ? "DRY RUN " : "", side.toUpperCase(),
                ticker, filled, entry, target);
        if (!dryRun) {
            placeMakerExit();
        }
    }

    private void placeMakerExit() {
        try {
            CreateOrderV2Response exit = orderExecutor.submitMaker(position.ticker, position.side, "sell",
                    position.remaining, BigDecimal.valueOf(position.target));
            position.exitOrderId = exit == null ? null : exit.getOrderId();
            position.exitPlacedMillis = System.currentTimeMillis();
            position.lastPollMillis = position.exitPlacedMillis; // first status check a second later
            log.info("Strat5 — maker exit resting: sell {} x{} @ {} | order {}", position.side.toUpperCase(),
                    position.remaining, position.target, position.exitOrderId);
        } catch (Exception e) {
            // e.g. post-only rejected because the bid already reached the target: exit as taker in manage()
            log.warn("Strat5 — maker exit not placed ({}), will exit as taker at target", e.getMessage());
        }
    }

    // ─── Exit ─────────────────────────────────────────────────────────────────

    private void manage(KalshiOrderBook book, long secondsLeft) {
        BigDecimal bid = book.bestBid(position.side);
        if (dryRun) {
            if (bid != null && bid.doubleValue() >= position.target) {
                close(position.target, position.remaining, "reverted, maker exit filled (simulated)", BigDecimal.ZERO);
                return;
            }
        } else if (position.exitOrderId != null) {
            pollMakerExit();
            if (position == null) {
                return;
            }
        } else if (bid != null && bid.doubleValue() >= position.target) {
            takerExit(bid.doubleValue(), "reverted, taker exit at target");
            return;
        }
        long heldSeconds = (System.currentTimeMillis() - position.openedAtMillis) / 1000;
        boolean timeUp = heldSeconds >= maxHoldSeconds || secondsLeft <= exitBySecondsLeft;
        if (!timeUp) {
            return;
        }
        if (secondsLeft < 5) {
            log.info("Strat5 — could not exit {} x{} {} before close, held to settlement",
                    position.ticker, position.remaining, position.side);
            holdToSettlement();
            position = null;
            return;
        }
        if (bid == null) {
            return; // no buyers yet; retry next tick
        }
        String why = heldSeconds >= maxHoldSeconds ? "no revert in " + maxHoldSeconds + "s" : secondsLeft + "s to close";
        if (dryRun) {
            close(bid.doubleValue(), position.remaining, "time stop (" + why + "), sold at bid (simulated)",
                    BigDecimal.ZERO);
            return;
        }
        if (position.exitOrderId != null) {
            try {
                kalshiService.cancelOrder(position.exitOrderId, position.ticker);
            } catch (Exception e) {
                log.warn("Strat5 — cancel of maker exit {} failed: {}", position.exitOrderId, e.getMessage());
            }
            syncMakerExit(); // count fills that raced the cancel before selling the rest
            if (position == null) {
                return;
            }
            position.exitOrderId = null;
        }
        takerExit(Math.max(0.01, bid.doubleValue() - stopSlippage), "time stop (" + why + ")");
    }

    /** Checks the resting maker exit at most once per ORDER_POLL_MS. */
    private void pollMakerExit() {
        long now = System.currentTimeMillis();
        if (now - position.lastPollMillis < ORDER_POLL_MS) {
            return;
        }
        position.lastPollMillis = now;
        syncMakerExit();
    }

    /**
     * Reads the maker exit order and books any fills not yet counted (its fill_count is the
     * running total). Clears exitOrderId once nothing is resting. Also used right after a cancel,
     * so fills that raced the cancel are still counted.
     */
    private void syncMakerExit() {
        Order order;
        try {
            order = kalshiService.getEventOrder(position.exitOrderId);
        } catch (WebClientResponseException.NotFound e) {
            // A just-placed order can 404 for a moment before Kalshi's read side sees it
            boolean justPlaced = System.currentTimeMillis() - position.exitPlacedMillis < 10_000;
            if (justPlaced) {
                log.debug("Strat5 — maker exit {} not readable yet", position.exitOrderId);
            } else {
                log.warn("Strat5 — maker exit {} still not found 10s after placing it", position.exitOrderId);
            }
            return;
        } catch (Exception e) {
            log.warn("Strat5 — could not read maker exit {}: {}", position.exitOrderId, e.toString());
            return;
        }
        if (order == null) {
            return;
        }
        int filledTotal = (int) Math.round(Double.parseDouble(order.getFillCountFp()));
        int newlySold = filledTotal - position.makerSold;
        boolean stillResting = "resting".equals(order.getStatus());
        if (newlySold > 0) {
            position.makerSold = filledTotal;
            close(position.target, newlySold, "reverted, maker exit filled", BigDecimal.ZERO);
        }
        if (position != null && !stillResting) {
            position.exitOrderId = null;
        }
    }

    private void takerExit(double limit, String why) {
        CreateOrderV2Response response;
        try {
            response = orderExecutor.submit(position.ticker, position.side, "sell", position.remaining,
                    BigDecimal.valueOf(limit), OrderExecutor.IMMEDIATE_OR_CANCEL);
        } catch (Exception e) {
            log.error("Strat5 — exit SELL {} x{} @ {} failed, will retry", position.side, position.remaining, limit, e);
            return;
        }
        int filled = response == null || response.getFillCount() == null
                ? 0 : (int) Math.floor(Double.parseDouble(response.getFillCount()));
        if (filled == 0) {
            log.info("Strat5 — exit SELL {} x{} @ >= {} got no fill, retrying", position.side, position.remaining, limit);
            return;
        }
        BigDecimal fill = OrderExecutor.fillPrice(position.side, response);
        close(fill == null ? limit : fill.doubleValue(), filled, why, TradeLedger.fee(response, filled));
    }

    /** Books `contracts` sold at `price`; finishes the trade when nothing is left. */
    private void close(double price, int contracts, String why, BigDecimal fee) {
        ledger.sell(strategyName(), position.ticker, position.side, contracts, BigDecimal.valueOf(price),
                BigDecimal.valueOf(position.entryPrice), fee, why);
        double pnl = (price - position.entryPrice) * contracts;
        position.realizedPnl += pnl;
        position.remaining -= contracts;
        log.info("Strat5 — {}SOLD {} {} x{} @ {} ({}) | entry {} | P&L ${} before fees{}", dryRun ? "DRY RUN " : "",
                position.side.toUpperCase(), position.ticker, contracts, price, why, position.entryPrice,
                String.format("%+.2f", pnl), position.remaining > 0 ? " | " + position.remaining + " left" : "");
        if (position.remaining <= 0) {
            log.info("Strat5 — TRADE DONE {} | total P&L ${} before fees", position.ticker,
                    String.format("%+.2f", position.realizedPnl));
            position = null;
        }
    }

    private void holdToSettlement() {
        ledger.holdToSettlement(strategyName(), position.ticker, position.side, position.remaining,
                BigDecimal.valueOf(position.entryPrice), closeTime);
    }

    private String strategyName() {
        return dryRun ? "Strat5 (dry run)" : "Strat5";
    }

    private void onNewMarket(Market market) {
        if (position != null) {
            log.info("Strat5 — market rolled with {} x{} {} still held, settles on its own",
                    position.ticker, position.remaining, position.side);
            holdToSettlement();
            position = null;
        }
        ticker = market.getTicker();
        closeTime = market.getClose_time();
        tradedThisMarket = false;
        mids.clear();
    }
}
