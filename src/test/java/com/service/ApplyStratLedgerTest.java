package com.service;

import com.model.kalshi.*;
import com.model.kalshi.Order;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;
import java.math.BigDecimal;
import java.nio.file.*;
import java.time.OffsetDateTime;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Strat1 with the real ledger: positions survive a restart, and every miss and fill is booked. */
class ApplyStratLedgerTest {
    static final String T = "KXBTC15M-26NOV140545-45";
    static final double K = 100_000;
    @TempDir Path dir;
    OrderExecutor ex = mock(OrderExecutor.class);
    KalshiService kalshi = mock(KalshiService.class);
    FifteenMinMarketTracker tracker = mock(FifteenMinMarketTracker.class);
    BrtiIndexStream brti = mock(BrtiIndexStream.class);

    static Market market(String t, int closesIn, String result) {
        Market m = new Market(); m.setTicker(t); m.setFloor_strike(K); m.setResult(result);
        m.setClose_time(OffsetDateTime.now().plusSeconds(closesIn)); return m;
    }
    ApplyStrat strat(TradeLedger ledger) {
        KalshiOrderBookStream bs = mock(KalshiOrderBookStream.class);
        KalshiOrderBook b = new KalshiOrderBook(T);
        b.setLevel("no", new BigDecimal("0.96"), new BigDecimal("100"));
        b.setLevel("yes", new BigDecimal("0.03"), new BigDecimal("100"));
        when(bs.getBook(any())).thenReturn(b);
        when(brti.latest()).thenReturn(new BrtiIndexStream.Tick(System.currentTimeMillis(), K - 5));
        when(brti.sigmaLogPerSecond(anyLong(), anyInt())).thenReturn(1.5e-5);
        ApplyStrat s = new ApplyStrat(ex, bs, tracker, brti, ledger, kalshi);
        Object[][] f = {{"yoloWindowStartSecondsLeft", 200L}, {"yoloWindowEndSecondsLeft", 90L}, {"yoloPriceRange", 40},
                {"yoloMultiplier", 15.0}, {"yoloPriceToSpend", 3}, {"minEdge", -1.0}, {"maxChaseDollars", 0.01}, {"maxAttemptsPerMarket", 3}};
        for (Object[] x : f) ReflectionTestUtils.setField(s, (String) x[0], x[1]);
        return s;
    }
    static void signal(ApplyStrat s) { ReflectionTestUtils.setField(s, "nextAttemptMillis", 0L); ReflectionTestUtils.invokeMethod(s, "onSignal", ""); }
    static CreateOrderV2Response resp(String n) {
        CreateOrderV2Response r = new CreateOrderV2Response(); r.setFillCount(n); r.setAverageFillPrice("0.0400"); r.setAverageFeePaid("0.0027"); return r;
    }
    TradeLedger ledger() { return new TradeLedger(kalshi, dir.toString(), "bot"); }
    List<String> csv() throws Exception { Path p = dir.resolve("bot/bot-trades.csv"); return Files.exists(p) ? Files.readAllLines(p) : List.of(); }

    void run(boolean restart) throws Exception {
        when(ex.submit(any(), any(), any(), anyInt(), any(), any())).thenReturn(resp("49.00"));
        when(tracker.current()).thenReturn(market(T, 150, null));
        TradeLedger l = ledger(); ApplyStrat s = strat(l);
        signal(s);
        assertEquals(2, csv().size());
        if (restart) { l = ledger(); s = strat(l); }
        else ReflectionTestUtils.setField(s, "currentMarket", market(T, -60, null));
        if (restart) { when(tracker.current()).thenReturn(market(T, 60, null)); signal(s); ReflectionTestUtils.setField(s, "currentMarket", market(T, -60, null)); }
        when(tracker.current()).thenReturn(market("KXBTC15M-26NOV140600-00", 840, null));
        signal(s); // market rolls
        when(kalshi.getEventMarkets("KXBTC15M-26NOV140545")).thenReturn(List.of(market(T, -60, "yes")));
        l.checkSettlements(); l.checkSettlements();
        assertEquals(1, csv().stream().filter(r -> r.contains(",settle,49,1,49,")).count(), String.join("\n", csv()));
    }
    @Test void settlesWithoutRestart() throws Exception { run(false); }
    @Test void settlesAfterRestart() throws Exception { run(true); }

