package com.service;

import lombok.extern.slf4j.Slf4j;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;

/**
 * Maintains a rolling window of BTC price ticks and estimates realized
 * volatility, expressed as sigma per sqrt-second (i.e. the stddev of
 * log-returns normalized to a 1-second step). This is the input
 * GbmProbabilityModel needs to project forward to the contract's close time.
 * <p>
 * Feed it every price update you get (BRTI ticks, or your external feed -
 * whichever is lowest latency). It self-trims to the configured window.
 * <p>
 * Thread-safety: methods are synchronized since ticks likely arrive on a
 * websocket/callback thread while reads happen from your scheduled job thread.
 */
@Slf4j
public class VolatilityEstimator {
    private record Tick(long epochMillis, double price) {
    }

    private final Deque<Tick> window = new ArrayDeque<>();
    private final long windowMillis;
    private final int minTicksRequired;

    /**
     * @param windowSeconds    how far back to look. 60-120s is a reasonable start
     *                         for a 15-min contract - long enough to smooth noise,
     *                         short enough to react to a regime change.
     * @param minTicksRequired minimum ticks before the estimate is trusted (avoids
     *                         a wild sigma from 2 data points right after startup).
     */
    public VolatilityEstimator(int windowSeconds, int minTicksRequired) {
        this.windowMillis = windowSeconds * 1000L;
        this.minTicksRequired = minTicksRequired;
    }

    public synchronized void addTick(double price) {
        addTick(price, Instant.now().toEpochMilli());
    }

    public synchronized void addTick(double price, long epochMillis) {
        if (price <= 0) return; // guard against bad feed data
        window.addLast(new Tick(epochMillis, price));
        long cutoff = epochMillis - windowMillis;
        while (!window.isEmpty() && window.peekFirst().epochMillis() < cutoff) {
            window.pollFirst();
        }
    }

    /**
     * Call this on each quarter-tick so one window's vol doesn't bleed into the next.
     */
    public synchronized void reset() {
        window.clear();
    }

    /**
     * @return sigma per sqrt-second, or null if there isn't enough data yet.
     */
    public synchronized Double sigmaPerSqrtSecond() {
        if (window.size() < minTicksRequired) {
            log.debug("Vol estimate skipped - {} ticks in window (need {})", window.size(), minTicksRequired);
            return null;
        }
        Tick[] ticks = window.toArray(new Tick[0]);
        int n = ticks.length;
        double sumVariancePerSecond = 0;
        int count = 0;
        for (int i = 1; i < n; i++) {
            double dtSeconds = (ticks[i].epochMillis() - ticks[i - 1].epochMillis()) / 1000.0;
            double prevPrice = ticks[i - 1].price();
            if (dtSeconds <= 0 || prevPrice <= 0) continue;
            double logReturn = Math.log(ticks[i].price() / prevPrice);
            // Normalize each return's squared value to a per-second variance
            // contribution before averaging - handles irregularly spaced ticks
            // (websocket/REST jitter) better than a naive stddev of raw returns.
            sumVariancePerSecond += (logReturn * logReturn) / dtSeconds;
            count++;
        }
        if (count == 0) return null;
        double variancePerSecond = sumVariancePerSecond / count;
        return Math.sqrt(variancePerSecond);
    }

    public synchronized int tickCount() {
        return window.size();
    }
}