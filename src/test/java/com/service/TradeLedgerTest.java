package com.service;

import com.model.kalshi.Market;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** CSV rows, running totals, settlement booking and rebuilding the totals after a restart. */
class TradeLedgerTest {
    private static final String TICKER = "KXBTC15M-25OCT251430-30";

    @TempDir
    Path dir;

    private static BigDecimal d(String v) {
        return new BigDecimal(v);
    }

    private static TradeLedger.Stats stats(TradeLedger ledger, String strategy) {
        @SuppressWarnings("unchecked")
        var all = (java.util.Map<String, TradeLedger.Stats>) ReflectionTestUtils.getField(ledger, "allTime");
        return all.get(strategy);
    }

    @Test
    void buyThenSellIsRecordedAndSurvivesRestart() throws Exception {
        TradeLedger ledger = new TradeLedger(mock(KalshiService.class), dir.toString(), "bot");
        ledger.buy("Strat3", TICKER, "yes", 10, d("0.30"), d("0.15"), "");
        ledger.sell("Strat3", TICKER, "yes", 10, d("0.40"), d("0.30"), d("0.17"), "take profit");

        List<String> rows = Files.readAllLines(dir.resolve("bot").resolve("bot-trades.csv"));
        assertEquals(TradeLedger.HEADER, rows.get(0));
        assertEquals(3, rows.size());
        assertTrue(rows.get(1).contains(",Strat3," + TICKER + ",yes,buy,10,0.3,-3,0.15,,"));
        assertTrue(rows.get(2).contains(",yes,sell,10,0.4,4,0.17,1,\"take profit\""));

        TradeLedger.Stats s = stats(ledger, "Strat3");
        assertEquals(0, d("3").compareTo(s.boughtValue));
        assertEquals(0, d("4").compareTo(s.soldValue));
        assertEquals(0, d("1").compareTo(s.pnl));
        assertEquals(0, d("0.32").compareTo(s.fees));
        assertEquals(1, s.wins);
        String statsText = Files.readString(dir.resolve("bot").resolve("bot-stats.txt"));
        assertTrue(statsText.contains("Strat3"), statsText);
        assertTrue(statsText.contains("net $    +0.68"), statsText);

        TradeLedger reloaded = new TradeLedger(mock(KalshiService.class), dir.toString(), "bot");
        TradeLedger.Stats r = stats(reloaded, "Strat3");
        assertEquals(BigDecimal.valueOf(10), r.contractsBought);
        assertEquals(0, d("1").compareTo(r.pnl));
        assertEquals(0, d("0.32").compareTo(r.fees));
    }

    @Test
    void movesATradesFileFromTheOldFlatLayout() throws Exception {
        Files.writeString(dir.resolve("bot-trades.csv"), TradeLedger.HEADER + "\n"
                + "2026-10-25T15:30:53-04:00,Strat3," + TICKER + ",no,buy,3,0.3,-0.9,0.04,,\"\"\n");

        TradeLedger ledger = new TradeLedger(mock(KalshiService.class), dir.toString(), "bot");

        assertFalse(Files.exists(dir.resolve("bot-trades.csv")));
        assertTrue(Files.exists(dir.resolve("bot").resolve("bot-trades.csv")));
        assertEquals(BigDecimal.valueOf(3), stats(ledger, "Strat3").contractsBought);
    }

    private static Market market(String result) {
        Market market = new Market();
        ReflectionTestUtils.setField(market, "ticker", TICKER);
        ReflectionTestUtils.setField(market, "result", result);
        return market;
    }

