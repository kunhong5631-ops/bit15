package com.service;

import com.model.kalshi.CreateOrderV2Response;
import com.model.kalshi.KalshiOrderBook;
import com.model.kalshi.Market;
import com.model.kalshi.Order;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Favorite detection, the maker entry and exit, the fair-value stop, and dry-run simulation. */
class ApplyStrat6Test {
    private static final String TICKER = "KXBTC15M-TEST";
    private static final double STRIKE = 100_000.0;
    private OrderExecutor orderExecutor;
    private KalshiService kalshiService;
    private BrtiIndexStream brti;
    private ApplyStrat6 strat;
    private KalshiOrderBook book;

    private static BigDecimal d(String v) {
        return new BigDecimal(v);
    }

    private static CreateOrderV2Response response(int count, String yesLegPrice, String orderId) {
        CreateOrderV2Response r = new CreateOrderV2Response();
        r.setFillCount(count + ".00");
        r.setAverageFillPrice(count == 0 ? null : yesLegPrice);
        r.setOrderId(orderId);
        return r;
    }

    private static Order order(String status, int filled, int remaining) {
        Order o = new Order();
        ReflectionTestUtils.setField(o, "status", status);
        ReflectionTestUtils.setField(o, "fillCountFp", filled + ".00");
        ReflectionTestUtils.setField(o, "remainingCountFp", remaining + ".00");
        return o;
    }

    /** NO book with the given bid/ask (YES side mirrors it). */
    private void noBook(String bid, String ask) {
        book = new KalshiOrderBook(TICKER);
        book.setLevel("no", d(bid), d("100"));
        book.setLevel("yes", BigDecimal.ONE.subtract(d(ask)), d("100"));
    }

    private void spot(double value) {
        when(brti.latest()).thenReturn(new BrtiIndexStream.Tick(System.currentTimeMillis(), value));
    }

    private Object field(String name) {
        return ReflectionTestUtils.getField(strat, name);
    }

    @BeforeEach
    void setUp() {
        orderExecutor = mock(OrderExecutor.class);
        kalshiService = mock(KalshiService.class);
        brti = mock(BrtiIndexStream.class);
        FifteenMinMarketTracker tracker = mock(FifteenMinMarketTracker.class);
        KalshiOrderBookStream bookStream = mock(KalshiOrderBookStream.class);
        strat = new ApplyStrat6(tracker, bookStream, brti, orderExecutor, kalshiService, mock(TradeLedger.class));

        Market market = new Market();
        market.setTicker(TICKER);
        market.setFloor_strike(STRIKE);
        market.setClose_time(OffsetDateTime.now().plusMinutes(8));
        when(tracker.current()).thenReturn(market);
        when(bookStream.getBook(TICKER)).thenAnswer(inv -> book);
        // $10/s vol, 8 min left: BRTI $300 under the strike => fair NO ~0.92
        spot(STRIKE - 300);
        when(brti.sigmaLogPerSecond(anyLong(), anyInt())).thenReturn(0.0001);

        ReflectionTestUtils.setField(strat, "dryRun", false);
        ReflectionTestUtils.setField(strat, "entryStartSecondsLeft", 720L);
        ReflectionTestUtils.setField(strat, "entryStopSecondsLeft", 180L);
        ReflectionTestUtils.setField(strat, "minPrice", 0.70);
        ReflectionTestUtils.setField(strat, "maxPrice", 0.92);
        ReflectionTestUtils.setField(strat, "maxSpread", 0.05);
        ReflectionTestUtils.setField(strat, "improveBid", true);
        ReflectionTestUtils.setField(strat, "minEdge", 0.03);
        ReflectionTestUtils.setField(strat, "yesExtraEdge", 0.02);
        ReflectionTestUtils.setField(strat, "makerFeeRate", 0.0175);
        ReflectionTestUtils.setField(strat, "entryTimeoutSeconds", 60L);
        ReflectionTestUtils.setField(strat, "requoteCooldownSeconds", 5L);
        ReflectionTestUtils.setField(strat, "cancelEdgeBuffer", 0.01);
        ReflectionTestUtils.setField(strat, "idleOrderPollMs", 5000L);
        ReflectionTestUtils.setField(strat, "takeProfit", 0.04);
        ReflectionTestUtils.setField(strat, "stopLoss", 0.10);
        ReflectionTestUtils.setField(strat, "stopSlippage", 0.03);
        ReflectionTestUtils.setField(strat, "exitBySecondsLeft", 60L);
        ReflectionTestUtils.setField(strat, "holdToSettlement", true);
        ReflectionTestUtils.setField(strat, "volMultiplier", 1.0);
        ReflectionTestUtils.setField(strat, "dollarsPerTrade", 5.0);
        ReflectionTestUtils.setField(strat, "momentumWindowSeconds", 45L);
        ReflectionTestUtils.setField(strat, "maxAdverseMoveSigmas", 1.0);
        ReflectionTestUtils.setField(strat, "shortVolWindowSeconds", 60L);
        ReflectionTestUtils.setField(strat, "minShortVolReturns", 30);
        ReflectionTestUtils.setField(strat, "maxVolRatio", 2.0);
    }

