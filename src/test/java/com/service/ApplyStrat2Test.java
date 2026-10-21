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
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Strike selection against a real Kalshi hourly event (src/test/resources/kalshi-event-sample.json):
 * YES asks hit 0.01 from the $65,100 strike upward, NO asks are 0.01 from $64,300 downward.
 */
class ApplyStrat2Test {
    private ApplyStrat2 strat;
    private List<Market> markets;

    @BeforeEach
    void setUp() throws Exception {
        strat = new ApplyStrat2(null, null);
        ReflectionTestUtils.setField(strat, "targetPrice", new BigDecimal("0.01"));
        ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());
        try (InputStream is = getClass().getClassLoader().getResourceAsStream("kalshi-event-sample.json")) {
            JsonNode root = mapper.readTree(is);
            markets = mapper.convertValue(root.get("markets"),
                    mapper.getTypeFactory().constructCollectionType(List.class, Market.class));
        }
    }

    @Test
    void firstYesAtOneCentIsLowestStrikePricedThere() {
        Market yes = strat.firstYesAtTarget(markets).orElseThrow();
        assertEquals("KXBTCD-26JUL1919-T65099.99", yes.getTicker());
    }

    @Test
    void firstNoAtOneCentIsHighestStrikePricedThere() {
        Market no = strat.firstNoAtTarget(markets).orElseThrow();
        assertEquals("KXBTCD-26JUL1919-T64299.99", no.getTicker());
    }

    @Test
    void hourlyBudgetIsSplitEvenlyBetweenSides() {
        ReflectionTestUtils.setField(strat, "maxSpendPerHour", new BigDecimal("2.00"));
        assertEquals(100, (int) ReflectionTestUtils.invokeMethod(strat, "contractsPerSide")); // $1 per side @ 1c
        ReflectionTestUtils.setField(strat, "maxSpendPerHour", new BigDecimal("0.05"));
        assertEquals(2, (int) ReflectionTestUtils.invokeMethod(strat, "contractsPerSide"));   // $0.025 per side -> 2 whole contracts
    }

    @Test
    void nothingQualifiesWhenTargetIsBelowEveryAsk() {
        ReflectionTestUtils.setField(strat, "targetPrice", new BigDecimal("0.005"));
        assertTrue(strat.firstYesAtTarget(markets).isEmpty());
        assertTrue(strat.firstNoAtTarget(markets).isEmpty());
    }
}
