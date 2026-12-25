package com.recorder;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.model.kalshi.KalshiOrderBook;
import com.model.kalshi.Market;
import com.service.BrtiIndexStream;
import com.service.FifteenMinMarketTracker;
import com.service.KalshiOrderBookStream;
import com.service.KalshiService;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Profile;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * Records every 15-minute market, reversal or not, to look for patterns later. Never trades. Runs in its own
 * container (bit15-recorder), so nothing here can slow down or stop a trading bot.
 *
 *   markets.csv             one row per settled market, with what was known at 180, 120 and 60 seconds left
 *   days/<day>.csv          one row per second, New York days. Once the day is over and its last market has a
 *                           result, it is summarized and compressed to .csv.gz (archiveFinishedDays)
 *   daily.csv               the summary: one row per day
 *   market_paths.csv        the summary: one row per market, from its per-second rows
 *   pending.json            markets still waiting for Kalshi's result, so a restart doesn't lose them
 *
 * The sampler thread reads the live feeds once a second and never touches the disk or network; the writer
 * thread saves the files and asks Kalshi for results. A value that wasn't known is left blank.
 */
@Slf4j
@Service
@Profile("fifteen-min")
@ConditionalOnProperty(name = "recorder.enabled", havingValue = "true")
public class MarketRecorder {
    static final int[] SNAPSHOT_SECONDS = {180, 120, 60};
    /** A snapshot later than this (e.g. just restarted) is left blank rather than stored under the wrong time. */
    private static final int SNAPSHOT_SLACK_SECONDS = 2;
    private static final long MAX_BTC_AGE_MS = 5_000;
    private static final int HOUR = 3_600;
    /** Seconds kept in memory while the day's file can't be written (e.g. open in Excel). */
    private static final int MAX_UNSAVED_SECONDS = 12 * HOUR;
    private static final long FIRST_RESULT_CHECK_MS = 30_000;
    private static final long GIVE_UP_MS = 7 * 24 * 3_600_000L;
    /** A finished day waits this long for missing results before it is archived without them... */
    private static final long ARCHIVE_WAIT_MS = 6 * 3_600_000L;
    /** ...and at least this long after a start, when the results of a day the PC was off for are still coming in. */
    private static final long ARCHIVE_WAIT_AFTER_START_MS = 600_000;

    static final List<String> SNAPSHOT_COLUMNS = List.of("btc", "distance", "leader", "volatility", "quietness",
            "move_1m", "volume_1m", "volume_ratio", "yes_bid", "yes_ask", "no_bid", "no_ask", "reversed");
    static final List<String> MARKET_COLUMNS = marketColumns();
    static final String MARKET_HEADER = String.join(",", MARKET_COLUMNS);
    static final String SECOND_HEADER = "time_utc,ticker,seconds_left,strike,btc,yes_bid,yes_bid_size,yes_ask,"
            + "yes_ask_size,no_bid,no_ask,final_minute_avg,final_minute_ticks,coinbase_price,coinbase_volume,"
            + "coinbase_buy_volume";

    private static final ZoneId NEW_YORK = ZoneId.of("America/New_York");
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** A market whose snapshots are being taken or that waits for its result. cells = column -> value. */
    record PendingMarket(String ticker, String eventTicker, long closeMs, Map<String, String> cells) {}

    private record SecondRow(LocalDate day, String line) {}

    private final FifteenMinMarketTracker tracker;
    private final KalshiOrderBookStream books;
    private final BrtiIndexStream brti;
    private final CoinbaseTradeFeed coinbase;
    private final KalshiService kalshi;
    private final ObjectMapper json = new ObjectMapper();

    private final Path folder;
    private final Path daysFolder;
    private final Path pendingFile;
    private Path marketsFile;

    private final ScheduledExecutorService sampler = daemon("recorder-sampler");
    private final ScheduledExecutorService writer = daemon("recorder-writer");

    // Sampler thread only
    private long lastSecond;
    /** BTC traded in each of the last 3,600 seconds, oldest first; null = the feed was down. */
    private final Deque<Double> volumes = new LinkedList<>();

