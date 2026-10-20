package com.service;

import com.model.kalshi.*;
import com.util.PriceUtils;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import reactor.core.Disposable;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

import java.math.BigDecimal;
import java.util.List;

/**
 * Early-window mean-reversion scalp on the BTC 15-minute markets.
 *
 * While the market has between entryWindowStartMinutesLeft and entryWindowEndMinutesLeft
 * minutes remaining (e.g. 15 -> 12), if either side's ask drops to buyThreshold or below
 * (e.g. YES 0.30 / NO 0.70, or YES 0.70 / NO 0.30), buy that cheap side and immediately
 * rest a sell order at entry + takeProfit (e.g. 0.30 -> 0.40). If the sell never fills,
 * the position is held to settlement.
 *
 * Prices come from the live WebSocket order book (KalshiOrderBookStream), not REST polling.
 * At most one entry per market.
 */
@Slf4j
@Service
@Profile("fifteen-min")
@ConditionalOnProperty(name = "strat3.enabled", havingValue = "true")
@RequiredArgsConstructor
public class ApplyStrat3 {
    private final KalshiService kalshiService;
    private final OrderExecutor orderExecutor;
    private final KalshiOrderBookStream bookStream;
    // ─── Config ───────────────────────────────────────────────────────────────
    @Value("${strat3.entryWindowStartMinutesLeft}")
    private double entryWindowStartMinutesLeft;
    @Value("${strat3.entryWindowEndMinutesLeft}")
    private double entryWindowEndMinutesLeft;
    @Value("${strat3.buyThreshold}")
    private BigDecimal buyThreshold;
    @Value("${strat3.takeProfit}")
    private BigDecimal takeProfit;
    @Value("${strat3.dollarsToSpend}")
    private double dollarsToSpend;
    // ─── State (guarded by "this") ────────────────────────────────────────────
    private Market currentMarket;
    /** True once we've traded (or failed in an unknown state) on currentMarket. */
    private boolean doneForMarket;
    private Scheduler strategyThread;
    private Disposable bookSubscription;

    // ─── Lifecycle ────────────────────────────────────────────────────────────

    @PostConstruct
    public void start() {
        // Order placement blocks, so book updates are handled off the WebSocket thread.
        // onBackpressureLatest + prefetch 1: if an order call is slow, skip stale updates
        // and evaluate only the newest book afterwards.
        strategyThread = Schedulers.newSingle("strat3");
        bookSubscription = bookStream.updates()
                .onBackpressureLatest()
                .publishOn(strategyThread, 1)
                .subscribe(this::onBookUpdate,
                        e -> log.error("Strat3 book subscription died", e));
    }

    @PreDestroy
    public void stop() {
        bookSubscription.dispose();
        strategyThread.dispose();
    }

    /**
     * Picks up the newly opened 15-min market as soon as it exists and switches the
     * order-book stream over to it. Only hits REST when the event ticker changes.
     */
    @Scheduled(fixedDelayString = "${strat3.marketRefreshMs}")
    public synchronized void refreshMarket() {
        String eventTicker = kalshiService.latestBtc15MinEventTicker();
        if (currentMarket != null && eventTicker.equals(currentMarket.getEvent_ticker())) {
            return;
        }
        List<Market> markets;
        try {
            markets = kalshiService.getEventMarkets(eventTicker);
        } catch (Exception e) {
            log.warn("Strat3 — failed to load market {}: {}", eventTicker, e.getMessage());
            return;
        }
        if (markets.isEmpty()) {
            return; // not listed yet, retry next tick
        }
        Market market = markets.getFirst();
        if (currentMarket != null) {
            bookStream.untrack(currentMarket.getTicker());
        }
        currentMarket = market;
        doneForMarket = false;
        bookStream.track(market.getTicker());
        log.info("Strat3 — now watching {} (closes {})", market.getTicker(), market.getClose_time());
    }

    // ─── Strat ───────────────────────────────────────────────────────────────

    private synchronized void onBookUpdate(String ticker) {
        if (currentMarket == null || doneForMarket || !ticker.equals(currentMarket.getTicker())) {
            return;
        }
        double minutesLeft = PriceUtils.secondsUntil(currentMarket.getClose_time()) / 60.0;
        if (minutesLeft > entryWindowStartMinutesLeft || minutesLeft < entryWindowEndMinutesLeft) {
            return;
        }
        KalshiOrderBook book = bookStream.getBook(ticker);
        if (book == null) {
            return;
        }
        BigDecimal yesAsk = book.bestYesAsk();
        BigDecimal noAsk = book.bestNoAsk();
        if (yesAsk != null && yesAsk.compareTo(buyThreshold) <= 0) {
            log.info("Strat3 — YES ask {} <= {} with {} min left | {}", yesAsk, buyThreshold,
                    String.format("%.2f", minutesLeft), book);
            enter("yes", yesAsk);
        } else if (noAsk != null && noAsk.compareTo(buyThreshold) <= 0) {
            log.info("Strat3 — NO ask {} <= {} with {} min left | {}", noAsk, buyThreshold,
                    String.format("%.2f", minutesLeft), book);
            enter("no", noAsk);
        }
    }

    /**
     * Buys immediate-or-cancel at the current ask, then rests a take-profit sell for
     * whatever filled. Zero fill => try again on the next book update.
     */
    private void enter(String side, BigDecimal ask) {
        int count = (int) Math.floor(dollarsToSpend / ask.doubleValue());
        if (count < 1) {
            log.warn("Strat3 — dollarsToSpend {} too small for ask {}", dollarsToSpend, ask);
            doneForMarket = true;
            return;
        }
        String ticker = currentMarket.getTicker();
        CreateOrderV2Response buy;
        try {
            buy = orderExecutor.submit(ticker, side, "buy", count, ask, OrderExecutor.IMMEDIATE_OR_CANCEL);
        } catch (Exception e) {
            // Unknown whether it reached the exchange — don't risk a double entry.
            log.error("Strat3 — BUY {} {} x{} @ {} failed, skipping this market", side, ticker, count, ask, e);
            doneForMarket = true;
            return;
        }
        int filled = buy == null || buy.getFillCount() == null
                ? 0 : (int) Math.floor(Double.parseDouble(buy.getFillCount()));
        if (filled == 0) {
            log.info("Strat3 — BUY {} {} x{} @ {} got no fill, will retry", side, ticker, count, ask);
            return;
        }
        doneForMarket = true;
        log.info("Strat3 — BOUGHT {} {} | filled {}/{} @ limit {} | orderId {}",
                side, ticker, filled, count, ask, buy.getOrderId());

        BigDecimal target = ask.add(takeProfit).min(new BigDecimal("0.99"));
        try {
            CreateOrderV2Response sell = orderExecutor.submit(
                    ticker, side, "sell", filled, target, OrderExecutor.GOOD_TILL_CANCELED);
            log.info("Strat3 — take-profit SELL {} {} x{} @ {} resting | orderId {}",
                    side, ticker, filled, target, sell == null ? null : sell.getOrderId());
        } catch (Exception e) {
            log.error("Strat3 — take-profit SELL {} {} x{} @ {} FAILED — position is unhedged until settlement",
                    side, ticker, filled, target, e);
        }
    }
}
