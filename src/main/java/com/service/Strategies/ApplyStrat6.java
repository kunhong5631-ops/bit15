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
import java.math.RoundingMode;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;

/**
 * "Favorite maker" on the BTC 15-minute markets: buy the favorite as a maker when it already has
 * an edge, and sell it as a maker for a small profit.
 *
 * Why: on Kalshi, makers lose far less than takers; favorites (~70c and up) are slightly
 * underpriced while longshots are overpriced (the favorite-longshot bias, steepest in crypto);
 * and traders overbet YES. So this only buys the favorite side, only with post-only orders
 * (no taker fee, earns the spread instead of paying it), and asks YES for extra edge.
 *
 * Entry: between entryStartSecondsLeft and entryStopSecondsLeft before close, for the side whose
 * ask is within [minPrice, maxPrice] and whose spread is at most maxSpread, join its best bid
 * (or, with improveBid, quote one tick above it, never at or through the ask). Only if fair value P(side) from BRTI vs the strike
 * (as in Strat5), minus that price and the maker fee, is at least minEdge (+ yesExtraEdge for YES),
 * rest a post-only buy there. Our bid fills when BTC moves toward the strike, so don't quote (and cancel a
 * resting buy) while BTC is already moving against the side, or short-term vol spikes above the vol fair
 * value is priced with. Cancel it if the edge goes away, after entryTimeoutSeconds, or once
 * entries stop; if nothing filled, re-quote after requoteCooldownSeconds.
 *
 * Exit: rest a post-only sell at entry + takeProfit. If fair value falls to entry - stopLoss,
 * cancel it and sell at the bid as a taker. With exitBySecondsLeft to go: holdToSettlement=true
 * leaves the sell resting and holds the rest to expiry (a favorite is worth more than its price);
 * false sells it at the bid instead.
 *
 * One position per market. dryRun=true (default) simulates fills from the book: our bid fills
 * once the ask trades down to it, our sell once the bid reaches it.
 */
@Slf4j
@Service
@Profile("fifteen-min")
@ConditionalOnProperty(name = "strat6.enabled", havingValue = "true")
@RequiredArgsConstructor
public class ApplyStrat6 {
    private static final String TIMER_TICK = "";
    /** Fastest order-status check, used when the book suggests one of our orders just traded. */
    private static final long ORDER_POLL_MS = 1_000;
    /** Wait before re-quoting after insufficient_balance; the balance rarely comes back within seconds. */
    private static final long BALANCE_BACKOFF_MS = 60_000;
    /** Longest wait between failed taker exits (doubles from ORDER_POLL_MS on each error). */
    private static final long MAX_TAKER_BACKOFF_MS = 8_000;
    private static final BigDecimal CENT = new BigDecimal("0.01");
    private static final BigDecimal MILLI = new BigDecimal("0.001");

    private final FifteenMinMarketTracker marketTracker;
    private final KalshiOrderBookStream bookStream;
    private final BrtiIndexStream brti;
    private final OrderExecutor orderExecutor;
    private final KalshiService kalshiService;
    private final TradeLedger ledger;
    // ─── Config ───────────────────────────────────────────────────────────────
    @Value("${strat6.dryRun}")
    private boolean dryRun;
    @Value("${strat6.entryStartSecondsLeft}")
    private long entryStartSecondsLeft;
    @Value("${strat6.entryStopSecondsLeft}")
    private long entryStopSecondsLeft;
    @Value("${strat6.minPrice}")
    private double minPrice;
    @Value("${strat6.maxPrice}")
    private double maxPrice;
    @Value("${strat6.maxSpread}")
    private double maxSpread;
    @Value("${strat6.improveBid}")
    private boolean improveBid;
    @Value("${strat6.minEdge}")
    private double minEdge;
    @Value("${strat6.yesExtraEdge}")
    private double yesExtraEdge;
    @Value("${strat6.makerFeeRate}")
    private double makerFeeRate;
    @Value("${strat6.entryTimeoutSeconds}")
    private long entryTimeoutSeconds;
    @Value("${strat6.requoteCooldownSeconds}")
    private long requoteCooldownSeconds;
    @Value("${strat6.cancelEdgeBuffer}")
    private double cancelEdgeBuffer;
    @Value("${strat6.idleOrderPollMs}")
    private long idleOrderPollMs;
    @Value("${strat6.takeProfit}")
    private double takeProfit;
    @Value("${strat6.stopLoss}")
    private double stopLoss;
    @Value("${strat6.stopPrice}")
    private double stopPrice;
    @Value("${strat6.skipMarketsAfterStop}")
    private int skipMarketsAfterStop;
    @Value("${strat6.stopSlippage}")
    private double stopSlippage;
    @Value("${strat6.exitBySecondsLeft}")
    private long exitBySecondsLeft;
    @Value("${strat6.holdToSettlement}")
    private boolean holdToSettlement;
    @Value("${strat6.volWindowSeconds}")
    private long volWindowSeconds;
    @Value("${strat6.minVolReturns}")
    private int minVolReturns;
    @Value("${strat6.volMultiplier}")
    private double volMultiplier;
    @Value("${strat6.momentumWindowSeconds}")
    private long momentumWindowSeconds;
    @Value("${strat6.maxAdverseMoveSigmas}")
    private double maxAdverseMoveSigmas;
    @Value("${strat6.shortVolWindowSeconds}")
    private long shortVolWindowSeconds;
    @Value("${strat6.minShortVolReturns}")
    private int minShortVolReturns;
    @Value("${strat6.maxVolRatio}")
    private double maxVolRatio;
    @Value("${strat6.dollarsPerTrade}")
    private double dollarsPerTrade;
    /** "fixed" = dollarsPerTrade per trade; "kelly" = fractional Kelly on walletMoney (see contractsFor). */
    @Value("${strat6.sizing}")
    private String sizing;
    @Value("${strat6.walletStart}")
    private double walletStart;
    @Value("${strat6.walletSince}")
    private String walletSince;
    @Value("${strat6.kellyFraction}")
    private double kellyFraction;
    @Value("${strat6.kellyMinTrades}")
    private int kellyMinTrades;
    @Value("${strat6.kellyLookbackTrades}")
    private int kellyLookbackTrades;
    @Value("${strat6.maxWalletFractionPerTrade}")
    private double maxWalletFractionPerTrade;
    @Value("${strat6.kellyProbeContracts}")
    private int kellyProbeContracts;
    private String lastSizingLog;
    // ─── State (guarded by "this") ────────────────────────────────────────────
    private Market market;
    private String ticker;
    private OffsetDateTime closeTime;
    /** A position was opened this market — no more entries. */
    private boolean doneThisMarket;
    /** Markets still to sit out after a losing trade (a stop is followed by another one more often than not). */
    private int marketsToSkip;
    private long cooldownUntilMillis;
    /** Resting maker buy, or null. */
    private Entry entry;
    /** Contracts held and being exited, or null. */
    private Position position;
    /** Last reason a quote was blocked by the BRTI filters, so each new reason is logged once. */
    private String lastBlockReason;
    private Scheduler strategyThread;
    private Disposable subscription;

