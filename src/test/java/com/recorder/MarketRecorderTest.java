package com.recorder;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.model.kalshi.KalshiOrderBook;
import com.model.kalshi.Market;
import com.service.BrtiIndexStream;
import com.service.FifteenMinMarketTracker;
import com.service.KalshiOrderBookStream;
import com.service.KalshiService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPInputStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.*;

class MarketRecorderTest {
    private static final long CLOSE = Instant.parse("2026-12-25T01:15:00Z").getEpochSecond();
    private static final String TICKER = "KXBTC15M-26DEC242015-15";

    @TempDir
    Path folder;
    private final FifteenMinMarketTracker tracker = mock(FifteenMinMarketTracker.class);
    private final KalshiOrderBookStream books = mock(KalshiOrderBookStream.class);
    private final BrtiIndexStream brti = mock(BrtiIndexStream.class);
    private final CoinbaseTradeFeed coinbase = mock(CoinbaseTradeFeed.class);
    private final KalshiService kalshi = mock(KalshiService.class);
    private final Market market = market(null, null);
    private MarketRecorder recorder;

    @BeforeEach
    void setUp() {
        recorder = newRecorder();
        when(tracker.current()).thenReturn(market);
        when(coinbase.drain(anyLong())).thenReturn(new CoinbaseTradeFeed.Trades(50_010.0, 0.5, 0.2));
        KalshiOrderBook book = new KalshiOrderBook(TICKER);
        book.setLevel("yes", new BigDecimal("0.0400"), new BigDecimal("10.00"));
        book.setLevel("no", new BigDecimal("0.9500"), new BigDecimal("20.00"));
        when(books.getBook(TICKER)).thenReturn(book);
    }

    private MarketRecorder newRecorder() {
        return new MarketRecorder(tracker, books, brti, coinbase, kalshi, folder);
    }

    private static Market market(String result, String finalPrice) {
        Market m = new Market();
        m.setTicker(TICKER);
        m.setEvent_ticker("KXBTC15M-26DEC242015");
        m.setClose_time(Instant.ofEpochSecond(CLOSE).atOffset(ZoneOffset.UTC));
        m.setFloor_strike(50_000.0);
        m.setResult(result);
        m.setExpiration_value(finalPrice);
        return m;
    }

    /** BRTI at this price now and 10 dollars lower a minute ago. */
    private void btc(long second, double price) {
        var now = new BrtiIndexStream.Tick(second * 1000 - 200, price);
        when(brti.latest()).thenReturn(now);
        when(brti.recentTicks(anyLong())).thenReturn(
                List.of(new BrtiIndexStream.Tick(now.timeMs() - 60_000, price - 10), now));
    }

    private void sampleAt(int secondsLeft, double price) {
        btc(CLOSE - secondsLeft, price);
        recorder.sample(CLOSE - secondsLeft);
    }

    private Map<String, String> onlyRow() throws IOException {
        List<String> lines = Files.readAllLines(folder.resolve("markets.csv"));
        assertEquals(2, lines.size());
        String[] names = lines.get(0).split(",");
        String[] values = lines.get(1).split(",", -1);
        assertEquals(names.length, values.length);
        Map<String, String> row = new HashMap<>();
        for (int i = 0; i < names.length; i++) {
            row.put(names[i], values[i]);
        }
        return row;
    }

