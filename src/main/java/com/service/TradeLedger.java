package com.service;

import com.model.kalshi.CreateOrderV2Response;
import com.model.kalshi.Market;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Records every fill the strategies make and keeps running statistics per strategy.
 *
 * Files (in ledger.dir/<bot.name>/, ledger.dir is mounted to ./logs by docker-compose):
 *   <bot.name>-trades.csv  one row per buy, sell or settlement — append-only, open it in Excel
 *   <bot.name>-stats.txt   per-strategy totals (all time and today, ET), rewritten after every row
 *
 * Totals are rebuilt from the CSV on startup, so they survive container restarts and rebuilds.
 * Positions held to settlement are booked once Kalshi publishes the market's result.
 * Dry-run fills are tracked under their own "(dry run)" strategy name so they never mix with real money.
 *
 * Two kinds of "what if" rows are appended once a market's result is known, so exits and missed
 * signals can be judged against what actually settled. Neither touches the real P&L:
 *   if_held  a market a strategy sold out of early: whether holding would have won, and its pnl column
 *            is how much more (or less) holding to settlement would have made than the actual exits
 *   missed   a signal whose order didn't fill (missed()): its pnl column is what it would have made
 */
@Slf4j
@Service
public class TradeLedger {
    static final String HEADER = "time,strategy,ticker,side,action,contracts,price,cash,fee,pnl,note";
    private static final ZoneId ET = ZoneId.of("America/New_York");
    /** Kalshi usually settles within a minute or two of close; give up on a result after this long. */
    private static final long SETTLEMENT_GIVE_UP_MS = 6 * 60 * 60 * 1000L;
    static final String IF_HELD = "if_held";
    static final String MISSED = "missed";
    /** Don't ask for a what-if result sooner than this after the exit / missed order (the market is still open). */
    long whatIfFirstCheckMs = 60_000;

    private final KalshiService kalshiService;
    /** Settles Polymarket US positions (tickers starting with "cpc-"); null in tests that don't need it. */
    private final PolymarketUsService polymarket;
    private final Path tradesFile;
    private final Path statsFile;
    private final String bot;
    /** Keyed by strategy name, then "all" / today's date. */
    private final Map<String, Stats> allTime = new TreeMap<>();
    private final Map<String, Stats> today = new TreeMap<>();
    private LocalDate todayDate = LocalDate.now(ET);
    private final List<Pending> pending = new ArrayList<>();
    /** Every CSV row (split, 11 columns), loaded at startup and appended as written; read by netSince / tradeResults. */
    private final List<String[]> rows = new ArrayList<>();
    /** Early exits and missed orders waiting for their market's result, keyed by strategy|ticker|side|action. */
    private final Map<String, WhatIf> whatIfs = new TreeMap<>();

    private record Pending(String strategy, String ticker, String side, BigDecimal contracts, BigDecimal entryPrice,
                           long closeMs) {
    }

    /**
     * if_held: `contracts` sold for `value` in total, exit "stop" if any of them was a stop.
     * missed: `contracts` that would have cost `value`.
     */
    private record WhatIf(String action, String strategy, String ticker, String side, String exit, int contracts,
                          BigDecimal value, long sinceMs) {
        String key() {
            return key(action, strategy, ticker, side);
        }

        static String key(String action, String strategy, String ticker, String side) {
            return strategy + "|" + ticker + "|" + side + "|" + action;
        }
    }

    static final class Stats {
        int buys;
        BigDecimal contractsBought = BigDecimal.ZERO;
        BigDecimal boughtValue = BigDecimal.ZERO;
        BigDecimal soldValue = BigDecimal.ZERO;
        BigDecimal settledValue = BigDecimal.ZERO;
        BigDecimal fees = BigDecimal.ZERO;
        BigDecimal pnl = BigDecimal.ZERO;
        /** Exits (sells and settlements) that made / lost money. */
        int wins;
        int losses;
        /** if_held: early exits by kind, how many holding would have reversed, and holding's extra P&L. */
        int heldTakeProfits;
        int heldTakeProfitsWouldLose;
        int heldStops;
        int heldStopsWouldWin;
        BigDecimal heldExtra = BigDecimal.ZERO;
        /** missed: unfilled signals, how many would have won, and what they would have made. */
        int missed;
        int missedWouldWin;
        BigDecimal missedPnl = BigDecimal.ZERO;

