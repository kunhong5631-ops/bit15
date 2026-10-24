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

    private volatile Market current;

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
        List<Market> markets;
        try {
            markets = kalshiService.getEventMarkets(eventTicker);
        } catch (Exception e) {
            log.warn("Market tracker — failed to load {}: {}", eventTicker, e.toString()); // toString: a ReadTimeoutException has a null message
            return;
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
}
