package com.service;

import com.model.polymarket.PmAmount;
import com.model.polymarket.PmBook;
import com.model.polymarket.PmMarket;
import com.model.polymarket.PmOrder;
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
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Daily tail ticket on Polymarket US: 1c NO on the daily BTC ladder ("BTC Price Today at 5PM ET",
 * event btc-above-day-YYYY-MM-DD, one "BTC at or above $X" market per strike, $250 apart, settled on
 * the BRTI 60-second average like Kalshi's).
 *
 * Entry: each daily ladder is listed at 4pm ET the day before its 5pm close. Within entryWindowMinutes
 * of it opening, buy NO on the first strike below the price whose NO costs at most targetPrice (the
 * highest strike with NO ask <= 1c), spending at most maxSpendPerDay. This pays if BTC falls below that
 * strike by tomorrow 5pm.
 *
 * Exit: once buying ends, rest a post-only sell of everything at entry x takeProfitMultiplier and check it
 * every exitPollMs. When it fills, the trade is done and we're out of the event. If the NO bid is already at
 * the target, sell immediate-or-cancel at the target instead. Whatever hasn't sold by the close is held to
 * settlement. takeProfitMultiplier=0 holds everything to settlement.
 *
 * Polymarket US trades one instrument per market (YES): buying NO at p is ORDER_INTENT_BUY_SHORT at YES
 * price 1 - p, and the NO ask is 1 - the YES bid. There is no daily ladder closing on a Friday (the weekly
 * owns that expiry), so this sits Thursdays out.
 *
 * dryRun=true places no orders: buys fill at the NO ask up to its size, and the exit fills once the NO bid
 * reaches the target. Positions live in memory: a restart while holding leaves the resting sell on
 * Polymarket but drops the position from this bot's ledger.
 */
@Slf4j
@Service
@Profile("daily")
@ConditionalOnProperty(name = "strat7.enabled", havingValue = "true")
@RequiredArgsConstructor
public class ApplyStrat7 {
    private static final String NAME = "Strat7";
    private static final String SIDE = "no";
    private static final BigDecimal MAX_PRICE = new BigDecimal("0.99");
    /** The daily ladder is listed this long before its 5pm close (4pm ET the day before). */
    private static final Duration LISTED_BEFORE_CLOSE = Duration.ofHours(25);
    /** Stop looking for a ladder that still isn't listed this long after its entry window would have ended. */
    private static final Duration LISTING_GRACE = Duration.ofMinutes(30);

    private final PolymarketUsService polymarket;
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
    private String eventSlug;
    private LocalDate closeDate;
    private OffsetDateTime eventOpenTime;
    private boolean buyingDone;
    private int remainingToBuy;
    private PmMarket boughtMarket;
    private int boughtContracts;
    private BigDecimal boughtCost = BigDecimal.ZERO;
    /** Held positions. Yesterday's can still be open (until 5pm) when today's buying starts at 4pm. */
    private final List<Position> positions = new ArrayList<>();

    private static final class Position {
        final String slug;
        final String eventSlug;
        final OffsetDateTime closeTime;
        final BigDecimal entryPrice;
        final BigDecimal target;
        final int contracts;
        int remaining;
        String exitOrderId;
        /** Fills of the current exit order already booked (its cumQuantity is a running total). */
        int exitSold;
        BigDecimal exitFeesBooked = BigDecimal.ZERO;
        long nextPollMillis;
        BigDecimal realizedPnl = BigDecimal.ZERO;

        Position(PmMarket market, String eventSlug, OffsetDateTime closeTime, BigDecimal entryPrice, BigDecimal target,
                 int contracts) {
            this.slug = market.getSlug();
            this.eventSlug = eventSlug;
            this.closeTime = closeTime;
            this.entryPrice = entryPrice;
            this.target = target;
            this.contracts = contracts;
            this.remaining = contracts;
        }
    }

    @PostConstruct
    public void logStartupConfig() {
        if (!dryRun && !polymarket.canTrade()) {
            throw new IllegalStateException("strat7.dryRun=false needs a Polymarket US API key: set POLYMARKET_KEY_ID and POLYMARKET_SECRET_KEY");
        }
        log.info("ApplyStrat7 (daily, Polymarket US) {} | buy first NO at <= ${} | max ${} per day = {} contracts | first {} min after the daily ladder opens | {}",
                dryRun ? "DRY RUN" : "LIVE", targetPrice, maxSpendPerDay, contractsPerDay(), entryWindowMinutes,
                takeProfitMultiplier.signum() > 0
                        ? "exit: maker sell at " + takeProfitMultiplier + "x entry, checked every " + exitPollMs + "ms, else hold to settlement"
                        : "exit: hold to settlement");
    }

    // ─── Scan ─────────────────────────────────────────────────────────────────

    @Scheduled(fixedDelayString = "${strat7.scanMs}")
    public synchronized void scan() {
        manageExits();
        LocalDate close = PolymarketUsService.dailyCloseDate(ZonedDateTime.now(PolymarketUsService.ET));
        String slug = PolymarketUsService.dailyEventSlug(close);
        if (!slug.equals(eventSlug)) {
            startDay(slug, close);
        }
        if (buyingDone) {
            return;
        }
        // Once the open time is known, skip REST calls entirely outside the window
        if (eventOpenTime != null && Instant.now().isAfter(windowEnd())) {
            finishBuying();
            return;
        }
        List<PmMarket> ladder;
        try {
            ladder = polymarket.getEventMarkets(eventSlug).stream()
                    .filter(m -> m.isAboveBelow() && m.strike() != null)
                    .toList();
        } catch (PolymarketUsService.NotListedException e) {
            // Tomorrow's ladder is looked up from 3:55pm but only listed at ~4pm
            if (Instant.now().isAfter(listingDeadline())) {
                log.info("Strat7 — {} still not listed {} min after its entry window; nothing to buy today",
                        eventSlug, LISTING_GRACE.toMinutes());
                buyingDone = true;
            } else {
                log.debug("Strat7 — {} not listed yet", eventSlug);
            }
            return;
        } catch (Exception e) {
            log.warn("Strat7 — failed to load {}: {}", eventSlug, e.getMessage());
            return;
        }
        if (ladder.isEmpty()) {
            return; // listed without strikes yet, retry next scan
        }
        if (eventOpenTime == null) {
            // The event is created at 4:00pm but its strikes open for trading a few minutes later
            eventOpenTime = ladder.stream().map(PmMarket::getStartDate).filter(Objects::nonNull)
                    .min(Comparator.naturalOrder()).orElse(OffsetDateTime.now());
            if (Instant.now().isAfter(windowEnd())) {
                // e.g. app started after the window
                log.info("Strat7 — {} opened at {}, more than {} min ago; nothing to buy until the next daily ladder",
                        eventSlug, eventOpenTime, entryWindowMinutes);
                buyingDone = true;
                return;
            }
        }
        firstNoAtTarget(ladder).ifPresent(this::buy);
    }

    private void startDay(String slug, LocalDate close) {
        if (eventSlug != null && !buyingDone) {
            finishBuying();
        }
        eventSlug = slug;
        closeDate = close;
        eventOpenTime = null;
        remainingToBuy = contractsPerDay();
        buyingDone = remainingToBuy <= 0;
        boughtMarket = null;
        boughtContracts = 0;
        boughtCost = BigDecimal.ZERO;
        if (close.getDayOfWeek() == DayOfWeek.FRIDAY) {
            log.info("Strat7 — {} would close on a Friday: Polymarket US lists no daily ladder then (the weekly owns that expiry); nothing to buy today",
                    slug);
            buyingDone = true;
            return;
        }
        log.info("Strat7 — watching {} | buying up to {} NO at <= ${} within {} min of it opening",
                slug, remainingToBuy, targetPrice, entryWindowMinutes);
    }

    /** Entry window over (or budget spent): report what's left unbought and start the exit. */
    private void finishBuying() {
        buyingDone = true;
        if (remainingToBuy > 0) {
            log.info("Strat7 — entry window over for {}, {} NO contracts left unbought", eventSlug, remainingToBuy);
        }
        if (boughtContracts <= 0) {
            log.info("Strat7 — no position in {} today", eventSlug);
            return;
        }
        BigDecimal entry = boughtCost.divide(BigDecimal.valueOf(boughtContracts), 4, RoundingMode.HALF_UP);
        OffsetDateTime closeTime = PolymarketUsService.dailyClose(closeDate).toOffsetDateTime();
        if (takeProfitMultiplier.signum() <= 0) {
            log.info("Strat7 — holding NO {} x{} @ {} to settlement (no take profit)",
                    boughtMarket.getSlug(), boughtContracts, entry);
            ledger.holdToSettlement(NAME, boughtMarket.getSlug(), SIDE, boughtContracts, entry, closeTime);
            return;
        }
        Position p = new Position(boughtMarket, eventSlug, closeTime, entry, exitTarget(entry, takeProfitMultiplier),
                boughtContracts);
        positions.add(p);
        log.info("Strat7 — holding NO {} (strike ${}) x{} @ {} | take profit at {} | closes {}", p.slug,
                boughtMarket.strike(), p.contracts, p.entryPrice, p.target, p.closeTime);
        if (!dryRun) {
            placeExit(p);
        }
    }

    /** entry x multiplier, rounded up to a whole cent, at most 0.99. */
    static BigDecimal exitTarget(BigDecimal entry, BigDecimal multiplier) {
        return entry.multiply(multiplier).setScale(2, RoundingMode.UP).min(MAX_PRICE);
    }

    private Instant listingDeadline() {
        return PolymarketUsService.dailyClose(closeDate).minus(LISTED_BEFORE_CLOSE)
                .plusMinutes(entryWindowMinutes).plus(LISTING_GRACE).toInstant();
    }

    // ─── Market selection ─────────────────────────────────────────────────────

    /** Highest strike whose NO can be bought at or below targetPrice (NO ask = 1 - YES bid). */
    Optional<PmMarket> firstNoAtTarget(List<PmMarket> markets) {
        return markets.stream()
                .filter(m -> m.strike() != null)
                .filter(m -> m.noAsk() != null && m.noAsk().signum() > 0 && m.noAsk().compareTo(targetPrice) <= 0)
                .max(Comparator.comparingDouble(PmMarket::strike));
    }

    // ─── Entry ────────────────────────────────────────────────────────────────

    /**
     * Immediate-or-cancel NO buy limited at targetPrice (YES price 1 - targetPrice), so it never pays more
     * even if the quote moved. Partial/zero fills retry on the next scan while the window is open. Every buy
     * of the day goes to the first strike it filled on, so the position stays in one market.
     */
    private void buy(PmMarket market) {
        if (boughtMarket != null && !boughtMarket.getSlug().equals(market.getSlug())) {
            // The first 1c strike moved; keep adding to the one we already hold.
            log.debug("Strat7 — first NO at <= ${} is now {}, staying on {}", targetPrice,
                    market.getSlug(), boughtMarket.getSlug());
            return;
        }
        int filled;
        BigDecimal price;
        BigDecimal fee;
        String askSize = "?";
        if (dryRun) {
            PmBook.Level yesBid;
            try {
                yesBid = polymarket.getBook(market.getSlug()).bestBid(); // the NO ask, seen from the YES side
            } catch (Exception e) {
                log.debug("Strat7 — failed to load the book of {}: {}", market.getSlug(), e.getMessage());
                return;
            }
            BigDecimal noAsk = yesBid == null || yesBid.getPx() == null ? null : BigDecimal.ONE.subtract(yesBid.getPx().decimal());
            if (noAsk == null || noAsk.compareTo(targetPrice) > 0) {
                return; // moved since the ladder was read
            }
            askSize = yesBid.getQty();
            filled = Math.min(remainingToBuy, PmBook.wholeQty(yesBid));
            price = noAsk;
            fee = BigDecimal.ZERO;
        } else {
            PmOrder order;
            try {
                String id = polymarket.createOrder(market.getSlug(), PolymarketUsService.BUY_NO,
                        BigDecimal.ONE.subtract(targetPrice), remainingToBuy, PolymarketUsService.IMMEDIATE_OR_CANCEL, false);
                order = polymarket.getOrder(id);
            } catch (Exception e) {
                // Unknown whether (or how much) it filled — don't risk buying twice.
                log.error("Strat7 — BUY NO {} x{} @ {} failed or unreadable, stopping for the day; check the position on Polymarket US",
                        market.getSlug(), remainingToBuy, targetPrice, e);
                finishBuying();
                return;
            }
            filled = order == null ? 0 : order.filledWhole();
            price = noPrice(order == null ? null : order.getAvgPx(), targetPrice);
            fee = fees(order);
            if (price.compareTo(targetPrice) > 0) {
                log.warn("Strat7 — NO fill price {} is above the {} limit: check how Polymarket US reports avgPx ({})",
                        price, targetPrice, order.getAvgPx().getValue());
            }
        }
        if (filled <= 0) {
            log.debug("Strat7 — BUY NO {} x{} @ {} got no fill, retrying next scan",
                    market.getSlug(), remainingToBuy, targetPrice);
            return;
        }
        remainingToBuy -= filled;
        boughtMarket = market;
        boughtContracts += filled;
        boughtCost = boughtCost.add(price.multiply(BigDecimal.valueOf(filled)));
        ledger.buy(NAME, market.getSlug(), SIDE, filled, price, fee, dryRun ? "dry run" : "");
        log.info("Strat7 — {}BUY NO {} (strike ${}) | filled {} @ {} | NO ask {} x{} | {} left to buy",
                dryRun ? "DRY RUN " : "", market.getSlug(), market.strike(), filled, price, market.noAsk(), askSize,
                remainingToBuy);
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

    /**
     * Sells everything left at the target: immediate-or-cancel if the NO bid is already there, otherwise a
     * post-only resting sell (YES price 1 - target).
     */
    private void placeExit(Position p) {
        BigDecimal noBid = currentNoBid(p);
        if (noBid != null && noBid.compareTo(p.target) >= 0) {
            takerExit(p);
            return;
        }
        try {
            p.exitOrderId = polymarket.createOrder(p.slug, PolymarketUsService.SELL_NO, BigDecimal.ONE.subtract(p.target),
                    p.remaining, PolymarketUsService.GOOD_TILL_CANCEL, true);
            p.exitSold = 0;
            p.exitFeesBooked = BigDecimal.ZERO;
            log.info("Strat7 — take profit resting: sell NO {} x{} @ {} | order {}", p.slug, p.remaining, p.target,
                    p.exitOrderId);
        } catch (Exception e) {
            log.warn("Strat7 — take-profit sell not placed ({}), retrying in {}ms", e.getMessage(), exitPollMs);
        }
    }

    private void takerExit(Position p) {
        PmOrder order;
        try {
            String id = polymarket.createOrder(p.slug, PolymarketUsService.SELL_NO, BigDecimal.ONE.subtract(p.target),
                    p.remaining, PolymarketUsService.IMMEDIATE_OR_CANCEL, false);
            order = polymarket.getOrder(id);
        } catch (Exception e) {
            log.warn("Strat7 — exit SELL NO {} x{} @ {} failed ({}), retrying in {}ms", p.slug, p.remaining, p.target,
                    e.getMessage(), exitPollMs);
            return;
        }
        int filled = order == null ? 0 : order.filledWhole();
        if (filled == 0) {
            log.debug("Strat7 — exit SELL NO {} x{} @ {} got no fill, retrying in {}ms", p.slug, p.remaining, p.target,
                    exitPollMs);
            return;
        }
        close(p, noPrice(order.getAvgPx(), p.target), filled, "take profit, taker exit at target", fees(order));
    }

    /** Books exit fills not yet counted; clears the order once it can't fill any more so it's re-placed. */
    private void syncExit(Position p) {
        PmOrder order;
        try {
            order = polymarket.getOrder(p.exitOrderId);
        } catch (Exception e) {
            log.debug("Strat7 — could not read exit order {}: {}", p.exitOrderId, e.getMessage());
            return; // retry next poll
        }
        if (order == null) {
            return;
        }
        int filledTotal = order.filledWhole();
        BigDecimal feesTotal = fees(order);
        int newlySold = filledTotal - p.exitSold;
        if (newlySold > 0) {
            BigDecimal fee = feesTotal.subtract(p.exitFeesBooked);
            p.exitSold = filledTotal;
            p.exitFeesBooked = feesTotal;
            close(p, p.target, newlySold, "take profit, maker exit filled", fee);
        }
        if (positions.contains(p) && order.isDone()) {
            log.info("Strat7 — exit order {} is {} with {} left", p.exitOrderId, order.getState(), p.remaining);
            p.exitOrderId = null;
        }
    }

    /** Dry run: the resting sell fills once the NO bid reaches the target. */
    private void simulateExit(Position p) {
        BigDecimal noBid = currentNoBid(p);
        if (noBid != null && noBid.compareTo(p.target) >= 0) {
            close(p, p.target, p.remaining, "take profit, maker exit filled (simulated)", BigDecimal.ZERO);
        }
    }

    /** 1 - best YES ask of the position's market, or null if unknown. */
    private BigDecimal currentNoBid(Position p) {
        try {
            return polymarket.getEventMarkets(p.eventSlug).stream()
                    .filter(m -> p.slug.equals(m.getSlug())).findFirst()
                    .map(PmMarket::noBid).orElse(null);
        } catch (Exception e) {
            log.debug("Strat7 — failed to load {}: {}", p.eventSlug, e.getMessage());
            return null;
        }
    }

    /** Books `contracts` sold at `price`; once nothing is left, the trade is done and we're out of the event. */
    private void close(Position p, BigDecimal price, int contracts, String why, BigDecimal fee) {
        ledger.sell(NAME, p.slug, SIDE, contracts, price, p.entryPrice, fee, why);
        BigDecimal pnl = price.subtract(p.entryPrice).multiply(BigDecimal.valueOf(contracts));
        p.realizedPnl = p.realizedPnl.add(pnl);
        p.remaining -= contracts;
        log.info("Strat7 — {}SOLD NO {} x{} @ {} ({}) | entry {} | P&L ${} before fees{}", dryRun ? "DRY RUN " : "",
                p.slug, contracts, price, why, p.entryPrice, String.format("%+.2f", pnl),
                p.remaining > 0 ? " | " + p.remaining + " left" : "");
        if (p.remaining <= 0) {
            log.info("Strat7 — TRADE DONE {} | took profit, out of the event | total P&L ${} before fees",
                    p.slug, String.format("%+.2f", p.realizedPnl));
            positions.remove(p);
        }
    }

    /** Market closed without the take profit filling: the rest settles at $1 or $0. */
    private void holdRestToSettlement(Position p) {
        positions.remove(p);
        log.info("Strat7 — {} closed, take profit {} not reached for {} of {} | holding them to settlement | realized P&L ${} before fees",
                p.slug, p.target, p.remaining, p.contracts, String.format("%+.2f", p.realizedPnl));
        ledger.holdToSettlement(NAME, p.slug, SIDE, p.remaining, p.entryPrice, p.closeTime);
    }

    // ─── Helpers ──────────────────────────────────────────────────────────────

    /** NO price of a fill: avgPx is the YES (instrument) price, so NO = 1 - avgPx; `fallback` if unknown. */
    static BigDecimal noPrice(PmAmount avgPx, BigDecimal fallback) {
        BigDecimal yes = avgPx == null ? null : avgPx.decimal();
        return yes == null || yes.signum() <= 0 ? fallback : BigDecimal.ONE.subtract(yes);
    }

    private static BigDecimal fees(PmOrder order) {
        BigDecimal fee = order == null || order.getCommissionNotionalTotalCollected() == null
                ? null : order.getCommissionNotionalTotalCollected().decimal();
        return fee == null ? BigDecimal.ZERO : fee;
    }

    /** The whole daily budget goes to NO. */
    private int contractsPerDay() {
        return maxSpendPerDay.divideToIntegralValue(targetPrice).intValue();
    }

    private Instant windowEnd() {
        return eventOpenTime.toInstant().plusSeconds(entryWindowMinutes * 60);
    }
}