    private static final class Entry {
        final String ticker;
        final String side;
        final BigDecimal price;
        final int count;
        final long placedAtMillis;
        /** Live only: the resting order, and how many of its fills / fees are already booked. */
        String orderId;
        int filled;
        BigDecimal feesBooked = BigDecimal.ZERO;
        long lastPollMillis;
        /** Why it's being canceled, once decided; kept until Kalshi confirms the order is done. */
        String cancelWhy;
        long lastCancelMillis;
        boolean cancelUnconfirmedLogged;

        Entry(String ticker, String side, BigDecimal price, int count) {
            this.ticker = ticker;
            this.side = side;
            this.price = price;
            this.count = count;
            this.placedAtMillis = System.currentTimeMillis();
            this.lastPollMillis = placedAtMillis;
        }
    }

    private static final class Position {
        final String ticker;
        final String side;
        final BigDecimal entryPrice;
        final BigDecimal target;
        int remaining;
        /** Live only: the resting maker sell, or null, and how many of its fills / fees are booked. */
        String exitOrderId;
        long exitPlacedMillis;
        int makerSold;
        BigDecimal makerFeesBooked = BigDecimal.ZERO;
        long lastPollMillis;
        long lastExitAttemptMillis;
        /** Taker exits are throttled so a failing stop can't flood the rate limit. */
        long nextTakerAttemptMillis;
        /** Stop: the maker exit must be confirmed gone before selling the rest, or both could sell. */
        long lastExitCancelMillis;
        boolean exitCancelUnconfirmedLogged;
        int takerErrors;
        boolean holdLogged;
        double realizedPnl;

        Position(String ticker, String side, BigDecimal entryPrice, int contracts, BigDecimal target) {
            this.ticker = ticker;
            this.side = side;
            this.entryPrice = entryPrice;
            this.remaining = contracts;
            this.target = target;
        }
    }

    @PostConstruct
    public void start() {
        log.info("ApplyStrat6 (favorite maker) {} | favorite ask {}-{} | edge >= {} (+{} for YES) after {} maker fee | "
                        + "entries {}s -> {}s before close | exit +{} as maker, stop {} | {} | {} | wallet ${} since {}",
                dryRun ? "DRY RUN — no orders" : "LIVE", minPrice, maxPrice, minEdge, yesExtraEdge, makerFeeRate,
                entryStartSecondsLeft, entryStopSecondsLeft, takeProfit,
                stopPrice > 0 ? "when the bid falls to " + stopPrice : "at fair <= entry - " + stopLoss,
                holdToSettlement ? "else hold to settlement" : "else sell " + exitBySecondsLeft + "s before close",
                "kelly".equalsIgnoreCase(sizing)
                        ? String.format("sizing %.2f Kelly after %d trades (else $%s/trade), max %.0f%% of wallet per trade",
                        kellyFraction, kellyMinTrades, dollarsPerTrade, 100 * maxWalletFractionPerTrade)
                        : "$" + dollarsPerTrade + "/trade",
                String.format("%.2f", walletMoney()), walletSince);
        strategyThread = Schedulers.newBoundedElastic(1, Integer.MAX_VALUE, "strat6");
        subscription = Flux.merge(
                        bookStream.updates(),
                        brti.updates().map(t -> TIMER_TICK),
                        Flux.interval(Duration.ofSeconds(1)).map(t -> TIMER_TICK))
                .onBackpressureLatest()
                .publishOn(strategyThread, 1)
                .subscribe(s -> evaluate(), e -> log.error("Strat6 subscription died", e));
    }

