package com.service;

import com.model.kalshi.CreateOrderV2Response;
import com.model.kalshi.KalshiOrderBook;
import com.model.kalshi.Market;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.OffsetDateTime;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Entry sizing, limit price and averaging across partial fills. */
class ApplyStrat3Test {
    private OrderExecutor orderExecutor;
    private ApplyStrat3 strat;
    private KalshiOrderBook book;

    private static BigDecimal d(String v) {
        return new BigDecimal(v);
    }

    /** Kalshi reports average_fill_price on the YES leg. */
    private static CreateOrderV2Response filled(int count, String yesLegAvgPrice) {
        CreateOrderV2Response r = new CreateOrderV2Response();
        r.setFillCount(count + ".00");
        r.setAverageFillPrice(count == 0 ? null : yesLegAvgPrice);
        r.setOrderId("order-" + count);
        return r;
    }

    @BeforeEach
    void setUp() {
        orderExecutor = mock(OrderExecutor.class);
        strat = new ApplyStrat3(mock(FifteenMinMarketTracker.class), orderExecutor, mock(KalshiOrderBookStream.class),
                mock(TradeLedger.class));
        ReflectionTestUtils.setField(strat, "entryWindowStartMinutesLeft", 15.0);
        ReflectionTestUtils.setField(strat, "entryWindowEndMinutesLeft", 12.0);
        ReflectionTestUtils.setField(strat, "buyThreshold", d("0.30"));
        ReflectionTestUtils.setField(strat, "takeProfit", d("0.07"));
        ReflectionTestUtils.setField(strat, "takeProfitDecayPerMinute", d("0.02"));
        ReflectionTestUtils.setField(strat, "minTakeProfit", d("0.01"));
        ReflectionTestUtils.setField(strat, "forceExitMinutesLeft", 8.0);
        ReflectionTestUtils.setField(strat, "dollarsToSpend", 3.0); // 3 / 0.30 = 10 contracts

        Market market = new Market();
        market.setTicker("KXBTC15M-TEST");
        market.setClose_time(OffsetDateTime.now().plusMinutes(14));
        ReflectionTestUtils.setField(strat, "currentMarket", market);

        book = new KalshiOrderBook("KXBTC15M-TEST");
        book.setLevel("yes", d("0.72"), d("1")); // NO ask = 0.28
        book.setLevel("yes", d("0.70"), d("5")); // NO ask 0.30 behind it
    }

    private void signal() {
        ReflectionTestUtils.invokeMethod(strat, "onSignalForBook", book, 14.0);
    }

    private Object position() {
        return ReflectionTestUtils.getField(strat, "position");
    }

    @Test
    void buysAtThresholdLimitNotTheAskAndTopsUpTheRest() {
        // first order: wants all 10, limit at the threshold; 1 fills at NO 0.28 (YES leg 0.72)
        when(orderExecutor.submit(eq("KXBTC15M-TEST"), eq("no"), eq("buy"), eq(10), eq(d("0.30")), anyString()))
                .thenReturn(filled(1, "0.7200"));
        // top-up: only the 9 still missing, same limit; fills at NO 0.30 (YES leg 0.70)
        when(orderExecutor.submit(eq("KXBTC15M-TEST"), eq("no"), eq("buy"), eq(9), eq(d("0.30")), anyString()))
                .thenReturn(filled(9, "0.7000"));

        signal();
        assertEquals(1, ReflectionTestUtils.getField(position(), "bought"));
        assertEquals(0, d("0.28").compareTo((BigDecimal) ReflectionTestUtils.getField(position(), "entryPrice")));

        signal();
        assertEquals(10, ReflectionTestUtils.getField(position(), "remaining"));
        assertTrue((Boolean) ReflectionTestUtils.getField(position(), "buyingDone"));
        // (1 x 0.28 + 9 x 0.30) / 10 = 0.298
        assertEquals(0, d("0.298").compareTo((BigDecimal) ReflectionTestUtils.getField(position(), "entryPrice")));

        signal(); // target reached: no further buys
        verify(orderExecutor, times(2)).submit(any(), any(), eq("buy"), anyInt(), any(), any());
    }

    @Test
    void zeroFillBacksOffInsteadOfRetryingEverySignal() {
        when(orderExecutor.submit(any(), any(), eq("buy"), anyInt(), any(), any())).thenReturn(filled(0, null));

        signal();
        signal();
        signal();
        verify(orderExecutor, times(1)).submit(any(), any(), eq("buy"), anyInt(), any(), any());
        assertNull(position());
    }

    @Test
    void stopsToppingUpOnceTheEntryWindowEnds() {
        when(orderExecutor.submit(any(), eq("no"), eq("buy"), eq(10), any(), any())).thenReturn(filled(4, "0.7200"));
        signal();

        ReflectionTestUtils.invokeMethod(strat, "onSignalForBook", book, 11.0); // past the 15 -> 12 window
        assertTrue((Boolean) ReflectionTestUtils.getField(position(), "buyingDone"));
        assertEquals(4, ReflectionTestUtils.getField(position(), "remaining"));
        verify(orderExecutor, times(1)).submit(any(), any(), eq("buy"), anyInt(), any(), any());
    }
}
