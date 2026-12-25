package com.recorder;

import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/** Boils one day of per-second rows down to one row per market (market_paths.csv) and one row (daily.csv). */
@Slf4j
final class DaySummary {
    static final String PATH_HEADER = "ticker,close_new_york,result,crossings,last_cross_seconds_left,max_above,"
            + "max_below,yes_low_ask_5m,yes_low_ask_seconds_left,no_low_ask_5m,no_low_ask_seconds_left,volume,"
            + "seconds_recorded";
    static final String DAY_HEADER = "date,markets,with_result,reversal_rate_180s,reversal_rate_120s,"
            + "reversal_rate_60s,cheap_bets_180s,cheap_wins_180s,cheap_avg_ask_180s,cheap_bets_120s,cheap_wins_120s,"
            + "cheap_avg_ask_120s,btc_open,btc_high,btc_low,btc_close,volume,seconds_recorded";
    /** "Cheap" = a side asking at most this at the snapshot. */
    private static final double CHEAP_ASK = 0.10;
    private static final int LOW_ASK_SECONDS = 300;

    private static final List<String> SECOND_COLUMNS = List.of(MarketRecorder.SECOND_HEADER.split(","));
    private static final int TICKER = SECOND_COLUMNS.indexOf("ticker");
    private static final int SECONDS_LEFT = SECOND_COLUMNS.indexOf("seconds_left");
    private static final int STRIKE = SECOND_COLUMNS.indexOf("strike");
    private static final int BTC = SECOND_COLUMNS.indexOf("btc");
    private static final int YES_ASK = SECOND_COLUMNS.indexOf("yes_ask");
    private static final int NO_ASK = SECOND_COLUMNS.indexOf("no_ask");
    private static final int VOLUME = SECOND_COLUMNS.indexOf("coinbase_volume");

    /** What one market did, second by second. */
    private static final class MarketPath {
        private Boolean above;
        private int crossings;
        private Integer lastCrossLeft;
        private Double maxAbove;
        private Double maxBelow;
        private Double yesLow;
        private Integer yesLowLeft;
        private Double noLow;
        private Integer noLowLeft;
        private Double volume;
        private int seconds;

        private void add(String[] row) {
            seconds++;
            int left = row[SECONDS_LEFT].isEmpty() ? 0 : (int) Double.parseDouble(row[SECONDS_LEFT]);
            Double btc = value(row[BTC]);
            Double strike = value(row[STRIKE]);
            if (btc != null && strike != null) {
                double distance = btc - strike;
                boolean nowAbove = distance >= 0;
                if (above != null && above != nowAbove) {
                    crossings++;
                    lastCrossLeft = left;
                }
                above = nowAbove;
                maxAbove = Math.max(maxAbove == null ? 0 : maxAbove, distance);
                maxBelow = Math.max(maxBelow == null ? 0 : maxBelow, -distance);
            }
            if (left <= LOW_ASK_SECONDS) {
                Double yes = value(row[YES_ASK]);
                if (yes != null && (yesLow == null || yes < yesLow)) {
                    yesLow = yes;
                    yesLowLeft = left;
                }
                Double no = value(row[NO_ASK]);
                if (no != null && (noLow == null || no < noLow)) {
                    noLow = no;
                    noLowLeft = left;
                }
            }
            Double traded = value(row[VOLUME]);
            if (traded != null) {
                volume = (volume == null ? 0 : volume) + traded;
            }
        }
    }

    private final Map<String, MarketPath> paths = new LinkedHashMap<>();
    private Double open;
    private double high = Double.NEGATIVE_INFINITY;
    private double low = Double.POSITIVE_INFINITY;
    private Double close;
    private Double volume;
    private int seconds;

    /**
     * Reads a day's files. Damaged lines are skipped, and so is a second that was in an earlier file. An archive that
     * can't be read is only skipped while the day's uncompressed file is there too; otherwise data would be missing.
     */
    static DaySummary of(List<Path> files) throws IOException {
        DaySummary day = new DaySummary();
        Set<String> times = new HashSet<>();
        for (Path file : files) {
            try (Stream<String> lines = RecorderFiles.lines(file)) {
                lines.map(line -> line.split(",", -1))
                        .filter(row -> row.length == SECOND_COLUMNS.size() && Character.isDigit(first(row[0])))
                        .filter(row -> times.add(row[0]))
                        .forEach(day::addIfValid);
            } catch (IOException | UncheckedIOException e) {
                boolean hasOriginal = files.getLast().toString().endsWith(".csv");
                if (!hasOriginal || file.equals(files.getLast())) {
                    throw e instanceof UncheckedIOException u ? u.getCause() : (IOException) e;
                }
                log.warn("Recorder — {} is damaged, using the uncompressed file: {}", file, e.toString());
            }
        }
        return day;
    }