    @Test
    void savesOneRowPerMarketWithWhatWasKnownAtEachSnapshot() throws Exception {
        for (int left = 185; left >= 55; left--) {
            sampleAt(left, left > 100 ? 49_980 + left / 100.0 : 50_020);
        }
        when(kalshi.getEventMarkets("KXBTC15M-26DEC242015")).thenReturn(List.of(market("", null)));
        recorder.write((CLOSE + 31) * 1000);
        assertFalse(Files.exists(folder.resolve("markets.csv")), "no result yet");

        when(kalshi.getEventMarkets("KXBTC15M-26DEC242015")).thenReturn(List.of(market("yes", "50,021.50")));
        recorder.write((CLOSE + 60) * 1000);
        recorder.write((CLOSE + 90) * 1000);

        Map<String, String> row = onlyRow();
        assertEquals("live_brti", row.get("source"));
        assertEquals("2026-12-25 01:15:00", row.get("close_utc"));
        assertEquals("2026-12-24 20:15:00", row.get("close_new_york"));
        assertEquals("50021.50", row.get("final_price"));
        assertEquals("49981.8", row.get("btc_180s"));
        assertEquals("-18.2", row.get("distance_180s"));
        assertEquals("no", row.get("leader_180s"));
        assertEquals("1", row.get("reversed_180s"));
        assertEquals("-18.8", row.get("distance_120s"));
        assertEquals("20", row.get("distance_60s"));
        assertEquals("0", row.get("reversed_60s"));
        assertEquals("10", row.get("move_1m_180s"));
        assertEquals("", row.get("volume_1m_180s"), "only 6 seconds of volume known");
        assertEquals("30", row.get("volume_1m_120s"));
        assertEquals("", row.get("volume_ratio_120s"), "needs most of an hour");
        assertEquals("", row.get("volatility_120s"));
        assertEquals("0.04", row.get("yes_bid_180s"));
        assertEquals("0.05", row.get("yes_ask_180s"));
        assertEquals("0.95", row.get("no_bid_180s"));
        assertEquals("0.96", row.get("no_ask_180s"));

        List<String> seconds = Files.readAllLines(folder.resolve("days/2026-12-24.csv"));
        assertEquals(1 + 131, seconds.size());
        assertEquals(MarketRecorder.SECOND_HEADER, seconds.get(0));
        assertEquals("2026-12-25 01:11:55," + TICKER + ",185,50000,49981.85,0.04,10,0.05,20,0.95,0.96,,,50010,0.5,0.2",
                seconds.get(1));
    }

    @Test
    void aRestartKeepsSnapshotsAndNeverWritesAMarketTwice() throws Exception {
        sampleAt(180, 49_980);
        recorder.write((CLOSE - 170) * 1000);

        recorder = newRecorder();
        sampleAt(110, 49_990); // back up too late for the 120-second snapshot
        sampleAt(59, 49_995);  // one second late is close enough
        when(kalshi.getEventMarkets(anyString())).thenReturn(List.of(market("no", "49990")));
        recorder.write((CLOSE - 50) * 1000);
        byte[] pendingBefore = Files.readAllBytes(folder.resolve("pending.json"));
        recorder.write((CLOSE + 60) * 1000);

        Map<String, String> row = onlyRow();
        assertEquals("49980", row.get("btc_180s"));
        assertEquals("", row.get("btc_120s"));
        assertEquals("", row.get("reversed_120s"));
        assertEquals("49995", row.get("btc_60s"));

        // Killed after writing the row but before updating pending.json
        Files.write(folder.resolve("pending.json"), pendingBefore);
        recorder = newRecorder();
        recorder.write((CLOSE + 90) * 1000);
        onlyRow();
        assertEquals("[]", Files.readString(folder.resolve("pending.json")));
    }

    @Test
    void leavesUnknownValuesBlank() throws Exception {
        when(books.getBook(TICKER)).thenReturn(null);
        when(coinbase.drain(anyLong())).thenReturn(null);
        btc(CLOSE - 300, 49_980); // the BRTI feed stopped two minutes ago
        recorder.sample(CLOSE - 180);
        recorder.sample(CLOSE); // closed, next market not listed yet
        when(kalshi.getEventMarkets(anyString())).thenReturn(List.of(market("no", "49990")));
        recorder.write((CLOSE + 60) * 1000);

        Map<String, String> row = onlyRow();
        for (String name : MarketRecorder.SNAPSHOT_COLUMNS) {
            assertEquals("", row.get(name + "_180s"), name);
        }
        List<String> seconds = Files.readAllLines(folder.resolve("days/2026-12-24.csv"));
        assertEquals("2026-12-25 01:12:00," + TICKER + ",180,50000,,,,,,,,,,,,", seconds.get(1));
        assertEquals("2026-12-25 01:15:00,,,,,,,,,,,,,,,", seconds.get(2));
    }