    /** Rows not yet on disk; guarded by itself. */
    private final Deque<SecondRow> unsaved = new ArrayDeque<>();
    /** By ticker; guarded by itself, cells included. */
    private final Map<String, PendingMarket> pending = new TreeMap<>();
    private volatile boolean pendingChanged;

    // Writer thread only
    private Set<String> recorded = new HashSet<>();
    private boolean loaded;
    private boolean writeFailing;
    private long startedMs;
    private long nextArchiveTry;
    private final Set<LocalDate> archiveFailures = new HashSet<>();
    private final Map<String, Long> nextResultCheck = new LinkedHashMap<>();

    public MarketRecorder(FifteenMinMarketTracker tracker, KalshiOrderBookStream books, BrtiIndexStream brti,
                          CoinbaseTradeFeed coinbase, KalshiService kalshi,
                          @Value("${ledger.dir}/${bot.name}") Path folder) {
        this.tracker = tracker;
        this.books = books;
        this.brti = brti;
        this.coinbase = coinbase;
        this.kalshi = kalshi;
        this.marketsFile = folder.resolve("markets.csv");
        this.folder = folder;
        this.daysFolder = folder.resolve("days");
        this.pendingFile = folder.resolve("pending.json");
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        log.info("Recorder — writing every 15-minute market to {}", marketsFile.toAbsolutePath());
        sampler.execute(this::sampleAndReschedule);
        writer.scheduleWithFixedDelay(() -> write(System.currentTimeMillis()), 0, 10, TimeUnit.SECONDS);
    }

