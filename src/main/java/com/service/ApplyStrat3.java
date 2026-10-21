package com.service;

import com.model.kalshi.*;
import com.util.PriceUtils;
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
import java.math.RoundingMode;
import java.time.Duration;

/**
 * Early-window mean-reversion scalp on the BTC 15-minute markets.
 *
 * Entry: while the market has between entryWindowStartMinutesLeft and entryWindowEndMinutesLeft
 * minutes remaining (e.g. 15 -> 12), if either side's ask drops to buyThreshold or below
 * (e.g. YES 0.30 / NO 0.70, or YES 0.70 / NO 0.30), buy that cheap side.
 *
 * Exit: sell as soon as the bid for our side is at least entry + the required profit. The
 * required profit starts at takeProfit and shrinks linearly with time down to minTakeProfit
 * at takeProfitDecayEndMinutesLeft (e.g. +0.10 right after entry, +0.01 with 1 min left),
 * so the closer to close, the smaller the profit we'll accept (0.30 -> 0.31 near the end).
 * If it never gets there, the position is held to settlement.
 *
 * Prices come from the live WebSocket order book (KalshiOrderBookStream), not REST polling.
 * At most one entry per market.
 */
@Slf4j
@Service
@Profile("fifteen-min")
@ConditionalOnProperty(name = "strat3.enabled", havingValue = "true")
@RequiredArgsConstructor
public class ApplyStrat3 {
    /** Emitted every second so the shrinking profit target is re-checked even when the book is quiet. */
    private static final String TIMER_TICK = "";
    /** After a sell fills nothing, wait this long before retrying unless the best bid changes. */
    private static final long EXIT_RETRY_BACKOFF_MS = 5_000;

    private final FifteenMinMarketTracker marketTracker;
    private final OrderExecutor orderExecutor;
    private final KalshiOrderBookStream bookStream;
    // ─── Config ───────────────────────────────────────────────────────────────
    @Value("${strat3.entryWindowStartMinutesLeft}")
    private double entryWindowStartMinutesLeft;
    @Value("${strat3.entryWindowEndMinutesLeft}")
    private double entryWindowEndMinutesLeft;
    @Value("${strat3.buyThreshold}")
    private BigDecimal buyThreshold;
    @Value("${strat3.takeProfit}")
    private BigDecimal takeProfit;
    @Value("${strat3.minTakeProfit}")
    private BigDecimal minTakeProfit;
    @Value("${strat3.takeProfitDecayPerMinute}")
    private BigDecimal takeProfitDecayPerMinute;
    @Value("${strat3.forceExitMinutesLeft}")
    private double forceExitMinutesLeft;
    @Value("${strat3.dollarsToSpend}")
    private double dollarsToSpend;
    // ─── State (guarded by "this") ────────────────────────────────────────────
    private Market currentMarket;
    /** True once we've entered (or failed in an unknown state) on currentMarket — no more entries. */
    private boolean doneForMarket;
    /** Contracts we hold and are trying to exit, or null. */
    private Position position;
    private Scheduler strategyThread;
    private Disposable bookSubscription;

    private static final class Position {
        final String ticker;
        final String side;
        final BigDecimal entryPrice;
        final double entryMinutesLeft;
        int remaining;
        /** Best bid at the last sell attempt that filled nothing, and when — used to back off retries. */
        BigDecimal unfilledAtBid;
        long unfilledAtMillis;
        boolean warnedNoBids;

        Position(String ticker, String side, BigDecimal entryPrice, double entryMinutesLeft, int remaining) {
            this.ticker = ticker;
            this.side = side;
            this.entryPrice = entryPrice;
            this.entryMinutesLeft = entryMinutesLeft;
            this.remaining = remaining;
        }
    }

    // ─── Lifecycle ────────────────────────────────────────────────────────────
    
    @PostConstruct
    public void start() {
        // Order placement blocks, so book updates are handled off the WebSocket thread.
        // onBackpressureLatest + prefetch 1: if an order call is slow, skip stale updates
        // and evaluate only the newest signal afterwards.
        // Must be a blocking-capable scheduler: newSingle/parallel threads reject block().
        // One thread keeps signals strictly in order.
        strategyThread = Schedulers.newBoundedElastic(1, Integer.MAX_VALUE, "strat3");
        bookSubscription = Flux.merge(
                        bookStream.updates(),
                        Flux.interval(Duration.ofSeconds(1)).map(t -> TIMER_TICK))
                .onBackpressureLatest()
                .publishOn(strategyThread, 1)
                .subscribe(this::onSignal,
                        e -> log.error("Strat3 subscription died", e));
    }

