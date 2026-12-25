package com.service;

import com.model.kalshi.CreateOrderV2Response;
import com.model.kalshi.KalshiOrderBook;
import com.model.kalshi.Market;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Strat1 (yolo): buy the high-multiplier side only when the last minute of BRTI reverses toward it
 * and fair value (final-minute average model) beats the ask.
 */
class ApplyStratTrendTest {
    private static final String TICKER = "KXBTC15M-TEST";
    private static final double STRIKE = 100_000.0;
    /** sigma = 100k * 1.5e-5 * 1.1 = $1.65/s, enough for a few-dollar reversal to be worth 4c. */
    private static final double SIGMA_LOG = 1.5e-5;
    private OrderExecutor orderExecutor;
    private BrtiIndexStream brti;
    private TradeLedger ledger;
    private FifteenMinMarketTracker tracker;
    private Market market;
    private ApplyStrat strat;
    private KalshiService kalshi;
    private KalshiOrderBook book;

    private static BigDecimal d(String v) {
        return new BigDecimal(v);
    }

    /** One tick per second for `seconds`, moving linearly from `from` to `to`, ending now. */
    private void brtiMinute(double from, double to, int seconds) {
        long now = System.currentTimeMillis();
        List<BrtiIndexStream.Tick> ticks = new ArrayList<>();
        for (int i = 0; i <= seconds; i++) {
            ticks.add(new BrtiIndexStream.Tick(now - (seconds - i) * 1000L, from + (to - from) * i / seconds));
        }
        when(brti.recentTicks(anyLong())).thenReturn(ticks);
        when(brti.latest()).thenReturn(ticks.get(ticks.size() - 1));
    }

    /** YES ask 0.04 (25x, the high-multiplier side), NO ask 0.98. */
    private void yesIsTheLongshot() {
        book = new KalshiOrderBook(TICKER);
        book.setLevel("no", d("0.96"), d("100"));
        book.setLevel("yes", d("0.02"), d("100"));
    }

    /** NO ask 0.04 (25x), YES ask 0.98. */
    private void noIsTheLongshot() {
        book = new KalshiOrderBook(TICKER);
        book.setLevel("yes", d("0.96"), d("100"));
        book.setLevel("no", d("0.02"), d("100"));
    }

    private void closesIn(int seconds) {
        market.setClose_time(OffsetDateTime.now().plusSeconds(seconds));
    }

    /** The final minute's running average so far, as Kalshi reports it. */
    private void finalMinute(double avg, int count) {
        when(brti.finalMinute()).thenReturn(new BrtiIndexStream.FinalMinute(avg, count, System.currentTimeMillis()));
    }

    private void signal() {
        ReflectionTestUtils.invokeMethod(strat, "onSignal", "");
    }

    /** The IOC limit sits between the 0.04 ask and the 20x cap (below 0.05). */
    private void verifyBuy(String side) {
        verify(orderExecutor).submit(eq(TICKER), eq(side), eq("buy"), anyInt(),
                argThat(p -> p.compareTo(d("0.04")) >= 0 && p.compareTo(d("0.05")) < 0),
                eq(OrderExecutor.IMMEDIATE_OR_CANCEL));
    }

    private void verifyNoBuy() {
        verify(orderExecutor, never()).submit(any(), any(), any(), anyInt(), any(), any());
    }