        void add(String action, BigDecimal contracts, BigDecimal cash, BigDecimal fee, BigDecimal rowPnl, String note) {
            if (action.equals(IF_HELD) || action.equals(MISSED)) {
                addWhatIf(action, rowPnl == null ? BigDecimal.ZERO : rowPnl, note == null ? "" : note);
                return;
            }
            fees = fees.add(fee);
            switch (action) {
                case "buy" -> {
                    buys++;
                    contractsBought = contractsBought.add(contracts);
                    boughtValue = boughtValue.add(cash.negate());
                }
                case "sell" -> soldValue = soldValue.add(cash);
                case "settle" -> settledValue = settledValue.add(cash);
                default -> {
                }
            }
            if (rowPnl != null) {
                pnl = pnl.add(rowPnl);
                if (rowPnl.signum() > 0) {
                    wins++;
                } else {
                    losses++;
                }
            }
        }

        /** The note says whether holding won ("held WON") and, for if_held, which exit it was ("exit stop"). */
        private void addWhatIf(String action, BigDecimal rowPnl, String note) {
            boolean heldWon = note.contains("held WON");
            if (action.equals(MISSED)) {
                missed++;
                missedWouldWin += heldWon ? 1 : 0;
                missedPnl = missedPnl.add(rowPnl);
                return;
            }
            heldExtra = heldExtra.add(rowPnl);
            if (note.contains("exit stop")) {
                heldStops++;
                heldStopsWouldWin += heldWon ? 1 : 0;
            } else if (note.contains("exit take profit")) {
                heldTakeProfits++;
                heldTakeProfitsWouldLose += heldWon ? 0 : 1;
            }
        }

        String format(String label) {
            int exits = wins + losses;
            String line = String.format("  %-6s buys %4d | contracts %5s | bought $%9.2f | sold $%9.2f | settled $%9.2f | "
                            + "P&L $%+9.2f | fees $%7.2f | net $%+9.2f | wins %d/%d (%s)",
                    label, buys, plain(contractsBought), boughtValue, soldValue, settledValue, pnl, fees,
                    pnl.subtract(fees), wins, exits, exits == 0 ? "-" : String.format("%.0f%%", 100.0 * wins / exits));
            if (heldTakeProfits + heldStops > 0) {
                line += String.format("%n         if held: take-profits %d (%d would have lost) | stops %d (%d would have won)"
                                + " | holding instead of exiting: $%+.2f",
                        heldTakeProfits, heldTakeProfitsWouldLose, heldStops, heldStopsWouldWin, heldExtra);
            }
            if (missed > 0) {
                line += String.format("%n         missed (no fill): %d (%d would have won) | if they had filled: $%+.2f",
                        missed, missedWouldWin, missedPnl);
            }
            return line;
        }
    }

    public TradeLedger(KalshiService kalshiService, String dir, String bot) {
        this(kalshiService, null, dir, bot);
    }

    @Autowired
    public TradeLedger(KalshiService kalshiService,
                       PolymarketUsService polymarket,
                       @Value("${ledger.dir:logs}") String dir,
                       @Value("${bot.name:bit15}") String bot) {
        this.kalshiService = kalshiService;
        this.polymarket = polymarket;
        this.bot = bot;
        this.tradesFile = Path.of(dir, bot, bot + "-trades.csv");
        this.statsFile = Path.of(dir, bot, bot + "-stats.txt");
        moveFromFlatLayout(Path.of(dir, bot + "-trades.csv"), tradesFile);
        loadExisting();
    }

    /** Older builds wrote logs/<bot>-trades.csv; move it into logs/<bot>/ so its history isn't lost. */
    private static void moveFromFlatLayout(Path old, Path current) {
        if (Files.notExists(old) || Files.exists(current)) {
            return;
        }
        try {
            Files.createDirectories(current.getParent());
            Files.move(old, current);
            log.info("Ledger — moved {} to {}", old, current);
        } catch (IOException e) {
            log.warn("Ledger — could not move {} to {}: {}", old, current, e.toString());
        }
    }

    // ─── Recording ────────────────────────────────────────────────────────────

    /** A buy fill: `contracts` of `side` at `price` each, paying `fee` in total. */
    public void buy(String strategy, String ticker, String side, int contracts, BigDecimal price,
                    BigDecimal fee, String note) {
        buy(strategy, ticker, side, BigDecimal.valueOf(contracts), price, fee, note);
    }