    @Test void partialFill() throws Exception {
        when(ex.submit(any(), any(), any(), anyInt(), any(), any())).thenReturn(resp("12.00"));
        when(tracker.current()).thenReturn(market(T, 150, null));
        ApplyStrat s = strat(ledger()); signal(s); signal(s);
        verify(ex, times(1)).submit(any(), any(), any(), anyInt(), any(), any());
        assertTrue(csv().get(1).contains(",buy,12,0.04,-0.48,0.0324,"), csv().get(1));
    }
    @Test void missIsBookedWhenTheSignalGoesAwayAfterOneAttempt() throws Exception {
        TradeLedger l = mock(TradeLedger.class);
        when(ex.submit(any(), any(), any(), anyInt(), any(), any())).thenReturn(resp("0.00"));
        when(tracker.current()).thenReturn(market(T, 150, null));
        ApplyStrat s = strat(l); signal(s);
        when(tracker.current()).thenReturn(market("KXBTC15M-26NOV140600-00", 840, null)); signal(s);
        verify(l).missed(any(), any(), any(), anyInt(), any());
    }

    // ─── Fills under one contract ─────────────────────────────────────────────

    @Test void fractionUnderOneContractIsRecordedAndSettled() throws Exception {
        when(ex.submit(any(), any(), any(), anyInt(), any(), any())).thenReturn(resp("0.50"));
        when(tracker.current()).thenReturn(market(T, 150, null));
        TradeLedger l = ledger(); ApplyStrat s = strat(l); signal(s); signal(s);
        verify(ex, times(1)).submit(any(), any(), any(), anyInt(), any(), any());
        assertTrue(csv().get(1).contains(",yes,buy,0.5,0.04,-0.02,0.00135,"), csv().get(1));
        l = ledger(); // the fraction is read back after a restart
        ReflectionTestUtils.setField(s, "currentMarket", null);
        settle(l, "yes");
        assertTrue(csv().get(2).contains(",yes,settle,0.5,1,0.5,0,0.48,"), String.join("\n", csv()));
    }

    // ─── Orders without an answer ─────────────────────────────────────────────