    @Test
    void keepsRowsUntilTheFilesCanBeWritten() throws Exception {
        Files.createDirectories(folder.resolve("days/2026-12-24.csv")); // a folder in the way: writing fails
        Files.createDirectories(folder.resolve("days/2026-12-24.csv/x"));
        sampleAt(180, 49_980);
        recorder.write((CLOSE - 170) * 1000);
        sampleAt(170, 49_981);
        recorder.write((CLOSE - 160) * 1000);

        Files.delete(folder.resolve("days/2026-12-24.csv/x"));
        Files.delete(folder.resolve("days/2026-12-24.csv"));
        recorder.write((CLOSE - 150) * 1000);
        assertEquals(3, Files.readAllLines(folder.resolve("days/2026-12-24.csv")).size());
    }

    /** Midnight New York time that ends 2026-12-24. */
    private static final long MIDNIGHT = Instant.parse("2026-12-25T05:00:00Z").getEpochSecond();

    private String unzip(String name) throws IOException {
        try (var in = new GZIPInputStream(Files.newInputStream(folder.resolve(name)))) {
            return new String(in.readAllBytes());
        }
    }

    /** The 11:45 PM to midnight market: below the strike, briefly above it, then below. Then the next day starts. */
    private void recordLastMarketOfTheDay() {
        market.setClose_time(Instant.ofEpochSecond(MIDNIGHT).atOffset(ZoneOffset.UTC));
        for (int left = 200; left >= -5; left--) {
            btc(MIDNIGHT - left, left == 100 ? 50_004 : 49_980);
            recorder.sample(MIDNIGHT - left);
        }
    }

    private Market settledAtMidnight() {
        Market settled = market("yes", "50001");
        settled.setClose_time(Instant.ofEpochSecond(MIDNIGHT).atOffset(ZoneOffset.UTC));
        return settled;
    }

    @Test
    void archivesTheDayOnceItsLastMarketHasAResult() throws Exception {
        recordLastMarketOfTheDay();
        Path day = folder.resolve("days/2026-12-24.csv");
        when(kalshi.getEventMarkets(anyString())).thenReturn(List.of(market("", null)));
        recorder.write((MIDNIGHT + 90) * 1000);
        String raw = Files.readString(day);
        assertFalse(Files.exists(folder.resolve("daily.csv")), "still waiting for the result");
        assertEquals(1 + 200, raw.lines().count(), "midnight itself belongs to the next day");

        when(kalshi.getEventMarkets(anyString())).thenReturn(List.of(settledAtMidnight()));
        recorder.write((MIDNIGHT + 120) * 1000);
        recorder.write((MIDNIGHT + 300) * 1000);

        assertFalse(Files.exists(day));
        assertEquals(raw, unzip("days/2026-12-24.csv.gz"));
        assertEquals(1 + 6, Files.readAllLines(folder.resolve("days/2026-12-25.csv")).size(), "today stays open");
        assertEquals(List.of(DaySummary.DAY_HEADER,
                        "2026-12-24,1,1,1,1,1,1,1,0.05,1,1,0.05,49980,50004,49980,49980,100,200"),
                Files.readAllLines(folder.resolve("daily.csv")));
        assertEquals(List.of(DaySummary.PATH_HEADER,
                        TICKER + ",2026-12-25 00:00:00,yes,2,99,4,20,0.05,200,0.96,200,100,200"),
                Files.readAllLines(folder.resolve("market_paths.csv")));
    }

