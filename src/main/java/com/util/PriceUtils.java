package com.util;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Arrays;

/** Pricing / time helpers shared by the strategies. Prices are in dollars (0.01 - 0.99). */
public final class PriceUtils {

    private static final double MAX_BUY_PRICE = 0.98;

    private PriceUtils() {
    }

    /** How many times your stake a contract bought at askDollars pays if it wins. */
    public static double payoutRatio(double askDollars) {
        return 1.0 / askDollars;
    }

    /** Ask plus slippage, capped so we never bid more than 0.98. */
    public static double withSlippage(double askDollars, double slippageDollars) {
        return Math.min(askDollars + slippageDollars, MAX_BUY_PRICE);
    }

    public static double median(double[] values) {
        double[] sorted = values.clone();
        Arrays.sort(sorted);
        int n = sorted.length;
        return n % 2 == 0
                ? (sorted[n / 2 - 1] + sorted[n / 2]) / 2.0
                : sorted[n / 2];
    }

    /** Seconds from now until the given time (negative if already past). */
    public static long secondsUntil(OffsetDateTime time) {
        return time.toEpochSecond() - Instant.now().getEpochSecond();
    }
}