    /** Kalshi fills down to 0.01 of a contract. */
    public synchronized void buy(String strategy, String ticker, String side, BigDecimal contracts, BigDecimal price,
                                 BigDecimal fee, String note) {
        write(strategy, ticker, side, "buy", contracts, price, price.multiply(contracts).negate(), fee, null, note);
    }

    /** A sell fill; P&L is against the position's average entry price. */
    public synchronized void sell(String strategy, String ticker, String side, int contracts, BigDecimal price,
                                  BigDecimal entryPrice, BigDecimal fee, String note) {
        BigDecimal n = BigDecimal.valueOf(contracts);
        write(strategy, ticker, side, "sell", n, price, price.multiply(n), fee,
                price.subtract(entryPrice).multiply(n), note);
        addWhatIf(IF_HELD, strategy, ticker, side, exitKind(note), contracts, price.multiply(n), System.currentTimeMillis());
    }

    /**
     * A signal whose order got no fill: `contracts` at `price`. Once the market settles a "missed" row
     * records what it would have made — nothing is bought, and the real P&L is unaffected.
     */
    public synchronized void missed(String strategy, String ticker, String side, int contracts, BigDecimal price) {
        if (contracts <= 0) {
            return;
        }
        addWhatIf(MISSED, strategy, ticker, side, "", contracts, price.multiply(BigDecimal.valueOf(contracts)),
                System.currentTimeMillis());
    }

    private static String exitKind(String note) {
        String n = note == null ? "" : note.toLowerCase();
        return n.startsWith("stop") ? "stop" : n.startsWith("take profit") ? "take profit" : "other";
    }

    /** Adds to the market's pending what-if; several sells of one position add up (a stop anywhere makes it a stop). */
    private void addWhatIf(String action, String strategy, String ticker, String side, String exit, int contracts,
                           BigDecimal value, long sinceMs) {
        whatIfs.merge(WhatIf.key(action, strategy, ticker, side),
                new WhatIf(action, strategy, ticker, side, exit, contracts, value, sinceMs),
                (a, b) -> new WhatIf(action, strategy, ticker, side,
                        a.exit().equals("stop") || b.exit().equals("stop") ? "stop" : b.exit(),
                        a.contracts() + b.contracts(), a.value().add(b.value()), b.sinceMs()));
    }

    /** Contracts left to expire: booked at $1 or $0 once Kalshi publishes the result. */
    public void holdToSettlement(String strategy, String ticker, String side, int contracts,
                                 BigDecimal entryPrice, OffsetDateTime closeTime) {
        holdToSettlement(strategy, ticker, side, BigDecimal.valueOf(contracts), entryPrice, closeTime);
    }

    public synchronized void holdToSettlement(String strategy, String ticker, String side, BigDecimal contracts,
                                              BigDecimal entryPrice, OffsetDateTime closeTime) {
        if (contracts.signum() <= 0) {
            return;
        }
        pending.add(new Pending(strategy, ticker, side, contracts, entryPrice, closeTime.toInstant().toEpochMilli()));
        log.info("Ledger — {} x{} {} {} @ {} waiting for settlement", strategy, plain(contracts), side, ticker, entryPrice);
    }

    @Scheduled(fixedDelay = 30_000, initialDelay = 30_000)
    public synchronized void checkSettlements() {
        long now = System.currentTimeMillis();
        Map<String, String> results = new TreeMap<>(); // one lookup per market per pass
        for (Iterator<Pending> it = pending.iterator(); it.hasNext(); ) {
            Pending p = it.next();
            if (now < p.closeMs() + 30_000) {
                continue;
            }
            String result = results.computeIfAbsent(p.ticker(), this::marketResultOrEmpty);
            if ("yes".equals(result) || "no".equals(result)) {
                it.remove(); // before write(), so the stats it rewrites don't still count this as waiting
                BigDecimal payout = result.equals(p.side()) ? BigDecimal.ONE : BigDecimal.ZERO;
                BigDecimal n = p.contracts();
                write(p.strategy(), p.ticker(), p.side(), "settle", p.contracts(), payout, payout.multiply(n),
                        BigDecimal.ZERO, payout.subtract(p.entryPrice()).multiply(n), "result " + result);
            } else if (now > p.closeMs() + SETTLEMENT_GIVE_UP_MS) {
                log.warn("Ledger — no result for {} after 6h, not booking {} x{} {}",
                        p.ticker(), p.strategy(), p.contracts(), p.side());
                it.remove();
            }
        }
        for (Iterator<WhatIf> it = whatIfs.values().iterator(); it.hasNext(); ) {
            WhatIf w = it.next();
            if (now < w.sinceMs() + whatIfFirstCheckMs) {
                continue;
            }
            String result = results.computeIfAbsent(w.ticker(), this::marketResultOrEmpty);
            if ("yes".equals(result) || "no".equals(result)) {
                it.remove();
                writeWhatIf(w, result);
            } else if (now > w.sinceMs() + SETTLEMENT_GIVE_UP_MS) {
                it.remove();
            }
        }
    }