    /** Settles T an hour later than the ledger's own clock needs. */
    private void settle(TradeLedger l, String result) {
        when(kalshi.getEventMarkets("KXBTC15M-26NOV140545")).thenReturn(List.of(market(T, -60, result)));
        l.checkSettlements();
    }
    private ApplyStrat timedOut(TradeLedger l, int closesIn) {
        when(ex.submit(any(), any(), any(), anyInt(), any(), any()))
                .thenThrow(new OrderOutcomeUnknownException("id-1", new RuntimeException("ReadTimeout")));
        when(tracker.current()).thenReturn(market(T, closesIn, null));
        ApplyStrat s = strat(l); signal(s); signal(s);
        verify(ex, times(1)).submit(any(), any(), any(), anyInt(), any(), any()); // never a second order
        return s;
    }
    private static Order order(String status, String filled, String cost) throws Exception {
        return new com.fasterxml.jackson.databind.ObjectMapper().readValue(String.format(
                "{\"client_order_id\":\"id-1\",\"status\":\"%s\",\"fill_count_fp\":\"%s\",\"taker_fill_cost_dollars\":\"%s\",\"taker_fees_dollars\":\"0.11\"}",
                status, filled, cost), Order.class);
    }
    @Test void timedOutOrderThatFilledIsBooked() throws Exception {
        ApplyStrat s = timedOut(ledger(), 150);
        when(kalshi.findOrder(T, "id-1")).thenThrow(new RuntimeException("still down")).thenReturn(null)
                .thenReturn(order("executed", "40.00", "1.60"));
        s.checkUnknownOrders(); s.checkUnknownOrders();
        assertEquals(0, csv().size()); // unreachable, then not listed yet: keep looking
        s.checkUnknownOrders(); s.checkUnknownOrders();
        assertEquals(2, csv().size());
        assertTrue(csv().get(1).contains(",Strat1," + T + ",yes,buy,40,0.04,-1.6,0.11,"), csv().get(1));
    }
    @Test void fillCostOnTheOtherSideIsConverted() throws Exception {
        ApplyStrat s = timedOut(ledger(), 150);
        when(kalshi.findOrder(T, "id-1")).thenReturn(order("executed", "40.00", "38.40")); // 0.96 each
        s.checkUnknownOrders();
        assertTrue(csv().get(1).contains(",yes,buy,40,0.04,"), csv().get(1));
    }
    @Test void timedOutOrderThatDidNotFillIsAMiss() throws Exception {
        TradeLedger l = mock(TradeLedger.class);
        ApplyStrat s = timedOut(l, 150);
        when(kalshi.findOrder(T, "id-1")).thenReturn(order("canceled", "0.00", "0"));
        s.checkUnknownOrders(); s.checkUnknownOrders();
        verify(l, times(1)).missed(eq("Strat1"), eq(T), eq("yes"), anyInt(), any());
    }

    // ─── Paper trading ────────────────────────────────────────────────────────

    @Test void paperModeSendsNoOrderAndBooksUnderItsOwnName() throws Exception {
        when(tracker.current()).thenReturn(market(T, 150, null));
        ApplyStrat s = strat(ledger()); ReflectionTestUtils.setField(s, "dryRun", true);
        signal(s); signal(s);
        verifyNoInteractions(ex);
        assertEquals(2, csv().size());
        // $3 / (5c limit + 1c) = 49 contracts at the 4c offer
        assertTrue(csv().get(1).contains(",Strat1 (dry run)," + T + ",yes,buy,49,0.04,-1.96,0.131712,"), csv().get(1));
    }
    @Test void paperModeSettlesAfterARestart() throws Exception {
        when(tracker.current()).thenReturn(market(T, 150, null));
        ApplyStrat s = strat(ledger()); ReflectionTestUtils.setField(s, "dryRun", true);
        signal(s);
        TradeLedger l = ledger();
        settle(l, "no");
        assertTrue(csv().get(2).contains(",Strat1 (dry run)," + T + ",yes,settle,49,0,0,0,-1.96,"), String.join("\n", csv()));
    }
    private long quietBuys(double quiet, boolean dryRun) throws Exception {
        when(tracker.current()).thenReturn(market(T, 178, null)); // the 180s checkpoint
        when(brti.quietness()).thenReturn(quiet);
        when(ex.submit(any(), any(), any(), anyInt(), any(), any())).thenReturn(resp("49.00"));
        ApplyStrat s = strat(ledger()); ReflectionTestUtils.setField(s, "dryRun", dryRun);
        when(brti.latest()).thenReturn(new BrtiIndexStream.Tick(System.currentTimeMillis(), K - 80)); // too far for the normal rule
        signal(s); signal(s);
        verifyNoInteractions(ex);
        return csv().stream().filter(r -> r.contains(",Strat1 quiet (dry run)," + T + ",yes,buy,49,0.04,")).count();
    }
    @Test void quietRuleBuysOnPaperOnlyWhenQuiet() throws Exception { assertEquals(1, quietBuys(0.7, true)); }
    @Test void quietRuleSkipsALivelyMarket() throws Exception { assertEquals(0, quietBuys(0.5, true)); }
    @Test void quietRuleNeverTradesLive() throws Exception { assertEquals(0, quietBuys(0.7, false)); }
}