    @Test
    void archivesMissedDaysOnStartWithoutRepeatingRows() throws Exception {
        recordLastMarketOfTheDay();
        when(kalshi.getEventMarkets(anyString())).thenReturn(List.of(settledAtMidnight()));
        recorder.write((MIDNIGHT + 30) * 1000); // saved, then the PC was turned off for two days
        byte[] raw = Files.readAllBytes(folder.resolve("days/2026-12-24.csv"));

        recorder = newRecorder();
        recorder.write((MIDNIGHT + 2 * 86_400 + 3_600) * 1000);
        assertEquals(3, Files.readAllLines(folder.resolve("daily.csv")).size(), "both days");
        assertTrue(Files.exists(folder.resolve("days/2026-12-24.csv.gz")));
        assertTrue(Files.exists(folder.resolve("days/2026-12-25.csv.gz")));

        // Stopped after the summary and the compressed copy but before the original was deleted
        Files.write(folder.resolve("days/2026-12-24.csv"), raw);
        recorder = newRecorder();
        recorder.write((MIDNIGHT + 2 * 86_400 + 7_200) * 1000);
        assertFalse(Files.exists(folder.resolve("days/2026-12-24.csv")));
        assertFalse(Files.exists(folder.resolve("days/2026-12-24-2.csv.gz")));
        assertEquals(3, Files.readAllLines(folder.resolve("daily.csv")).size());
        assertEquals(2, Files.readAllLines(folder.resolve("market_paths.csv")).size());
    }

    @Test
    void archivesWithoutAResultThatNeverComes() throws Exception {
        recordLastMarketOfTheDay();
        when(kalshi.getEventMarkets(anyString())).thenReturn(List.of());
        recorder.write((MIDNIGHT + 5 * 3_600) * 1000);
        assertTrue(Files.exists(folder.resolve("days/2026-12-24.csv")));
        recorder.write((MIDNIGHT + 6 * 3_600 + 1) * 1000);
        assertEquals("2026-12-24,1,0,,,,0,0,,0,0,,49980,50004,49980,49980,100,200",
                Files.readAllLines(folder.resolve("daily.csv")).get(1));
        assertTrue(Files.exists(folder.resolve("days/2026-12-24.csv.gz")));
    }

    @Test
    void neverDeletesADayThatDiffersFromItsArchive() throws Exception {
        Path days = Files.createDirectories(folder.resolve("days"));
        LocalDate day = LocalDate.parse("2026-12-24");
        Files.writeString(days.resolve("2026-12-24.csv"), "h\n1\n");
        RecorderFiles.compress(days, day);
        Files.writeString(days.resolve("2026-12-24.csv"), "h\n2\n");
        RecorderFiles.compress(days, day);
        assertEquals("h\n1\n", unzip("days/2026-12-24.csv.gz"));
        assertEquals("h\n2\n", unzip("days/2026-12-24-2.csv.gz"));
        Files.write(days.resolve("2026-12-24-2.csv.gz"), new byte[]{1, 2, 3}); // damaged archive
        Files.writeString(days.resolve("2026-12-24.csv"), "h\n2\n");
        RecorderFiles.compress(days, day);
        assertEquals("h\n2\n", unzip("days/2026-12-24-3.csv.gz"));
    }

    @Test
    void aLateResultUpdatesTheSummaryOfAnArchivedDay() throws Exception {
        recordLastMarketOfTheDay();
        when(kalshi.getEventMarkets(anyString())).thenReturn(List.of());
        recorder.write((MIDNIGHT + 5 * 3_600) * 1000);
        recorder.write((MIDNIGHT + 6 * 3_600 + 1) * 1000);
        String withoutResult = Files.readString(folder.resolve("daily.csv"));
        Files.writeString(folder.resolve("daily.csv"), "2026-12-23,keep\n", java.nio.file.StandardOpenOption.APPEND);

        when(kalshi.getEventMarkets(anyString())).thenReturn(List.of(settledAtMidnight()));
        recorder.write((MIDNIGHT + 7 * 3_600) * 1000);
        assertTrue(withoutResult.contains("2026-12-24,1,0,"));
        assertEquals(List.of(DaySummary.DAY_HEADER,
                        "2026-12-24,1,1,1,1,1,1,1,0.05,1,1,0.05,49980,50004,49980,49980,100,200", "2026-12-23,keep"),
                Files.readAllLines(folder.resolve("daily.csv")));
        List<String> paths = Files.readAllLines(folder.resolve("market_paths.csv"));
        assertEquals(2, paths.size());
        assertTrue(paths.get(1).startsWith(TICKER + ",2026-12-25 00:00:00,yes,2,"));
        recorder.write((MIDNIGHT + 7 * 3_600 + 10) * 1000);
        assertEquals("[]", Files.readString(folder.resolve("pending.json")));
    }

