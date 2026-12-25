package com.recorder;

import com.service.BrtiIndexStream.Tick;

import java.util.List;

/** Volatility for the recorder. The rows for past markets were filled with the same formula, so the two compare. */
final class Volatility {
    private static final long STEP_MS = 5_000;
    private static final int[] WINDOW_MINUTES = {5, 15, 60};

    private Volatility() {}

    /**
     * BTC's typical one-minute move in dollars: geometric mean of the volatility over the last 5, 15 and 60
     * minutes, from 5-second moves. Null until 80% of each window is covered.
     */
    static Double typicalMinuteMove(List<Tick> lastHour, double price) {
        double logSigma = 0;
        for (int minutes : WINDOW_MINUTES) {
            Double variance = variancePerSecond(lastHour, minutes * 60_000L);
            if (variance == null || variance == 0) {
                return null;
            }
            logSigma += Math.log(variance) / 2 / WINDOW_MINUTES.length;
        }
        return Math.exp(logSigma) * Math.sqrt(60) * price;
    }

    /** Variance of the log price per second, from overlapping 5-second moves ending in the last windowMs. */
    private static Double variancePerSecond(List<Tick> ticks, long windowMs) {
        if (ticks.isEmpty()) {
            return null;
        }
        long cutoff = ticks.getLast().timeMs() - windowMs;
        double sumSq = 0;
        double sumSeconds = 0;
        long coveredMs = 0;
        int from = 0;
        for (int to = 1; to < ticks.size(); to++) {
            Tick end = ticks.get(to);
            while (from + 1 < to && ticks.get(from + 1).timeMs() <= end.timeMs() - STEP_MS) {
                from++;
            }
            long dt = end.timeMs() - ticks.get(from).timeMs();
            if (end.timeMs() <= cutoff || dt < STEP_MS || dt > 2 * STEP_MS) {
                continue; // too old, or a gap in the feed
            }
            double r = Math.log(end.value() / ticks.get(from).value());
            sumSq += r * r;
            sumSeconds += dt / 1000.0;
            coveredMs += end.timeMs() - ticks.get(to - 1).timeMs();
        }
        return coveredMs < windowMs * 0.8 ? null : sumSq / sumSeconds;
    }
}