    /**
     * if_held: holding pays $1 or $0 per contract sold; pnl = that minus what the exits actually got.
     * missed: pnl = the payout minus what the order would have cost.
     */
    private void writeWhatIf(WhatIf w, String result) {
        boolean won = result.equals(w.side());
        BigDecimal payout = won ? BigDecimal.ONE : BigDecimal.ZERO;
        BigDecimal pnl = payout.multiply(BigDecimal.valueOf(w.contracts())).subtract(w.value());
        String note = w.action().equals(IF_HELD)
                ? String.format("result %s | exit %s | held %s | holding instead: $%s", result, w.exit(),
                won ? "WON" : "LOST", plain(pnl))
                : String.format("result %s | no fill | held %s | if filled: $%s", result, won ? "WON" : "LOST", plain(pnl));
        write(w.strategy(), w.ticker(), w.side(), w.action(), BigDecimal.valueOf(w.contracts()), payout, BigDecimal.ZERO, BigDecimal.ZERO,
                pnl, note);
    }

    private String marketResultOrEmpty(String ticker) {
        String result = marketResult(ticker);
        return result == null ? "" : result;
    }

    private String marketResult(String ticker) {
        if (ticker.startsWith("cpc-")) {
            // Polymarket US market slug, e.g. cpc-btc-above-day-2026-11-08-73500 (Strat7)
            try {
                return polymarket == null ? null : polymarket.settlementResult(ticker);
            } catch (Exception e) {
                log.warn("Ledger — could not read Polymarket US result of {}: {}", ticker, e.toString());
                return null;
            }
        }
        // KXBTC15M-25OCT251430-30 belongs to event KXBTC15M-25OCT251430
        String eventTicker = ticker.substring(0, ticker.lastIndexOf('-'));
        try {
            return kalshiService.getEventMarkets(eventTicker).stream()
                    .filter(m -> ticker.equals(m.getTicker()))
                    .map(Market::getResult)
                    .findFirst().orElse(null);
        } catch (Exception e) {
            log.warn("Ledger — could not read result of {}: {}", ticker, e.toString());
            return null;
        }
    }

    // ─── Reading ──────────────────────────────────────────────────────────────

    private static boolean realAction(String action) {
        return action.equals("buy") || action.equals("sell") || action.equals("settle");
    }

    /** Realized P&L net of all fees for `strategy` from rows at or after `since` (what-if rows excluded). */
    public synchronized BigDecimal netSince(String strategy, OffsetDateTime since) {
        BigDecimal net = BigDecimal.ZERO;
        for (String[] c : rows) {
            if (!c[1].equals(strategy) || !realAction(c[4]) || OffsetDateTime.parse(c[0]).isBefore(since)) {
                continue;
            }
            net = net.add(c[9].isEmpty() ? BigDecimal.ZERO : new BigDecimal(c[9])).subtract(new BigDecimal(c[8]));
        }
        return net;
    }