    @PreDestroy
    public void stop() {
        bookSubscription.dispose();
        strategyThread.dispose();
    }

    // ─── Strat ───────────────────────────────────────────────────────────────

    private synchronized void onSignal(String ticker) {
        Market market = marketTracker.current();
        if (market == null) {
            return;
        }
        if (currentMarket == null || !market.getTicker().equals(currentMarket.getTicker())) {
            onNewMarket(market);
        }
        if (!ticker.equals(TIMER_TICK) && !ticker.equals(currentMarket.getTicker())) {
            return;
        }
        KalshiOrderBook book = bookStream.getBook(currentMarket.getTicker());
        if (book == null) {
            return;
        }
        double minutesLeft = PriceUtils.secondsUntil(currentMarket.getClose_time()) / 60.0;
        if (position != null) {
            tryExit(book, minutesLeft);
        } else if (!doneForMarket) {
            tryEnter(book, minutesLeft);
        }
    }

    /** The tracker rolled to the next market: anything still held settles on its own. */
    private void onNewMarket(Market market) {
        if (position != null) {
            log.info("Strat3 — {} x{} {} never hit its target, held to settlement",
                    position.ticker, position.remaining, position.side);
            position = null;
        }
        currentMarket = market;
        doneForMarket = false;
        log.info("Strat3 — now trading {} (closes {})", market.getTicker(), market.getClose_time());
    }

    private void tryEnter(KalshiOrderBook book, double minutesLeft) {
        if (minutesLeft > entryWindowStartMinutesLeft || minutesLeft < entryWindowEndMinutesLeft) {
            return;
        }
        BigDecimal yesAsk = book.bestYesAsk();
        BigDecimal noAsk = book.bestNoAsk();
        if (yesAsk != null && yesAsk.compareTo(buyThreshold) <= 0) {
            log.info("Strat3 — YES ask {} <= {} with {} min left | {}", yesAsk, buyThreshold,
                    String.format("%.2f", minutesLeft), book);
            enter("yes", yesAsk, minutesLeft);
        } else if (noAsk != null && noAsk.compareTo(buyThreshold) <= 0) {
            log.info("Strat3 — NO ask {} <= {} with {} min left | {}", noAsk, buyThreshold,
                    String.format("%.2f", minutesLeft), book);
            enter("no", noAsk, minutesLeft);
        }
    }

    /** Buys immediate-or-cancel at the current ask. Zero fill => try again on the next signal. */
    private void enter(String side, BigDecimal ask, double minutesLeft) {
        int count = (int) Math.floor(dollarsToSpend / ask.doubleValue());
        if (count < 1) {
            log.warn("Strat3 — dollarsToSpend {} too small for ask {}", dollarsToSpend, ask);
            doneForMarket = true;
            return;
        }
        String ticker = currentMarket.getTicker();
        CreateOrderV2Response buy;
        try {
            buy = orderExecutor.submit(ticker, side, "buy", count, ask, OrderExecutor.IMMEDIATE_OR_CANCEL);
        } catch (Exception e) {
            // Unknown whether it reached the exchange — don't risk a double entry.
            log.error("Strat3 — BUY {} {} x{} @ {} failed, skipping this market", side, ticker, count, ask, e);
            doneForMarket = true;
            return;
        }
        int filled = filledCount(buy);
        if (filled == 0) {
            log.info("Strat3 — BUY {} {} x{} @ {} got no fill, will retry", side, ticker, count, ask);
            return;
        }
        doneForMarket = true;
        position = new Position(ticker, side, ask, minutesLeft, filled);
        log.info("Strat3 — BOUGHT {} {} | filled {}/{} @ limit {} | orderId {} | target +{} (-{}/min, floor +{}), force exit at {} min left",
                side, ticker, filled, count, ask, buy.getOrderId(),
                requiredProfit(minutesLeft), takeProfitDecayPerMinute, minTakeProfit, forceExitMinutesLeft);
    }