    @PreDestroy
    public void stop() {
        subscription.dispose();
        strategyThread.dispose();
    }

    // ─── Signals ──────────────────────────────────────────────────────────────

    synchronized void evaluate() {
        Market current = marketTracker.current();
        if (current == null || current.getFloor_strike() == null) {
            return;
        }
        if (!current.getTicker().equals(ticker)) {
            onNewMarket(current);
        }
        KalshiOrderBook book = bookStream.getBook(ticker);
        if (book == null) {
            return;
        }
        long secondsLeft = (closeTime.toInstant().toEpochMilli() - System.currentTimeMillis()) / 1000;
        if (entry != null) {
            manageEntry(book, secondsLeft);
            return;
        }
        if (position != null) {
            manageExit(book, secondsLeft);
            return;
        }
        if (doneThisMarket || secondsLeft > entryStartSecondsLeft || secondsLeft < entryStopSecondsLeft
                || System.currentTimeMillis() < cooldownUntilMillis) {
            return;
        }
        Double fairYes = fairProbYes(secondsLeft);
        if (fairYes == null) {
            return;
        }
        if (!tryQuote(book, "yes", fairYes)) {
            tryQuote(book, "no", 1 - fairYes);
        }
    }

    /** P(YES) from BRTI vs strike with the remaining time, or null without enough history. */
    private Double fairProbYes(long secondsLeft) {
        BrtiIndexStream.Tick spot = brti.latest();
        Double sigmaLog = brti.sigmaLogPerSecond(volWindowSeconds, minVolReturns);
        if (spot == null || sigmaLog == null) {
            return null;
        }
        double sigma = spot.value() * sigmaLog * volMultiplier;
        return TwapSettlementModel.probYesBeforeFinalMinute(spot.value(), market.getFloor_strike(), sigma,
                secondsLeft - TwapSettlementModel.WINDOW_TICKS);
    }

    private double fairProb(String side, long secondsLeft) {
        Double fairYes = fairProbYes(secondsLeft);
        return fairYes == null ? Double.NaN : side.equals("yes") ? fairYes : 1 - fairYes;
    }

    /** Edge of buying at `price` as a maker: fair value - price - maker fee. */
    private double edge(double fair, BigDecimal price) {
        return fair - price.doubleValue() - TwapSettlementModel.takerFee(price.doubleValue(), makerFeeRate);
    }

    private double requiredEdge(String side) {
        // Traders overbet YES, so YES favorites need more edge than NO favorites
        return minEdge + (side.equals("yes") ? yesExtraEdge : 0);
    }

    /**
     * Why a maker buy on `side` shouldn't rest right now, or null if it's fine. Our bid fills when BTC
     * moves toward the strike, so skip (and cancel) while it's already doing that faster than usual, or
     * while short-term volatility is well above the volatility fair value is priced with.
     */
    private String brtiBlockReason(String side) {
        Double sigmaLong = brti.sigmaLogPerSecond(volWindowSeconds, minVolReturns);
        if (sigmaLong == null || sigmaLong == 0) {
            return null;
        }
        Double sigmaShort = brti.sigmaLogPerSecond(shortVolWindowSeconds, minShortVolReturns);
        if (sigmaShort != null && sigmaShort / sigmaLong > maxVolRatio) {
            return String.format("%ds vol %.1fx the %ds vol", shortVolWindowSeconds, sigmaShort / sigmaLong, volWindowSeconds);
        }
        List<BrtiIndexStream.Tick> recent = brti.recentTicks(momentumWindowSeconds);
        if (recent.size() < 2) {
            return null;
        }
        BrtiIndexStream.Tick first = recent.get(0);
        BrtiIndexStream.Tick last = recent.get(recent.size() - 1);
        double seconds = (last.timeMs() - first.timeMs()) / 1000.0;
        if (seconds <= 0) {
            return null;
        }
        // YES loses as BTC falls, NO as it rises; measure the move in sigmas over the time it took
        double move = Math.log(last.value() / first.value()) * (side.equals("yes") ? -1 : 1);
        double sigmas = move / (sigmaLong * Math.sqrt(seconds));
        if (sigmas > maxAdverseMoveSigmas) {
            return String.format("BTC moved %.1f sigma against %s in %.0fs", sigmas, side.toUpperCase(), seconds);
        }
        return null;
    }