    /**
     * Net result per contract of each closed trade (one per market: its sells and settlement less all its fees,
     * over the contracts bought) at or after `since`, oldest first, at most the last `limit`. A market still
     * open (fewer contracts out than in) is left out.
     */
    public synchronized List<Double> tradeResults(String strategy, OffsetDateTime since, int limit) {
        Map<String, double[]> byTicker = new java.util.LinkedHashMap<>(); // bought, closed, pnl - fees
        for (String[] c : rows) {
            if (!c[1].equals(strategy) || !realAction(c[4]) || OffsetDateTime.parse(c[0]).isBefore(since)) {
                continue;
            }
            double[] t = byTicker.computeIfAbsent(c[2], k -> new double[3]);
            double n = Double.parseDouble(c[5]);
            if (c[4].equals("buy")) {
                t[0] += n;
            } else {
                t[1] += n;
                // move to the end so the order is by last exit
                byTicker.remove(c[2]);
                byTicker.put(c[2], t);
            }
            t[2] += (c[9].isEmpty() ? 0 : Double.parseDouble(c[9])) - Double.parseDouble(c[8]);
        }
        List<Double> results = new ArrayList<>();
        for (double[] t : byTicker.values()) {
            if (t[0] > 0 && t[1] >= t[0]) {
                results.add(t[2] / t[0]);
            }
        }
        return results.size() <= limit ? results : new ArrayList<>(results.subList(results.size() - limit, results.size()));
    }

    // ─── Files ────────────────────────────────────────────────────────────────

    private void write(String strategy, String ticker, String side, String action, BigDecimal contracts, BigDecimal price,
                       BigDecimal cash, BigDecimal fee, BigDecimal pnl, String note) {
        String time = ZonedDateTime.now(ET).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
        String row = String.join(",", time, strategy, ticker, side, action, plain(contracts),
                plain(price), plain(cash), plain(fee), pnl == null ? "" : plain(pnl),
                note == null ? "" : '"' + note.replace("\"", "'") + '"');
        try {
            Files.createDirectories(tradesFile.getParent());
            if (Files.notExists(tradesFile)) {
                Files.writeString(tradesFile, HEADER + System.lineSeparator(), StandardCharsets.UTF_8);
            }
            Files.writeString(tradesFile, row + System.lineSeparator(), StandardCharsets.UTF_8,
                    StandardOpenOption.APPEND);
        } catch (IOException e) {
            log.error("Ledger — could not append to {}: {}", tradesFile, e.toString());
        }
        rows.add(row.split(",", 11));
        apply(strategy, action, contracts, cash, fee, pnl, note, LocalDate.now(ET));
        Stats s = allTime.get(strategy);
        log.info("Ledger — {} {} {} x{} @ {}{} | {} all-time P&L ${} net of fees", strategy, action.toUpperCase(),
                side, plain(contracts), plain(price), pnl == null ? "" : " (P&L $" + plain(pnl) + ")", strategy,
                String.format("%+.2f", s.pnl.subtract(s.fees)));
        writeStats();
    }

    private void apply(String strategy, String action, BigDecimal contracts, BigDecimal cash, BigDecimal fee,
                       BigDecimal pnl, String note, LocalDate date) {
        allTime.computeIfAbsent(strategy, k -> new Stats()).add(action, contracts, cash, fee, pnl, note);
        rollDay();
        if (date.equals(todayDate)) {
            today.computeIfAbsent(strategy, k -> new Stats()).add(action, contracts, cash, fee, pnl, note);
        }
    }

    private void rollDay() {
        LocalDate now = LocalDate.now(ET);
        if (!now.equals(todayDate)) {
            todayDate = now;
            today.clear();
        }
    }

