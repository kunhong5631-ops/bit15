package com.service;

import com.model.kalshi.*;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/**
 * Daily tail ticket on the BTC daily market (the 5pm ET event of KXBTCD, e.g. KXBTCD-26NOV0817).
 *
 * Entry, like ApplyStrat2 but once a day and YES only: each daily event has one "BTC at or above $X"
 * market per strike, and YES gets cheaper as the strike rises. Within entryWindowMinutes of a new
 * daily event opening (4pm ET, the day before its 5pm close), buy YES on the first (lowest) strike
 * whose YES ask is at most targetPrice (e.g. 1c), spending at most maxSpendPerDay.
 *
 * Exit: once buying ends, rest a post-only sell of everything at entry x takeProfitMultiplier (10 = 1c -> 10c)
 * and check it every
 * exitPollMs. When it fills, the trade is done and we're out of the event. If the bid is already at the
 * target (post-only rejected), sell immediate-or-cancel at the target instead. Whatever hasn't sold by
 * the close is held to settlement. takeProfitMultiplier=0 holds everything to settlement.
 *
 * Friday's 5pm event is Kalshi's weekly, listed a week ahead, so no new daily event opens on
 * Thursday and this sits that day out.
 *
 * dryRun=true places no orders: buys fill at the ask up to the ask size, and the exit fills once the
 * YES bid reaches the target.
 *
 * Positions live in memory: a restart while holding leaves the resting sell on Kalshi but drops the
 * position from this bot's ledger.
 */
@Slf4j
@Service
@Profile("daily")
@ConditionalOnProperty(name = "strat7.enabled", havingValue = "true")
@RequiredArgsConstructor
public class ApplyStrat7 {
    private static final String NAME = "Strat7";
    private static final BigDecimal MAX_PRICE = new BigDecimal("0.99");

    private final KalshiService kalshiService;
    private final OrderExecutor orderExecutor;
    private final TradeLedger ledger;
    // ─── Config ───────────────────────────────────────────────────────────────
    @Value("${strat7.dryRun}")
    private boolean dryRun;
    @Value("${strat7.targetPrice}")
    private BigDecimal targetPrice;
    @Value("${strat7.maxSpendPerDay}")
    private BigDecimal maxSpendPerDay;
    @Value("${strat7.entryWindowMinutes}")
    private long entryWindowMinutes;
    @Value("${strat7.takeProfitMultiplier}")
    private BigDecimal takeProfitMultiplier;
    @Value("${strat7.exitPollMs}")
    private long exitPollMs;
    // ─── State (guarded by "this") ────────────────────────────────────────────
    /** Today's buying. */
    private String eventTicker;
    private OffsetDateTime eventOpenTime;
    private boolean buyingDone;
    private int remainingToBuy;
    private Market boughtMarket;
    private int boughtContracts;
    private BigDecimal boughtCost = BigDecimal.ZERO;
    /** Held positions. Yesterday's can still be open (until 5pm) when today's buying starts at 4pm. */
    private final List<Position> positions = new ArrayList<>();

    private static final class Position {
        final String ticker;
        final String eventTicker;
        final OffsetDateTime closeTime;
        final BigDecimal entryPrice;
        final BigDecimal target;
        final int contracts;
        int remaining;
        String exitOrderId;
        /** Fills of the current exit order already booked (its fill_count is a running total). */
        int exitSold;
        BigDecimal exitFeesBooked = BigDecimal.ZERO;
        long nextPollMillis;
        BigDecimal realizedPnl = BigDecimal.ZERO;

        Position(Market market, BigDecimal entryPrice, BigDecimal target, int contracts) {
            this.ticker = market.getTicker();
            this.eventTicker = market.getEvent_ticker();
            this.closeTime = market.getClose_time();
            this.entryPrice = entryPrice;
            this.target = target;
            this.contracts = contracts;
            this.remaining = contracts;
        }
    }

    @PostConstruct
    public void logStartupConfig() {
        log.info("ApplyStrat7 (daily) {} | buy first YES at <= ${} | max ${} per day = {} contracts | first {} min after the daily event opens | {}",
                dryRun ? "DRY RUN" : "LIVE", targetPrice, maxSpendPerDay, contractsPerDay(), entryWindowMinutes,
                takeProfitMultiplier.signum() > 0
                        ? "exit: maker sell at " + takeProfitMultiplier + "x entry, checked every " + exitPollMs + "ms, else hold to settlement"
                        : "exit: hold to settlement");
    }

    // ─── Scan ─────────────────────────────────────────────────────────────────

