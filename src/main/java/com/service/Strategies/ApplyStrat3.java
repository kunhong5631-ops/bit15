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
 * (e.g. YES 0.30 / NO 0.70, or YES 0.70 / NO 0.30), buy that cheap side. Buys are limited at
 * buyThreshold, so they take every offer up to it; after a partial fill the rest is bought on
 * later updates (same side, still <= buyThreshold) until dollarsToSpend / buyThreshold contracts
 * are held, the entry window ends, or selling starts. The entry price is the average fill.
 *
 * Exit: sell as soon as the bid for our side is at least entry + the required profit. The
 * required profit starts at takeProfit and drops by takeProfitDecayPerMinute for every minute
 * held, never below minTakeProfit. Once only forceExitMinutesLeft remain, whatever is still
 * held is sold immediately into the existing bids, at a profit or a loss.
 *
 * Prices come from the live WebSocket order book (KalshiOrderBookStream), not REST polling.
 * At most one position per market.
 */
@Slf4j
@Service
@Profile("fifteen-min")
@ConditionalOnProperty(name = "strat3.enabled", havingValue = "true")
@RequiredArgsConstructor
public class ApplyStrat3 {
    /** Emitted every second so the shrinking profit target is re-checked even when the book is quiet. */
    private static final String TIMER_TICK = "";
    /** After a buy/sell fills nothing, wait this long before retrying unless the price changes. */
    private static final long RETRY_BACKOFF_MS = 5_000;
    /** ...and never retry sooner than this, even at a new price (Kalshi rate-limits order posts). */
    private static final long MIN_RETRY_MS = 1_000;

    private final FifteenMinMarketTracker marketTracker;
    private final OrderExecutor orderExecutor;
    private final KalshiOrderBookStream bookStream;
    private final TradeLedger ledger;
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
    /** Ask at the last buy attempt that filled nothing, and when — used to back off retries. */
    private BigDecimal unfilledBuyAtAsk;
    private long unfilledBuyAtMillis;
    private Scheduler strategyThread;
    private Disposable bookSubscription;

    private static final class Position {
        final String ticker;
        final String side;
        final double entryMinutesLeft;
        /** Contracts we want in total (budget / buyThreshold). */
        final int targetContracts;
        /** Contracts bought so far, their total cost, and the resulting average entry price. */
        int bought;
        BigDecimal cost = BigDecimal.ZERO;
        BigDecimal entryPrice;
        /** Contracts still held. */
        int remaining;
        /** No more top-up buys: target reached, selling started, window over, or a buy errored. */
        boolean buyingDone;
        /** Best bid at the last sell attempt that filled nothing, and when — used to back off retries. */
        BigDecimal unfilledAtBid;
        long unfilledAtMillis;
        boolean warnedNoBids;
        /** Take profit triggered: sell whatever is left at the bid on every signal until flat. */
        boolean takingProfit;

        Position(String ticker, String side, double entryMinutesLeft, int targetContracts) {
            this.ticker = ticker;
            this.side = side;
            this.entryMinutesLeft = entryMinutesLeft;
            this.targetContracts = targetContracts;
        }

        void addFill(int contracts, BigDecimal price) {
            bought += contracts;
            remaining += contracts;
            cost = cost.add(price.multiply(BigDecimal.valueOf(contracts)));
            entryPrice = cost.divide(BigDecimal.valueOf(bought), 4, RoundingMode.HALF_UP);
            buyingDone = buyingDone || bought >= targetContracts;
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
        onSignalForBook(book, PriceUtils.secondsUntil(currentMarket.getClose_time()) / 60.0);
    }

    private void onSignalForBook(KalshiOrderBook book, double minutesLeft) {
        if (position != null) {
            tryTopUp(book, minutesLeft);
            if (position != null) {
                tryExit(book, minutesLeft);
            }
        } else if (!doneForMarket) {
            tryEnter(book, minutesLeft);
        }
    }

    /** The tracker rolled to the next market: anything still held settles on its own. */
    private void onNewMarket(Market market) {
        if (position != null) {
            log.info("Strat3 — {} x{} {} never hit its target, held to settlement",
                    position.ticker, position.remaining, position.side);
            ledger.holdToSettlement("Strat3", position.ticker, position.side, position.remaining,
                    position.entryPrice, currentMarket.getClose_time());
            position = null;
        }
        currentMarket = market;
        doneForMarket = false;
        unfilledBuyAtAsk = null;
        log.info("Strat3 — now trading {} (closes {})", market.getTicker(), market.getClose_time());
    }

