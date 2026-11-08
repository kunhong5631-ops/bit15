package com.service;

import jakarta.annotation.PostConstruct;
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
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Daily tail ticket on the BTC daily ladder ("BTC at or above $X at 5pm ET", one market per strike).
 *
 * Always trades Kalshi (KXBTCD-…17, strat7.kalshi.side). With strat7.polymarket.enabled=true it also trades
 * Polymarket US's daily ladder (btc-above-day-…, strat7.polymarket.side), as a separate leg with its own
 * window, position and ledger name (Strat7 / Strat7PM). Both ladders list at ~4pm ET the day before their
 * 5pm close and settle on the BRTI 60-second average.
 *
 * Entry: within entryWindowMinutes of a new daily ladder opening, buy the first strike whose side costs at
 * most targetPrice (e.g. 1c), spending at most maxSpendPerDay per venue: for YES the lowest such strike,
 * for NO the highest. Immediate-or-cancel limited at targetPrice, so it never pays more.
 *
 * Exit: once buying ends, rest a post-only sell of everything at entry x takeProfitMultiplier and check it
 * every exitPollMs. When it fills, the trade is done and we're out of the event. If the bid is already at
 * the target, sell immediate-or-cancel at the target instead. Whatever hasn't sold by the close is held to
 * settlement. takeProfitMultiplier=0 holds everything to settlement.
 *
 * No new daily ladder closes on a Friday (Kalshi's 5pm Friday event is the weekly, listed a week ahead;
 * Polymarket US has none), so this sits Thursdays out.
 *
 * dryRun (Kalshi) and polymarket.dryRun place no orders: buys fill at the ask up to its size, and the exit
 * fills once the bid reaches the target. Positions live in memory: a restart while holding leaves the resting
 * sell on the exchange but drops the position from this bot's ledger.
 */
@Slf4j
@Service
@Profile("daily")
@ConditionalOnProperty(name = "strat7.enabled", havingValue = "true")
public class ApplyStrat7 {
    static final ZoneId ET = ZoneId.of("America/New_York");
    private static final BigDecimal MAX_PRICE = new BigDecimal("0.99");
    /** Daily ladders are listed this long before their 5pm close (4pm ET the day before). */
    private static final Duration LISTED_BEFORE_CLOSE = Duration.ofHours(25);
    /** Stop looking for a ladder that still isn't listed this long after its entry window would have ended. */
    private static final Duration LISTING_GRACE = Duration.ofMinutes(30);

    private final TradeLedger ledger;
    private final List<Leg> legs = new ArrayList<>();
    // ─── Config ───────────────────────────────────────────────────────────────
    private final BigDecimal targetPrice;
    private final BigDecimal maxSpendPerDay;
    private final long entryWindowMinutes;
    private final BigDecimal takeProfitMultiplier;
    private final long exitPollMs;

    public ApplyStrat7(KalshiService kalshiService, OrderExecutor orderExecutor, PolymarketUsService polymarket,
                       TradeLedger ledger,
                       @Value("${strat7.dryRun}") boolean dryRun,
                       @Value("${strat7.kalshi.side:yes}") String kalshiSide,
                       @Value("${strat7.polymarket.enabled:false}") boolean polymarketEnabled,
                       @Value("${strat7.polymarket.side:no}") String polymarketSide,
                       @Value("${strat7.polymarket.dryRun:true}") boolean polymarketDryRun,
                       @Value("${strat7.targetPrice}") BigDecimal targetPrice,
                       @Value("${strat7.maxSpendPerDay}") BigDecimal maxSpendPerDay,
                       @Value("${strat7.entryWindowMinutes}") long entryWindowMinutes,
                       @Value("${strat7.takeProfitMultiplier}") BigDecimal takeProfitMultiplier,
                       @Value("${strat7.exitPollMs}") long exitPollMs) {
        this.ledger = ledger;
        this.targetPrice = targetPrice;
        this.maxSpendPerDay = maxSpendPerDay;
        this.entryWindowMinutes = entryWindowMinutes;
        this.takeProfitMultiplier = takeProfitMultiplier;
        this.exitPollMs = exitPollMs;
        legs.add(new Leg(new KalshiDailyVenue(kalshiService, orderExecutor, side(kalshiSide)), dryRun));
        if (polymarketEnabled) {
            legs.add(new Leg(new PolymarketDailyVenue(polymarket, side(polymarketSide)), polymarketDryRun));
        }
    }

    private static String side(String s) {
        String side = s.trim().toLowerCase();
        if (!side.equals("yes") && !side.equals("no")) {
            throw new IllegalArgumentException("Strat7 side must be yes or no, got " + s);
        }
        return side;
    }