    @Scheduled(fixedDelayString = "${strat7.scanMs}")
    public synchronized void scan() {
        manageExits();
        String latest = kalshiService.latestBtcDailyEventTicker();
        if (!latest.equals(eventTicker)) {
            startDay(latest);
        }
        if (buyingDone) {
            return;
        }
        // Once the open time is known, skip REST calls entirely outside the window
        if (eventOpenTime != null && Instant.now().isAfter(windowEnd())) {
            finishBuying();
            return;
        }
        List<Market> markets;
        try {
            markets = kalshiService.getEventMarkets(eventTicker);
        } catch (Exception e) {
            // Tomorrow's event is looked up from 3:55pm but only listed at 4pm
            if (String.valueOf(e.getMessage()).contains("not_found")) {
                log.debug("Strat7 — {} not listed yet", eventTicker);
            } else {
                log.warn("Strat7 — failed to load {}: {}", eventTicker, e.getMessage());
            }
            return;
        }
        if (markets.isEmpty()) {
            return; // not listed yet, retry next scan
        }
        if (eventOpenTime == null) {
            eventOpenTime = markets.getFirst().getOpen_time();
            if (Instant.now().isAfter(windowEnd())) {
                // e.g. app started after the window, or Friday's weekly event that opened a week ago
                log.info("Strat7 — {} opened at {}, more than {} min ago; nothing to buy until the next daily event",
                        eventTicker, eventOpenTime, entryWindowMinutes);
                buyingDone = true;
                return;
            }
        }
        firstYesAtTarget(markets).ifPresent(this::buy);
    }

    private void startDay(String ticker) {
        if (eventTicker != null && !buyingDone) {
            finishBuying();
        }
        eventTicker = ticker;
        eventOpenTime = null;
        remainingToBuy = contractsPerDay();
        buyingDone = remainingToBuy <= 0;
        boughtMarket = null;
        boughtContracts = 0;
        boughtCost = BigDecimal.ZERO;
        log.info("Strat7 — watching {} | buying up to {} YES at <= ${} within {} min of it opening",
                ticker, remainingToBuy, targetPrice, entryWindowMinutes);
    }

    /** Entry window over (or budget spent): report what's left unbought and start the exit. */
    private void finishBuying() {
        buyingDone = true;
        if (remainingToBuy > 0) {
            log.info("Strat7 — entry window over for {}, {} YES contracts left unbought", eventTicker, remainingToBuy);
        }
        if (boughtContracts <= 0) {
            log.info("Strat7 — no position in {} today", eventTicker);
            return;
        }
        BigDecimal entry = boughtCost.divide(BigDecimal.valueOf(boughtContracts), 4, RoundingMode.HALF_UP);
        if (takeProfitMultiplier.signum() <= 0) {
            log.info("Strat7 — holding YES {} x{} @ {} to settlement (no take profit)",
                    boughtMarket.getTicker(), boughtContracts, entry);
            ledger.holdToSettlement(NAME, boughtMarket.getTicker(), "yes", boughtContracts, entry,
                    boughtMarket.getClose_time());
            return;
        }
        Position p = new Position(boughtMarket, entry, exitTarget(entry, takeProfitMultiplier), boughtContracts);
        positions.add(p);
        log.info("Strat7 — holding YES {} (strike ${}) x{} @ {} | take profit at {} | closes {}", p.ticker,
                boughtMarket.getFloor_strike(), p.contracts, p.entryPrice, p.target, p.closeTime);
        if (!dryRun) {
            placeExit(p);
        }
    }

    /** entry x multiplier, rounded up to a whole cent, at most 0.99. */
    static BigDecimal exitTarget(BigDecimal entry, BigDecimal multiplier) {
        return entry.multiply(multiplier).setScale(2, RoundingMode.UP).min(MAX_PRICE);
    }

    // ─── Market selection ─────────────────────────────────────────────────────

    /** Lowest strike whose YES can be bought at or below targetPrice. */
    Optional<Market> firstYesAtTarget(List<Market> markets) {
        return markets.stream()
                .filter(m -> "greater".equals(m.getStrike_type()) && m.getFloor_strike() != null)
                .filter(m -> atOrBelowTarget(m.getYes_ask_dollars()))
                .min(Comparator.comparingDouble(Market::getFloor_strike));
    }

    /** Ask exists (> 0) and is at most targetPrice. */
    private boolean atOrBelowTarget(String askDollars) {
        if (askDollars == null) {
            return false;
        }
        BigDecimal ask = new BigDecimal(askDollars);
        return ask.signum() > 0 && ask.compareTo(targetPrice) <= 0;
    }

    // ─── Entry ────────────────────────────────────────────────────────────────