    @Test
    void aDamagedOrBlockedDayDoesNotHoldUpTheOthers() throws Exception {
        Path days = Files.createDirectories(folder.resolve("days"));
        String rest = ",".repeat(15);
        byte[] damaged = (MarketRecorder.SECOND_HEADER + "\n2026-12-21 12:00:00" + rest + "\n2026-12-21 12:00:0X" + rest
                + "\n").getBytes();
        damaged[damaged.length - 2 - rest.length()] = (byte) 0xFF; // not valid text
        Files.write(days.resolve("2026-12-21.csv"), damaged);
        Files.createDirectories(days.resolve("2026-12-22.csv/x")); // can't be read at all
        Files.writeString(days.resolve("2026-12-23.csv"),
                MarketRecorder.SECOND_HEADER + "\n2026-12-23 12:00:00" + rest + "\n");
        recorder.write((CLOSE - 160) * 1000);

        assertTrue(Files.exists(days.resolve("2026-12-21.csv.gz")));
        assertTrue(Files.exists(days.resolve("2026-12-22.csv/x")));
        assertTrue(Files.exists(days.resolve("2026-12-23.csv.gz")));
        assertFalse(Files.exists(days.resolve("2026-12-23.csv")));
        assertEquals(List.of("date", "2026-12-21", "2026-12-23"), Files.readAllLines(folder.resolve("daily.csv"))
                .stream().map(l -> l.split(",")[0]).toList());
    }

    @Test
    void anUnsettledMarketOnlyDelaysItsOwnDay() throws Exception {
        recordLastMarketOfTheDay(); // never settles
        when(kalshi.getEventMarkets(anyString())).thenReturn(List.of());
        recorder.write((MIDNIGHT + 7 * 3_600) * 1000);
        when(tracker.current()).thenReturn(null);
        recorder.sample(MIDNIGHT + 40_000);
        recorder.write((MIDNIGHT + 86_400 + 90) * 1000); // 90 seconds after the next midnight
        assertTrue(Files.exists(folder.resolve("days/2026-12-25.csv.gz")));
        assertFalse(Files.readString(folder.resolve("pending.json")).equals("[]"));
    }

    @Test
    void aDamagedArchiveNextToTheOriginalIsNotUsed() throws Exception {
        recordLastMarketOfTheDay();
        when(kalshi.getEventMarkets(anyString())).thenReturn(List.of(settledAtMidnight()));
        Files.createDirectories(folder.resolve("days"));
        Files.write(folder.resolve("days/2026-12-24.csv.gz"), new byte[]{1, 2, 3});
        recorder.write((MIDNIGHT + 120) * 1000);
        assertTrue(Files.readAllLines(folder.resolve("daily.csv")).get(1).endsWith(",100,200"));
        assertFalse(Files.exists(folder.resolve("days/2026-12-24.csv")));
        assertEquals(1 + 200, unzip("days/2026-12-24-2.csv.gz").lines().count());

        // Without the original, a damaged archive must not replace a good summary with a partial one
        assertThrows(IOException.class, () -> DaySummary.of(RecorderFiles.filesOf(folder.resolve("days"),
                LocalDate.parse("2026-12-24"))));
    }