    @BeforeEach
    void setUp() {
        orderExecutor = mock(OrderExecutor.class);
        brti = mock(BrtiIndexStream.class);
        ledger = mock(TradeLedger.class);
        tracker = mock(FifteenMinMarketTracker.class);
        KalshiOrderBookStream bookStream = mock(KalshiOrderBookStream.class);
        kalshi = mock(KalshiService.class);
        strat = new ApplyStrat(orderExecutor, bookStream, tracker, brti, ledger, kalshi);

        market = new Market();
        market.setTicker(TICKER);
        market.setFloor_strike(STRIKE);
        closesIn(70); // inside the 80 -> 15 window, 10s before the final minute
        when(tracker.current()).thenReturn(market);
        when(bookStream.getBook(TICKER)).thenAnswer(inv -> book);
        when(brti.sigmaLogPerSecond(anyLong(), anyInt())).thenReturn(SIGMA_LOG);

        ReflectionTestUtils.setField(strat, "yoloWindowStartSecondsLeft", 80L);
        ReflectionTestUtils.setField(strat, "yoloWindowEndSecondsLeft", 15L);
        ReflectionTestUtils.setField(strat, "maxPriceAgeSeconds", 5L);
        ReflectionTestUtils.setField(strat, "yoloPriceRange", 20);
        ReflectionTestUtils.setField(strat, "yoloMultiplier", 20.0);
        ReflectionTestUtils.setField(strat, "yoloPriceToSpend", 3);
        ReflectionTestUtils.setField(strat, "slippageCents", 0.02);
        ReflectionTestUtils.setField(strat, "yoloTrendWindowSeconds", 60L);
        ReflectionTestUtils.setField(strat, "yoloMinTrend", 5.0);
        ReflectionTestUtils.setField(strat, "minEdge", 0.01);
        ReflectionTestUtils.setField(strat, "takerFeeRate", 0.07);
        ReflectionTestUtils.setField(strat, "volWindowSeconds", 300L);
        ReflectionTestUtils.setField(strat, "minVolReturns", 120);
        ReflectionTestUtils.setField(strat, "volMultiplier", 1.1);
        ReflectionTestUtils.setField(strat, "calibrationSecondsLeft", new long[0]);
        ReflectionTestUtils.setField(strat, "maxAttemptsPerMarket", 1); // retries tested on their own
    }

    @Test
    void buysYesWhenTheLastMinuteRisesTowardIt() {
        yesIsTheLongshot();
        brtiMinute(STRIKE - 12, STRIKE - 4, 60); // still under the strike but rising $8
        signal();
        verifyBuy("yes");
    }

    @Test
    void buysNoWhenTheLastMinuteFallsTowardIt() {
        noIsTheLongshot();
        brtiMinute(STRIKE + 15, STRIKE + 3, 60);
        signal();
        verifyBuy("no");
    }

    @Test
    void buysTheLongshotEvenWhenNobodyBidsOnIt() {
        book = new KalshiOrderBook(TICKER);
        book.setLevel("no", d("0.96"), d("100")); // YES ask 0.04, but no YES bids, so no NO ask
        brtiMinute(STRIKE - 12, STRIKE - 4, 60);
        signal();
        verifyBuy("yes");
    }

    @Test
    void noBuyWhenTheTrendIsAwayFromTheLongshot() {
        yesIsTheLongshot();
        brtiMinute(STRIKE - 4, STRIKE - 12, 60); // falling: YES is getting less likely
        signal();
        verifyNoBuy();
    }

    @Test
    void noBuyOnATrendSmallerThanTheMinimum() {
        yesIsTheLongshot();
        brtiMinute(STRIKE - 10, STRIKE - 7, 60); // +$3 < $5
        signal();
        verifyNoBuy();
    }

    @Test
    void noBuyWhenBrtiIsOutsideThePriceRange() {
        yesIsTheLongshot();
        brtiMinute(STRIKE - 40, STRIKE - 30, 60); // rising, but $30 from the strike > $20
        signal();
        verifyNoBuy();
    }

    @Test
    void noBuyWithoutAFullMinuteOfHistory() {
        yesIsTheLongshot();
        brtiMinute(STRIKE - 12, STRIKE - 4, 20); // only 20s of ticks, e.g. just restarted
        signal();
        verifyNoBuy();
    }

    @Test
    void noBuyWhenFairValueDoesNotBeatTheAsk() {
        yesIsTheLongshot();
        brtiMinute(STRIKE - 12, STRIKE - 4, 60);
        when(brti.sigmaLogPerSecond(anyLong(), anyInt())).thenReturn(1e-7); // BTC barely moves: $4 is out of reach
        signal();
        verifyNoBuy();
    }

    @Test
    void noBuyInTheFinalMinuteWhenTheTicksAlreadyInLockOutTheSide() {
        closesIn(30);
        yesIsTheLongshot();
        brtiMinute(STRIKE - 12, STRIKE - 4, 60); // spot is close and rising...
        finalMinute(STRIKE - 60, 30);            // ...but half the average is $60 under: the rest must average strike + 60
        signal();
        verifyNoBuy();
    }

    @Test
    void buysInTheFinalMinuteWhenTheAverageIsStillReachable() {
        closesIn(30);
        yesIsTheLongshot();
        brtiMinute(STRIKE - 12, STRIKE - 4, 60);
        finalMinute(STRIKE - 2, 30); // the rest must average strike + 2
        signal();
        verifyBuy("yes");
    }