    // ─── Entry ────────────────────────────────────────────────────────────────

    /** Quotes a maker buy on `side` if it's the favorite and has the edge; true if an order went out. */
    private boolean tryQuote(KalshiOrderBook book, String side, double fair) {
        BigDecimal bid = book.bestBid(side);
        BigDecimal ask = book.bestAsk(side);
        if (bid == null || ask == null || ask.subtract(bid).doubleValue() > maxSpread
                || ask.doubleValue() < minPrice || ask.doubleValue() > maxPrice) {
            return false;
        }
        // Join the best bid, or (improveBid) one tick above it but never at the ask (post-only would be
        // rejected). Joining leaves others ahead in the queue to absorb a seller who knows the price is falling.
        BigDecimal tick = tick(bid, ask);
        BigDecimal price = improveBid ? bid.add(tick).min(ask.subtract(tick)).max(bid) : bid;
        double edge = edge(fair, price);
        if (edge < requiredEdge(side)) {
            log.debug("Strat6 — {} favorite {}/{} but edge {} < {} (fair {})", side, bid, ask,
                    String.format("%.3f", edge), requiredEdge(side), String.format("%.3f", fair));
            return false;
        }
        String blocked = brtiBlockReason(side);
        if (blocked != null) {
            // Compare without the numbers, which change every tick: log once per kind of block
            String kind = side + ": " + blocked.replaceAll("[0-9.]+", "#");
            if (!kind.equals(lastBlockReason)) {
                log.info("Strat6 — {} has edge {} but not quoting: {}", side.toUpperCase(), String.format("%.3f", edge), blocked);
            }
            lastBlockReason = kind;
            return false;
        }
        lastBlockReason = null;
        int count = contractsFor(price);
        if (count < 1) {
            return false;
        }
        log.info("Strat6 — EDGE {} | fair {} vs bid {}/ask {} | quoting buy x{} @ {} (edge {})", side.toUpperCase(),
                String.format("%.3f", fair), bid, ask, count, price, String.format("%.3f", edge));
        Entry e = new Entry(ticker, side, price, count);
        if (!dryRun) {
            try {
                CreateOrderV2Response response = orderExecutor.submitMaker(ticker, side, "buy", count, price);
                e.orderId = response == null ? null : response.getOrderId();
            } catch (Exception ex) {
                // e.g. post-only rejected because the ask moved onto our price
                long backoffMs = String.valueOf(ex.getMessage()).contains("insufficient_balance")
                        ? BALANCE_BACKOFF_MS : requoteCooldownSeconds * 1000;
                log.warn("Strat6 — maker buy not placed ({}), re-quoting in {}s", ex.getMessage(), backoffMs / 1000);
                cooldownUntilMillis = System.currentTimeMillis() + backoffMs;
                return true;
            }
            if (e.orderId == null) {
                log.warn("Strat6 — maker buy returned no order id, re-quoting in {}s", requoteCooldownSeconds);
                cooldownUntilMillis = System.currentTimeMillis() + requoteCooldownSeconds * 1000;
                return true;
            }
        }
        entry = e;
        return true;
    }

    /**
     * The book's price step: 0.1c where Kalshi quotes sub-cent prices (above 90c / below 10c), else 1c.
     * Read off the book, since stepping a whole cent there and rounding to cents bids below the best bid.
     */
    private static BigDecimal tick(BigDecimal bid, BigDecimal ask) {
        return subCent(bid) || subCent(ask) ? MILLI : CENT;
    }

    private static boolean subCent(BigDecimal price) {
        return price.stripTrailingZeros().scale() > 2;
    }

    private void manageEntry(KalshiOrderBook book, long secondsLeft) {
        boolean resting = true;
        if (dryRun) {
            BigDecimal ask = book.bestAsk(entry.side);
            if (ask != null && ask.compareTo(entry.price) <= 0) {
                bookEntryFill(entry.count - entry.filled, BigDecimal.ZERO);
            }
        } else if (pollDue(entry.lastPollMillis, entryMayHaveFilled(book))) {
            entry.lastPollMillis = System.currentTimeMillis();
            String status = syncEntry();
            resting = status == null || "resting".equals(status);
        }
        if (entry.filled >= entry.count || !resting) {
            finishEntry("filled " + entry.filled + "/" + entry.count);
            return;
        }
        if (entry.cancelWhy == null) {
            double edge = edge(fairProb(entry.side, secondsLeft), entry.price);
            if (secondsLeft < entryStopSecondsLeft) {
                entry.cancelWhy = "entry window over";
            } else if (System.currentTimeMillis() - entry.placedAtMillis >= entryTimeoutSeconds * 1000) {
                entry.cancelWhy = "not filled in " + entryTimeoutSeconds + "s";
            } else if (!(edge >= requiredEdge(entry.side) - cancelEdgeBuffer)) {
                // The buffer keeps a small dip in fair value from cancelling and re-posting every few seconds
                entry.cancelWhy = "edge gone (" + String.format("%.3f", edge) + ")";
            } else {
                entry.cancelWhy = brtiBlockReason(entry.side);
            }
        }
        if (entry.cancelWhy != null && System.currentTimeMillis() - entry.lastCancelMillis >= ORDER_POLL_MS) {
            entry.lastCancelMillis = System.currentTimeMillis();
            if (cancelEntry()) {
                finishEntry(entry.cancelWhy);
            } else if (!entry.cancelUnconfirmedLogged) {
                // Never assume a failed cancel means canceled: the order may still be resting, or may have
                // filled. Keep tracking it (no new quote meanwhile) and retry until Kalshi says which.
                entry.cancelUnconfirmedLogged = true;
                log.warn("Strat6 — maker buy {} x{} @ {} not confirmed canceled ({} filled so far) — still tracking it",
                        entry.side, entry.count, entry.price, entry.filled);
            }
        }
    }