    private void writeStats() {
        rollDay();
        StringBuilder sb = new StringBuilder();
        sb.append(bot).append(" — updated ").append(ZonedDateTime.now(ET).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME))
                .append(System.lineSeparator())
                .append("P&L = exit value - entry cost (before fees); net = P&L - fees. Today is ").append(todayDate)
                .append(" ET.").append(System.lineSeparator());
        if (!pending.isEmpty()) {
            sb.append(pending.size()).append(" position(s) waiting for settlement").append(System.lineSeparator());
        }
        for (Map.Entry<String, Stats> e : allTime.entrySet()) {
            sb.append(System.lineSeparator()).append(e.getKey()).append(System.lineSeparator())
                    .append(e.getValue().format("all")).append(System.lineSeparator())
                    .append(today.getOrDefault(e.getKey(), new Stats()).format("today")).append(System.lineSeparator());
        }
        try {
            Files.createDirectories(statsFile.getParent());
            Files.writeString(statsFile, sb.toString(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            log.error("Ledger — could not write {}: {}", statsFile, e.toString());
        }
    }

    /** Rebuilds the totals from an existing trades CSV. */
    private void loadExisting() {
        if (Files.notExists(tradesFile)) {
            return;
        }
        try {
            List<String> lines = Files.readAllLines(tradesFile, StandardCharsets.UTF_8);
            long cutoff = System.currentTimeMillis() - SETTLEMENT_GIVE_UP_MS;
            for (String line : lines) {
                if (line.isBlank() || line.startsWith("time,")) {
                    continue;
                }
                String[] c = line.split(",", 11);
                rows.add(c);
                OffsetDateTime time = OffsetDateTime.parse(c[0]);
                String action = c[4];
                String note = c.length > 10 ? c[10].replaceAll("^\"|\"$", "") : "";
                apply(c[1], action, new BigDecimal(c[5]), new BigDecimal(c[7]), new BigDecimal(c[8]),
                        c[9].isEmpty() ? null : new BigDecimal(c[9]), note, time.atZoneSameInstant(ET).toLocalDate());
                // Re-arm what-ifs still waiting for a result when the container stopped
                if (action.equals("sell") && time.toInstant().toEpochMilli() > cutoff) {
                    BigDecimal n = new BigDecimal(c[5]);
                    addWhatIf(IF_HELD, c[1], c[2], c[3], exitKind(note), n.intValue(), new BigDecimal(c[6]).multiply(n),
                            time.toInstant().toEpochMilli());
                } else if (action.equals(IF_HELD) || action.equals(MISSED)) {
                    whatIfs.remove(WhatIf.key(action, c[1], c[2], c[3]));
                }
            }
            rearmOpenPositions();
            log.info("Ledger — loaded {} rows from {}{}", lines.size() - 1, tradesFile,
                    whatIfs.isEmpty() ? "" : " (" + whatIfs.size() + " what-if result(s) still to check)");
        } catch (Exception e) {
            log.error("Ledger — could not read {}, stats start from zero: {}", tradesFile, e.toString());
        }
    }

    /**
     * Strat1 holds every buy to settlement but only hands it to holdToSettlement at the market roll, so a
     * restart before the result was booked would lose it: wait for the result of any buy with no settle row.
     */
    private void rearmOpenPositions() {
        Map<String, Pending> open = new java.util.LinkedHashMap<>();
        for (String[] c : rows) {
            if (!c[1].equals("Strat1") && !c[1].startsWith("Strat1 ")) { // "Strat1 (dry run)" too
                continue;
            }
            String key = c[1] + "|" + c[2] + "|" + c[3];
            if (c[4].equals("buy")) {
                // Wait at least until the close, and give Kalshi the usual 6h from now if that has passed
                long closeMs = Math.max(System.currentTimeMillis() - 30_000, closeMs(c[2]));
                open.put(key, new Pending(c[1], c[2], c[3], new BigDecimal(c[5]), new BigDecimal(c[6]), closeMs));
            } else if (c[4].equals("settle")) {
                open.remove(key);
            }
        }
        for (Pending p : open.values()) {
            pending.add(p);
            log.info("Ledger — {} x{} {} {} @ {} was open at the restart, waiting for settlement",
                    p.strategy(), plain(p.contracts()), p.side(), p.ticker(), p.entryPrice());
        }
    }

    /** Close time in the ticker: KXBTC15M-26NOV140545-45 closes 2026-11-14 05:45 ET. 0 if it can't be read. */
    private static long closeMs(String ticker) {
        try {
            DateTimeFormatter format = new java.time.format.DateTimeFormatterBuilder().parseCaseInsensitive()
                    .appendPattern("yyMMMddHHmm").toFormatter(java.util.Locale.ENGLISH);
            return java.time.LocalDateTime.parse(ticker.split("-")[1], format).atZone(ET).toInstant().toEpochMilli();
        } catch (RuntimeException e) {
            return 0;
        }
    }

    private static String plain(BigDecimal v) {
        return v.stripTrailingZeros().toPlainString();
    }

    /** Total fee Kalshi charged for an order's fills (average_fee_paid is per contract), or 0. */
    public static BigDecimal fee(CreateOrderV2Response response, int filled) {
        return fee(response, BigDecimal.valueOf(filled));
    }

    public static BigDecimal fee(CreateOrderV2Response response, BigDecimal filled) {
        if (response == null || response.getAverageFeePaid() == null) {
            return BigDecimal.ZERO;
        }
        return new BigDecimal(response.getAverageFeePaid()).multiply(filled);
    }
}