    @Test
    void noBuyInTheFinalMinuteWithoutItsRunningAverage() {
        closesIn(30);
        yesIsTheLongshot();
        brtiMinute(STRIKE - 12, STRIKE - 4, 60);
        signal(); // finalMinute() is null
        verifyNoBuy();
    }

    @Test
    void logsCalibrationEveryMarketThenTheResultAtTheRoll() {
        ReflectionTestUtils.setField(strat, "calibrationSecondsLeft", new long[]{120, 30});
        closesIn(30);
        book = new KalshiOrderBook(TICKER);
        book.setLevel("no", d("0.50"), d("100"));
        book.setLevel("yes", d("0.48"), d("100")); // a coin flip: nothing to buy
        brtiMinute(STRIKE - 3, STRIKE + 3, 60);
        finalMinute(STRIKE + 1, 30);
        signal();
        verifyNoBuy();
        // at 30s left only the 30s checkpoint is due; 120s is too late to log under its own label
        Map<?, ?> calibrations = (Map<?, ?>) ReflectionTestUtils.getField(strat, "calibrations");
        assertEquals(Set.of(30L), calibrations.keySet());

        long close = market.getClose_time().toInstant().toEpochMilli();
        when(brti.finalMinute()).thenReturn(new BrtiIndexStream.FinalMinute(STRIKE + 2, 60, close));
        Market next = new Market();
        next.setTicker("KXBTC15M-NEXT");
        next.setFloor_strike(STRIKE);
        next.setClose_time(OffsetDateTime.now().plusMinutes(15));
        Market closed = market;
        when(tracker.current()).thenReturn(next);
        ReflectionTestUtils.invokeMethod(strat, "logResult", closed);
        assertTrue((Boolean) ReflectionTestUtils.getField(strat, "resultLogged"));
    }

    /**
     * Nov 8: 20 of 66 markets got fewer than 60 BRTI ticks in their final minute, so no RESULT line was ever
     * written. Now the calibration is queued at the roll and written from Kalshi's settled result.
     */
    @Test
    void shortFinalMinuteGetsItsResultFromKalshi() {
        ReflectionTestUtils.setField(strat, "calibrationSecondsLeft", new long[]{30});
        closesIn(30);
        book = new KalshiOrderBook(TICKER);
        book.setLevel("no", d("0.50"), d("100"));
        book.setLevel("yes", d("0.48"), d("100"));
        brtiMinute(STRIKE - 3, STRIKE + 3, 60);
        finalMinute(STRIKE + 1, 30);
        signal(); // logs the 30s calibration
        assertEquals(1, ((Map<?, ?>) ReflectionTestUtils.getField(strat, "calibrations")).size());

        closesIn(-60); // closed a minute ago, with only 57 of the 60 final-minute ticks received
        long close = market.getClose_time().toInstant().toEpochMilli();
        when(brti.finalMinute()).thenReturn(new BrtiIndexStream.FinalMinute(STRIKE + 2, 57, close));
        Market next = new Market();
        next.setTicker("KXBTC15M-NEXT");
        next.setFloor_strike(STRIKE);
        next.setClose_time(OffsetDateTime.now().plusMinutes(15));
        when(tracker.current()).thenReturn(next);
        signal(); // the roll: no 60-tick result, so it's queued
        java.util.Queue<?> pending = (java.util.Queue<?>) ReflectionTestUtils.getField(strat, "pendingResults");
        assertEquals(1, pending.size());

        strat.logPendingResults(); // Kalshi hasn't settled it yet: stays queued
        assertEquals(1, pending.size());

        Market settled = new Market();
        settled.setTicker(TICKER);
        settled.setResult("yes");
        when(kalshi.getEventMarkets("KXBTC15M")).thenReturn(List.of(settled));
        strat.logPendingResults();
        assertTrue(pending.isEmpty());
        verify(kalshi, times(2)).getEventMarkets("KXBTC15M");
    }