    /**
     * Order-status checks cost a REST call each (rate-limited, shared by every container on the key),
     * so check every ORDER_POLL_MS only when the book hints at a fill, else every idleOrderPollMs.
     */
    private boolean pollDue(long lastPollMillis, boolean mayHaveFilled) {
        long since = System.currentTimeMillis() - lastPollMillis;
        return since >= (mayHaveFilled ? ORDER_POLL_MS : idleOrderPollMs);
    }

    /** Our bid should be the best bid; if it's gone from the top, or an ask reached it, it may have filled. */
    private boolean entryMayHaveFilled(KalshiOrderBook book) {
        BigDecimal bid = book.bestBid(entry.side);
        BigDecimal ask = book.bestAsk(entry.side);
        return bid == null || bid.compareTo(entry.price) < 0 || (ask != null && ask.compareTo(entry.price) <= 0);
    }

    /** Our sell should be the best ask; if it's gone from the top, or a bid reached it, it may have filled. */
    private boolean exitMayHaveFilled(KalshiOrderBook book) {
        BigDecimal bid = book.bestBid(position.side);
        BigDecimal ask = book.bestAsk(position.side);
        return ask == null || ask.compareTo(position.target) > 0 || (bid != null && bid.compareTo(position.target) >= 0);
    }

    /** Live: reads the resting buy and books new fills. Returns its status ("resting", "canceled", "executed"), or null if unreadable. */
    private String syncEntry() {
        Order order = readOrder(entry.orderId, entry.placedAtMillis);
        if (order == null) {
            return null;
        }
        int filledTotal = (int) Math.round(Double.parseDouble(order.getFillCountFp()));
        BigDecimal feesTotal = order.getMakerFeesDollars() == null ? BigDecimal.ZERO : new BigDecimal(order.getMakerFeesDollars());
        if (filledTotal > entry.filled) {
            bookEntryFill(filledTotal - entry.filled, feesTotal.subtract(entry.feesBooked));
            entry.feesBooked = feesTotal;
        }
        return order.getStatus();
    }

    private void bookEntryFill(int contracts, BigDecimal fee) {
        entry.filled += contracts;
        ledger.buy(strategyName(), entry.ticker, entry.side, contracts, entry.price, fee, "maker buy");
        log.info("Strat6 — {}BOUGHT {} {} x{} @ {} as maker | {}/{} filled", dryRun ? "DRY RUN " : "",
                entry.side.toUpperCase(), entry.ticker, contracts, entry.price, entry.filled, entry.count);
    }

    /**
     * Live: cancels the resting buy, then counts any fills that raced the cancel. Returns true only once
     * Kalshi shows the order done (canceled or executed); a not_found cancel or an unreadable order is
     * not proof of either, and has left orders resting (and later filling, unmanaged) before.
     */
    private boolean cancelEntry() {
        if (dryRun || entry.orderId == null) {
            return true;
        }
        try {
            kalshiService.cancelOrder(entry.orderId, entry.ticker);
        } catch (Exception e) {
            log.warn("Strat6 — cancel of maker buy {} failed: {}", entry.orderId, e.getMessage());
        }
        String status = syncEntry();
        return status != null && !"resting".equals(status);
    }

    /** The buy is done (filled, canceled or gone): open the position from whatever filled. */
    private void finishEntry(String why) {
        Entry e = entry;
        entry = null;
        if (e.filled == 0) {
            log.info("Strat6 — maker buy {} x{} @ {} canceled with no fill ({})", e.side, e.count, e.price, why);
            cooldownUntilMillis = System.currentTimeMillis() + requoteCooldownSeconds * 1000;
            return;
        }
        doneThisMarket = true;
        // Keep a sub-cent entry's precision (0.905 + 0.08 -> 0.985), else whole cents
        BigDecimal target = e.price.add(BigDecimal.valueOf(takeProfit)).min(new BigDecimal("0.99"))
                .setScale(Math.max(2, e.price.stripTrailingZeros().scale()), RoundingMode.HALF_UP);
        position = new Position(e.ticker, e.side, e.price, e.filled, target);
        log.info("Strat6 — holding {} {} x{} @ {} ({}) | exit target {}", e.side.toUpperCase(), e.ticker, e.filled,
                e.price, why, target);
        if (!dryRun) {
            placeMakerExit();
        }
    }

