package com.service;

import org.apache.commons.math3.distribution.NormalDistribution;

/**
 * Prices a "will BTC be above strike at close" contract using a driftless
 * Geometric Brownian Motion assumption over the remaining time in the window.
 * <p>
 * Driftless is a deliberate simplification: over a 15-minute horizon, BTC's
 * expected drift is negligible next to its volatility, so the current price
 * is treated as the best unbiased estimate of the future price, and
 * sigma * sqrt(t) does all the work. If you later want to fold in a momentum
 * or order-flow signal, that's where a drift term would go - keep it separate
 * from this class so you can A/B the driftless version against it.
 */
public class GbmProbabilityModel {
    private static final NormalDistribution STANDARD_NORMAL = new NormalDistribution(0, 1);

    /**
     * @param currentPrice       latest BTC price (ideally your lowest-latency feed)
     * @param strike             the contract's floor_strike
     * @param sigmaPerSqrtSecond from VolatilityEstimator.sigmaPerSqrtSecond()
     * @param secondsRemaining   time left until contract close
     * @return probability BTC settles ABOVE strike (i.e. probability "yes" wins),
     * or null if inputs aren't usable yet (e.g. no vol estimate).
     */
    public static Double probAboveStrike(double currentPrice, double strike,
                                         Double sigmaPerSqrtSecond, long secondsRemaining) {
        if (sigmaPerSqrtSecond == null || sigmaPerSqrtSecond <= 0) return null;
        if (currentPrice <= 0 || strike <= 0) return null;
        if (secondsRemaining <= 0) {
            // No time left for anything to change - resolve on current price
            return currentPrice > strike ? 1.0 : 0.0;
        }
        double logMoneyness = Math.log(currentPrice / strike);
        double sigmaOverHorizon = sigmaPerSqrtSecond * Math.sqrt((double) secondsRemaining);
        if (sigmaOverHorizon <= 0) {
            return currentPrice > strike ? 1.0 : 0.0;
        }
        // z = how many standard deviations "away from the strike" price currently
        // sits, in log-return space. Larger z -> more confident price stays above strike.
        double z = logMoneyness / sigmaOverHorizon;
        return STANDARD_NORMAL.cumulativeProbability(z);
    }

    /**
     * Edge = model probability minus the market's implied probability for that side.
     * For a binary contract, the ask price itself IS the market's implied
     * probability (a "yes" contract priced at $0.65 implies the market thinks
     * there's a 65% chance yes wins) - not 1/ask, which is the payout multiplier.
     * <p>
     * Positive edge means the model thinks that side is underpriced by the market.
     */
    public static double edge(double modelProbForSide, double askDollarsForSide) {
        return modelProbForSide - askDollarsForSide;
    }
}