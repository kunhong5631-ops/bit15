package com.service;

import com.model.kalshi.Market;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * Keeps track of the currently open BTC 15-minute market for every fifteen-min strategy,
 * and owns its order-book subscription. Strategies read current() and the book from
 * KalshiOrderBookStream; they never track/untrack themselves, so one strategy can't
 * unsubscribe a market another is still using.
 */
@Slf4j
@Service
@Profile("fifteen-min")
@RequiredArgsConstructor
public class FifteenMinMarketTracker {
    private final KalshiService kalshiService;
    private final KalshiOrderBookStream bookStream;

    /**
     * Kalshi sometimes lists no market at all for a stretch (e.g. Thursday 03:00-05:00 ET, when it
     * returns not_found for every event in between). A new market can also be a second late at the roll,
     * so keep the normal refresh rate for the first NOT_FOUND_BEFORE_BACKOFF misses, then warn once
     * and only ask every NOT_FOUND_BACKOFF_MS until it's listed or the next event is due.
     */
    private static final int NOT_FOUND_BEFORE_BACKOFF = 5;
    private static final long NOT_FOUND_BACKOFF_MS = 30_000;

    private volatile Market current;
    /** The event ticker Kalshi last answered not_found for, how many times in a row, and when to ask again. */
    private String missingEventTicker;
    private int notFoundCount;
    private long missingRetryAtMillis;

    /** The open market, or null until the first one has been loaded. */
    public Market current() {
        return current;
    }

    /**
     * Switches to the new market as soon as Kalshi lists it. Only hits REST when the event
     * ticker changes, or while the market's strike (floor_strike) hasn't been published yet.
     */
    @Scheduled(fixedDelayString = "${fifteenMin.marketRefreshMs}")
    public synchronized void refresh() {
        String eventTicker = kalshiService.latestBtc15MinEventTicker();
        Market existing = current;
        boolean sameMarket = existing != null && eventTicker.equals(existing.getEvent_ticker());
        if (sameMarket && existing.getFloor_strike() != null) {
            return;
        }
        if (eventTicker.equals(missingEventTicker) && System.currentTimeMillis() < missingRetryAtMillis) {
            return;
        }
        List<Market> markets;
        try {
            markets = kalshiService.getEventMarkets(eventTicker);
        } catch (Exception e) {
            if (String.valueOf(e.getMessage()).contains("not_found")) {
                onNotFound(eventTicker);
            } else {
                log.warn("Market tracker — failed to load {}: {}", eventTicker, e.toString()); // toString: a ReadTimeoutException has a null message
            }
            return;
        }
        if (eventTicker.equals(missingEventTicker)) {
            if (notFoundCount >= NOT_FOUND_BEFORE_BACKOFF) {
                log.info("Market tracker — {} is listed now", eventTicker);
            }
            missingEventTicker = null;
            notFoundCount = 0;
        }
        if (markets.isEmpty()) {
            return; // not listed yet, retry next tick
        }
        Market market = markets.getFirst();
        current = market;
        if (sameMarket) {
            if (market.getFloor_strike() != null) {
                log.info("Market tracker — {} strike published: ${}", market.getTicker(), market.getFloor_strike());
            }
            return;
        }
        if (existing != null) {
            bookStream.untrack(existing.getTicker());
        }
        bookStream.track(market.getTicker());
        log.info("Market tracker — now watching {} (closes {}, strike {})",
                market.getTicker(), market.getClose_time(), market.getFloor_strike());
    }

    /** Counts a not_found for this event; past NOT_FOUND_BEFORE_BACKOFF in a row, warns once and backs off. */
    private void onNotFound(String eventTicker) {
        if (!eventTicker.equals(missingEventTicker)) {
            missingEventTicker = eventTicker;
            notFoundCount = 0;
        }
        notFoundCount++;
        if (notFoundCount < NOT_FOUND_BEFORE_BACKOFF) {
            return;
        }
        if (notFoundCount == NOT_FOUND_BEFORE_BACKOFF) {
            log.warn("Market tracker — {} not listed on Kalshi (not_found) — checking every {}s until it is",
                    eventTicker, NOT_FOUND_BACKOFF_MS / 1000);
        }
        missingRetryAtMillis = System.currentTimeMillis() + NOT_FOUND_BACKOFF_MS;
    }
}
