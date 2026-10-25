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

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Panic detection, the fade entry, and the maker exit / time stop — live mode, mocked exchange. */
class ApplyStrat5Test {
    private static final String TICKER = "KXBTC15M-TEST";
    private OrderExecutor orderExecutor;
    private KalshiService kalshiService;
    private ApplyStrat5 strat;
    private KalshiOrderBook book;

    private static BigDecimal d(String v) {
        return new BigDecimal(v);
    }

    private static CreateOrderV2Response filled(int count, String yesLegPrice, String orderId) {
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

    /** YES book with the given bid/ask (NO side mirrors it). */
    private void yesBook(String bid, String ask) {
        book = new KalshiOrderBook(TICKER);
        book.setLevel("yes", d(bid), d("100"));
        book.setLevel("no", BigDecimal.ONE.subtract(d(ask)), d("100"));
    }

    @BeforeEach
    void setUp() {
        orderExecutor = mock(OrderExecutor.class);
        kalshiService = mock(KalshiService.class);
        FifteenMinMarketTracker tracker = mock(FifteenMinMarketTracker.class);
        KalshiOrderBookStream bookStream = mock(KalshiOrderBookStream.class);
        BrtiIndexStream brti = mock(BrtiIndexStream.class);
        strat = new ApplyStrat5(tracker, bookStream, brti, orderExecutor, kalshiService, mock(TradeLedger.class));

        Market market = new Market();
        market.setTicker(TICKER);
        market.setFloor_strike(100_000.0);
        market.setClose_time(OffsetDateTime.now().plusMinutes(8));
        when(tracker.current()).thenReturn(market);
        when(bookStream.getBook(TICKER)).thenAnswer(inv -> book);
        // BRTI at the strike with modest vol: fair P(YES) = 0.5
        when(brti.latest()).thenReturn(new BrtiIndexStream.Tick(System.currentTimeMillis(), 100_000.0));
        when(brti.sigmaLogPerSecond(anyLong(), anyInt())).thenReturn(0.0001);

        ReflectionTestUtils.setField(strat, "dryRun", false);
        ReflectionTestUtils.setField(strat, "panicThreshold", 0.10);
        ReflectionTestUtils.setField(strat, "minMove", 0.08);
        ReflectionTestUtils.setField(strat, "panicWindowSeconds", 15L);
        ReflectionTestUtils.setField(strat, "maxSpread", 0.10);
        ReflectionTestUtils.setField(strat, "entryMinEdge", 0.06);
        ReflectionTestUtils.setField(strat, "revertTarget", 0.10);
        ReflectionTestUtils.setField(strat, "maxHoldSeconds", 180L);
        ReflectionTestUtils.setField(strat, "exitBySecondsLeft", 90L);
        ReflectionTestUtils.setField(strat, "stopSlippage", 0.03);
        ReflectionTestUtils.setField(strat, "entryStopSecondsLeft", 240L);
        ReflectionTestUtils.setField(strat, "volMultiplier", 1.0);
        ReflectionTestUtils.setField(strat, "takerFeeRate", 0.07);
        ReflectionTestUtils.setField(strat, "maxPrice", 0.95);
        ReflectionTestUtils.setField(strat, "dollarsPerTrade", 5.0);
    }

    @Test
    void fadesASweepThenExitsAsMakerAtTarget() {
        yesBook("0.49", "0.51");             // mid 0.50 = fair
        strat.evaluate();
        yesBook("0.67", "0.69");             // swept to mid 0.68 within seconds: YES overbought
        // fade = buy NO; NO ask 0.31, fair NO 0.50 -> limit keeps 6c edge after fee
        when(orderExecutor.submit(eq(TICKER), eq("no"), eq("buy"), anyInt(), any(), eq(OrderExecutor.IMMEDIATE_OR_CANCEL)))
                .thenReturn(filled(12, "0.6900", "buy-1"));       // NO filled at 0.31 (YES leg 0.69)
        when(orderExecutor.submitMaker(eq(TICKER), eq("no"), eq("sell"), eq(12), any()))
                .thenReturn(filled(0, null, "exit-1"));
        strat.evaluate();

        verify(orderExecutor).submitMaker(TICKER, "no", "sell", 12, BigDecimal.valueOf(0.41)); // 0.31 + 0.10

        when(kalshiService.getEventOrder("exit-1")).thenReturn(order("executed", 12, 0));
        // first status check waits a second after placing the exit; pretend that second has passed
        ReflectionTestUtils.setField(ReflectionTestUtils.getField(strat, "position"), "lastPollMillis", 0L);
        strat.evaluate();
        assertNull(ReflectionTestUtils.getField(strat, "position"), "trade should be closed by the maker fill");
        verify(kalshiService, never()).cancelOrder(any(), any());
    }

    @Test
    void slowDriftIsNotAPanic() {
        yesBook("0.67", "0.69"); // already far from fair, but no move inside the window
        strat.evaluate();
        strat.evaluate();
        verify(orderExecutor, never()).submit(any(), any(), any(), anyInt(), any(), any());
    }

    @Test
    void timeStopCancelsMakerExitCountsRacingFillsAndSellsTheRest() {
        yesBook("0.49", "0.51");
        strat.evaluate();
        yesBook("0.67", "0.69");
        when(orderExecutor.submit(eq(TICKER), eq("no"), eq("buy"), anyInt(), any(), any()))
                .thenReturn(filled(12, "0.6900", "buy-1"));
        when(orderExecutor.submitMaker(any(), any(), any(), anyInt(), any())).thenReturn(filled(0, null, "exit-1"));
        strat.evaluate();

        // held too long: 4 sold via the maker order before the cancel landed, 8 left
        Object position = ReflectionTestUtils.getField(strat, "position");
        ReflectionTestUtils.setField(position, "openedAtMillis", System.currentTimeMillis() - 200_000);
        ReflectionTestUtils.setField(position, "lastPollMillis", System.currentTimeMillis()); // skip regular poll
        when(kalshiService.getEventOrder("exit-1")).thenReturn(order("canceled", 4, 0));
        when(orderExecutor.submit(eq(TICKER), eq("no"), eq("sell"), eq(8), any(), eq(OrderExecutor.IMMEDIATE_OR_CANCEL)))
                .thenReturn(filled(8, "0.7000", "sell-1"));
        strat.evaluate();

        verify(kalshiService).cancelOrder("exit-1", TICKER);
        verify(orderExecutor).submit(eq(TICKER), eq("no"), eq("sell"), eq(8), any(), any());
        assertNull(ReflectionTestUtils.getField(strat, "position"));
    }
}