    /** Quotes NO at 0.81 (one cent over the 0.80 bid), and the order fills completely. */
    private void enterNoAt81() {
        noBook("0.80", "0.82");
        when(orderExecutor.submitMaker(eq(TICKER), eq("no"), eq("buy"), anyInt(), any()))
                .thenReturn(response(0, null, "buy-1"));
        when(orderExecutor.submitMaker(eq(TICKER), eq("no"), eq("sell"), anyInt(), any()))
                .thenReturn(response(0, null, "exit-1"));
        strat.evaluate();
        verify(orderExecutor).submitMaker(TICKER, "no", "buy", 6, d("0.81")); // floor(5 / 0.81)

        when(kalshiService.getEventOrder("buy-1")).thenReturn(order("executed", 6, 0));
        ReflectionTestUtils.setField(field("entry"), "lastPollMillis", 0L);
        strat.evaluate();
        assertNull(field("entry"));
        assertNotNull(field("position"));
        verify(orderExecutor).submitMaker(TICKER, "no", "sell", 6, d("0.85")); // 0.81 + 0.04
    }

    @Test
    void buysTheFavoriteAsMakerThenSellsAsMakerAtTarget() {
        enterNoAt81();

        when(kalshiService.getEventOrder("exit-1")).thenReturn(order("executed", 6, 0));
        ReflectionTestUtils.setField(field("position"), "lastPollMillis", 0L);
        strat.evaluate();

        assertNull(field("position"), "trade should be closed by the maker fill");
        verify(orderExecutor, never()).submit(any(), any(), any(), anyInt(), any(), any());
        verify(kalshiService, never()).cancelOrder(any(), any());
    }

    @Test
    void quotesOneSubCentTickAboveTheBidWhereTheBookIsInTenthsOfACent() {
        spot(STRIKE - 500); // fair NO ~0.99, so 0.90+ has edge
        ReflectionTestUtils.setField(strat, "maxPrice", 0.94);
        noBook("0.905", "0.910");
        strat.evaluate();
        // not 0.91 (a cent up, which is the ask) or 0.90 (rounded down below the bid)
        verify(orderExecutor).submitMaker(eq(TICKER), eq("no"), eq("buy"), anyInt(),
                argThat(p -> p.compareTo(d("0.906")) == 0));
    }

    @Test
    void joinsTheBestBidUnlessImproveBidIsOn() {
        ReflectionTestUtils.setField(strat, "improveBid", false);
        noBook("0.80", "0.82");
        strat.evaluate();
        verify(orderExecutor).submitMaker(TICKER, "no", "buy", 6, d("0.80")); // floor(5 / 0.80)
    }

