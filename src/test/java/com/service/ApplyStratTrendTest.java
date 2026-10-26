package com.service;

import com.model.kalshi.CreateOrderV2Response;
import com.model.kalshi.KalshiOrderBook;
import com.model.kalshi.Market;
import com.model.kalshi.OpenPosition;
import com.model.kalshi.Order;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Strat1 (yolo): buy the high-multiplier side only when the last minute of BRTI reverses toward it. */
class ApplyStratTrendTest {
    private static final String TICKER = "KXBTC15M-TEST";
    private static final double STRIKE = 100_000.0;
    private OrderExecutor orderExecutor;
    private BrtiIndexStream brti;
    private KalshiService kalshiService;
    private TradeLedger ledger;
    private FifteenMinMarketTracker tracker;
    private Market market;
    private ApplyStrat strat;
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

    private void signal() {
        ReflectionTestUtils.invokeMethod(strat, "onSignal", "");
    }

    @BeforeEach
    void setUp() {
        orderExecutor = mock(OrderExecutor.class);
        brti = mock(BrtiIndexStream.class);
        kalshiService = mock(KalshiService.class);
        ledger = mock(TradeLedger.class);
        tracker = mock(FifteenMinMarketTracker.class);
        KalshiOrderBookStream bookStream = mock(KalshiOrderBookStream.class);
        strat = new ApplyStrat(mock(FetchCrypto.class), orderExecutor, bookStream, tracker, brti, kalshiService, ledger);

        market = new Market();
        market.setTicker(TICKER);
        market.setFloor_strike(STRIKE);
        market.setClose_time(OffsetDateTime.now().plusSeconds(60)); // inside the 80 -> 15 window
        when(tracker.current()).thenReturn(market);
        when(bookStream.getBook(TICKER)).thenAnswer(inv -> book);

        ReflectionTestUtils.setField(strat, "yoloWindowStartSecondsLeft", 80L);
        ReflectionTestUtils.setField(strat, "yoloWindowEndSecondsLeft", 15L);
        ReflectionTestUtils.setField(strat, "maxPriceAgeSeconds", 5L);
        ReflectionTestUtils.setField(strat, "yoloPriceRange", 20);
        ReflectionTestUtils.setField(strat, "yoloMultiplier", 20.0);
        ReflectionTestUtils.setField(strat, "yoloPriceToSpend", 3);
        ReflectionTestUtils.setField(strat, "slippageCents", 0.02);
        ReflectionTestUtils.setField(strat, "yoloTrendWindowSeconds", 60L);
        ReflectionTestUtils.setField(strat, "yoloMinTrend", 5.0);
    }

    @Test
    void buysYesWhenTheLastMinuteRisesTowardIt() {
        yesIsTheLongshot();
        brtiMinute(STRIKE - 12, STRIKE - 4, 60); // still under the strike but rising $8
        signal();
        verify(orderExecutor).buy(eq(TICKER), eq("yes"), anyInt(), eq(d("0.04")));
    }

    @Test
    void buysNoWhenTheLastMinuteFallsTowardIt() {
        noIsTheLongshot();
        brtiMinute(STRIKE + 15, STRIKE + 3, 60);
        signal();
        verify(orderExecutor).buy(eq(TICKER), eq("no"), anyInt(), eq(d("0.04")));
    }

    @Test
    void noBuyWhenTheTrendIsAwayFromTheLongshot() {
        yesIsTheLongshot();
        brtiMinute(STRIKE - 4, STRIKE - 12, 60); // falling: YES is getting less likely
        signal();
        verify(orderExecutor, never()).buy(any(), any(), anyInt(), any());
    }

    @Test
    void noBuyOnATrendSmallerThanTheMinimum() {
        yesIsTheLongshot();
        brtiMinute(STRIKE - 10, STRIKE - 7, 60); // +$3 < $5
        signal();
        verify(orderExecutor, never()).buy(any(), any(), anyInt(), any());
    }

    @Test
    void noBuyWhenBrtiIsOutsideThePriceRange() {
        yesIsTheLongshot();
        brtiMinute(STRIKE - 40, STRIKE - 30, 60); // rising, but $30 from the strike > $20
        signal();
        verify(orderExecutor, never()).buy(any(), any(), anyInt(), any());
    }

    @Test
    void noBuyWithoutAFullMinuteOfHistory() {
        yesIsTheLongshot();
        brtiMinute(STRIKE - 12, STRIKE - 4, 20); // only 20s of ticks, e.g. just restarted
        signal();
        verify(orderExecutor, never()).buy(any(), any(), anyInt(), any());
    }

    @Test
    void buysOnlyOncePerMarket() {
        yesIsTheLongshot();
        brtiMinute(STRIKE - 12, STRIKE - 4, 60);
        signal();
        signal();
        verify(orderExecutor, times(1)).buy(any(), any(), anyInt(), any());
    }

    @Test
    void writesTheBuyAndLateRestingFillsToTheLedgerThenHoldsToSettlement() {
        yesIsTheLongshot();
        brtiMinute(STRIKE - 12, STRIKE - 4, 60);
        CreateOrderV2Response response = new CreateOrderV2Response();
        response.setOrderId("yolo-1");
        response.setFillCount("50.00");          // 50 of the order filled right away...
        response.setAverageFillPrice("0.0400");
        response.setAverageFeePaid("0.0026");
        when(orderExecutor.buy(eq(TICKER), eq("yes"), anyInt(), any()))
                .thenAnswer(inv -> new OpenPosition(TICKER, "yes", response));
        signal();
        verify(ledger).buy(eq("Strat1"), eq(TICKER), eq("yes"), eq(50), eq(d("0.0400")), any(), eq("yolo"));

        Order order = new Order();                // ...and 25 more while it rested
        ReflectionTestUtils.setField(order, "fillCountFp", "75.00");
        ReflectionTestUtils.setField(order, "makerFeesDollars", "0.0175");
        when(kalshiService.getEventOrder("yolo-1")).thenReturn(order);
        OffsetDateTime closed = market.getClose_time();
        Market next = new Market();
        next.setTicker("KXBTC15M-NEXT");
        next.setFloor_strike(STRIKE);
        next.setClose_time(OffsetDateTime.now().plusMinutes(15));
        when(tracker.current()).thenReturn(next);
        signal();

        verify(ledger).buy("Strat1", TICKER, "yes", 25, d("0.04"), d("0.0175"), "yolo, resting part filled");
        verify(ledger).holdToSettlement("Strat1", TICKER, "yes", 75, d("0.0400"), closed);
    }
}