    @Test
    void fullFinalMinuteNeedsNoKalshiLookup() {
        ReflectionTestUtils.setField(strat, "calibrationSecondsLeft", new long[]{30});
        closesIn(30);
        book = new KalshiOrderBook(TICKER);
        book.setLevel("no", d("0.50"), d("100"));
        book.setLevel("yes", d("0.48"), d("100"));
        brtiMinute(STRIKE - 3, STRIKE + 3, 60);
        finalMinute(STRIKE + 1, 30);
        signal();
        closesIn(-60);
        long close = market.getClose_time().toInstant().toEpochMilli();
        when(brti.finalMinute()).thenReturn(new BrtiIndexStream.FinalMinute(STRIKE + 2, 60, close));
        Market next = new Market();
        next.setTicker("KXBTC15M-NEXT");
        next.setFloor_strike(STRIKE);
        next.setClose_time(OffsetDateTime.now().plusMinutes(15));
        when(tracker.current()).thenReturn(next);
        signal();
        assertTrue(((java.util.Queue<?>) ReflectionTestUtils.getField(strat, "pendingResults")).isEmpty());
        strat.logPendingResults();
        verifyNoInteractions(kalshi);
    }

    @Test
    void buysOnlyOncePerMarket() {
        yesIsTheLongshot();
        brtiMinute(STRIKE - 12, STRIKE - 4, 60);
        signal();
        signal();
        verify(orderExecutor, times(1)).submit(any(), any(), any(), anyInt(), any(), any());
    }

    @Test
    void noBuyInACalmMarketWhenAMinimumVolatilityIsSet() {
        yesIsTheLongshot();
        brtiMinute(STRIKE - 12, STRIKE - 4, 60);
        ReflectionTestUtils.setField(strat, "minSigmaPerSecond", 5.0); // sigma here is $1.65/s
        signal();
        verifyNoBuy();

        ReflectionTestUtils.setField(strat, "minSigmaPerSecond", 1.0);
        ReflectionTestUtils.setField(strat, "bought", false);
        signal();
        verifyBuy("yes");
    }

    @Test
    void limitIsTheHighestPriceThatStillPaysTheMultiplier() {
        // 30x cap = below 3.33c; fair 16% leaves plenty of edge, so the cap binds: 3.3c on the 0.1c grid
        assertEquals(d("0.033"), ApplyStrat.limitPrice(d("0.021"), 0.16, 30, 0.02, 0.07, 0));
    }

    @Test
    void limitIsTheHighestPriceThatStillKeepsTheEdge() {
        // fair 6%: 3.7c leaves 6 - 3.7 - fee(0.25) = 2.05c >= 2c, 3.8c doesn't
        assertEquals(d("0.037"), ApplyStrat.limitPrice(d("0.021"), 0.06, 10, 0.02, 0.07, 0));
    }

    @Test
    void limitUsesWholeCentsFromTenCentsAndNeverGoesBelowTheAsk() {
        assertEquals(d("0.24"), ApplyStrat.limitPrice(d("0.14"), 0.50, 4, 0.02, 0.07, 0)); // 4x cap: below 25c
        assertEquals(d("0.021"), ApplyStrat.limitPrice(d("0.021"), 0.04, 30, 0.02, 0.07, 0)); // no room above the ask
    }

    @Test
    void limitCanChaseAboveTheMultiplierPriceWhileTheEdgeHolds() {
        // ask 3.3c right under the 30x price (3.33c): with a 1c chase the order may pay up to 4.3c
        assertEquals(d("0.043"), ApplyStrat.limitPrice(d("0.033"), 0.16, 30, 0.02, 0.07, 0.01));
        // ...but never past the edge: fair 6% allows at most 3.7c
        assertEquals(d("0.037"), ApplyStrat.limitPrice(d("0.033"), 0.06, 30, 0.02, 0.07, 0.01));
        // ask 24c at 4x (no room under 25c): chase to 25c
        assertEquals(d("0.25"), ApplyStrat.limitPrice(d("0.24"), 0.50, 4, 0.02, 0.07, 0.01));
    }

    @Test
    void edgeCheckOffLimitIsAskPlusChaseNotTheMultiplierCap() {
        // minEdge -1 at 15x (cap 6.6c): a 1.2c ask is limited at 2.2c, not 6.6c, whatever the model says
        assertEquals(d("0.022"), ApplyStrat.limitPrice(d("0.012"), 0.002, 15, -1, 0.07, 0.01));
        // ...and never past the 15x cap: a 6.0c ask stops at 6.6c, not 7.0c
        assertEquals(d("0.066"), ApplyStrat.limitPrice(d("0.060"), 0.002, 15, -1, 0.07, 0.01));
        // no chase configured: exactly the ask
        assertEquals(d("0.012"), ApplyStrat.limitPrice(d("0.012"), 0.002, 15, -1, 0.07, 0));
    }