    @Test
    void noQuoteWhileBtcIsMovingAgainstTheSide() {
        // NO loses as BTC rises: +$90 in 45s is ~1.35 sigma at $10/s
        long now = System.currentTimeMillis();
        when(brti.recentTicks(45L)).thenReturn(List.of(
                new BrtiIndexStream.Tick(now - 45_000, STRIKE - 390), new BrtiIndexStream.Tick(now, STRIKE - 300)));
        noBook("0.80", "0.82");
        strat.evaluate();
        verify(orderExecutor, never()).submitMaker(any(), any(), any(), anyInt(), any());
    }

    @Test
    void noQuoteWhileShortTermVolSpikes() {
        when(brti.sigmaLogPerSecond(eq(60L), anyInt())).thenReturn(0.0003); // 3x the long-window vol
        noBook("0.80", "0.82");
        strat.evaluate();
        verify(orderExecutor, never()).submitMaker(any(), any(), any(), anyInt(), any());
    }

    @Test
    void noQuoteWithoutEdge() {
        spot(STRIKE); // fair 0.50: the 0.80 favorite is overpriced
        noBook("0.80", "0.82");
        strat.evaluate();
        verify(orderExecutor, never()).submitMaker(any(), any(), any(), anyInt(), any());
    }

    @Test
    void noQuoteOnALongshot() {
        spot(STRIKE + 300); // fair YES ~0.92, but YES is the 0.18 side here — the favorite is NO, overpriced
        noBook("0.80", "0.82");
        strat.evaluate();
        verify(orderExecutor, never()).submitMaker(any(), any(), any(), anyInt(), any());
    }

    @Test
    void cancelsTheBuyWhenTheEdgeDisappears() {
        noBook("0.80", "0.82");
        when(orderExecutor.submitMaker(any(), any(), any(), anyInt(), any())).thenReturn(response(0, null, "buy-1"));
        strat.evaluate();

        spot(STRIKE);
        when(kalshiService.getEventOrder("buy-1")).thenReturn(order("canceled", 0, 0));
        strat.evaluate();

        verify(kalshiService).cancelOrder("buy-1", TICKER);
        assertNull(field("entry"));
        assertNull(field("position"));
    }

    @Test
    void aCancelThatFailsWhileTheBuyIsStillRestingKeepsTrackingIt() {
        noBook("0.80", "0.82");
        when(orderExecutor.submitMaker(any(), any(), any(), anyInt(), any())).thenReturn(response(0, null, "buy-1"));
        strat.evaluate();

        spot(STRIKE); // edge gone
        when(kalshiService.cancelOrder("buy-1", TICKER)).thenThrow(new RuntimeException("Cancel failed 4xx: not_found"));
        when(kalshiService.getEventOrder("buy-1")).thenReturn(order("resting", 0, 6));
        strat.evaluate();
        strat.evaluate();
        assertNotNull(field("entry"), "a buy that may still be resting must not be forgotten");
        verify(orderExecutor, times(1)).submitMaker(any(), any(), eq("buy"), anyInt(), any()); // no second quote

        doReturn(6.0).when(kalshiService).cancelOrder("buy-1", TICKER); // the retry goes through
        when(kalshiService.getEventOrder("buy-1")).thenReturn(order("canceled", 0, 0));
        ReflectionTestUtils.setField(field("entry"), "lastCancelMillis", 0L);
        strat.evaluate();
        assertNull(field("entry"));
        assertNull(field("position"));
    }

    @Test
    void aCancelThatFailsBecauseTheBuyFilledOpensThePosition() {
        noBook("0.80", "0.82");
        when(orderExecutor.submitMaker(any(), any(), eq("buy"), anyInt(), any())).thenReturn(response(0, null, "buy-1"));
        when(orderExecutor.submitMaker(any(), any(), eq("sell"), anyInt(), any())).thenReturn(response(0, null, "exit-1"));
        strat.evaluate();

        spot(STRIKE); // edge gone, but the order already filled
        when(kalshiService.cancelOrder("buy-1", TICKER)).thenThrow(new RuntimeException("Cancel failed 4xx: not_found"));
        when(kalshiService.getEventOrder("buy-1")).thenReturn(order("executed", 6, 0));
        strat.evaluate();

        assertNull(field("entry"));
        assertNotNull(field("position"), "the fill must be managed, not left unrecorded");
        verify(orderExecutor).submitMaker(TICKER, "no", "sell", 6, d("0.85"));
    }

