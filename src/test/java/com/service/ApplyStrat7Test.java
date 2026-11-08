package com.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.model.kalshi.Market;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.InputStream;
import java.math.BigDecimal;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Strike selection against a real Kalshi daily event (src/test/resources/kalshi-daily-event-sample.json,
 * KXBTCD-26NOV0817): YES asks reach 0.01 first at $77,999.99, go back up to 2-4c above that, and are
 * 0.01 again from $80,749.99.
 */
class ApplyStrat7Test {
    private static final ZoneId ET = ZoneId.of("America/New_York");
    private ApplyStrat7 strat;
    private List<Market> markets;

    @BeforeEach
    void setUp() throws Exception {
        strat = new ApplyStrat7(null, null, null);
        ReflectionTestUtils.setField(strat, "targetPrice", new BigDecimal("0.01"));
        ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());
        try (InputStream is = getClass().getClassLoader().getResourceAsStream("kalshi-daily-event-sample.json")) {
            JsonNode root = mapper.readTree(is);
            markets = mapper.convertValue(root.get("markets"),
                    mapper.getTypeFactory().constructCollectionType(List.class, Market.class));
        }
    }

    @Test
    void firstYesAtOneCentIsLowestStrikePricedThere() {
        Market yes = strat.firstYesAtTarget(markets).orElseThrow();
        assertEquals("KXBTCD-26NOV0817-T77999.99", yes.getTicker());
    }

    @Test
    void higherTargetPicksALowerStrike() {
        ReflectionTestUtils.setField(strat, "targetPrice", new BigDecimal("0.02"));
        assertEquals("KXBTCD-26NOV0817-T77499.99", strat.firstYesAtTarget(markets).orElseThrow().getTicker());
    }

    @Test
    void nothingQualifiesWhenTargetIsBelowEveryAsk() {
        ReflectionTestUtils.setField(strat, "targetPrice", new BigDecimal("0.005"));
        assertTrue(strat.firstYesAtTarget(markets).isEmpty());
    }

    @Test
    void wholeDailyBudgetGoesToYes() {
        ReflectionTestUtils.setField(strat, "maxSpendPerDay", new BigDecimal("1.00"));
        assertEquals(100, (int) ReflectionTestUtils.invokeMethod(strat, "contractsPerDay"));
        ReflectionTestUtils.setField(strat, "maxSpendPerDay", new BigDecimal("0.055"));
        assertEquals(5, (int) ReflectionTestUtils.invokeMethod(strat, "contractsPerDay"));
    }

    @Test
    void takeProfitTargetIsEntryTimesMultiplierRoundedUpToACent() {
        assertEquals(new BigDecimal("0.10"), ApplyStrat7.exitTarget(new BigDecimal("0.0100"), new BigDecimal("10")));
        assertEquals(new BigDecimal("0.08"), ApplyStrat7.exitTarget(new BigDecimal("0.0075"), new BigDecimal("10"))); // 0.075 -> 0.08
        assertEquals(new BigDecimal("0.99"), ApplyStrat7.exitTarget(new BigDecimal("0.20"), new BigDecimal("10")));
    }

    @Test
    void dailyTickerIsTheFirst5pmCloseMoreThan65MinutesAway() {
        // Nov 7 at 3:54:59pm: still today's 5pm event (it opened yesterday)
        assertEquals("KXBTCD-26NOV0717", KalshiService.btcDailyEventTicker(ZonedDateTime.of(2026, 11, 7, 15, 54, 59, 0, ET)));
        // From 3:55pm: tomorrow's event, which opens at 4pm
        assertEquals("KXBTCD-26NOV0817", KalshiService.btcDailyEventTicker(ZonedDateTime.of(2026, 11, 7, 15, 55, 0, 0, ET)));
        assertEquals("KXBTCD-26NOV0817", KalshiService.btcDailyEventTicker(ZonedDateTime.of(2026, 11, 7, 16, 0, 1, 0, ET)));
        assertEquals("KXBTCD-26NOV0817", KalshiService.btcDailyEventTicker(ZonedDateTime.of(2026, 11, 7, 23, 30, 0, 0, ET)));
        assertEquals("KXBTCD-26NOV0817", KalshiService.btcDailyEventTicker(ZonedDateTime.of(2026, 11, 8, 0, 30, 0, 0, ET)));
    }
}