    @PreDestroy
    public void stop() {
        sampler.shutdownNow();
        writer.shutdown();
        try {
            writer.awaitTermination(6, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        try {
            save();
        } catch (IOException e) {
            log.warn("Recorder — could not save the last rows: {}", e.toString());
        }
    }

    // ─── Sampling, once a second ─────────────────────────────────────────────

    private void sampleAndReschedule() {
        long second = Math.round(System.currentTimeMillis() / 1000.0);
        try {
            if (second > lastSecond) {
                lastSecond = second;
                sample(second);
            }
        } catch (Throwable t) {
            log.warn("Recorder — could not record {}", Instant.ofEpochSecond(second), t);
        } finally {
            if (!sampler.isShutdown()) {
                sampler.schedule(this::sampleAndReschedule,
                        Math.max(1, (second + 1) * 1000 - System.currentTimeMillis()), TimeUnit.MILLISECONDS);
            }
        }
    }

    /** Stores what is known right now, at this whole second (UTC). */
    void sample(long second) {
        long nowMs = second * 1000;
        CoinbaseTradeFeed.Trades trades = coinbase.drain(System.currentTimeMillis());
        volumes.addLast(trades == null ? null : trades.volume());
        if (volumes.size() > HOUR) {
            volumes.removeFirst();
        }

        Market market = tracker.current();
        if (market != null && (market.getClose_time() == null
                || market.getClose_time().toInstant().toEpochMilli() <= nowMs)) {
            market = null; // the next one isn't listed yet
        }
        Integer secondsLeft = market == null ? null : (int) (market.getClose_time().toEpochSecond() - second);
        Double strike = market == null ? null : market.getFloor_strike();
        BrtiIndexStream.Tick tick = brti.latest();
        Double btc = tick == null || nowMs - tick.timeMs() > MAX_BTC_AGE_MS ? null : tick.value();
        KalshiOrderBook book = market == null ? null : books.getBook(market.getTicker());
        BigDecimal yesBid = book == null ? null : book.bestYesBid();
        BigDecimal yesAsk = book == null ? null : book.bestYesAsk();
        BigDecimal noBid = book == null ? null : book.bestNoBid();
        BigDecimal noAsk = book == null ? null : book.bestNoAsk();
        BrtiIndexStream.FinalMinute minute = secondsLeft == null || secondsLeft >= 60 ? null : brti.finalMinute();
        if (minute != null && minute.tickTimeMs() <= market.getClose_time().toInstant().toEpochMilli() - 60_000) {
            minute = null; // still the previous market's
        }

        Instant time = Instant.ofEpochSecond(second);
        String line = String.join(",", text(TIME.format(time.atOffset(ZoneOffset.UTC))),
                market == null ? "" : market.getTicker(), text(secondsLeft), text(strike), text(btc),
                text(yesBid), yesBid == null ? "" : text(book.noAskSize()),
                text(yesAsk), yesAsk == null ? "" : text(book.yesAskSize()), text(noBid), text(noAsk),
                minute == null ? "" : text(minute.avg()), minute == null ? "" : text(minute.count()),
                trades == null ? "" : text(trades.lastPrice()), trades == null ? "" : number(trades.volume(), 8),
                trades == null ? "" : number(trades.buyVolume(), 8));
        synchronized (unsaved) {
            unsaved.addLast(new SecondRow(LocalDate.ofInstant(time, NEW_YORK), line));
            if (unsaved.size() > MAX_UNSAVED_SECONDS) {
                unsaved.removeFirst();
            }
        }

        if (secondsLeft == null) {
            return;
        }
        for (int at : SNAPSHOT_SECONDS) {
            if (secondsLeft <= at && secondsLeft >= at - SNAPSHOT_SLACK_SECONDS) {
                snapshot(market, at, strike, btc, yesBid, yesAsk, noBid, noAsk);
            }
        }
    }

    private void snapshot(Market market, int at, Double strike, Double btc, BigDecimal yesBid, BigDecimal yesAsk,
                          BigDecimal noBid, BigDecimal noAsk) {
        synchronized (pending) {
            PendingMarket existing = pending.get(market.getTicker());
            if (existing != null && existing.cells().containsKey(column("leader", at))) {
                return; // taken a second ago
            }
        }
        Map<String, String> cells = new LinkedHashMap<>();
        cells.put(column("btc", at), text(btc));
        cells.put(column("distance", at), btc == null || strike == null ? "" : number(btc - strike, 2));
        cells.put(column("leader", at), btc == null || strike == null ? "" : btc >= strike ? "yes" : "no");
        cells.put(column("volatility", at),
                btc == null ? "" : number(Volatility.typicalMinuteMove(brti.recentTicks(HOUR + 10), btc), 3));
        cells.put(column("quietness", at), btc == null ? "" : number(brti.quietness(), 4));
        cells.put(column("move_1m", at), btc == null ? "" : number(moveOverLastMinute(), 2));
        Double volume = volumeLastMinute();
        cells.put(column("volume_1m", at), number(volume, 4));
        cells.put(column("volume_ratio", at), number(volumeRatio(volume), 3));
        cells.put(column("yes_bid", at), text(yesBid));
        cells.put(column("yes_ask", at), text(yesAsk));
        cells.put(column("no_bid", at), text(noBid));
        cells.put(column("no_ask", at), text(noAsk));
        synchronized (pending) {
            pending.computeIfAbsent(market.getTicker(), t -> new PendingMarket(t, market.getEvent_ticker(),
                    market.getClose_time().toInstant().toEpochMilli(), new LinkedHashMap<>())).cells().putAll(cells);
            pendingChanged = true;
        }
    }

    private Double moveOverLastMinute() {
        List<BrtiIndexStream.Tick> ticks = brti.recentTicks(63);
        BrtiIndexStream.Tick last = ticks.getLast();
        BrtiIndexStream.Tick before = null; // the newest tick at least 60 seconds older
        for (BrtiIndexStream.Tick t : ticks) {
            if (t.timeMs() <= last.timeMs() - 60_000) {
                before = t;
            }
        }
        return before == null ? null : last.value() - before.value();
    }

    private Double volumeLastMinute() {
        if (volumes.size() < 60) {
            return null;
        }
        double sum = 0;
        for (Double v : new ArrayList<>(volumes).subList(volumes.size() - 60, volumes.size())) {
            if (v == null) {
                return null;
            }
            sum += v;
        }
        return sum;
    }

    /** Last minute's volume over the last hour's average minute; null until 80% of the hour is known. */
    private Double volumeRatio(Double lastMinute) {
        double sum = 0;
        int known = 0;
        for (Double v : volumes) {
            if (v != null) {
                sum += v;
                known++;
            }
        }
        return lastMinute == null || known < HOUR * 0.8 || sum == 0 ? null : lastMinute / (sum / known * 60);
    }

    // ─── Saving and results, every 10 seconds ────────────────────────────────

    void write(long nowMs) {
        try {
            save();
            checkResults(nowMs);
            save();
            archiveFinishedDays(nowMs);
            if (writeFailing) {
                writeFailing = false;
                log.info("Recorder — files can be written again");
            }
        } catch (Throwable t) {
            if (!writeFailing) {
                writeFailing = true;
                log.warn("Recorder — can't write, keeping rows in memory and retrying. Is a file open in Excel?", t);
            }
        }
    }

    /** Saves what is only in memory. If a file can't be written, its rows stay in memory for the next try. */
    private synchronized void save() throws IOException {
        load();
        savePending();
        saveSeconds();
    }

    /**
     * Summarizes and compresses every day that is over, usually two minutes after midnight New York time, once its
     * last market (11:45 PM to 12:00 AM) has a result. Days missed while the PC was off are caught up on start.
     */
    private void archiveFinishedDays(long nowMs) throws IOException {
        if (startedMs == 0) {
            startedMs = nowMs;
        }
        if (nowMs < nextArchiveTry) {
            return;
        }
        LocalDate today = LocalDate.ofInstant(Instant.ofEpochMilli(nowMs), NEW_YORK);
        long midnight = midnight(today);
        if (nowMs < midnight + 60_000) {
            return; // yesterday's last second may still be in memory
        }
        nextArchiveTry = nowMs + 60_000; // if a file can't be written
        boolean waiting = false;
        boolean failed = false;
        for (LocalDate day : RecorderFiles.daysBefore(daysFolder, today)) {
            if (missingResults(day) && nowMs < Math.max(midnight(day.plusDays(1)) + ARCHIVE_WAIT_MS,
                    startedMs + ARCHIVE_WAIT_AFTER_START_MS)) {
                waiting = true;
                continue;
            }
            try {
                summarize(day);
                RecorderFiles.compress(daysFolder, day);
                archiveFailures.remove(day);
            } catch (IOException | RuntimeException e) {
                failed = true; // the other days still get their turn
                if (archiveFailures.add(day)) {
                    log.warn("Recorder — could not archive {}, its data is kept and it is tried again every minute", day, e);
                }
            }
        }
        if (!failed) {
            nextArchiveTry = waiting ? 0 : midnight(today.plusDays(1));
        }
    }

    private boolean missingResults(LocalDate day) {
        synchronized (pending) {
            return pending.values().stream().anyMatch(p -> day.equals(dayOf(p)));
        }
    }

    /** The New York day a market belongs to; the one closing at midnight belongs to the day that ends. */
    private static LocalDate dayOf(PendingMarket p) {
        return LocalDate.ofInstant(Instant.ofEpochMilli(p.closeMs() - 1), NEW_YORK);
    }

    private static long midnight(LocalDate day) {
        return day.atStartOfDay(NEW_YORK).toInstant().toEpochMilli();
    }

    /** Writes the day to daily.csv and its markets to market_paths.csv, replacing rows from an earlier try. */
    private void summarize(LocalDate day) throws IOException {
        DaySummary summary = DaySummary.of(RecorderFiles.filesOf(daysFolder, day));
        Map<String, Map<String, String>> markets = marketRows(summary.tickers());
        Map<String, String> pathRows = summary.pathRows(markets);
        if (!pathRows.isEmpty()) {
            RecorderFiles.upsert(RecorderFiles.withHeader(folder.resolve("market_paths.csv"), DaySummary.PATH_HEADER),
                    DaySummary.PATH_HEADER, pathRows);
        }
        String row = summary.dayRow(day, markets);
        RecorderFiles.upsert(RecorderFiles.withHeader(folder.resolve("daily.csv"), DaySummary.DAY_HEADER),
                DaySummary.DAY_HEADER, Map.of(day.toString(), row));
        log.info("Recorder — day summary: {}", row);
    }

    /** A result that came after its day was archived: redo that day's summary from the archive. */
    private void summarizeAgainIfArchived(PendingMarket p) throws IOException {
        LocalDate day = dayOf(p);
        List<Path> files = RecorderFiles.filesOf(daysFolder, day);
        if (!files.isEmpty() && !Files.exists(daysFolder.resolve(day + ".csv"))) {
            summarize(day);
        }
    }

    /** These markets' rows in markets.csv, by ticker, as column -> value. */
    private Map<String, Map<String, String>> marketRows(Set<String> tickers) throws IOException {
        Map<String, Map<String, String>> rows = new HashMap<>();
        if (Files.exists(marketsFile)) {
            try (Stream<String> lines = RecorderFiles.lines(marketsFile)) {
                lines.map(line -> line.split(",", -1))
                        .filter(cells -> cells.length == MARKET_COLUMNS.size() && tickers.contains(cells[0]))
                        .forEach(cells -> {
                            Map<String, String> row = new HashMap<>();
                            for (int i = 0; i < cells.length; i++) {
                                row.put(MARKET_COLUMNS.get(i), cells[i]);
                            }
                            rows.put(cells[0], row);
                        });
            }
        }
        return rows;
    }

    /** Picks up where the last run stopped. */
    private void load() throws IOException {
        if (loaded) {
            return;
        }
        marketsFile = RecorderFiles.withHeader(marketsFile, MARKET_HEADER);
        recorded = RecorderFiles.firstColumn(marketsFile, MARKET_COLUMNS.size());
        if (Files.exists(pendingFile)) {
            List<PendingMarket> saved = List.of();
            try {
                saved = json.readValue(pendingFile.toFile(), new TypeReference<>() {});
            } catch (com.fasterxml.jackson.core.JacksonException e) {
                log.warn("Recorder — {} is damaged, starting without it: {}", pendingFile, e.toString());
            }
            synchronized (pending) {
                for (PendingMarket p : saved) {
                    pending.merge(p.ticker(), p, (fresh, old) -> {
                        old.cells().forEach(fresh.cells()::putIfAbsent);
                        return fresh;
                    });
                }
            }
        }
        loaded = true;
        log.info("Recorder — {} markets already recorded, {} waiting for a result", recorded.size(), pending.size());
    }

    private void savePending() throws IOException {
        if (!pendingChanged) {
            return;
        }
        byte[] content;
        synchronized (pending) {
            content = json.writeValueAsBytes(pending.values());
            pendingChanged = false;
        }
        try {
            RecorderFiles.replace(pendingFile, content);
        } catch (IOException e) {
            pendingChanged = true;
            throw e;
        }
    }

    private void saveSeconds() throws IOException {
        while (true) {
            List<SecondRow> batch = new ArrayList<>(); // rows of one day
            synchronized (unsaved) {
                for (SecondRow row : unsaved) {
                    if (!batch.isEmpty() && !row.day().equals(batch.getFirst().day())) {
                        break;
                    }
                    batch.add(row);
                }
            }
            if (batch.isEmpty()) {
                return;
            }
            Path file = daysFolder.resolve(batch.getFirst().day() + ".csv");
            RecorderFiles.append(file, SECOND_HEADER, batch.stream().map(SecondRow::line).toList());
            synchronized (unsaved) {
                Set<SecondRow> saved = Collections.newSetFromMap(new IdentityHashMap<>());
                saved.addAll(batch);
                unsaved.removeIf(saved::contains);
            }
        }
    }

    private void checkResults(long nowMs) throws IOException {
        List<PendingMarket> closed;
        synchronized (pending) {
            closed = pending.values().stream().filter(p -> nowMs >= p.closeMs() + FIRST_RESULT_CHECK_MS).toList();
        }
        for (PendingMarket p : closed) {
            if (nowMs < nextResultCheck.getOrDefault(p.ticker(), 0L)) {
                continue;
            }
            if (recorded.contains(p.ticker())) {
                finish(p, nowMs); // stopped between writing the row and updating pending.json
                continue;
            }
            Market settled = null;
            try {
                settled = kalshi.getEventMarkets(p.eventTicker()).stream()
                        .filter(m -> p.ticker().equals(m.getTicker())).findFirst().orElse(null);
            } catch (Exception e) {
                log.debug("Recorder — could not read the result of {}: {}", p.ticker(), e.toString());
            }
            boolean hasResult = settled != null && ("yes".equals(settled.getResult()) || "no".equals(settled.getResult()));
            if (!hasResult && nowMs < p.closeMs() + GIVE_UP_MS) {
                // Usually settled within a minute; after 10 minutes only look every 5
                nextResultCheck.put(p.ticker(), nowMs + (nowMs < p.closeMs() + 600_000 ? 15_000 : 300_000));
                continue;
            }
            nextResultCheck.put(p.ticker(), nowMs + 60_000); // if the file can't be written
            RecorderFiles.append(marketsFile, MARKET_HEADER, List.of(marketRow(p, settled)));
            recorded.add(p.ticker());
            finish(p, nowMs);
            log.info("Recorder — {} saved, result {}", p.ticker(), hasResult ? settled.getResult() : "unknown");
        }
    }

    /** The market's row is in markets.csv: update the summary if its day already has one, then forget it. */
    private void finish(PendingMarket p, long nowMs) {
        try {
            summarizeAgainIfArchived(p);
        } catch (IOException | RuntimeException e) {
            if (nowMs < p.closeMs() + GIVE_UP_MS) {
                nextResultCheck.put(p.ticker(), nowMs + 3_600_000);
                log.warn("Recorder — will retry in an hour adding {} to its day's summary: {}", p.ticker(), e.toString());
                return;
            }
        }
        forget(p);
    }

    private void forget(PendingMarket p) {
        nextResultCheck.remove(p.ticker());
        synchronized (pending) {
            pending.remove(p.ticker());
            pendingChanged = true;
        }
    }

    static String marketRow(PendingMarket p, Market settled) {
        String result = settled == null || settled.getResult() == null ? "" : settled.getResult();
        Map<String, String> row = new LinkedHashMap<>(p.cells());
        Instant close = Instant.ofEpochMilli(p.closeMs());
        row.put("ticker", p.ticker());
        row.put("source", "live_brti");
        row.put("close_utc", TIME.format(close.atOffset(ZoneOffset.UTC)));
        row.put("close_new_york", TIME.format(close.atZone(NEW_YORK)));
        row.put("strike", settled == null ? "" : text(settled.getFloor_strike()));
        row.put("final_price", settled == null || settled.getExpiration_value() == null ? ""
                : settled.getExpiration_value().replace(",", ""));
        row.put("result", result);
        for (int at : SNAPSHOT_SECONDS) {
            String leader = row.getOrDefault(column("leader", at), "");
            row.put(column("reversed", at), leader.isEmpty() || result.isEmpty() ? "" : leader.equals(result) ? "0" : "1");
        }
        return String.join(",", MARKET_COLUMNS.stream().map(c -> row.getOrDefault(c, "")).toList());
    }

    // ─── Formatting ──────────────────────────────────────────────────────────

    private static List<String> marketColumns() {
        List<String> columns = new ArrayList<>(List.of("ticker", "source", "close_utc", "close_new_york", "strike",
                "final_price", "result"));
        for (int at : SNAPSHOT_SECONDS) {
            SNAPSHOT_COLUMNS.forEach(name -> columns.add(column(name, at)));
        }
        return List.copyOf(columns);
    }

    /** e.g. distance_180s */
    static String column(String name, int secondsLeft) {
        return name + "_" + secondsLeft + "s";
    }

    static String text(Object value) {
        return switch (value) {
            case null -> "";
            case BigDecimal d -> d.signum() == 0 ? "0" : d.stripTrailingZeros().toPlainString();
            case Double d -> text(BigDecimal.valueOf(d));
            default -> value.toString();
        };
    }

    static String number(Double value, int decimals) {
        return value == null || !Double.isFinite(value) ? ""
                : text(BigDecimal.valueOf(value).setScale(decimals, RoundingMode.HALF_UP));
    }

    private static ScheduledExecutorService daemon(String name) {
        return Executors.newSingleThreadScheduledExecutor(r -> {
            Thread thread = new Thread(r, name);
            thread.setDaemon(true);
            return thread;
        });
    }
}