    @Test
    void aNoFillIsRetriedAndOnlyTheLastFailureIsBookedAsMissed() {
        ReflectionTestUtils.setField(strat, "maxAttemptsPerMarket", 3);
        ReflectionTestUtils.setField(strat, "retryDelayMs", 0L);
        yesIsTheLongshot();
        brtiMinute(STRIKE - 12, STRIKE - 4, 60);
        CreateOrderV2Response noFill = new CreateOrderV2Response();
        noFill.setFillCount("0.00");
        when(orderExecutor.submit(any(), any(), any(), anyInt(), any(), any())).thenReturn(noFill);
        signal();
        signal();
        verify(ledger, never()).missed(any(), any(), any(), anyInt(), any());
        signal();
        signal(); // no 4th attempt
        verify(orderExecutor, times(3)).submit(any(), any(), any(), anyInt(), any(), any());
        verify(ledger, times(1)).missed(eq("Strat1"), eq(TICKER), eq("yes"), anyInt(), any());
    }

    @Test
    void aRetryThatFillsIsBookedAsABuy() {
        ReflectionTestUtils.setField(strat, "maxAttemptsPerMarket", 3);
        ReflectionTestUtils.setField(strat, "retryDelayMs", 0L);
        yesIsTheLongshot();
        brtiMinute(STRIKE - 12, STRIKE - 4, 60);
        CreateOrderV2Response noFill = new CreateOrderV2Response();
        noFill.setFillCount("0.00");
        CreateOrderV2Response fill = new CreateOrderV2Response();
        fill.setFillCount("20.00");
        fill.setAverageFillPrice("0.0410");
        when(orderExecutor.submit(any(), any(), any(), anyInt(), any(), any())).thenReturn(noFill, fill);
        signal();
        signal();
        signal(); // already bought: no more orders
        verify(orderExecutor, times(2)).submit(any(), any(), any(), anyInt(), any(), any());
        verify(ledger).buy(eq("Strat1"), eq(TICKER), eq("yes"), eq(20), any(), any(), eq("yolo"));
        verify(ledger, never()).missed(any(), any(), any(), anyInt(), any());
    }

    @Test
    void anUnfilledSignalIsRecordedAsMissed() {
        yesIsTheLongshot();
        brtiMinute(STRIKE - 12, STRIKE - 4, 60);
        CreateOrderV2Response noFill = new CreateOrderV2Response();
        noFill.setFillCount("0.00");
        when(orderExecutor.submit(any(), any(), any(), anyInt(), any(), any())).thenReturn(noFill);
        signal();
        verify(ledger).missed(eq("Strat1"), eq(TICKER), eq("yes"), anyInt(), any());
        verify(ledger, never()).buy(any(), any(), any(), anyInt(), any(), any(), any());
    }

    @Test
    void aFailedOrderSkipsTheMarketWithoutThrowing() {
        yesIsTheLongshot();
        brtiMinute(STRIKE - 12, STRIKE - 4, 60);
        when(orderExecutor.submit(any(), any(), any(), anyInt(), any(), any()))
                .thenThrow(new RuntimeException("Order failed 4xx: insufficient_balance"));
        assertDoesNotThrow(this::signal); // an exception here would end the subscription for good
        signal();
        verify(orderExecutor, times(1)).submit(any(), any(), any(), anyInt(), any(), any());
        verifyNoInteractions(ledger);
    }

    @Test
    void writesTheBuyToTheLedgerThenHoldsToSettlement() {
        yesIsTheLongshot();
        brtiMinute(STRIKE - 12, STRIKE - 4, 60);
        CreateOrderV2Response response = new CreateOrderV2Response();
        response.setOrderId("yolo-1");
        response.setFillCount("50.00");
        response.setAverageFillPrice("0.0400");
        response.setAverageFeePaid("0.0026");
        when(orderExecutor.submit(eq(TICKER), eq("yes"), eq("buy"), anyInt(), any(), any())).thenReturn(response);
        signal();
        verify(ledger).buy(eq("Strat1"), eq(TICKER), eq("yes"), eq(50), eq(d("0.0400")), any(), eq("yolo"));

        OffsetDateTime closed = market.getClose_time();
        Market next = new Market();
        next.setTicker("KXBTC15M-NEXT");
        next.setFloor_strike(STRIKE);
        next.setClose_time(OffsetDateTime.now().plusMinutes(15));
        when(tracker.current()).thenReturn(next);
        signal();

        verify(ledger).holdToSettlement("Strat1", TICKER, "yes", 50, d("0.0400"), closed);
    }
}