    @PostConstruct
    public void logStartupConfig() {
        for (Leg leg : legs) {
            if (!leg.dryRun && !leg.venue.canTrade()) {
                throw new IllegalStateException("Strat7 " + leg.venue.name()
                        + " is live but has no API key: set POLYMARKET_KEY_ID and POLYMARKET_SECRET_KEY, or keep strat7.polymarket.dryRun=true");
            }
            log.info("ApplyStrat7 (daily) [{}] {} | buy first {} at <= ${} | max ${} per day = {} contracts | first {} min after the daily ladder opens | {}",
                    leg.venue.name(), leg.dryRun ? "DRY RUN" : "LIVE", leg.venue.side().toUpperCase(), targetPrice,
                    maxSpendPerDay, contractsPerDay(), entryWindowMinutes,
                    takeProfitMultiplier.signum() > 0
                            ? "exit: maker sell at " + takeProfitMultiplier + "x entry, checked every " + exitPollMs + "ms, else hold to settlement"
                            : "exit: hold to settlement");
        }
        if (legs.size() == 1) {
            log.info("ApplyStrat7 (daily) — Polymarket US off (strat7.polymarket.enabled=false): Kalshi only");
        }
    }

    @Scheduled(fixedDelayString = "${strat7.scanMs}")
    public synchronized void scan() {
        LocalDate close = dailyCloseDate(ZonedDateTime.now(ET));
        for (Leg leg : legs) {
            try {
                leg.scan(close);
            } catch (Exception e) {
                // One venue failing must not stop the other
                log.error("Strat7 [{}] — scan failed", leg.venue.name(), e);
            }
        }
    }

    // ─── Shared rules ─────────────────────────────────────────────────────────

    /**
     * Close date of the newest daily ladder: the first 5pm ET close more than 65 minutes away, so it moves to
     * tomorrow's at 3:55pm, 5 minutes before tomorrow's ladder is listed.
     */
    static LocalDate dailyCloseDate(ZonedDateTime now) {
        ZonedDateTime nowET = now.withZoneSameInstant(ET);
        ZonedDateTime close = dailyClose(nowET.toLocalDate());
        if (!close.isAfter(nowET.plusMinutes(65))) {
            close = close.plusDays(1);
        }
        return close.toLocalDate();
    }

    /** 5pm ET on that date: when the daily ladder settles and trading stops. */
    static ZonedDateTime dailyClose(LocalDate closeDate) {
        return closeDate.atTime(17, 0).atZone(ET);
    }

    /** First strike whose side's ask is at most target: the lowest strike for YES, the highest for NO. */
    static Optional<DailyVenue.DailyStrike> firstAtTarget(List<DailyVenue.DailyStrike> ladder, String side,
                                                          BigDecimal target) {
        Comparator<DailyVenue.DailyStrike> byStrike = Comparator.comparingDouble(DailyVenue.DailyStrike::strike);
        var qualifying = ladder.stream()
                .filter(s -> s.ask() != null && s.ask().signum() > 0 && s.ask().compareTo(target) <= 0);
        return side.equals("yes") ? qualifying.min(byStrike) : qualifying.max(byStrike);
    }

    /** entry x multiplier, rounded up to a whole cent, at most 0.99. */
    static BigDecimal exitTarget(BigDecimal entry, BigDecimal multiplier) {
        return entry.multiply(multiplier).setScale(2, RoundingMode.UP).min(MAX_PRICE);
    }

    /** The whole daily budget goes to the one side, per venue. */
    int contractsPerDay() {
        return maxSpendPerDay.divideToIntegralValue(targetPrice).intValue();
    }

    // ─── One venue ────────────────────────────────────────────────────────────

    /** Strat7 on one exchange: today's buying plus any held positions. Guarded by the outer "this". */
    private final class Leg {
        final DailyVenue venue;
        final boolean dryRun;
        final String tag;
        // Today's buying
        String eventId;
        LocalDate closeDate;
        OffsetDateTime eventOpenTime;
        boolean buyingDone;
        int remainingToBuy;
        DailyVenue.DailyStrike bought;
        int boughtContracts;
        BigDecimal boughtCost = BigDecimal.ZERO;
        /** Yesterday's position can still be open (until 5pm) when today's buying starts at 4pm. */
        final List<Position> positions = new ArrayList<>();

        Leg(DailyVenue venue, boolean dryRun) {
            this.venue = venue;
            this.dryRun = dryRun;
            this.tag = "Strat7 [" + venue.name() + "]";
        }