    // ─── Exit ─────────────────────────────────────────────────────────────────

    private void placeMakerExit() {
        position.lastExitAttemptMillis = System.currentTimeMillis();
        try {
            CreateOrderV2Response exit = orderExecutor.submitMaker(position.ticker, position.side, "sell",
                    position.remaining, position.target);
            position.exitOrderId = exit == null ? null : exit.getOrderId();
            position.exitPlacedMillis = System.currentTimeMillis();
            position.lastPollMillis = position.exitPlacedMillis; // first status check a second later
            position.makerSold = 0;
            position.makerFeesBooked = BigDecimal.ZERO;
            log.info("Strat6 — maker exit resting: sell {} x{} @ {} | order {}", position.side.toUpperCase(),
                    position.remaining, position.target, position.exitOrderId);
        } catch (Exception e) {
            // e.g. post-only rejected because the bid already reached the target: sell as taker in manageExit()
            log.warn("Strat6 — maker exit not placed ({})", e.getMessage());
        }
    }

    private void manageExit(KalshiOrderBook book, long secondsLeft) {
        BigDecimal bid = book.bestBid(position.side);
        if (dryRun) {
            if (bid != null && bid.compareTo(position.target) >= 0) {
                close(position.target, position.remaining, "take profit, maker exit filled (simulated)", BigDecimal.ZERO);
                return;
            }
        } else if (position.exitOrderId != null) {
            if (pollDue(position.lastPollMillis, exitMayHaveFilled(book))) {
                position.lastPollMillis = System.currentTimeMillis();
                syncMakerExit();
                if (position == null) {
                    return;
                }
            }
        } else if (bid != null && bid.compareTo(position.target) >= 0) {
            takerExit(bid, "take profit, taker exit at target");
            return;
        } else if (System.currentTimeMillis() - position.lastExitAttemptMillis >= 5_000) {
            placeMakerExit();
        }
        if (stopPrice > 0) {
            // Price stop: Kalshi has no stop orders (a resting sell below the bid fills at once), so watch the
            // bid and sell when it reaches stopPrice. Runs into the final minute: it's the price, not the model
            if (bid != null && bid.doubleValue() <= stopPrice) {
                stopOut(bid, secondsLeft, "bid fell to " + bid);
                return;
            }
        } else if (secondsLeft > TwapSettlementModel.WINDOW_TICKS) {
            // In the final minute the pre-final-minute fair value no longer applies; the stop only runs before it
            double fair = fairProb(position.side, secondsLeft);
            if (fair <= position.entryPrice.doubleValue() - stopLoss) {
                stopOut(bid, secondsLeft, "fair value fell to " + String.format("%.3f", fair));
                return;
            }
        }
        if (secondsLeft <= exitBySecondsLeft) {
            if (holdToSettlement) {
                if (!position.holdLogged) {
                    position.holdLogged = true;
                    log.info("Strat6 — {}s to close, holding {} x{} {} to settlement (exit stays resting)",
                            secondsLeft, position.ticker, position.remaining, position.side);
                }
            } else {
                stopOut(bid, secondsLeft, secondsLeft + "s to close");
            }
        }
    }

    /** Sells everything left at the bid (minus stopSlippage), cancelling the maker exit first. */
    private void stopOut(BigDecimal bid, long secondsLeft, String why) {
        if (bid == null || secondsLeft < 5) {
            return; // no buyers, or too late to get an order in; retried next tick / settles on its own
        }
        if (dryRun) {
            close(bid, position.remaining, "stop (" + why + "), sold at bid (simulated)", BigDecimal.ZERO);
            return;
        }
        if (position.exitOrderId != null) {
            long now = System.currentTimeMillis();
            if (now - position.lastExitCancelMillis < ORDER_POLL_MS) {
                return;
            }
            position.lastExitCancelMillis = now;
            try {
                kalshiService.cancelOrder(position.exitOrderId, position.ticker);
            } catch (Exception e) {
                log.warn("Strat6 — cancel of maker exit {} failed: {}", position.exitOrderId, e.getMessage());
            }
            String status = syncMakerExit(); // count fills that raced the cancel before selling the rest
            if (position == null) {
                return;
            }
            if (status == null || "resting".equals(status)) {
                // A sell that may still be live plus a taker sell of the same contracts could sell more than
                // we hold; retry the cancel next tick instead
                if (!position.exitCancelUnconfirmedLogged) {
                    position.exitCancelUnconfirmedLogged = true;
                    log.warn("Strat6 — maker exit {} not confirmed canceled — not selling until it is", position.exitOrderId);
                }
                return;
            }
            position.exitOrderId = null;
        }
        BigDecimal limit = bid.subtract(BigDecimal.valueOf(stopSlippage)).max(CENT);
        takerExit(limit, "stop (" + why + ")");
    }