    @Test
    void stopWaitsUntilTheMakerExitIsConfirmedCanceled() {
        enterNoAt81();

        spot(STRIKE + 200); // stop triggers
        ReflectionTestUtils.setField(field("position"), "lastPollMillis", System.currentTimeMillis());
        when(kalshiService.cancelOrder("exit-1", TICKER)).thenThrow(new RuntimeException("Cancel failed 4xx: not_found"));
        when(kalshiService.getEventOrder("exit-1")).thenReturn(order("resting", 0, 6));
        strat.evaluate();
        verify(orderExecutor, never()).submit(any(), any(), eq("sell"), anyInt(), any(), any()); // could oversell

        doReturn(6.0).when(kalshiService).cancelOrder("exit-1", TICKER);
        when(kalshiService.getEventOrder("exit-1")).thenReturn(order("canceled", 0, 0));
        when(orderExecutor.submit(eq(TICKER), eq("no"), eq("sell"), eq(6), any(), eq(OrderExecutor.IMMEDIATE_OR_CANCEL)))
                .thenReturn(response(6, "0.2300", "sell-1"));
        ReflectionTestUtils.setField(field("position"), "lastExitCancelMillis", 0L);
        strat.evaluate();
        verify(orderExecutor).submit(TICKER, "no", "sell", 6, d("0.77"), OrderExecutor.IMMEDIATE_OR_CANCEL);
        assertNull(field("position"));
    }

    @Test
    void priceStopSellsOnceTheBidFallsToTheStopPrice() {
        ReflectionTestUtils.setField(strat, "stopPrice", 0.50);
        enterNoAt81();

        noBook("0.55", "0.57"); // falling, but above the stop price
        ReflectionTestUtils.setField(field("position"), "lastPollMillis", System.currentTimeMillis());
        strat.evaluate();
        verify(kalshiService, never()).cancelOrder(any(), any());

        noBook("0.50", "0.52"); // bid reached 0.50
        when(kalshiService.getEventOrder("exit-1")).thenReturn(order("canceled", 0, 0));
        when(orderExecutor.submit(eq(TICKER), eq("no"), eq("sell"), eq(6), any(), eq(OrderExecutor.IMMEDIATE_OR_CANCEL)))
                .thenReturn(response(6, "0.5000", "sell-1")); // NO sold at 0.50
        strat.evaluate();
        verify(kalshiService).cancelOrder("exit-1", TICKER);
        verify(orderExecutor).submit(TICKER, "no", "sell", 6, d("0.47"), OrderExecutor.IMMEDIATE_OR_CANCEL); // bid - 0.03
        assertNull(field("position"));
    }

    @Test
    void priceStopIgnoresTheFairValueStop() {
        ReflectionTestUtils.setField(strat, "stopPrice", 0.50);
        enterNoAt81();
        spot(STRIKE + 200); // fair value collapses, but the bid (0.80 book) is far above 0.50
        ReflectionTestUtils.setField(field("position"), "lastPollMillis", System.currentTimeMillis());
        strat.evaluate();
        verify(kalshiService, never()).cancelOrder(any(), any());
        assertNotNull(field("position"));
    }

    private void rollTo(String nextTicker) {
        Market next = new Market();
        next.setTicker(nextTicker);
        next.setFloor_strike(STRIKE);
        next.setClose_time(OffsetDateTime.now().plusMinutes(8));
        FifteenMinMarketTracker tracker = (FifteenMinMarketTracker) ReflectionTestUtils.getField(strat, "marketTracker");
        KalshiOrderBookStream bookStream = (KalshiOrderBookStream) ReflectionTestUtils.getField(strat, "bookStream");
        when(tracker.current()).thenReturn(next);
        when(bookStream.getBook(nextTicker)).thenAnswer(inv -> book);
    }