    private static char first(String cell) {
        return cell.isEmpty() ? ' ' : cell.charAt(0);
    }

    private void addIfValid(String[] row) {
        try {
            for (int i = SECONDS_LEFT; i < row.length; i++) {
                value(row[i]);
            }
        } catch (NumberFormatException e) {
            return;
        }
        add(row);
    }

    private void add(String[] row) {
        Double btc = value(row[BTC]);
        Double traded = value(row[VOLUME]);
        if (!row[TICKER].isEmpty()) {
            paths.computeIfAbsent(row[TICKER], t -> new MarketPath()).add(row);
        }
        seconds++;
        if (btc != null) {
            open = open == null ? btc : open;
            close = btc;
            high = Math.max(high, btc);
            low = Math.min(low, btc);
        }
        if (traded != null) {
            volume = (volume == null ? 0 : volume) + traded;
        }
    }

    Set<String> tickers() {
        return paths.keySet();
    }

    /** One line per market. markets = its row in markets.csv by column name, by ticker. */
    Map<String, String> pathRows(Map<String, Map<String, String>> markets) {
        Map<String, String> rows = new LinkedHashMap<>();
        paths.forEach((ticker, p) -> {
            Map<String, String> market = markets.getOrDefault(ticker, Map.of());
            rows.put(ticker, String.join(",", ticker, market.getOrDefault("close_new_york", ""),
                    market.getOrDefault("result", ""), text(p.above == null ? null : p.crossings),
                    text(p.lastCrossLeft), number(p.maxAbove, 2), number(p.maxBelow, 2), text(p.yesLow),
                    text(p.yesLowLeft), text(p.noLow), text(p.noLowLeft), number(p.volume, 4), text(p.seconds)));
        });
        return rows;
    }

    String dayRow(LocalDate date, Map<String, Map<String, String>> allMarkets) {
        List<Map<String, String>> markets = paths.keySet().stream().filter(allMarkets::containsKey)
                .map(allMarkets::get).toList();
        List<String> cells = new ArrayList<>(List.of(date.format(DateTimeFormatter.ISO_DATE), text(paths.size()),
                text(markets.stream().filter(m -> !m.get("result").isEmpty()).count())));
        for (int at : MarketRecorder.SNAPSHOT_SECONDS) {
            List<String> reversed = markets.stream().map(m -> m.get(MarketRecorder.column("reversed", at)))
                    .filter(r -> !r.isEmpty()).toList();
            cells.add(reversed.isEmpty() ? ""
                    : number((double) reversed.stream().filter("1"::equals).count() / reversed.size(), 4));
        }
        for (int at : new int[]{180, 120}) {
            int bets = 0;
            int wins = 0;
            double asks = 0;
            for (Map<String, String> m : markets) {
                for (String side : List.of("yes", "no")) {
                    Double ask = value(m.get(MarketRecorder.column(side + "_ask", at)));
                    if (ask != null && ask <= CHEAP_ASK && !m.get("result").isEmpty()) {
                        bets++;
                        asks += ask;
                        wins += side.equals(m.get("result")) ? 1 : 0;
                    }
                }
            }
            cells.addAll(List.of(text(bets), text(wins), bets == 0 ? "" : number(asks / bets, 4)));
        }
        cells.addAll(List.of(text(open), close == null ? "" : text(high), close == null ? "" : text(low), text(close),
                number(volume, 4), text(seconds)));
        return String.join(",", cells);
    }

    private static Double value(String cell) {
        return cell == null || cell.isEmpty() ? null : Double.valueOf(cell);
    }

    private static String text(Object value) {
        return MarketRecorder.text(value);
    }

    private static String number(Double value, int decimals) {
        return MarketRecorder.number(value, decimals);
    }
}