    private boolean inEntryWindow(double minutesLeft) {
        return minutesLeft <= entryWindowStartMinutesLeft && minutesLeft >= entryWindowEndMinutesLeft;
    }

    private void tryEnter(KalshiOrderBook book, double minutesLeft) {
        if (!inEntryWindow(minutesLeft)) {
            return;
        }
        BigDecimal yesAsk = book.bestYesAsk();
        BigDecimal noAsk = book.bestNoAsk();
        if (yesAsk != null && yesAsk.compareTo(buyThreshold) <= 0) {
            buy("yes", yesAsk, book, minutesLeft);
        } else if (noAsk != null && noAsk.compareTo(buyThreshold) <= 0) {
            buy("no", noAsk, book, minutesLeft);
        }
    }

    /**
     * After a partial fill, keep buying the same side while it's still at or below buyThreshold,
     * until the target size is reached, the entry window ends, or we start selling.
     */
    private void tryTopUp(KalshiOrderBook book, double minutesLeft) {
        if (position.buyingDone) {
            return;
        }
        if (!inEntryWindow(minutesLeft)) {
            position.buyingDone = true;
            log.info("Strat3 — entry window over, holding {}/{} {} @ avg {}",
                    position.bought, position.targetContracts, position.side, position.entryPrice);
            return;
        }
        BigDecimal ask = book.bestAsk(position.side);
        if (ask != null && ask.compareTo(buyThreshold) <= 0) {
            buy(position.side, ask, book, minutesLeft);
        }
    }

    /**
     * Immediate-or-cancel buy limited at buyThreshold, not the current ask: it takes every contract
     * offered at any price up to the threshold (filling at each offer's own price), so a thin
     * best level doesn't cap the fill — and it can never pay more than the strategy allows.
     * Zero fill => retry when the ask changes or after the backoff.
     */
    private void buy(String side, BigDecimal ask, KalshiOrderBook book, double minutesLeft) {
        if (recentlyUnfilledBuyAt(ask)) {
            return;
        }
        int target = (int) Math.floor(dollarsToSpend / buyThreshold.doubleValue());
        int count = position == null ? target : position.targetContracts - position.bought;
        if (count < 1) {
            log.warn("Strat3 — dollarsToSpend {} too small for buyThreshold {}", dollarsToSpend, buyThreshold);
            doneForMarket = true;
            return;
        }
        String ticker = currentMarket.getTicker();
        log.info("Strat3 — {} ask {} <= {} with {} min left, buying up to {} | {}", side.toUpperCase(), ask,
                buyThreshold, String.format("%.2f", minutesLeft), count, book);
        CreateOrderV2Response response;
        try {
            response = orderExecutor.submit(ticker, side, "buy", count, buyThreshold, OrderExecutor.IMMEDIATE_OR_CANCEL);
        } catch (Exception e) {
            // Unknown whether it reached the exchange — don't risk buying twice.
            log.error("Strat3 — BUY {} {} x{} @ <= {} failed, no more buying this market", side, ticker, count, buyThreshold, e);
            doneForMarket = true;
            if (position != null) {
                position.buyingDone = true;
            }
            return;
        }
        int filled = filledCount(response);
        if (filled == 0) {
            unfilledBuyAtAsk = ask;
            unfilledBuyAtMillis = System.currentTimeMillis();
            log.info("Strat3 — BUY {} {} x{} @ <= {} got no fill, retrying when the ask changes or in {}s",
                    side, ticker, count, buyThreshold, RETRY_BACKOFF_MS / 1000);
            return;
        }
        unfilledBuyAtAsk = null;
        BigDecimal fillPrice = OrderExecutor.fillPrice(side, response);
        if (fillPrice == null) {
            fillPrice = buyThreshold; // worst case; never understates our cost
        }
        if (position == null) {
            doneForMarket = true;
            position = new Position(ticker, side, minutesLeft, target);
        }
        position.addFill(filled, fillPrice);
        ledger.buy("Strat3", ticker, side, filled, fillPrice, TradeLedger.fee(response, filled), "");
        log.info("Strat3 — BOUGHT {} {} | +{} @ {} | holding {}/{} @ avg {} | orderId {} | target +{} (-{}/min, floor +{}), force exit at {} min left",
                side, ticker, filled, fillPrice, position.bought, position.targetContracts, position.entryPrice,
                response.getOrderId(), requiredProfit(minutesLeft), takeProfitDecayPerMinute, minTakeProfit,
                forceExitMinutesLeft);
    }