    @Test
    void sitsOutTheMarketAfterALosingTrade() {
        ReflectionTestUtils.setField(strat, "skipMarketsAfterStop", 1);
        enterNoAt81();
        spot(STRIKE + 200); // stop
        ReflectionTestUtils.setField(field("position"), "lastPollMillis", System.currentTimeMillis());
        when(kalshiService.getEventOrder("exit-1")).thenReturn(order("canceled", 0, 0));
        when(orderExecutor.submit(eq(TICKER), eq("no"), eq("sell"), eq(6), any(), eq(OrderExecutor.IMMEDIATE_OR_CANCEL)))
                .thenReturn(response(6, "0.2300", "sell-1"));
        strat.evaluate();
        assertNull(field("position"));

        spot(STRIKE - 300); // edge is back
        noBook("0.80", "0.82");
        rollTo("KXBTC15M-NEXT1");
        strat.evaluate();
        verify(orderExecutor, never()).submitMaker(eq("KXBTC15M-NEXT1"), any(), eq("buy"), anyInt(), any());

        when(orderExecutor.submitMaker(eq("KXBTC15M-NEXT2"), any(), eq("buy"), anyInt(), any())).thenReturn(response(0, null, "buy-2"));
        rollTo("KXBTC15M-NEXT2");
        strat.evaluate();
        verify(orderExecutor).submitMaker(eq("KXBTC15M-NEXT2"), eq("no"), eq("buy"), anyInt(), any());
    }

    private void kelly(double wallet, List<Double> results) {
        TradeLedger ledger = (TradeLedger) ReflectionTestUtils.getField(strat, "ledger");
        ReflectionTestUtils.setField(strat, "sizing", "kelly");
        ReflectionTestUtils.setField(strat, "walletStart", wallet);
        ReflectionTestUtils.setField(strat, "walletSince", "2026-11-03T22:45:00-05:00");
        ReflectionTestUtils.setField(strat, "kellyFraction", 0.25);
        ReflectionTestUtils.setField(strat, "kellyMinTrades", 30);
        ReflectionTestUtils.setField(strat, "kellyLookbackTrades", 100);
        ReflectionTestUtils.setField(strat, "maxWalletFractionPerTrade", 0.5);
        ReflectionTestUtils.setField(strat, "dollarsPerTrade", 3.0);
        when(ledger.netSince(any(), any())).thenReturn(BigDecimal.ZERO);
        when(ledger.tradeResults(any(), any(), anyInt())).thenReturn(results);
    }

    private static List<Double> trades(int wins, double win, int losses, double loss) {
        List<Double> r = new java.util.ArrayList<>();
        for (int i = 0; i < wins; i++) r.add(win);
        for (int i = 0; i < losses; i++) r.add(-loss);
        return r;
    }

    @Test
    void kellySizesFromTheMeasuredEdge() {
        // p 0.8, W 0.11, L 0.32 -> f = 0.8 - 0.2 x 0.32/0.11 = 0.218; x0.25 x $25 / 0.32 = 4.26 -> 4 contracts
        kelly(25, trades(80, 0.11, 20, 0.32));
        assertEquals(4, strat.contractsFor(d("0.81")));
    }

    @Test
    void kellyStopsTradingWhenTheEdgeIsGoneAndNoProbeIsSet() {
        kelly(25, trades(70, 0.11, 30, 0.32)); // f = 0.7 - 0.3 x 2.9 < 0
        assertEquals(0, strat.contractsFor(d("0.81")));
    }

    @Test
    void kellyKeepsProbingWithMinimumSizeWhenTheEdgeIsGone() {
        kelly(25, trades(70, 0.11, 30, 0.32));
        ReflectionTestUtils.setField(strat, "kellyProbeContracts", 1);
        assertEquals(1, strat.contractsFor(d("0.81")), "a frozen estimate could never recover");
    }