    /**
     * Before forceExitMinutesLeft: sell at the bid once (bid - entry) covers the time-decayed target.
     * At/after forceExitMinutesLeft: dump everything into whatever bids exist, profit or loss.
     */
    private void tryExit(KalshiOrderBook book, double minutesLeft) {
        BigDecimal bid = book.bestBid(position.side);
        if (bid == null) {
            if (minutesLeft <= forceExitMinutesLeft && !position.warnedNoBids) {
                position.warnedNoBids = true;
                log.warn("Strat3 — force exit wanted but no {} bids on {}, waiting for one",
                        position.side, position.ticker);
            }
            return;
        }
        if (recentlyUnfilledAt(bid)) {
            return;
        }
        BigDecimal profit = bid.subtract(position.entryPrice);
        BigDecimal limit;
        if (minutesLeft <= forceExitMinutesLeft) {
            // Limit at the lowest bid sweeps every level (fills happen at each bid's own price),
            // so this sells as much as the book can absorb right now. Markets can quote below
            // a cent near 0/1, so a fixed floor like 0.01 could sit above every bid.
            limit = book.lowestBid(position.side);
            log.warn("Strat3 — FORCE EXIT {} {} x{} with {} min left | bids {} down to {} (entry {}, {} each at best)",
                    position.side, position.ticker, position.remaining, String.format("%.2f", minutesLeft),
                    bid, limit, position.entryPrice, profit);
        } else {
            BigDecimal required = requiredProfit(minutesLeft);
            if (profit.compareTo(required) < 0) {
                return;
            }
            limit = bid;
            log.info("Strat3 — take profit {} {} | bid {} - entry {} = +{} >= required +{} with {} min left",
                    position.side, position.ticker, bid, position.entryPrice, profit, required,
                    String.format("%.2f", minutesLeft));
        }
        CreateOrderV2Response sell;
        try {
            sell = orderExecutor.submit(position.ticker, position.side, "sell", position.remaining, limit,
                    OrderExecutor.IMMEDIATE_OR_CANCEL);
        } catch (Exception e) {
            // Sells are reduce-only, so retrying on the next signal can't over-sell.
            log.error("Strat3 — SELL {} {} x{} @ {} failed, will retry",
                    position.side, position.ticker, position.remaining, limit, e);
            return;
        }
        int filled = filledCount(sell);
        if (filled == 0) {
            // The bid was gone by the time the order arrived. Don't hammer the exchange:
            // retry when the best bid changes or after the backoff.
            position.unfilledAtBid = bid;
            position.unfilledAtMillis = System.currentTimeMillis();
            log.info("Strat3 — SELL {} {} x{} @ {} got no fill, retrying when the bid changes or in {}s",
                    position.side, position.ticker, position.remaining, limit, EXIT_RETRY_BACKOFF_MS / 1000);
            return;
        }
        position.unfilledAtBid = null;
        position.remaining -= filled;
        log.info("Strat3 — SOLD {} {} x{} | avg price {} (entry {}) | {} left",
                position.side, position.ticker, filled,
                sell == null ? null : sell.getAverageFillPrice(), position.entryPrice, position.remaining);
        if (position.remaining <= 0) {
            position = null;
        }
    }

    /** True if the last sell attempt at this same best bid filled nothing less than the backoff ago. */
    private boolean recentlyUnfilledAt(BigDecimal bid) {
        return position.unfilledAtBid != null
                && position.unfilledAtBid.compareTo(bid) == 0
                && System.currentTimeMillis() - position.unfilledAtMillis < EXIT_RETRY_BACKOFF_MS;
    }

    /**
     * Profit per contract we'll accept: takeProfit at entry, minus takeProfitDecayPerMinute for
     * every minute held, never below minTakeProfit. Rounded up to the next cent.
     */
    private BigDecimal requiredProfit(double minutesLeft) {
        double minutesHeld = Math.max(0, position.entryMinutesLeft - minutesLeft);
        BigDecimal decayed = takeProfit.subtract(takeProfitDecayPerMinute.multiply(BigDecimal.valueOf(minutesHeld)));
        return decayed.max(minTakeProfit).setScale(2, RoundingMode.CEILING);
    }

    private static int filledCount(CreateOrderV2Response response) {
        return response == null || response.getFillCount() == null
                ? 0 : (int) Math.floor(Double.parseDouble(response.getFillCount()));
    }
}