    @Test
    void earlyExitsGetAnIfHeldRowOnceTheMarketSettlesWithoutTouchingRealPnl() throws Exception {
        KalshiService kalshi = mock(KalshiService.class);
        when(kalshi.getEventMarkets("KXBTC15M-25OCT251430")).thenReturn(List.of(market("")));
        TradeLedger ledger = new TradeLedger(kalshi, dir.toString(), "bot");
        ledger.whatIfFirstCheckMs = 0;
        ledger.buy("Strat6", TICKER, "no", 3, d("0.80"), BigDecimal.ZERO, "maker buy");
        ledger.sell("Strat6", TICKER, "no", 3, d("0.62"), d("0.80"), d("0.05"), "stop (fair value fell to 0.6)");
        ledger.checkSettlements(); // not settled yet
        assertEquals(0, stats(ledger, "Strat6").heldStops);

        when(kalshi.getEventMarkets("KXBTC15M-25OCT251430")).thenReturn(List.of(market("no")));
        ledger.checkSettlements();
        ledger.checkSettlements(); // once only
        TradeLedger.Stats s = stats(ledger, "Strat6");
        assertEquals(1, s.heldStops);
        assertEquals(1, s.heldStopsWouldWin);
        assertEquals(0, d("1.14").compareTo(s.heldExtra)); // 3 x $1 - 3 x 0.62
        assertEquals(0, d("-0.54").compareTo(s.pnl), "real P&L only has the stop");
        assertEquals(0, s.wins);

        List<String> rows = Files.readAllLines(dir.resolve("bot").resolve("bot-trades.csv"));
        assertEquals(4, rows.size());
        assertTrue(rows.get(3).contains(",no,if_held,3,1,0,0,1.14,\"result no | exit stop | held WON"), rows.get(3));
        String statsText = Files.readString(dir.resolve("bot").resolve("bot-stats.txt"));
        assertTrue(statsText.contains("stops 1 (1 would have won) | holding instead of exiting: $+1.14"), statsText);

        TradeLedger reloaded = new TradeLedger(kalshi, dir.toString(), "bot");
        assertEquals(1, stats(reloaded, "Strat6").heldStopsWouldWin);
        assertEquals(0, d("-0.54").compareTo(stats(reloaded, "Strat6").pnl));
    }

    @Test
    void aSellNotYetResolvedWhenTheContainerStoppedIsCheckedAfterARestart() {
        KalshiService kalshi = mock(KalshiService.class);
        when(kalshi.getEventMarkets("KXBTC15M-25OCT251430")).thenReturn(List.of(market("")));
        TradeLedger ledger = new TradeLedger(kalshi, dir.toString(), "bot");
        ledger.sell("Strat6", TICKER, "yes", 3, d("0.88"), d("0.80"), BigDecimal.ZERO, "take profit, maker exit filled");

        TradeLedger restarted = new TradeLedger(kalshi, dir.toString(), "bot");
        restarted.whatIfFirstCheckMs = 0;
        when(kalshi.getEventMarkets("KXBTC15M-25OCT251430")).thenReturn(List.of(market("no")));
        restarted.checkSettlements();
        TradeLedger.Stats s = stats(restarted, "Strat6");
        assertEquals(1, s.heldTakeProfits);
        assertEquals(1, s.heldTakeProfitsWouldLose);
        assertEquals(0, d("-2.64").compareTo(s.heldExtra)); // holding would have paid 0 instead of 3 x 0.88
    }

    @Test
    void anUnfilledSignalGetsAMissedRowWithWhatItWouldHaveMade() {
        KalshiService kalshi = mock(KalshiService.class);
        when(kalshi.getEventMarkets("KXBTC15M-25OCT251430")).thenReturn(List.of(market("yes")));
        TradeLedger ledger = new TradeLedger(kalshi, dir.toString(), "bot");
        ledger.whatIfFirstCheckMs = 0;
        ledger.missed("Strat1", TICKER, "yes", 50, d("0.02"));
        ledger.checkSettlements();

        TradeLedger.Stats s = stats(ledger, "Strat1");
        assertEquals(1, s.missed);
        assertEquals(1, s.missedWouldWin);
        assertEquals(0, d("49").compareTo(s.missedPnl)); // 50 x $1 - 50 x 0.02
        assertEquals(0, s.buys, "nothing was bought");
        assertEquals(0, BigDecimal.ZERO.compareTo(s.pnl));
    }

