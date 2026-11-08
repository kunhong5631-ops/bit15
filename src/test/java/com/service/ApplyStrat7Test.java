package com.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.model.polymarket.PmAmount;
import com.model.polymarket.PmEventResponse;
import com.model.polymarket.PmMarket;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.InputStream;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Strike selection against a real Polymarket US daily ladder (src/test/resources/polymarket-us-daily-event-sample.json,
 * btc-above-day-2026-11-08, read at ~00:40 ET with BTC near $75,750): no NO was offered at 1c; the cheapest NOs were
 * 2c (YES bid 0.98) on $72,750-$73,500, and 3c up to $73,750.
 */
class ApplyStrat7Test {
    private static final ZoneId ET = ZoneId.of("America/New_York");
    private ApplyStrat7 strat;
    private List<PmMarket> ladder;

    @BeforeEach
    void setUp() throws Exception {
        strat = new ApplyStrat7(null, null);
        ReflectionTestUtils.setField(strat, "targetPrice", new BigDecimal("0.01"));
        ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());
        try (InputStream is = getClass().getClassLoader().getResourceAsStream("polymarket-us-daily-event-sample.json")) {
            ladder = mapper.readValue(is, PmEventResponse.class).getEvent().getMarkets();
        }
    }

    @Test
    void ladderParsesWithStrikesAndOpenTime() {
        assertEquals(47, ladder.size());
        assertTrue(ladder.stream().allMatch(m -> m.isAboveBelow() && m.strike() != null));
        PmMarket m = ladder.stream().filter(x -> x.getSlug().endsWith("-73500")).findFirst().orElseThrow();
        assertEquals(73500.0, m.strike());
        assertEquals(new BigDecimal("0.0200"), m.noAsk()); // 1 - YES bid 0.98
        assertEquals("2026-11-08T22:00Z", m.settlementTime().toString()); // 5pm ET
    }

    @Test
    void nothingAtOneCentInThisSnapshot() {
        assertTrue(strat.firstNoAtTarget(ladder).isEmpty());
    }

    @Test
    void firstNoAtTargetIsTheHighestStrikePricedThere() {
        ReflectionTestUtils.setField(strat, "targetPrice", new BigDecimal("0.02"));
        assertEquals("cpc-btc-above-day-2026-11-08-73500", strat.firstNoAtTarget(ladder).orElseThrow().getSlug());
        ReflectionTestUtils.setField(strat, "targetPrice", new BigDecimal("0.03"));
        assertEquals("cpc-btc-above-day-2026-11-08-73750", strat.firstNoAtTarget(ladder).orElseThrow().getSlug());
    }

    @Test
    void wholeDailyBudgetGoesToNo() {
        ReflectionTestUtils.setField(strat, "maxSpendPerDay", new BigDecimal("2.00"));
        assertEquals(200, (int) ReflectionTestUtils.invokeMethod(strat, "contractsPerDay"));
    }

    @Test
    void takeProfitTargetIsEntryTimesMultiplierRoundedUpToACent() {
        assertEquals(new BigDecimal("0.10"), ApplyStrat7.exitTarget(new BigDecimal("0.0100"), new BigDecimal("10")));
        assertEquals(new BigDecimal("0.08"), ApplyStrat7.exitTarget(new BigDecimal("0.0075"), new BigDecimal("10")));
        assertEquals(new BigDecimal("0.99"), ApplyStrat7.exitTarget(new BigDecimal("0.20"), new BigDecimal("10")));
    }

    @Test
    void noFillPriceIsOneMinusTheYesAvgPx() {
        PmAmount avg = new PmAmount();
        avg.setValue("0.99");
        assertEquals(new BigDecimal("0.01"), ApplyStrat7.noPrice(avg, new BigDecimal("0.05")));
        assertEquals(new BigDecimal("0.05"), ApplyStrat7.noPrice(null, new BigDecimal("0.05")));
    }

    @Test
    void dailyLadderIsTheFirst5pmCloseMoreThan65MinutesAway() {
        // Nov 7 at 3:54:59pm: still today's ladder (listed yesterday)
        assertEquals(LocalDate.of(2026, 11, 7), PolymarketUsService.dailyCloseDate(ZonedDateTime.of(2026, 11, 7, 15, 54, 59, 0, ET)));
        // From 3:55pm: tomorrow's, which lists at 4pm
        assertEquals(LocalDate.of(2026, 11, 8), PolymarketUsService.dailyCloseDate(ZonedDateTime.of(2026, 11, 7, 15, 55, 0, 0, ET)));
        assertEquals(LocalDate.of(2026, 11, 8), PolymarketUsService.dailyCloseDate(ZonedDateTime.of(2026, 11, 8, 0, 30, 0, 0, ET)));
        assertEquals("btc-above-day-2026-11-08", PolymarketUsService.dailyEventSlug(LocalDate.of(2026, 11, 8)));
    }
}