    @Test
    void sizingIsLoggedOnlyWhenItChanges() {
        kelly(25, trades(80, 0.11, 20, 0.32));
        strat.contractsFor(d("0.81"));
        Object first = field("lastSizingLog");
        strat.contractsFor(d("0.81"));
        assertSame(first, field("lastSizingLog"), "same decision: not logged again");
    }

    @Test
    void kellyUsesTheFixedSizeUntilEnoughTradesAndCapsByTheWallet() {
        kelly(25, trades(10, 0.11, 2, 0.32)); // 12 trades < 30
        assertEquals(3, strat.contractsFor(d("0.81"))); // floor($3 / 0.81)
        kelly(4, trades(10, 0.11, 2, 0.32));  // wallet $4: at most $2 in one trade
        assertEquals(2, strat.contractsFor(d("0.81")));
        kelly(25, trades(95, 0.11, 5, 0.32)); // big edge: f = 0.805 -> Kelly wants 15 contracts
        ReflectionTestUtils.setField(strat, "maxWalletFractionPerTrade", 0.3); // cap: $7.50 / 0.81 = 9
        assertEquals(9, strat.contractsFor(d("0.81")));
    }

    @Test
    void stopsOutWhenFairValueFalls() {
        enterNoAt81();

        spot(STRIKE + 200); // BTC rallied: fair NO falls far below the 0.81 entry
        ReflectionTestUtils.setField(field("position"), "lastPollMillis", System.currentTimeMillis()); // skip regular poll
        when(kalshiService.getEventOrder("exit-1")).thenReturn(order("canceled", 0, 0));
        when(orderExecutor.submit(eq(TICKER), eq("no"), eq("sell"), eq(6), any(), eq(OrderExecutor.IMMEDIATE_OR_CANCEL)))
                .thenReturn(response(6, "0.2300", "sell-1")); // NO sold at 0.77
        strat.evaluate();

        verify(kalshiService).cancelOrder("exit-1", TICKER);
        verify(orderExecutor).submit(TICKER, "no", "sell", 6, d("0.77"), OrderExecutor.IMMEDIATE_OR_CANCEL);
        assertNull(field("position"));
    }

    @Test
    void dryRunSimulatesMakerFillsWithoutOrders() {
        ReflectionTestUtils.setField(strat, "dryRun", true);
        noBook("0.80", "0.82");
        strat.evaluate();
        assertNotNull(field("entry"));

        noBook("0.79", "0.81"); // ask traded down to our 0.81 bid
        strat.evaluate();
        assertNotNull(field("position"));

        noBook("0.85", "0.87"); // bid reached the 0.85 target
        strat.evaluate();
        assertNull(field("position"));

        noBook("0.80", "0.82");
        strat.evaluate();
        assertNull(field("entry"), "one trade per market");
        verifyNoInteractions(orderExecutor, kalshiService);
    }

    @Test
    void restingBuyIsPolledSlowlyWhileTheBookShowsNoFill() {
        noBook("0.80", "0.82");
        when(orderExecutor.submitMaker(any(), any(), any(), anyInt(), any())).thenReturn(response(0, null, "buy-1"));
        strat.evaluate(); // quotes NO at 0.81

        noBook("0.81", "0.82"); // our 0.81 bid is top of book, nobody is offering at 0.81: no fill possible
        ReflectionTestUtils.setField(field("entry"), "lastPollMillis", System.currentTimeMillis() - 2_000);
        strat.evaluate();
        strat.evaluate();
        verify(kalshiService, never()).getEventOrder(any());

        noBook("0.80", "0.82"); // our bid vanished from the top: it may have filled, check now
        when(kalshiService.getEventOrder("buy-1")).thenReturn(order("resting", 0, 6));
        strat.evaluate();
        verify(kalshiService, times(1)).getEventOrder("buy-1");
    }
}