    @Test
    void netSinceAndTradeResultsReadTheRowsAfterACutoff() {
        TradeLedger ledger = new TradeLedger(mock(KalshiService.class), dir.toString(), "bot");
        OffsetDateTime cutoff = OffsetDateTime.now().minusSeconds(1);
        ledger.buy("Strat6", TICKER, "no", 3, d("0.80"), BigDecimal.ZERO, "maker buy");
        ledger.sell("Strat6", TICKER, "no", 3, d("0.95"), d("0.80"), BigDecimal.ZERO, "take profit");   // +0.45
        ledger.buy("Strat6", "KXBTC15M-25OCT251445-45", "yes", 3, d("0.85"), BigDecimal.ZERO, "maker buy");
        ledger.sell("Strat6", "KXBTC15M-25OCT251445-45", "yes", 3, d("0.50"), d("0.85"), d("0.06"), "stop"); // -1.05 - 0.06
        ledger.buy("Strat6", "KXBTC15M-25OCT251500-00", "no", 3, d("0.80"), BigDecimal.ZERO, "maker buy"); // still open
        ledger.buy("Strat1", TICKER, "yes", 10, d("0.02"), d("0.01"), "yolo");                          // other strategy

        assertEquals(0, d("-0.66").compareTo(ledger.netSince("Strat6", cutoff)));
        List<Double> r = ledger.tradeResults("Strat6", cutoff, 100);
        assertEquals(2, r.size(), "the open trade is left out");
        assertEquals(0.15, r.get(0), 1e-9);  // +0.45 over 3 contracts
        assertEquals(-0.37, r.get(1), 1e-9); // -1.11 over 3
        List<Double> last = ledger.tradeResults("Strat6", cutoff, 1);
        assertEquals(1, last.size(), "last N only");
        assertEquals(-0.37, last.get(0), 1e-9);
        assertEquals(0, BigDecimal.ZERO.compareTo(ledger.netSince("Strat6", OffsetDateTime.now().plusMinutes(1))));
    }

    @Test
    void settledPositionIsNoLongerCountedAsWaiting() throws Exception {
        KalshiService kalshi = mock(KalshiService.class);
        when(kalshi.getEventMarkets("KXBTC15M-25OCT251430")).thenReturn(List.of(market("no")));
        TradeLedger ledger = new TradeLedger(kalshi, dir.toString(), "bot");
        ledger.holdToSettlement("Strat1", TICKER, "no", 2, d("0.02"), OffsetDateTime.now().minusMinutes(5));
        ledger.checkSettlements();
        String statsText = Files.readString(dir.resolve("bot").resolve("bot-stats.txt"));
        assertFalse(statsText.contains("waiting for settlement"), statsText);
    }

    @Test
    void heldPositionIsBookedOnceTheResultIsPublished() {
        KalshiService kalshi = mock(KalshiService.class);
        Market market = new Market();
        ReflectionTestUtils.setField(market, "ticker", TICKER);
        when(kalshi.getEventMarkets("KXBTC15M-25OCT251430")).thenReturn(List.of(market));
        TradeLedger ledger = new TradeLedger(kalshi, dir.toString(), "bot");

        ledger.holdToSettlement("Strat4", TICKER, "no", 2, d("0.90"), OffsetDateTime.now().minusMinutes(5));
        ledger.checkSettlements(); // no result yet
        assertNull(stats(ledger, "Strat4"));

        ReflectionTestUtils.setField(market, "result", "no");
        ledger.checkSettlements();
        TradeLedger.Stats s = stats(ledger, "Strat4");
        assertEquals(0, d("2").compareTo(s.settledValue));
        assertEquals(0, d("0.20").compareTo(s.pnl));

        ledger.checkSettlements(); // booked only once
        assertEquals(0, d("2").compareTo(stats(ledger, "Strat4").settledValue));
    }
}
