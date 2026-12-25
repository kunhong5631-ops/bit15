package com.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.model.kalshi.Market;
import com.model.polymarket.PmAmount;
import com.model.polymarket.PmEventResponse;
import com.model.polymarket.PmMarket;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Strat7 against real daily ladders:
 * - Kalshi KXBTCD-26NOV0817 (src/test/resources/kalshi-daily-event-sample.json): YES first reaches 0.01 at
 *   $77,999.99; NO is 0.01 from $72,749.99 down to $65,499.99 (and $66,999.99 and below).
 * - Polymarket US btc-above-day-2026-11-08 (polymarket-us-daily-event-sample.json): no NO at 1c; the cheapest NOs
 *   were 2c (YES bid 0.98) on $72,750-$73,500, and 3c up to $73,750.
 */
class ApplyStrat7Test {
    private static final ZoneId ET = ZoneId.of("America/New_York");
    private static final BigDecimal CENT = new BigDecimal("0.01");
    private static List<Market> kalshi;
    private static List<PmMarket> polymarket;

    @BeforeAll
    static void load() throws Exception {
        ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());
        try (InputStream is = ApplyStrat7Test.class.getClassLoader().getResourceAsStream("kalshi-daily-event-sample.json")) {
            JsonNode root = mapper.readTree(is);
            kalshi = mapper.convertValue(root.get("markets"),
                    mapper.getTypeFactory().constructCollectionType(List.class, Market.class));
        }
        try (InputStream is = ApplyStrat7Test.class.getClassLoader().getResourceAsStream("polymarket-us-daily-event-sample.json")) {
            polymarket = mapper.readValue(is, PmEventResponse.class).getEvent().getMarkets();
        }
    }

    // ─── Kalshi ───────────────────────────────────────────────────────────────

    @Test
    void kalshiYesIsTheLowestStrikeAtOneCent() {
        var ladder = KalshiDailyVenue.toStrikes(kalshi, "yes");
        assertEquals("KXBTCD-26NOV0817-T77999.99", ApplyStrat7.firstAtTarget(ladder, "yes", CENT).orElseThrow().marketId());
        assertEquals("KXBTCD-26NOV0817-T77499.99",
                ApplyStrat7.firstAtTarget(ladder, "yes", new BigDecimal("0.02")).orElseThrow().marketId());
    }

    @Test
    void kalshiNoIsTheHighestStrikeAtOneCent() {
        var ladder = KalshiDailyVenue.toStrikes(kalshi, "no");
        var first = ApplyStrat7.firstAtTarget(ladder, "no", CENT).orElseThrow();
        assertEquals("KXBTCD-26NOV0817-T73749.99", first.marketId());
        assertEquals(new BigDecimal("0.0100"), first.ask());
    }

    /**
     * KXBTCD-26NOV0917 (Nov 8, from Kalshi's 1-minute candles): at 4:01pm every strike from $80,500 to $85,000
     * still had its ~80c opening ask, so the only 1c strike was the top one and Strat7 bought it. By 4:22pm the
     * real 1c asks were up from $81,500 (with stale ~40c asks below it). The lowest-1c rule picks the right
     * strike once the ladder is priced, which is what entryDelayMinutes waits for.
     */
    @Test
    void kalshiYesRightAfterTheOpenVsOnceThePricesAreIn() {
        List<DailyVenue.DailyStrike> at401 = List.of(strike(80999.99, "0.80"), strike(81499.99, "0.80"),
                strike(84999.99, "0.80"), strike(85249.99, "0.01"));
        List<DailyVenue.DailyStrike> at425 = List.of(strike(80999.99, "0.40"), strike(81249.99, "0.41"),
                strike(81499.99, "0.01"), strike(81749.99, "0.01"), strike(85249.99, "0.01"));
        assertEquals("T85249.99", ApplyStrat7.firstAtTarget(at401, "yes", CENT).orElseThrow().marketId());
        assertEquals("T81499.99", ApplyStrat7.firstAtTarget(at425, "yes", CENT).orElseThrow().marketId());
    }

    private static DailyVenue.DailyStrike strike(double strike, String ask) {
        return new DailyVenue.DailyStrike("T" + strike, strike, new BigDecimal(ask), null, null, null, null);
    }

    @Test
    void kalshiDailyTicker() {
        KalshiDailyVenue venue = new KalshiDailyVenue(null, null, "yes");
        assertEquals("KXBTCD-26NOV0817", venue.eventId(LocalDate.of(2026, 11, 8)));
        assertEquals("KXBTCD-26DEC0117", venue.eventId(LocalDate.of(2026, 12, 1)));
    }

    // ─── Polymarket US ────────────────────────────────────────────────────────

    @Test
    void polymarketLadderParses() {
        var ladder = PolymarketDailyVenue.toStrikes(polymarket, "no");
        assertEquals(47, ladder.size());
        var s = ladder.stream().filter(x -> x.marketId().endsWith("-73500")).findFirst().orElseThrow();
        assertEquals(73500.0, s.strike());
        assertEquals(new BigDecimal("0.0200"), s.ask()); // 1 - YES bid 0.98
        assertEquals("2026-11-08T22:00Z", s.closeTime().toString()); // 5pm ET
        assertEquals("2026-11-07T21:02:46Z", ladder.stream().map(DailyVenue.DailyStrike::openTime)
                .min(java.util.Comparator.naturalOrder()).orElseThrow().toString());
    }

    @Test
    void polymarketNoAtTarget() {
        var ladder = PolymarketDailyVenue.toStrikes(polymarket, "no");
        assertTrue(ApplyStrat7.firstAtTarget(ladder, "no", CENT).isEmpty()); // nothing at 1c in this snapshot
        assertEquals("cpc-btc-above-day-2026-11-08-73500",
                ApplyStrat7.firstAtTarget(ladder, "no", new BigDecimal("0.02")).orElseThrow().marketId());
        assertEquals("cpc-btc-above-day-2026-11-08-73750",
                ApplyStrat7.firstAtTarget(ladder, "no", new BigDecimal("0.03")).orElseThrow().marketId());
    }

    @Test
    void polymarketEventSlug() {
        assertEquals("btc-above-day-2026-11-08", new PolymarketDailyVenue(null, "no").eventId(LocalDate.of(2026, 11, 8)));
    }

    @Test
    void polymarketFillPriceIsOnTheSideTraded() {
        PmAmount avg = new PmAmount();
        avg.setValue("0.99");
        assertEquals(new BigDecimal("0.01"), PolymarketDailyVenue.sidePrice(avg, false)); // NO = 1 - YES avgPx
        assertEquals(new BigDecimal("0.99"), PolymarketDailyVenue.sidePrice(avg, true));
        assertNull(PolymarketDailyVenue.sidePrice(null, false));
    }

    // ─── Shared rules ─────────────────────────────────────────────────────────

    @Test
    void takeProfitTargetIsEntryTimesMultiplierRoundedUpToACent() {
        assertEquals(new BigDecimal("0.10"), ApplyStrat7.exitTarget(new BigDecimal("0.0100"), new BigDecimal("10")));
        assertEquals(new BigDecimal("0.08"), ApplyStrat7.exitTarget(new BigDecimal("0.0075"), new BigDecimal("10")));
        assertEquals(new BigDecimal("0.99"), ApplyStrat7.exitTarget(new BigDecimal("0.20"), new BigDecimal("10")));
    }

    @Test
    void dailyLadderIsTheFirst5pmCloseMoreThan65MinutesAway() {
        // Nov 7 at 3:54:59pm: still today's ladder (listed yesterday)
        assertEquals(LocalDate.of(2026, 11, 7), ApplyStrat7.dailyCloseDate(ZonedDateTime.of(2026, 11, 7, 15, 54, 59, 0, ET)));
        // From 3:55pm: tomorrow's, which lists at 4pm
        assertEquals(LocalDate.of(2026, 11, 8), ApplyStrat7.dailyCloseDate(ZonedDateTime.of(2026, 11, 7, 15, 55, 0, 0, ET)));
        assertEquals(LocalDate.of(2026, 11, 8), ApplyStrat7.dailyCloseDate(ZonedDateTime.of(2026, 11, 8, 0, 30, 0, 0, ET)));
    }

    @Test
    void entryStartsAtTheClockTimeBeforeTheClose() {
        LocalDate monday = LocalDate.of(2026, 11, 9);
        // 00:00 = the midnight starting the close day, 17h before the 5pm close (ladder listed 4pm the day before)
        assertEquals(ZonedDateTime.of(2026, 11, 9, 0, 0, 0, 0, ET),
                ApplyStrat7.entryStart(monday, java.time.LocalTime.MIDNIGHT));
        assertEquals(ZonedDateTime.of(2026, 11, 9, 9, 30, 0, 0, ET),
                ApplyStrat7.entryStart(monday, java.time.LocalTime.of(9, 30)));
        // From 16:00 it's the evening before, right after the listing
        assertEquals(ZonedDateTime.of(2026, 11, 8, 20, 0, 0, 0, ET),
                ApplyStrat7.entryStart(monday, java.time.LocalTime.of(20, 0)));
        // At midnight the ladder to watch is the one closing that afternoon
        assertEquals(monday, ApplyStrat7.dailyCloseDate(ZonedDateTime.of(2026, 11, 9, 0, 0, 0, 0, ET)));
    }

    @Test
    void entryWindowMustEndBeforeTheSwitchToTomorrowsLadder() {
        assertThrows(IllegalArgumentException.class, () -> new ApplyStrat7(null, null, null, null, true, "yes", false,
                "no", true, CENT, new BigDecimal("2.00"), "15:52", 5, BigDecimal.TEN, 300_000));
    }

    @Test
    void polymarketLegOnlyWhenEnabled() {
        assertEquals(1, legs(false));
        assertEquals(2, legs(true));
    }

    private static int legs(boolean polymarketEnabled) {
        ApplyStrat7 strat = new ApplyStrat7(null, null, null, null, true, "yes", polymarketEnabled, "no", true,
                CENT, new BigDecimal("2.00"), "00:00", 5, BigDecimal.TEN, 300_000);
        assertEquals(200, strat.contractsPerDay());
        return ((List<?>) org.springframework.test.util.ReflectionTestUtils.getField(strat, "legs")).size();
    }
}
