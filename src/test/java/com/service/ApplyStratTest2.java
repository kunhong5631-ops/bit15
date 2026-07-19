//package com.service;
//
//import com.model.kalshi.GetEventResponse;
//import com.model.kalshi.Market;
//import com.model.kalshi.Order;
//import org.junit.jupiter.api.BeforeEach;
//import org.junit.jupiter.api.Test;
//import org.junit.jupiter.api.extension.ExtendWith;
//import org.mockito.Mock;
//import org.mockito.junit.jupiter.MockitoExtension;
//import org.springframework.test.util.ReflectionTestUtils;
//
//import java.time.ZoneOffset;
//import java.time.ZonedDateTime;
//import java.util.List;
//
//import static org.junit.jupiter.api.Assertions.*;
//import static org.mockito.ArgumentMatchers.any;
//import static org.mockito.Mockito.*;
//
/// **
// * NOTE: assumes Market/Order are Lombok-style POJOs with setters matching
// * the getter names already used in ApplyStrat2 (e.g. setYes_ask_dollars,
// * setFloor_strike, setClose_time, setTicker). Adjust construction if your
// * actual model classes use a builder or different field names.
// */
//@ExtendWith(MockitoExtension.class)
//class ApplyStratTest2 {
//    @Mock
//    private FetchCrypto fetchCrypto;
//    @Mock
//    private KalshiService kalshiService;
//    @Mock
//    private VolatilityEstimator volatilityEstimator;
//    @Mock
//    private Order mockOrder;
//    private ApplyStrat2 applyStrat2;
//    private static final double YOLO_PRICE_RANGE = 200;
//    private static final double YOLO_MULTIPLIER = 1.5;
//    private static final int YOLO_PRICE_TO_SPEND = 7;
//    private static final double MIN_EDGE = 0.05;
//    private static final double SLIPPAGE_CENTS = 0.02;
//
//    @BeforeEach
//    void setUp() {
//        applyStrat2 = new ApplyStrat2(fetchCrypto, kalshiService, volatilityEstimator);
//        ReflectionTestUtils.setField(applyStrat2, "yoloPriceRange", (int) YOLO_PRICE_RANGE);
//        ReflectionTestUtils.setField(applyStrat2, "yoloMultiplier", YOLO_MULTIPLIER);
//        ReflectionTestUtils.setField(applyStrat2, "yoloPriceToSpend", YOLO_PRICE_TO_SPEND);
//        ReflectionTestUtils.setField(applyStrat2, "minEdge", MIN_EDGE);
//        ReflectionTestUtils.setField(applyStrat2, "slippageCents", SLIPPAGE_CENTS);
//    }
//
//    private Market buildMarket(double floorStrike, String yesAsk, String noAsk, long secondsFromNowToClose) {
//        Market market = new Market();
//        market.setFloor_strike(floorStrike);
//        market.setYes_ask_dollars(yesAsk);
//        market.setNo_ask_dollars(noAsk);
//        market.setClose_time(ZonedDateTime.now(ZoneOffset.UTC).plusSeconds(secondsFromNowToClose).toOffsetDateTime());
//        market.setTicker("KXBTCD-TEST");
//        return market;
//    }
//
//    private GetEventResponse wrapInResponse(List<Market> markets) {
//        GetEventResponse response = new GetEventResponse();
//        response.setMarkets(markets);
//        return response;
//    }
//    // ─── runOnQuarter ───────────────────────────────────────────────────────
//
//    @Test
//    void runOnQuarter_fetchesMarketAndResetsState() {
//        Market market = buildMarket(100_000, "0.50", "0.50", 3600);
//        when(kalshiService.latestBtc1HourEventTicker()).thenReturn("KXBTCD-TEST");
//        when(kalshiService.getBTCEvent("KXBTCD-TEST")).thenReturn(wrapInResponse(List.of(market)));
//        ReflectionTestUtils.setField(applyStrat2, "bought", true);
//        ReflectionTestUtils.setField(applyStrat2, "priceReceived", true);
//        applyStrat2.runOnQuarter();
//        assertFalse((boolean) ReflectionTestUtils.getField(applyStrat2, "bought"));
//        assertFalse((boolean) ReflectionTestUtils.getField(applyStrat2, "priceReceived"));
//        verify(volatilityEstimator).reset();
//    }
//    // ─── runYolo guard conditions ───────────────────────────────────────────
//
//    @Test
//    void runYolo_skipsWhenPriceNotYetReceived() {
//        ReflectionTestUtils.setField(applyStrat2, "priceReceived", false);
//        applyStrat2.runYolo();
//        verify(kalshiService, never()).getBTCEvent(any());
//    }
//
//    @Test
//    void runYolo_skipsWhenMarketNotFound() {
//        ReflectionTestUtils.setField(applyStrat2, "priceReceived", true);
//        when(kalshiService.latestBtc1HourEventTicker()).thenReturn("KXBTCD-TEST");
//        when(kalshiService.getBTCEvent("KXBTCD-TEST")).thenReturn(null);
//        applyStrat2.runYolo();
//        assertFalse((boolean) ReflectionTestUtils.getField(applyStrat2, "bought"));
//    }
//
//    @Test
//    void runYolo_skipsEntryWhenAlreadyBought() {
//        ReflectionTestUtils.setField(applyStrat2, "priceReceived", true);
//        ReflectionTestUtils.setField(applyStrat2, "bought", true);
//        Market market = buildMarket(100_000, "0.50", "0.50", 3600);
//        when(kalshiService.latestBtc1HourEventTicker()).thenReturn("KXBTCD-TEST");
//        when(kalshiService.getBTCEvent("KXBTCD-TEST")).thenReturn(wrapInResponse(List.of(market)));
//        applyStrat2.runYolo();
//        // shouldn't attempt to place a new order since bought=true short-circuits
//        verify(kalshiService, never()).createOrder(any());
//    }
//    // ─── entry decision logic (via public updateBrtiPrice + runYolo) ──────
//
//    @Test
//    void yolo_buysYes_whenYesEdgeExceedsThreshold() {
//        // strike well below current price -> high probYes -> yes underpriced at 0.50
//        Market market = buildMarket(95_000, "0.50", "0.50", 3600);
//        setUpMarketFetch(market);
//        when(volatilityEstimator.sigmaPerSqrtSecond()).thenReturn(0.00003);
//        when(volatilityEstimator.tickCount()).thenReturn(20);
//        when(kalshiService.createOrder(any())).thenReturn(mockOrder);
//        when(mockOrder.getOutcomeSide()).thenReturn("yes");
//        when(mockOrder.getYesPriceDollars()).thenReturn("0.50");
//        when(mockOrder.getFillCountFp()).thenReturn("14");
//        ReflectionTestUtils.setField(applyStrat2, "priceReceived", true);
//        applyStrat2.updateBrtiPrice(100_000.0);
//        applyStrat2.runYolo();
//        verify(kalshiService).createOrder(argThat(req ->
//                req.getTicker().equals("KXBTCD-TEST") && "yes".equals(req.getSide())));
//        assertTrue((boolean) ReflectionTestUtils.getField(applyStrat2, "bought"));
//    }
//
//    @Test
//    void yolo_buysNo_whenNoEdgeExceedsThreshold() {
//        // strike well above current price -> low probYes/high probNo -> no underpriced at 0.50
//        Market market = buildMarket(105_000, "0.50", "0.50", 3600);
//        setUpMarketFetch(market);
//        when(volatilityEstimator.sigmaPerSqrtSecond()).thenReturn(0.00003);
//        when(volatilityEstimator.tickCount()).thenReturn(20);
//        when(kalshiService.createOrder(any())).thenReturn(mockOrder);
//        when(mockOrder.getOutcomeSide()).thenReturn("no");
//        when(mockOrder.getNoPriceDollars()).thenReturn("0.50");
//        when(mockOrder.getFillCountFp()).thenReturn("14");
//        ReflectionTestUtils.setField(applyStrat2, "priceReceived", true);
//        applyStrat2.updateBrtiPrice(100_000.0);
//        applyStrat2.runYolo();
//        verify(kalshiService).createOrder(argThat(req ->
//                req.getTicker().equals("KXBTCD-TEST") && "no".equals(req.getSide())));
//        assertTrue((boolean) ReflectionTestUtils.getField(applyStrat2, "bought"));
//    }
//
//    @Test
//    void yolo_skipsBuy_whenNoEdgeClearsThreshold() {
//        // price sits right at strike with very low volatility -> probs land near 50/50,
//        // and asks priced right at ~0.50 too -> edge should be near zero, below minEdge
//        Market market = buildMarket(100_000, "0.50", "0.50", 3600);
//        setUpMarketFetch(market);
//        when(volatilityEstimator.sigmaPerSqrtSecond()).thenReturn(0.0000001);
//        when(volatilityEstimator.tickCount()).thenReturn(20);
//        ReflectionTestUtils.setField(applyStrat2, "priceReceived", true);
//        applyStrat2.updateBrtiPrice(100_000.0);
//        applyStrat2.runYolo();
//        verify(kalshiService, never()).createOrder(any());
//        assertFalse((boolean) ReflectionTestUtils.getField(applyStrat2, "bought"));
//    }
//
//    @Test
//    void yolo_skips_whenSigmaIsNull() {
//        Market market = buildMarket(95_000, "0.10", "0.90", 3600);
//        setUpMarketFetch(market);
//        when(volatilityEstimator.sigmaPerSqrtSecond()).thenReturn(null);
//        when(volatilityEstimator.tickCount()).thenReturn(3);
//        ReflectionTestUtils.setField(applyStrat2, "priceReceived", true);
//        applyStrat2.updateBrtiPrice(100_000.0);
//        applyStrat2.runYolo();
//        verify(kalshiService, never()).createOrder(any());
//    }
//
//    @Test
//    void yolo_skips_whenSecondsRemainingIsZeroOrNegative() {
//        Market market = buildMarket(95_000, "0.10", "0.90", -5); // already closed
//        setUpMarketFetch(market);
//        when(volatilityEstimator.sigmaPerSqrtSecond()).thenReturn(0.00003);
//        when(volatilityEstimator.tickCount()).thenReturn(20);
//        ReflectionTestUtils.setField(applyStrat2, "priceReceived", true);
//        applyStrat2.updateBrtiPrice(100_000.0);
//        applyStrat2.runYolo();
//        verify(kalshiService, never()).createOrder(any());
//    }
//
//    @Test
//    void yolo_skips_whenDistanceToStrikeExceedsRange() {
//        // strike is 10,000 away - far beyond YOLO_PRICE_RANGE of 200
//        Market market = buildMarket(90_000, "0.10", "0.90", 3600);
//        setUpMarketFetch(market);
//        when(volatilityEstimator.sigmaPerSqrtSecond()).thenReturn(0.00003);
//        when(volatilityEstimator.tickCount()).thenReturn(20);
//        ReflectionTestUtils.setField(applyStrat2, "priceReceived", true);
//        applyStrat2.updateBrtiPrice(100_000.0);
//        applyStrat2.runYolo();
//        verify(kalshiService, never()).createOrder(any());
//    }
//
//    private void setUpMarketFetch(Market market) {
//        when(kalshiService.latestBtc1HourEventTicker()).thenReturn("KXBTCD-TEST");
//        when(kalshiService.getBTCEvent("KXBTCD-TEST")).thenReturn(wrapInResponse(List.of(market)));
//    }
//    // ─── helper methods (private - invoked via reflection) ─────────────────
//
//    @Test
//    void getClosestMarket_returnsNearestStrike() {
//        Market low = buildMarket(99_800, "0.5", "0.5", 3600);
//        Market mid = buildMarket(100_000, "0.5", "0.5", 3600);
//        Market high = buildMarket(100_300, "0.5", "0.5", 3600);
//        List<Market> markets = List.of(low, mid, high);
//        Market closest = (Market) ReflectionTestUtils.invokeMethod(
//                applyStrat2, "getClosestMarket", markets, 100_050.0);
//        assertEquals(mid, closest);
//    }
//
//    @Test
//    void getClosestMarket_returnsNullForEmptyList() {
//        Market closest = (Market) ReflectionTestUtils.invokeMethod(
//                applyStrat2, "getClosestMarket", List.of(), 100_000.0);
//        assertNull(closest);
//    }
//
//    @Test
//    void payoutRatio_isInverseOfAskPrice() {
//        double ratio = (double) ReflectionTestUtils.invokeMethod(applyStrat2, "payoutRatio", 0.25);
//        assertEquals(4.0, ratio, 0.0001);
//    }
//
//    @Test
//    void toPriceWithSlippage_addsSlippageAndCapsAt98Cents() {
//        String result = (String) ReflectionTestUtils.invokeMethod(applyStrat2, "toPriceWithSlippage", "0.50");
//        assertEquals("0.5200", result);
//        String capped = (String) ReflectionTestUtils.invokeMethod(applyStrat2, "toPriceWithSlippage", "0.99");
//        assertEquals("0.9800", capped);
//    }
//}