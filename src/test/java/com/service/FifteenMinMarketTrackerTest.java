package com.service;

import com.model.kalshi.Market;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;

/** Market tracker: backs off when Kalshi lists no market (not_found), without slowing a normal roll. */
class FifteenMinMarketTrackerTest {
    private static final RuntimeException NOT_FOUND =
            new RuntimeException("Kalshi 4xx: {\"error\":{\"code\":\"not_found\",\"message\":\"not found\"}}");
    private KalshiService kalshiService;
    private FifteenMinMarketTracker tracker;

    @BeforeEach
    void setUp() {
        kalshiService = mock(KalshiService.class);
        tracker = new FifteenMinMarketTracker(kalshiService, mock(KalshiOrderBookStream.class));
        when(kalshiService.latestBtc15MinEventTicker()).thenReturn("KXBTC15M-26OCT290330");
    }

    private static Market market(String eventTicker) {
        Market m = new Market();
        m.setTicker(eventTicker + "-30");
        m.setEvent_ticker(eventTicker);
        m.setFloor_strike(80_000.0);
        return m;
    }

    @Test
    void stopsAskingEveryTickOnceAnEventKeepsComingBackNotFound() {
        when(kalshiService.getEventMarkets("KXBTC15M-26OCT290330")).thenThrow(NOT_FOUND);
        for (int i = 0; i < 20; i++) {
            tracker.refresh();
        }
        verify(kalshiService, times(5)).getEventMarkets("KXBTC15M-26OCT290330");
    }

    @Test
    void asksForTheNextEventRightAwayEvenWhileBackingOff() {
        when(kalshiService.getEventMarkets("KXBTC15M-26OCT290330")).thenThrow(NOT_FOUND);
        for (int i = 0; i < 10; i++) {
            tracker.refresh();
        }
        when(kalshiService.latestBtc15MinEventTicker()).thenReturn("KXBTC15M-26OCT290345");
        when(kalshiService.getEventMarkets("KXBTC15M-26OCT290345")).thenReturn(List.of(market("KXBTC15M-26OCT290345")));
        tracker.refresh();
        assertEquals("KXBTC15M-26OCT290345-30", tracker.current().getTicker());
    }

    @Test
    void aMarketListedASecondLateIsStillPickedUpAtTheNormalRate() {
        when(kalshiService.getEventMarkets("KXBTC15M-26OCT290330"))
                .thenThrow(NOT_FOUND)
                .thenReturn(List.of(market("KXBTC15M-26OCT290330")));
        tracker.refresh();
        tracker.refresh();
        assertEquals("KXBTC15M-26OCT290330-30", tracker.current().getTicker());
    }
}