    /** True if the last buy at this same ask filled nothing less than the backoff ago. */
    private boolean recentlyUnfilledBuyAt(BigDecimal ask) {
        if (unfilledBuyAtAsk == null) {
            return false;
        }
        long since = System.currentTimeMillis() - unfilledBuyAtMillis;
        return since < MIN_RETRY_MS || (unfilledBuyAtAsk.compareTo(ask) == 0 && since < RETRY_BACKOFF_MS);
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
        String note;
        if (minutesLeft <= forceExitMinutesLeft) {
            note = "force exit";
            // Limit at the lowest bid sweeps every level (fills happen at each bid's own price),
            // so this sells as much as the book can absorb right now. Markets can quote below
            // a cent near 0/1, so a fixed floor like 0.01 could sit above every bid.
            limit = book.lowestBid(position.side);
            log.warn("Strat3 — FORCE EXIT {} {} x{} with {} min left | bids {} down to {} (entry {}, {} each at best)",
                    position.side, position.ticker, position.remaining, String.format("%.2f", minutesLeft),
                    bid, limit, position.entryPrice, profit);
        } else if (position.takingProfit) {
            // Take profit already started: sell the leftover now instead of waiting for the target again
            limit = bid;
            note = "take profit leftover";
            log.info("Strat3 — selling leftover {} {} x{} at bid {} (entry {})",
                    position.side, position.ticker, position.remaining, bid, position.entryPrice);
        } else {
            BigDecimal required = requiredProfit(minutesLeft);
            if (profit.compareTo(required) < 0) {
                return;
            }
            // Limit at the entry price sweeps every bid level down to break-even in one order,
            // so a thin best bid doesn't leave contracts behind
            limit = position.entryPrice.min(bid);
            position.takingProfit = true;
            note = "take profit";
            log.info("Strat3 — take profit {} {} | bid {} - entry {} = +{} >= required +{} with {} min left | selling down to {}",
                    position.side, position.ticker, bid, position.entryPrice, profit, required,
                    String.format("%.2f", minutesLeft), limit);
        }
        position.buyingDone = true; // once we start selling, stop topping up
        CreateOrderV2Response sell;
        try {
            sell = orderExecutor.submit(position.ticker, position.side, "sell", position.remaining, limit,
                    OrderExecutor.IMMEDIATE_OR_CANCEL);
        } catch (Exception e) {
            // Sells are reduce-only, so retrying can't over-sell. Back off like a no-fill so a
            // rate limit (429) isn't answered with another order on the very next book update.
            position.unfilledAtBid = bid;
            position.unfilledAtMillis = System.currentTimeMillis();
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
                    position.side, position.ticker, position.remaining, limit, RETRY_BACKOFF_MS / 1000);
            return;
        }
        position.unfilledAtBid = null;
        position.remaining -= filled;
        BigDecimal sellPrice = OrderExecutor.fillPrice(position.side, sell);
        log.info("Strat3 — SOLD {} {} x{} | avg price {} (entry {}) | {} left",
                position.side, position.ticker, filled, sellPrice, position.entryPrice, position.remaining);
        ledger.sell("Strat3", position.ticker, position.side, filled, sellPrice == null ? limit : sellPrice,
                position.entryPrice, TradeLedger.fee(sell, filled),
                note);
        if (position.remaining <= 0) {
            position = null;
        }
    }

    /** True if the last sell attempt at this same best bid filled nothing less than the backoff ago. */
    private boolean recentlyUnfilledAt(BigDecimal bid) {
        if (position.unfilledAtBid == null) {
            return false;
        }
        long since = System.currentTimeMillis() - position.unfilledAtMillis;
        // A flickering bid (0.42 -> 0.43 -> 0.42) counts as a change, so also wait MIN_RETRY_MS whatever the price
        return since < MIN_RETRY_MS
                || (position.unfilledAtBid.compareTo(bid) == 0 && since < RETRY_BACKOFF_MS);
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
