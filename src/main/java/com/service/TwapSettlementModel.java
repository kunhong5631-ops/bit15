package com.service;

import org.apache.commons.math3.distribution.NormalDistribution;

/**
 * Probability that a KXBTC15M market settles YES during its final minute.
 *
 * Settlement (from the market rules): YES if the simple average of the 60 one-second BRTI
 * values before close, rounded to 2 decimals, is at least the strike (itself the 60-second
 * average before open). After t of those ticks are known, only the remaining n = 60 - t are
 * uncertain:
 *
 *   final avg >= strike - 0.005   (rounds up to >= strike)
 *   <=>  mean(remaining n ticks) >= required = (60 * (strike - 0.005) - knownSum) / n
 *
 * The remaining ticks are consecutive points of one driftless random walk starting at the
 * current spot S with per-second std sigma (in dollars). Their mean is S + mean(W_1..W_n), where
 * Var(mean(W_1..W_n)) = sigma^2 * (n+1)(2n+1) / (6n). So
 *
 *   P(YES) = Phi( (S - required) / (sigma * sqrt((n+1)(2n+1) / (6n))) )
 */
public final class TwapSettlementModel {
    public static final int WINDOW_TICKS = 60;
    /** Settlement rounds the average to the cent, so anything >= strike - half a cent counts. */
    private static final double ROUNDING_TOLERANCE = 0.005;
    private static final NormalDistribution STANDARD_NORMAL = new NormalDistribution(0, 1);

    private TwapSettlementModel() {
    }

    /** Average the remaining ticks must reach for YES. */
    public static double requiredRemainingAverage(double knownAvg, int knownTicks, double strike) {
        int remaining = WINDOW_TICKS - knownTicks;
        return (WINDOW_TICKS * (strike - ROUNDING_TOLERANCE) - knownAvg * knownTicks) / remaining;
    }

    /**
     * @param knownAvg         average of the final-minute ticks so far (Kalshi's last_60s_windowed_average_15min)
     * @param knownTicks       how many of the 60 ticks are known (its window_size)
     * @param spot             latest BRTI value
     * @param strike           market floor_strike
     * @param sigmaPerSecond   std of one-second BRTI moves, in dollars
     */
    public static double probYes(double knownAvg, int knownTicks, double spot, double strike, double sigmaPerSecond) {
        int remaining = WINDOW_TICKS - knownTicks;
        if (remaining <= 0) {
            return knownAvg >= strike - ROUNDING_TOLERANCE ? 1.0 : 0.0;
        }
        double required = requiredRemainingAverage(knownAvg, knownTicks, strike);
        double sd = sigmaPerSecond * Math.sqrt((remaining + 1.0) * (2.0 * remaining + 1.0) / (6.0 * remaining));
        if (sd <= 0) {
            return spot >= required ? 1.0 : 0.0;
        }
        return STANDARD_NORMAL.cumulativeProbability((spot - required) / sd);
    }

    /**
     * P(YES) before the final minute starts, secondsBeforeFinalMinute away. The final average is
     * spot + (walk until the final minute) + (mean of the 60-tick walk after it), so its variance is
     * sigma^2 * (secondsBeforeFinalMinute + 61 * 121 / 360) — the second term is the 60-tick
     * averaging, (n+1)(2n+1)/(6n) with n = 60, i.e. ~20.5 seconds' worth instead of 60.
     */
    public static double probYesBeforeFinalMinute(double spot, double strike, double sigmaPerSecond,
                                                  double secondsBeforeFinalMinute) {
        double averagingVariance = (WINDOW_TICKS + 1.0) * (2.0 * WINDOW_TICKS + 1.0) / (6.0 * WINDOW_TICKS);
        double sd = sigmaPerSecond * Math.sqrt(Math.max(0, secondsBeforeFinalMinute) + averagingVariance);
        if (sd <= 0) {
            return spot >= strike - ROUNDING_TOLERANCE ? 1.0 : 0.0;
        }
        return STANDARD_NORMAL.cumulativeProbability((spot - (strike - ROUNDING_TOLERANCE)) / sd);
    }

    /** Kalshi quadratic taker fee per contract: 0.07 * p * (1 - p) (times the series multiplier). */
    public static double takerFee(double price, double feeRate) {
        return feeRate * price * (1 - price);
    }

    /**
     * Highest price on the cent grid at which buying a contract worth trueProb still leaves
     * at least minEdge after the taker fee, capped at maxPrice; 0 if none.
     */
    public static double maxPriceWithEdge(double trueProb, double minEdge, double feeRate, double maxPrice) {
        for (int cents = (int) Math.round(maxPrice * 100); cents >= 1; cents--) {
            double price = cents / 100.0;
            if (trueProb - price - takerFee(price, feeRate) >= minEdge) {
                return price;
            }
        }
        return 0;
    }
}