        String side() {
            return venue.side();
        }

        String SIDE() {
            return venue.side().toUpperCase();
        }

        void scan(LocalDate close) {
            manageExits();
            String id = venue.eventId(close);
            if (!id.equals(eventId)) {
                startDay(id, close);
            }
            if (buyingDone) {
                return;
            }
            // Once the open time is known, skip REST calls entirely outside the window
            if (eventOpenTime != null && Instant.now().isAfter(windowEnd())) {
                finishBuying();
                return;
            }
            List<DailyVenue.DailyStrike> ladder;
            try {
                ladder = venue.ladder(eventId);
            } catch (DailyVenue.NotListedException e) {
                // Tomorrow's ladder is looked up from 3:55pm but only listed at ~4pm
                if (Instant.now().isAfter(listingDeadline())) {
                    log.info("{} — {} still not listed {} min after its entry window; nothing to buy today",
                            tag, eventId, LISTING_GRACE.toMinutes());
                    buyingDone = true;
                } else {
                    log.debug("{} — {} not listed yet", tag, eventId);
                }
                return;
            } catch (Exception e) {
                log.warn("{} — failed to load {}: {}", tag, eventId, e.getMessage());
                return;
            }
            if (ladder.isEmpty()) {
                return; // listed without strikes yet, retry next scan
            }
            if (eventOpenTime == null) {
                // Polymarket US creates the event at 4:00pm and opens its strikes a few minutes later
                eventOpenTime = ladder.stream().map(DailyVenue.DailyStrike::openTime).filter(Objects::nonNull)
                        .min(Comparator.naturalOrder()).orElse(OffsetDateTime.now());
                if (Instant.now().isAfter(windowEnd())) {
                    // e.g. app started after the window
                    log.info("{} — {} opened at {}, more than {} min ago; nothing to buy until the next daily ladder",
                            tag, eventId, eventOpenTime, entryWindowMinutes);
                    buyingDone = true;
                    return;
                }
            }
            firstAtTarget(ladder, side(), targetPrice).ifPresent(this::buy);
        }

        void startDay(String id, LocalDate close) {
            if (eventId != null && !buyingDone) {
                finishBuying();
            }
            eventId = id;
            closeDate = close;
            eventOpenTime = null;
            remainingToBuy = contractsPerDay();
            buyingDone = remainingToBuy <= 0;
            bought = null;
            boughtContracts = 0;
            boughtCost = BigDecimal.ZERO;
            if (close.getDayOfWeek() == DayOfWeek.FRIDAY) {
                log.info("{} — {} would close on a Friday: no new daily ladder then (the weekly owns that expiry); nothing to buy today",
                        tag, id);
                buyingDone = true;
                return;
            }
            log.info("{} — watching {} | buying up to {} {} at <= ${} within {} min of it opening",
                    tag, id, remainingToBuy, SIDE(), targetPrice, entryWindowMinutes);
        }

        /** Entry window over (or budget spent): report what's left unbought and start the exit. */
        void finishBuying() {
            buyingDone = true;
            if (remainingToBuy > 0) {
                log.info("{} — entry window over for {}, {} {} contracts left unbought", tag, eventId, remainingToBuy, SIDE());
            }
            if (boughtContracts <= 0) {
                log.info("{} — no position in {} today", tag, eventId);
                return;
            }
            BigDecimal entry = boughtCost.divide(BigDecimal.valueOf(boughtContracts), 4, RoundingMode.HALF_UP);
            OffsetDateTime closeTime = bought.closeTime() != null ? bought.closeTime() : dailyClose(closeDate).toOffsetDateTime();
            if (takeProfitMultiplier.signum() <= 0) {
                log.info("{} — holding {} {} x{} @ {} to settlement (no take profit)", tag, SIDE(), bought.marketId(),
                        boughtContracts, entry);
                ledger.holdToSettlement(venue.strategyName(), bought.marketId(), side(), boughtContracts, entry, closeTime);
                return;
            }
            Position p = new Position(bought.marketId(), eventId, closeTime, entry, exitTarget(entry, takeProfitMultiplier),
                    boughtContracts);
            positions.add(p);
            log.info("{} — holding {} {} (strike ${}) x{} @ {} | take profit at {} | closes {}", tag, SIDE(), p.marketId,
                    bought.strike(), p.contracts, p.entryPrice, p.target, p.closeTime);
            if (!dryRun) {
                placeExit(p);
            }
        }

        Instant listingDeadline() {
            return dailyClose(closeDate).minus(LISTED_BEFORE_CLOSE)
                    .plusMinutes(entryWindowMinutes).plus(LISTING_GRACE).toInstant();
        }