    /**
     * Reads the maker exit and books fills not yet counted (fill_count is the running total).
     * Clears exitOrderId once nothing is resting. Returns its status, or null if unreadable.
     */
    private String syncMakerExit() {
        Order order = readOrder(position.exitOrderId, position.exitPlacedMillis);
        if (order == null) {
            return null;
        }
        int filledTotal = (int) Math.round(Double.parseDouble(order.getFillCountFp()));
        BigDecimal feesTotal = order.getMakerFeesDollars() == null ? BigDecimal.ZERO : new BigDecimal(order.getMakerFeesDollars());
        boolean stillResting = "resting".equals(order.getStatus());
        int newlySold = filledTotal - position.makerSold;
        if (newlySold > 0) {
            BigDecimal fee = feesTotal.subtract(position.makerFeesBooked);
            position.makerSold = filledTotal;
            position.makerFeesBooked = feesTotal;
            close(position.target, newlySold, "take profit, maker exit filled", fee);
        }
        if (position != null && !stillResting) {
            position.exitOrderId = null;
        }
        return order.getStatus();
    }

    private void takerExit(BigDecimal limit, String why) {
        long now = System.currentTimeMillis();
        if (now < position.nextTakerAttemptMillis) {
            return;
        }
        CreateOrderV2Response response;
        try {
            response = orderExecutor.submit(position.ticker, position.side, "sell", position.remaining, limit,
                    OrderExecutor.IMMEDIATE_OR_CANCEL);
        } catch (Exception e) {
            // Back off exponentially: retrying every tick on a 429 only keeps the shared key rate-limited
            long backoffMs = Math.min(ORDER_POLL_MS << Math.min(position.takerErrors, 4), MAX_TAKER_BACKOFF_MS);
            position.takerErrors++;
            position.nextTakerAttemptMillis = now + backoffMs;
            log.error("Strat6 — exit SELL {} x{} @ {} failed ({}), retrying in {}ms", position.side,
                    position.remaining, limit, e.getMessage(), backoffMs);
            return;
        }
        position.takerErrors = 0;
        int filled = response == null || response.getFillCount() == null
                ? 0 : (int) Math.floor(Double.parseDouble(response.getFillCount()));
        if (filled == 0) {
            position.nextTakerAttemptMillis = now + ORDER_POLL_MS;
            log.info("Strat6 — exit SELL {} x{} @ >= {} got no fill, retrying", position.side, position.remaining, limit);
            return;
        }
        BigDecimal fill = OrderExecutor.fillPrice(position.side, response);
        close(fill == null ? limit : fill, filled, why, TradeLedger.fee(response, filled));
    }

    /** Books `contracts` sold at `price`; finishes the trade when nothing is left. */
    private void close(BigDecimal price, int contracts, String why, BigDecimal fee) {
        ledger.sell(strategyName(), position.ticker, position.side, contracts, price, position.entryPrice, fee, why);
        double pnl = price.subtract(position.entryPrice).doubleValue() * contracts;
        position.realizedPnl += pnl;
        position.remaining -= contracts;
        log.info("Strat6 — {}SOLD {} {} x{} @ {} ({}) | entry {} | P&L ${} before fees{}", dryRun ? "DRY RUN " : "",
                position.side.toUpperCase(), position.ticker, contracts, price, why, position.entryPrice,
                String.format("%+.2f", pnl), position.remaining > 0 ? " | " + position.remaining + " left" : "");
        if (position.remaining <= 0) {
            log.info("Strat6 — TRADE DONE {} | total P&L ${} before fees | wallet ${}", position.ticker,
                    String.format("%+.2f", position.realizedPnl), String.format("%.2f", walletMoney()));
            if (position.realizedPnl < 0 && skipMarketsAfterStop > 0) {
                // The market after a stop stopped out 31% of the time vs 23-24% overall (Oct 27 - Nov 2)
                marketsToSkip = skipMarketsAfterStop;
                log.info("Strat6 — losing trade: sitting out the next {} market(s)", skipMarketsAfterStop);
            }
            position = null;
        }
    }

    /** An order by id, or null if it can't be read right now (a just-placed order can 404 briefly). */
    private Order readOrder(String orderId, long placedMillis) {
        try {
            return kalshiService.getEventOrder(orderId);
        } catch (WebClientResponseException.NotFound e) {
            if (System.currentTimeMillis() - placedMillis >= 10_000) {
                log.warn("Strat6 — order {} still not found 10s after placing it", orderId);
            }
            return null;
        } catch (Exception e) {
            log.warn("Strat6 — could not read order {}: {}", orderId, e.toString());
            return null;
        }
    }

    // ─── Market roll ──────────────────────────────────────────────────────────

    private String strategyName() {
        return dryRun ? "Strat6 (dry run)" : "Strat6";
    }

    // ─── Sizing ───────────────────────────────────────────────────────────────

    /** walletStart plus this strategy's realized P&L net of fees since walletSince (rebuilt from the trades CSV). */
    double walletMoney() {
        BigDecimal net = walletSince == null ? null : ledger.netSince(strategyName(), OffsetDateTime.parse(walletSince));
        return walletStart + (net == null ? 0 : net.doubleValue());
    }