    /**
     * Immediate-or-cancel buy limited at targetPrice, so it never pays more even if the listed ask
     * moved. Partial/zero fills retry on the next scan while the window is open. Every buy of the day
     * goes to the first strike it filled on, so the position stays in one market.
     */
    private void buy(Market market) {
        if (boughtMarket != null && !boughtMarket.getTicker().equals(market.getTicker())) {
            // The first 1c strike moved; keep adding to the one we already hold.
            log.debug("Strat7 — first YES at <= ${} is now {}, staying on {}", targetPrice,
                    market.getTicker(), boughtMarket.getTicker());
            return;
        }
        int filled;
        BigDecimal price;
        BigDecimal fee;
        if (dryRun) {
            filled = Math.min(remainingToBuy, askSize(market));
            price = new BigDecimal(market.getYes_ask_dollars());
            fee = BigDecimal.ZERO;
        } else {
            CreateOrderV2Response response;
            try {
                response = orderExecutor.submit(market.getTicker(), "yes", "buy", remainingToBuy, targetPrice,
                        OrderExecutor.IMMEDIATE_OR_CANCEL);
            } catch (Exception e) {
                // Unknown whether it reached the exchange — don't risk buying twice.
                log.error("Strat7 — BUY yes {} x{} @ {} failed, stopping for the day",
                        market.getTicker(), remainingToBuy, targetPrice, e);
                finishBuying();
                return;
            }
            filled = filledCount(response);
            BigDecimal avg = OrderExecutor.fillPrice("yes", response);
            price = avg == null ? targetPrice : avg;
            fee = TradeLedger.fee(response, filled);
        }
        if (filled <= 0) {
            log.debug("Strat7 — BUY yes {} x{} @ {} got no fill, retrying next scan",
                    market.getTicker(), remainingToBuy, targetPrice);
            return;
        }
        remainingToBuy -= filled;
        boughtMarket = market;
        boughtContracts += filled;
        boughtCost = boughtCost.add(price.multiply(BigDecimal.valueOf(filled)));
        ledger.buy(NAME, market.getTicker(), "yes", filled, price, fee, dryRun ? "dry run" : "");
        log.info("Strat7 — {}BUY YES {} (strike ${}) | filled {} @ {} | ask {} x{} | {} left to buy",
                dryRun ? "DRY RUN " : "", market.getTicker(), market.getFloor_strike(), filled, price,
                market.getYes_ask_dollars(), market.getYes_ask_size_fp(), remainingToBuy);
        if (remainingToBuy <= 0) {
            finishBuying();
        }
    }

    // ─── Exit ─────────────────────────────────────────────────────────────────

    private void manageExits() {
        long now = System.currentTimeMillis();
        for (Position p : List.copyOf(positions)) {
            if (now < p.nextPollMillis) {
                continue;
            }
            p.nextPollMillis = now + exitPollMs;
            boolean closed = !Instant.now().isBefore(p.closeTime.toInstant());
            if (dryRun) {
                if (!closed) {
                    simulateExit(p);
                }
            } else if (p.exitOrderId != null) {
                syncExit(p); // also catches fills just before the close
            } else if (!closed) {
                placeExit(p);
            }
            if (closed && positions.contains(p)) {
                holdRestToSettlement(p);
            }
        }
    }

    /** Post-only sell of everything left at the target; if the bid is already there, sell IOC at the target. */
    private void placeExit(Position p) {
        try {
            CreateOrderV2Response exit = orderExecutor.submitMaker(p.ticker, "yes", "sell", p.remaining, p.target);
            p.exitOrderId = exit == null ? null : exit.getOrderId();
            p.exitSold = 0;
            p.exitFeesBooked = BigDecimal.ZERO;
            log.info("Strat7 — take profit resting: sell YES {} x{} @ {} | order {}", p.ticker, p.remaining,
                    p.target, p.exitOrderId);
        } catch (Exception e) {
            // e.g. post-only rejected because the bid already reached the target
            log.info("Strat7 — maker exit not placed ({}), trying immediate-or-cancel at {}", e.getMessage(), p.target);
            takerExit(p);
        }
    }

    private void takerExit(Position p) {
        CreateOrderV2Response response;
        try {
            response = orderExecutor.submit(p.ticker, "yes", "sell", p.remaining, p.target,
                    OrderExecutor.IMMEDIATE_OR_CANCEL);
        } catch (Exception e) {
            log.warn("Strat7 — exit SELL YES {} x{} @ {} failed ({}), retrying in {}ms", p.ticker, p.remaining,
                    p.target, e.getMessage(), exitPollMs);
            return;
        }
        int filled = filledCount(response);
        if (filled == 0) {
            log.debug("Strat7 — exit SELL YES {} x{} @ {} got no fill, retrying in {}ms", p.ticker, p.remaining,
                    p.target, exitPollMs);
            return;
        }
        BigDecimal fill = OrderExecutor.fillPrice("yes", response);
        close(p, fill == null ? p.target : fill, filled, "take profit, taker exit at target",
                TradeLedger.fee(response, filled));
    }