        Instant windowEnd() {
            return eventOpenTime.toInstant().plusSeconds(entryWindowMinutes * 60);
        }

        // ─── Entry ────────────────────────────────────────────────────────────

        /** Every buy of the day goes to the first strike it filled on, so the position stays in one market. */
        void buy(DailyVenue.DailyStrike strike) {
            if (bought != null && !bought.marketId().equals(strike.marketId())) {
                log.debug("{} — first {} at <= ${} is now {}, staying on {}", tag, SIDE(), targetPrice,
                        strike.marketId(), bought.marketId());
                return;
            }
            DailyVenue.Fill fill;
            String askSize = strike.askSize();
            if (dryRun) {
                DailyVenue.Quote ask;
                try {
                    ask = venue.bestAsk(strike);
                } catch (Exception e) {
                    log.debug("{} — failed to read the ask of {}: {}", tag, strike.marketId(), e.getMessage());
                    return;
                }
                if (ask == null || ask.price().compareTo(targetPrice) > 0) {
                    return; // moved since the ladder was read
                }
                askSize = String.valueOf(ask.size());
                fill = new DailyVenue.Fill(Math.min(remainingToBuy, ask.size()), ask.price(), BigDecimal.ZERO);
            } else {
                try {
                    fill = venue.buy(strike, remainingToBuy, targetPrice);
                } catch (Exception e) {
                    // Unknown whether (or how much) it filled — don't risk buying twice.
                    log.error("{} — BUY {} {} x{} @ {} failed or unreadable, stopping for the day; check the position on {}",
                            tag, SIDE(), strike.marketId(), remainingToBuy, targetPrice, venue.name(), e);
                    finishBuying();
                    return;
                }
            }
            if (fill.filled() <= 0) {
                log.debug("{} — BUY {} {} x{} @ {} got no fill, retrying next scan", tag, SIDE(), strike.marketId(),
                        remainingToBuy, targetPrice);
                return;
            }
            BigDecimal price = fill.price() == null ? targetPrice : fill.price();
            if (price.compareTo(targetPrice) > 0) {
                log.warn("{} — fill price {} is above the {} limit: check how {} reports fill prices", tag, price,
                        targetPrice, venue.name());
            }
            remainingToBuy -= fill.filled();
            bought = strike;
            boughtContracts += fill.filled();
            boughtCost = boughtCost.add(price.multiply(BigDecimal.valueOf(fill.filled())));
            ledger.buy(venue.strategyName(), strike.marketId(), side(), fill.filled(), price, fill.fee(),
                    dryRun ? "dry run" : "");
            log.info("{} — {}BUY {} {} (strike ${}) | filled {} @ {} | ask {} x{} | {} left to buy", tag,
                    dryRun ? "DRY RUN " : "", SIDE(), strike.marketId(), strike.strike(), fill.filled(), price,
                    strike.ask(), askSize, remainingToBuy);
            if (remainingToBuy <= 0) {
                finishBuying();
            }
        }

        // ─── Exit ─────────────────────────────────────────────────────────────

