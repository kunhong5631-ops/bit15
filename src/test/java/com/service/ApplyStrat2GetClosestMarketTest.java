//package com.service;
//
//import com.fasterxml.jackson.databind.JsonNode;
//import com.fasterxml.jackson.databind.ObjectMapper;
//import com.model.kalshi.Market;
//import org.junit.jupiter.api.BeforeEach;
//import org.junit.jupiter.api.Test;
//import org.springframework.test.util.ReflectionTestUtils;
//
//import java.io.InputStream;
//import java.util.List;
//
//import static org.junit.jupiter.api.Assertions.*;
//
/// **
// * Tests getClosestMarket() against a real Kalshi hourly-event JSON response
// * (see src/test/resources/kalshi-event-sample.json), which contains 5 markets
// * with strikes spaced $100 apart: 54099.99, 54199.99, 54299.99, 54399.99, 54499.99.
// */
//class ApplyStrat2GetClosestMarketTest {
//    private ApplyStrat2 applyStrat2;
//    private List<Market> markets;
//
//    @BeforeEach
//    void setUp() throws Exception {
//        // ApplyStrat2's other collaborators aren't exercised by this test,
//        // so mocks aren't needed - nulls are fine since getClosestMarket()
//        // doesn't touch fetchCrypto/kalshiService/volatilityEstimator.
//        applyStrat2 = new ApplyStrat2(null, null, null);
//        markets = loadMarketsFromFixture();
//        assertEquals(5, markets.size(), "fixture should contain 5 markets");
//    }
//
//    private List<Market> loadMarketsFromFixture() throws Exception {
//        ObjectMapper mapper = new ObjectMapper();
//        try (InputStream is = getClass().getClassLoader()
//                .getResourceAsStream("kalshi-event-sample.json")) {
//            assertNotNull(is, "kalshi-event-sample.json must be on the test classpath " +
//                    "(place it in src/test/resources/)");
//            JsonNode root = mapper.readTree(is);
//            JsonNode marketsNode = root.get("markets");
//            return mapper.convertValue(marketsNode, mapper.getTypeFactory()
//                    .constructCollectionType(List.class, Market.class));
//        }
//    }
//
//    private Market invokeGetClosestMarket(List<Market> markets, double price) {
//        return (Market) ReflectionTestUtils.invokeMethod(applyStrat2, "getClosestMarket", markets, price);
//    }
//
//    @Test
//    void returnsExactMatch_whenPriceEqualsAStrike() {
//        Market result = invokeGetClosestMarket(markets, 54299.99);
//        assertEquals(54299.99, result.getFloor_strike(), 0.001);
//    }
//
//    @Test
//    void picksHigherStrike_whenPriceIsCloserToUpperNeighbor() {
//        // 54150.00 is 50.01 from 54099.99 but only 49.99 from 54199.99
//        Market result = invokeGetClosestMarket(markets, 54150.00);
//        assertEquals(54199.99, result.getFloor_strike(), 0.001);
//    }
//
//    @Test
//    void picksLowerStrike_whenPriceIsCloserToLowerNeighbor() {
//        // 54350.00 is 50.01 from 54399.99 but only 49.99 from 54299.99
//        Market result = invokeGetClosestMarket(markets, 54350.00);
//        assertEquals(54299.99, result.getFloor_strike(), 0.001);
//    }
//
//    @Test
//    void picksHighestStrike_whenPriceIsAboveAllStrikes() {
//        Market result = invokeGetClosestMarket(markets, 60_000.00);
//        assertEquals(54499.99, result.getFloor_strike(), 0.001);
//    }
//
//    @Test
//    void picksLowestStrike_whenPriceIsBelowAllStrikes() {
//        Market result = invokeGetClosestMarket(markets, 1_000.00);
//        assertEquals(54099.99, result.getFloor_strike(), 0.001);
//    }
//
//    @Test
//    void returnsNull_whenMarketListIsEmpty() {
//        assertNull(invokeGetClosestMarket(List.of(), 54200.00));
//    }
//
//    @Test
//    void returnsNull_whenMarketListIsNull() {
//        assertNull(invokeGetClosestMarket(null, 54200.00));
//    }
//}