    /** Kelly inputs from closed trades since walletSince: win rate, average win and loss per contract (net of fees). */
    record KellyInputs(int trades, double winRate, double avgWin, double avgLoss) {
        /** Fraction of the wallet to risk per trade: p - (1 - p) * L / W; negative = no edge. */
        double fraction() {
            return avgWin <= 0 || avgLoss <= 0 ? 0 : winRate - (1 - winRate) * avgLoss / avgWin;
        }
    }

    KellyInputs kellyInputs() {
        List<Double> results = ledger.tradeResults(strategyName(), OffsetDateTime.parse(walletSince), kellyLookbackTrades);
        if (results == null) {
            results = List.of();
        }
        double wins = 0, sumWin = 0, sumLoss = 0;
        for (double r : results) {
            if (r > 0) {
                wins++;
                sumWin += r;
            } else {
                sumLoss -= r;
            }
        }
        int n = results.size();
        double losses = n - wins;
        return new KellyInputs(n, n == 0 ? 0 : wins / n, wins == 0 ? 0 : sumWin / wins, losses == 0 ? 0 : sumLoss / losses);
    }

    /**
     * Contracts to quote at `price`. Fixed: dollarsPerTrade worth. Kelly: risk kellyFraction x Kelly of
     * walletMoney, where one contract risks its average loss; at most maxWalletFractionPerTrade of the wallet in
     * one trade; 0 (no trade) when the measured edge is gone. Until kellyMinTrades trades have closed since
     * walletSince (under the current settings), falls back to the fixed size, capped by the wallet.
     */
    int contractsFor(BigDecimal price) {
        int fixed = (int) Math.floor(dollarsPerTrade / price.doubleValue());
        if (!"kelly".equalsIgnoreCase(sizing)) {
            return fixed;
        }
        double wallet = walletMoney();
        if (wallet <= 0) {
            logSizing(String.format("Strat6 — wallet $%.2f is empty, not trading", wallet));
            return 0;
        }
        int maxByWallet = (int) Math.floor(wallet * maxWalletFractionPerTrade / price.doubleValue());
        KellyInputs k = kellyInputs();
        if (k.trades() < kellyMinTrades || k.avgLoss() <= 0) {
            logSizing(String.format("Strat6 — sizing: fixed $%s until %d trades since %s (%d so far) | wallet $%.2f",
                    dollarsPerTrade, kellyMinTrades, walletSince, k.trades(), wallet));
            return Math.min(fixed, maxByWallet);
        }
        double f = k.fraction();
        int contracts;
        if (f <= 0) {
            // No measured edge. Stopping outright would freeze the estimate (no new trades, same lookback forever),
            // so keep probing with a minimum size until the recent trades show an edge again
            contracts = kellyProbeContracts;
        } else {
            contracts = (int) Math.floor(kellyFraction * f * wallet / k.avgLoss());
        }
        logSizing(String.format("Strat6 — sizing: Kelly %.3f | p %.3f W %.3f L %.3f over %d trades | x%s of wallet $%.2f -> x%d%s (cap x%d)",
                f, k.winRate(), k.avgWin(), k.avgLoss(), k.trades(), kellyFraction, wallet, contracts,
                f <= 0 ? " probe" : "", maxByWallet));
        return Math.min(contracts, maxByWallet);
    }

    /** The sizing decision is made on every quote attempt (many times a second); log it only when it changes. */
    private void logSizing(String message) {
        if (!message.equals(lastSizingLog)) {
            lastSizingLog = message;
            log.info(message);
        }
    }

    private void onNewMarket(Market next) {
        if (entry != null) {
            boolean confirmed = cancelEntry();
            Entry e = entry;
            entry = null;
            if (!confirmed) {
                log.warn("Strat6 — maker buy {} on {} never confirmed canceled ({} of {} filled as far as known) — check Kalshi for a position",
                        e.orderId, e.ticker, e.filled, e.count);
            }
            if (e.filled > 0) {
                position = new Position(e.ticker, e.side, e.price, e.filled, e.price);
            }
        }
        if (position != null) {
            if (!dryRun && position.exitOrderId != null) {
                syncMakerExit(); // last fills before close
            }
            if (position != null) {
                log.info("Strat6 — market rolled with {} x{} {} still held, settles on its own",
                        position.ticker, position.remaining, position.side);
                ledger.holdToSettlement(strategyName(), position.ticker, position.side, position.remaining,
                        position.entryPrice, closeTime);
                position = null;
            }
        }
        market = next;
        ticker = next.getTicker();
        closeTime = next.getClose_time();
        doneThisMarket = false;
        cooldownUntilMillis = 0;
        if (marketsToSkip > 0) {
            marketsToSkip--;
            doneThisMarket = true;
            log.info("Strat6 — skipping {} after a losing trade ({} more to skip)", ticker, marketsToSkip);
        }
    }
}