    @Test
    void readsADaysArchivesInTheOrderTheyWereMade() throws Exception {
        Path days = Files.createDirectories(folder.resolve("days"));
        LocalDate day = LocalDate.parse("2026-12-24");
        for (int i = 1; i <= 11; i++) {
            Files.writeString(days.resolve("2026-12-24.csv"), "part " + i);
            RecorderFiles.compress(days, day);
        }
        Files.writeString(days.resolve("2026-12-24.csv"), "now");
        List<String> names = RecorderFiles.filesOf(days, day).stream().map(f -> f.getFileName().toString()).toList();
        assertEquals("2026-12-24.csv.gz", names.get(0));
        assertEquals("2026-12-24-2.csv.gz", names.get(1));
        assertEquals("2026-12-24-11.csv.gz", names.get(10));
        assertEquals("2026-12-24.csv", names.get(11));
    }

    @Test
    void continuesAfterAHalfWrittenLine() throws Exception {
        Files.createDirectories(folder.resolve("days"));
        Files.writeString(folder.resolve("days/2026-12-24.csv"), MarketRecorder.SECOND_HEADER + "\n2026-12-25 01:0");
        sampleAt(170, 49_980);
        recorder.write((CLOSE - 160) * 1000);
        assertEquals(3, Files.readAllLines(folder.resolve("days/2026-12-24.csv")).size());
    }

    @Test
    void addsToTheFilledInFileButNotToOneWithOtherColumns() throws Exception {
        Path markets = folder.resolve("markets.csv");
        Files.writeString(markets, "\uFEFF" + MarketRecorder.MARKET_HEADER + "\r\nold" + ",".repeat(MarketRecorder.MARKET_COLUMNS.size() - 1) + "\r\n");
        assertEquals(markets, RecorderFiles.withHeader(markets, MarketRecorder.MARKET_HEADER));
        assertEquals(java.util.Set.of("old"), RecorderFiles.firstColumn(markets, MarketRecorder.MARKET_COLUMNS.size()));
        Files.writeString(markets, "a,b\n1,2\n");
        assertEquals(folder.resolve("markets-2.csv"), RecorderFiles.withHeader(markets, MarketRecorder.MARKET_HEADER));
    }

    @Test
    void volatilityIsTheTypicalMoveOfAMinute() {
        List<BrtiIndexStream.Tick> ticks = new ArrayList<>();
        java.util.Random random = new java.util.Random(1);
        double price = 50_000;
        for (int i = 0; i <= 3_600; i++) {
            ticks.add(new BrtiIndexStream.Tick(i * 1000L, price));
            price *= Math.exp(0.0001 * random.nextGaussian());
        }
        // 0.01% a second = 0.01% * sqrt(60) * 50,000 = $38.7 a minute
        assertEquals(38.7, Volatility.typicalMinuteMove(ticks, 50_000), 4);
        assertNull(Volatility.typicalMinuteMove(ticks.subList(0, 2_000), 50_000), "less than 80% of the hour");
    }

    @Test
    void coinbaseVolumeCountsOnlyFullyObservedSeconds() {
        CoinbaseTradeFeed feed = new CoinbaseTradeFeed(new ObjectMapper());
        long t = 1_798_000_000_000L;
        assertNull(feed.drain(t + 1_000));
        feed.onMessage("{\"type\":\"last_match\",\"side\":\"sell\",\"size\":\"9\",\"price\":\"1\"}", t + 1_500);
        assertNull(feed.drain(t + 2_000), "connected halfway through this second");
        feed.onMessage("{\"type\":\"match\",\"side\":\"sell\",\"size\":\"0.25\",\"price\":\"50000.1\"}", t + 2_100);
        feed.onMessage("{\"type\":\"match\",\"side\":\"buy\",\"size\":\"0.5\",\"price\":\"50000\"}", t + 2_200);
        assertEquals(new CoinbaseTradeFeed.Trades(50_000.0, 0.75, 0.25), feed.drain(t + 3_000));
        assertEquals(new CoinbaseTradeFeed.Trades(50_000.0, 0, 0), feed.drain(t + 4_000));
        assertNull(feed.drain(t + 9_000), "silent, not quiet");
    }
}
