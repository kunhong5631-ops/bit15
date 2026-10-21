package com.service;

import com.model.kalshi.*;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/**
 * Hourly tail-ticket strategy on the BTC 1-hour markets (KXBTCD).
 *
 * Each hourly event has one "BTC at or above $X" market per strike. YES gets cheaper as the
 * strike rises and NO gets cheaper as it falls. At the start of every hour (within
 * entryWindowMinutes of the event opening) this buys:
 *  - YES on the first (lowest) strike whose YES ask is at most targetPrice (e.g. 1c), and
 *  - NO on the first (highest) strike whose NO ask is at most targetPrice,
 * spending at most maxSpendPerHour dollars in total, split evenly between the two sides.
 * Both are held to settlement.
 */
@Slf4j
@Service
@Profile("one-hour")
@RequiredArgsConstructor
public class ApplyStrat2 {
    private final KalshiService kalshiService;
    private final OrderExecutor orderExecutor;
    // ─── Config ───────────────────────────────────────────────────────────────
    @Value("${strat.hourly.targetPrice}")
    private BigDecimal targetPrice;
    @Value("${strat.hourly.maxSpendPerHour}")
    private BigDecimal maxSpendPerHour;
    @Value("${strat.hourly.entryWindowMinutes}")
    private long entryWindowMinutes;
    // ─── State (guarded by "this") ────────────────────────────────────────────
    private String eventTicker;
    private OffsetDateTime eventOpenTime;
    private Leg yesLeg;
    private Leg noLeg;

    /** One side's buying for the current hour. */
    private static final class Leg {
        final String side;
        int remaining;
        boolean done;

        Leg(String side, int contracts) {
            this.side = side;
            this.remaining = contracts;
            this.done = contracts <= 0;
        }
    }

    @PostConstruct
    public void logStartupConfig() {
        log.info("ApplyStrat2 (one-hour) initialized | buy first YES/NO at <= ${} | max ${} per hour = {} contracts per side | first {} min of each hour",
                targetPrice, maxSpendPerHour, contractsPerSide(), entryWindowMinutes);
    }

    // ─── Scan ─────────────────────────────────────────────────────────────────

    @Scheduled(fixedDelayString = "${strat.hourly.scanMs}")
    public synchronized void scan() {
        String latest = kalshiService.latestBtc1HourEventTicker();
        if (!latest.equals(eventTicker)) {
            startHour(latest);
        }
        if (yesLeg.done && noLeg.done) {
            return;
        }
        // Once the open time is known, skip REST calls entirely outside the window
        if (eventOpenTime != null && Instant.now().isAfter(windowEnd())) {
            closeWindow();
            return;
        }
        List<Market> markets;
        try {
            markets = kalshiService.getEventMarkets(eventTicker);
        } catch (Exception e) {
            log.warn("Hourly — failed to load {}: {}", eventTicker, e.getMessage());
            return;
        }
        if (markets.isEmpty()) {
            return; // not listed yet, retry next scan
        }
        if (eventOpenTime == null) {
            eventOpenTime = markets.getFirst().getOpen_time();
            if (Instant.now().isAfter(windowEnd())) {
                closeWindow(); // e.g. app started mid-hour
                return;
            }
        }
        if (!yesLeg.done) {
            firstYesAtTarget(markets).ifPresent(m -> buy(yesLeg, m));
        }
        if (!noLeg.done) {
            firstNoAtTarget(markets).ifPresent(m -> buy(noLeg, m));
        }
    }

    private void startHour(String ticker) {
        eventTicker = ticker;
        eventOpenTime = null;
        int contracts = contractsPerSide();
        yesLeg = new Leg("yes", contracts);
        noLeg = new Leg("no", contracts);
        log.info("Hourly — new event {} | buying up to {} YES and {} NO at <= ${}",
                ticker, contracts, contracts, targetPrice);
    }

    private void closeWindow() {
        for (Leg leg : List.of(yesLeg, noLeg)) {
            if (!leg.done) {
                log.info("Hourly — entry window over for {}, {} {} contracts left unbought",
                        eventTicker, leg.remaining, leg.side.toUpperCase());
                leg.done = true;
            }
        }
    }

    // ─── Market selection ─────────────────────────────────────────────────────

    /** Lowest strike whose YES can be bought at or below targetPrice. */
    Optional<Market> firstYesAtTarget(List<Market> markets) {
        return markets.stream()
                .filter(this::isAboveMarket)
                .filter(m -> atOrBelowTarget(m.getYes_ask_dollars()))
                .min(Comparator.comparingDouble(Market::getFloor_strike));
    }

    /** Highest strike whose NO can be bought at or below targetPrice. */
    Optional<Market> firstNoAtTarget(List<Market> markets) {
        return markets.stream()
                .filter(this::isAboveMarket)
                .filter(m -> atOrBelowTarget(m.getNo_ask_dollars()))
                .max(Comparator.comparingDouble(Market::getFloor_strike));
    }

    private boolean isAboveMarket(Market m) {
        return "greater".equals(m.getStrike_type()) && m.getFloor_strike() != null;
    }

    /** Ask exists (> 0) and is at most targetPrice. */
    private boolean atOrBelowTarget(String askDollars) {
        if (askDollars == null) {
            return false;
        }
        BigDecimal ask = new BigDecimal(askDollars);
        return ask.signum() > 0 && ask.compareTo(targetPrice) <= 0;
    }

    // ─── Orders ───────────────────────────────────────────────────────────────

    /**
     * Immediate-or-cancel buy limited at targetPrice, so it never pays more even if the
     * listed ask moved. Partial/zero fills retry on the next scan while the window is open.
     */
    private void buy(Leg leg, Market market) {
        CreateOrderV2Response response;
        try {
            response = orderExecutor.submit(market.getTicker(), leg.side, "buy", leg.remaining, targetPrice,
                    OrderExecutor.IMMEDIATE_OR_CANCEL);
        } catch (Exception e) {
            // Unknown whether it reached the exchange — don't risk buying twice.
            log.error("Hourly — BUY {} {} x{} @ {} failed, stopping this side for the hour",
                    leg.side, market.getTicker(), leg.remaining, targetPrice, e);
            leg.done = true;
            return;
        }
        int filled = response == null || response.getFillCount() == null
                ? 0 : (int) Math.floor(Double.parseDouble(response.getFillCount()));
        if (filled == 0) {
            log.debug("Hourly — BUY {} {} x{} @ {} got no fill, retrying next scan",
                    leg.side, market.getTicker(), leg.remaining, targetPrice);
            return;
        }
        leg.remaining -= filled;
        leg.done = leg.remaining <= 0;
        log.info("Hourly — BUY {} {} (strike ${}) | filled {} @ avg {} | {} left to buy",
                leg.side.toUpperCase(), market.getTicker(), market.getFloor_strike(), filled,
                response == null ? null : response.getAverageFillPrice(), leg.remaining);
    }

    /** Half the hourly budget goes to each side. */
    private int contractsPerSide() {
        BigDecimal perSide = maxSpendPerHour.divide(BigDecimal.valueOf(2));
        return perSide.divideToIntegralValue(targetPrice).intValue();
    }

    private Instant windowEnd() {
        return eventOpenTime.toInstant().plusSeconds(entryWindowMinutes * 60);
    }
}