    /** Books exit fills not yet counted; clears the order once nothing is resting so it's re-placed. */
    private void syncExit(Position p) {
        Order order;
        try {
            order = kalshiService.getEventOrder(p.exitOrderId);
        } catch (Exception e) {
            log.debug("Strat7 — could not read exit order {}: {}", p.exitOrderId, e.getMessage());
            return; // a just-placed order can 404 briefly; retry next poll
        }
        if (order == null) {
            return;
        }
        int filledTotal = (int) Math.round(Double.parseDouble(order.getFillCountFp()));
        BigDecimal feesTotal = order.getMakerFeesDollars() == null ? BigDecimal.ZERO : new BigDecimal(order.getMakerFeesDollars());
        int newlySold = filledTotal - p.exitSold;
        if (newlySold > 0) {
            BigDecimal fee = feesTotal.subtract(p.exitFeesBooked);
            p.exitSold = filledTotal;
            p.exitFeesBooked = feesTotal;
            close(p, p.target, newlySold, "take profit, maker exit filled", fee);
        }
        if (positions.contains(p) && !"resting".equals(order.getStatus())) {
            log.info("Strat7 — exit order {} is {} with {} left", p.exitOrderId, order.getStatus(), p.remaining);
            p.exitOrderId = null;
        }
    }

    /** Dry run: the resting sell fills once the YES bid reaches the target. */
    private void simulateExit(Position p) {
        Market market;
        try {
            market = kalshiService.getEventMarkets(p.eventTicker).stream()
                    .filter(m -> p.ticker.equals(m.getTicker())).findFirst().orElse(null);
        } catch (Exception e) {
            log.debug("Strat7 — failed to load {}: {}", p.eventTicker, e.getMessage());
            return;
        }
        if (market == null || market.getYes_bid_dollars() == null) {
            return;
        }
        if (new BigDecimal(market.getYes_bid_dollars()).compareTo(p.target) >= 0) {
            close(p, p.target, p.remaining, "take profit, maker exit filled (simulated)", BigDecimal.ZERO);
        }
    }

    /** Books `contracts` sold at `price`; once nothing is left, the trade is done and we're out of the event. */
    private void close(Position p, BigDecimal price, int contracts, String why, BigDecimal fee) {
        ledger.sell(NAME, p.ticker, "yes", contracts, price, p.entryPrice, fee, why);
        BigDecimal pnl = price.subtract(p.entryPrice).multiply(BigDecimal.valueOf(contracts));
        p.realizedPnl = p.realizedPnl.add(pnl);
        p.remaining -= contracts;
        log.info("Strat7 — {}SOLD YES {} x{} @ {} ({}) | entry {} | P&L ${} before fees{}", dryRun ? "DRY RUN " : "",
                p.ticker, contracts, price, why, p.entryPrice, String.format("%+.2f", pnl),
                p.remaining > 0 ? " | " + p.remaining + " left" : "");
        if (p.remaining <= 0) {
            log.info("Strat7 — TRADE DONE {} | took profit, out of the event | total P&L ${} before fees",
                    p.ticker, String.format("%+.2f", p.realizedPnl));
            positions.remove(p);
        }
    }

    /** Market closed without the take profit filling: the rest settles at $1 or $0. */
    private void holdRestToSettlement(Position p) {
        positions.remove(p);
        log.info("Strat7 — {} closed, take profit {} not reached for {} of {} | holding them to settlement | realized P&L ${} before fees",
                p.ticker, p.target, p.remaining, p.contracts, String.format("%+.2f", p.realizedPnl));
        ledger.holdToSettlement(NAME, p.ticker, "yes", p.remaining, p.entryPrice, p.closeTime);
    }

    // ─── Helpers ──────────────────────────────────────────────────────────────

    private static int filledCount(CreateOrderV2Response response) {
        return response == null || response.getFillCount() == null
                ? 0 : (int) Math.floor(Double.parseDouble(response.getFillCount()));
    }

    private static int askSize(Market market) {
        String size = market.getYes_ask_size_fp();
        return size == null ? 0 : (int) Math.floor(Double.parseDouble(size));
    }

    /** The whole daily budget goes to YES. */
    private int contractsPerDay() {
        return maxSpendPerDay.divideToIntegralValue(targetPrice).intValue();
    }

    private Instant windowEnd() {
        return eventOpenTime.toInstant().plusSeconds(entryWindowMinutes * 60);
    }
}
