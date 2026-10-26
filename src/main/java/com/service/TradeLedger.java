package com.service;

import com.model.kalshi.CreateOrderV2Response;
import com.model.kalshi.Market;
import lombok.extern.slf4j.Slf4j;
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
 */
@Slf4j
@Service
public class TradeLedger {
    static final String HEADER = "time,strategy,ticker,side,action,contracts,price,cash,fee,pnl,note";
    private static final ZoneId ET = ZoneId.of("America/New_York");
    /** Kalshi usually settles within a minute or two of close; give up on a result after this long. */
    private static final long SETTLEMENT_GIVE_UP_MS = 6 * 60 * 60 * 1000L;

    private final KalshiService kalshiService;
    private final Path tradesFile;
    private final Path statsFile;
    private final String bot;
    /** Keyed by strategy name, then "all" / today's date. */
    private final Map<String, Stats> allTime = new TreeMap<>();
    private final Map<String, Stats> today = new TreeMap<>();
    private LocalDate todayDate = LocalDate.now(ET);
    private final List<Pending> pending = new ArrayList<>();

    private record Pending(String strategy, String ticker, String side, int contracts, BigDecimal entryPrice,
                           long closeMs) {
    }

    static final class Stats {
        int buys;
        int contractsBought;
        BigDecimal boughtValue = BigDecimal.ZERO;
        BigDecimal soldValue = BigDecimal.ZERO;
        BigDecimal settledValue = BigDecimal.ZERO;
        BigDecimal fees = BigDecimal.ZERO;
        BigDecimal pnl = BigDecimal.ZERO;
        /** Exits (sells and settlements) that made / lost money. */
        int wins;
        int losses;

        void add(String action, int contracts, BigDecimal cash, BigDecimal fee, BigDecimal rowPnl) {
            fees = fees.add(fee);
            switch (action) {
                case "buy" -> {
                    buys++;
                    contractsBought += contracts;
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

        String format(String label) {
            int exits = wins + losses;
            return String.format("  %-6s buys %4d | contracts %5d | bought $%9.2f | sold $%9.2f | settled $%9.2f | "
                            + "P&L $%+9.2f | fees $%7.2f | net $%+9.2f | wins %d/%d (%s)",
                    label, buys, contractsBought, boughtValue, soldValue, settledValue, pnl, fees,
                    pnl.subtract(fees), wins, exits, exits == 0 ? "-" : String.format("%.0f%%", 100.0 * wins / exits));
        }
    }

    public TradeLedger(KalshiService kalshiService,
                       @Value("${ledger.dir:logs}") String dir,
                       @Value("${bot.name:bit15}") String bot) {
        this.kalshiService = kalshiService;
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
    public synchronized void buy(String strategy, String ticker, String side, int contracts, BigDecimal price,
                                 BigDecimal fee, String note) {
        write(strategy, ticker, side, "buy", contracts, price, price.multiply(BigDecimal.valueOf(contracts)).negate(),
                fee, null, note);
    }

    /** A sell fill; P&L is against the position's average entry price. */
    public synchronized void sell(String strategy, String ticker, String side, int contracts, BigDecimal price,
                                  BigDecimal entryPrice, BigDecimal fee, String note) {
        BigDecimal n = BigDecimal.valueOf(contracts);
        write(strategy, ticker, side, "sell", contracts, price, price.multiply(n), fee,
                price.subtract(entryPrice).multiply(n), note);
    }

    /** Contracts left to expire: booked at $1 or $0 once Kalshi publishes the result. */
    public synchronized void holdToSettlement(String strategy, String ticker, String side, int contracts,
                                              BigDecimal entryPrice, OffsetDateTime closeTime) {
        if (contracts <= 0) {
            return;
        }
        pending.add(new Pending(strategy, ticker, side, contracts, entryPrice, closeTime.toInstant().toEpochMilli()));
        log.info("Ledger — {} x{} {} {} @ {} waiting for settlement", strategy, contracts, side, ticker, entryPrice);
    }

    @Scheduled(fixedDelay = 30_000, initialDelay = 30_000)
    public synchronized void checkSettlements() {
        long now = System.currentTimeMillis();
        for (Iterator<Pending> it = pending.iterator(); it.hasNext(); ) {
            Pending p = it.next();
            if (now < p.closeMs() + 30_000) {
                continue;
            }
            String result = marketResult(p.ticker());
            if ("yes".equals(result) || "no".equals(result)) {
                BigDecimal payout = result.equals(p.side()) ? BigDecimal.ONE : BigDecimal.ZERO;
                BigDecimal n = BigDecimal.valueOf(p.contracts());
                write(p.strategy(), p.ticker(), p.side(), "settle", p.contracts(), payout, payout.multiply(n),
                        BigDecimal.ZERO, payout.subtract(p.entryPrice()).multiply(n), "result " + result);
                it.remove();
            } else if (now > p.closeMs() + SETTLEMENT_GIVE_UP_MS) {
                log.warn("Ledger — no result for {} after 6h, not booking {} x{} {}",
                        p.ticker(), p.strategy(), p.contracts(), p.side());
                it.remove();
            }
        }
    }

    private String marketResult(String ticker) {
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

    // ─── Files ────────────────────────────────────────────────────────────────

    private void write(String strategy, String ticker, String side, String action, int contracts, BigDecimal price,
                       BigDecimal cash, BigDecimal fee, BigDecimal pnl, String note) {
        String time = ZonedDateTime.now(ET).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
        String row = String.join(",", time, strategy, ticker, side, action, String.valueOf(contracts),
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
        apply(strategy, action, contracts, cash, fee, pnl, LocalDate.now(ET));
        Stats s = allTime.get(strategy);
        log.info("Ledger — {} {} {} x{} @ {}{} | {} all-time P&L ${} net of fees", strategy, action.toUpperCase(),
                side, contracts, plain(price), pnl == null ? "" : " (P&L $" + plain(pnl) + ")", strategy,
                String.format("%+.2f", s.pnl.subtract(s.fees)));
        writeStats();
    }

    private void apply(String strategy, String action, int contracts, BigDecimal cash, BigDecimal fee,
                       BigDecimal pnl, LocalDate date) {
        allTime.computeIfAbsent(strategy, k -> new Stats()).add(action, contracts, cash, fee, pnl);
        rollDay();
        if (date.equals(todayDate)) {
            today.computeIfAbsent(strategy, k -> new Stats()).add(action, contracts, cash, fee, pnl);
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
            for (String line : lines) {
                if (line.isBlank() || line.startsWith("time,")) {
                    continue;
                }
                String[] c = line.split(",", 11);
                LocalDate date = OffsetDateTime.parse(c[0]).atZoneSameInstant(ET).toLocalDate();
                apply(c[1], c[4], Integer.parseInt(c[5]), new BigDecimal(c[7]), new BigDecimal(c[8]),
                        c[9].isEmpty() ? null : new BigDecimal(c[9]), date);
            }
            log.info("Ledger — loaded {} rows from {}", lines.size() - 1, tradesFile);
        } catch (Exception e) {
            log.error("Ledger — could not read {}, stats start from zero: {}", tradesFile, e.toString());
        }
    }

    private static String plain(BigDecimal v) {
        return v.stripTrailingZeros().toPlainString();
    }

    /** Total fee Kalshi charged for an order's fills (average_fee_paid is per contract), or 0. */
    public static BigDecimal fee(CreateOrderV2Response response, int filled) {
        if (response == null || response.getAverageFeePaid() == null) {
            return BigDecimal.ZERO;
        }
        return new BigDecimal(response.getAverageFeePaid()).multiply(BigDecimal.valueOf(filled));
    }
}