        void manageExits() {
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

        /** Sells everything left at the target: immediate-or-cancel if the bid is already there, else post-only. */
        void placeExit(Position p) {
            BigDecimal bid = currentBid(p);
            if (bid != null && bid.compareTo(p.target) >= 0) {
                takerExit(p);
                return;
            }
            try {
                p.exitOrderId = venue.restSell(p.marketId, p.remaining, p.target);
                p.exitSold = 0;
                p.exitFeesBooked = BigDecimal.ZERO;
                log.info("{} — take profit resting: sell {} {} x{} @ {} | order {}", tag, SIDE(), p.marketId,
                        p.remaining, p.target, p.exitOrderId);
            } catch (Exception e) {
                // e.g. post-only rejected because the bid just reached the target: next poll sells as taker
                log.warn("{} — take-profit sell not placed ({}), retrying in {}ms", tag, e.getMessage(), exitPollMs);
            }
        }

        void takerExit(Position p) {
            DailyVenue.Fill fill;
            try {
                fill = venue.sell(p.marketId, p.remaining, p.target);
            } catch (Exception e) {
                log.warn("{} — exit SELL {} {} x{} @ {} failed ({}), retrying in {}ms", tag, SIDE(), p.marketId,
                        p.remaining, p.target, e.getMessage(), exitPollMs);
                return;
            }
            if (fill.filled() <= 0) {
                log.debug("{} — exit SELL {} {} x{} @ {} got no fill, retrying in {}ms", tag, SIDE(), p.marketId,
                        p.remaining, p.target, exitPollMs);
                return;
            }
            close(p, fill.price() == null ? p.target : fill.price(), fill.filled(), "take profit, taker exit at target",
                    fill.fee());
        }

        /** Books exit fills not yet counted; clears the order once it can't fill any more so it's re-placed. */
        void syncExit(Position p) {
            DailyVenue.OrderState order;
            try {
                order = venue.order(p.exitOrderId);
            } catch (Exception e) {
                log.debug("{} — could not read exit order {}: {}", tag, p.exitOrderId, e.getMessage());
                return; // a just-placed order can 404 briefly; retry next poll
            }
            if (order == null) {
                return;
            }
            int newlySold = order.filledTotal() - p.exitSold;
            if (newlySold > 0) {
                BigDecimal fee = order.feesTotal().subtract(p.exitFeesBooked);
                p.exitSold = order.filledTotal();
                p.exitFeesBooked = order.feesTotal();
                close(p, p.target, newlySold, "take profit, maker exit filled", fee);
            }
            if (positions.contains(p) && order.done()) {
                log.info("{} — exit order {} is {} with {} left", tag, p.exitOrderId, order.status(), p.remaining);
                p.exitOrderId = null;
            }
        }

        /** Dry run: the resting sell fills once the bid reaches the target. */
        void simulateExit(Position p) {
            BigDecimal bid = currentBid(p);
            if (bid != null && bid.compareTo(p.target) >= 0) {
                close(p, p.target, p.remaining, "take profit, maker exit filled (simulated)", BigDecimal.ZERO);
            }
        }

        /** The side's best bid in the position's market, or null if unknown. */
        BigDecimal currentBid(Position p) {
            try {
                return venue.ladder(p.eventId).stream()
                        .filter(s -> p.marketId.equals(s.marketId())).findFirst()
                        .map(DailyVenue.DailyStrike::bid).orElse(null);
            } catch (Exception e) {
                log.debug("{} — failed to load {}: {}", tag, p.eventId, e.getMessage());
                return null;
            }
        }

        /** Books `contracts` sold at `price`; once nothing is left, the trade is done and we're out of the event. */
        void close(Position p, BigDecimal price, int contracts, String why, BigDecimal fee) {
            ledger.sell(venue.strategyName(), p.marketId, side(), contracts, price, p.entryPrice, fee, why);
            BigDecimal pnl = price.subtract(p.entryPrice).multiply(BigDecimal.valueOf(contracts));
            p.realizedPnl = p.realizedPnl.add(pnl);
            p.remaining -= contracts;
            log.info("{} — {}SOLD {} {} x{} @ {} ({}) | entry {} | P&L ${} before fees{}", tag, dryRun ? "DRY RUN " : "",
                    SIDE(), p.marketId, contracts, price, why, p.entryPrice, String.format("%+.2f", pnl),
                    p.remaining > 0 ? " | " + p.remaining + " left" : "");
            if (p.remaining <= 0) {
                log.info("{} — TRADE DONE {} | took profit, out of the event | total P&L ${} before fees",
                        tag, p.marketId, String.format("%+.2f", p.realizedPnl));
                positions.remove(p);
            }
        }

        /** Market closed without the take profit filling: the rest settles at $1 or $0. */
        void holdRestToSettlement(Position p) {
            positions.remove(p);
            log.info("{} — {} closed, take profit {} not reached for {} of {} | holding them to settlement | realized P&L ${} before fees",
                    tag, p.marketId, p.target, p.remaining, p.contracts, String.format("%+.2f", p.realizedPnl));
            ledger.holdToSettlement(venue.strategyName(), p.marketId, side(), p.remaining, p.entryPrice, p.closeTime);
        }
    }

    private static final class Position {
        final String marketId;
        final String eventId;
        final OffsetDateTime closeTime;
        final BigDecimal entryPrice;
        final BigDecimal target;
        final int contracts;
        int remaining;
        String exitOrderId;
        /** Fills of the current exit order already booked (its filled count is a running total). */
        int exitSold;
        BigDecimal exitFeesBooked = BigDecimal.ZERO;
        long nextPollMillis;
        BigDecimal realizedPnl = BigDecimal.ZERO;

        Position(String marketId, String eventId, OffsetDateTime closeTime, BigDecimal entryPrice, BigDecimal target,
                 int contracts) {
            this.marketId = marketId;
            this.eventId = eventId;
            this.closeTime = closeTime;
            this.entryPrice = entryPrice;
            this.target = target;
            this.contracts = contracts;
            this.remaining = contracts;
        }
    }
}
