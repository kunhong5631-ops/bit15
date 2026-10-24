package com.service;

import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class TwapSettlementModelTest {

    /**
     * Simulates the remaining ticks as a driftless random walk from spot and checks the model's
     * closed-form P(YES) against the empirical frequency — validates the (n+1)(2n+1)/(6n) variance.
     */
    @Test
    void probabilityMatchesMonteCarloOfTheRemainingPath() {
        Random rng = new Random(42);
        double strike = 100_000.00;
        double sigma = 15.0; // $ per second
        int[][] cases = {{20, 0}, {40, 0}, {55, 0}};
        double[][] setups = {
                // knownAvg, spot
                {99_990.0, 100_004.0},
                {100_003.0, 99_998.0},
                {100_000.5, 99_995.0},
        };
        for (int c = 0; c < cases.length; c++) {
            int known = cases[c][0];
            double knownAvg = setups[c][0];
            double spot = setups[c][1];
            int remaining = 60 - known;
            int trials = 200_000;
            int yes = 0;
            for (int i = 0; i < trials; i++) {
                double price = spot;
                double sum = knownAvg * known;
                for (int k = 0; k < remaining; k++) {
                    price += sigma * rng.nextGaussian();
                    sum += price;
                }
                double finalAvg = Math.round(sum / 60 * 100) / 100.0; // settlement rounds to the cent
                if (finalAvg >= strike) {
                    yes++;
                }
            }
            double empirical = (double) yes / trials;
            double model = TwapSettlementModel.probYes(knownAvg, known, spot, strike, sigma);
            assertEquals(empirical, model, 0.005, "known=" + known + " model=" + model + " empirical=" + empirical);
        }
    }

    /** Before the final minute: walk until it starts, then average the 60 settlement ticks. */
    @Test
    void probabilityBeforeFinalMinuteMatchesMonteCarlo() {
        Random rng = new Random(7);
        double strike = 100_000.00;
        double sigma = 10.0;
        double[][] cases = {{100_020.0, 120}, {99_970.0, 300}, {100_005.0, 30}};
        for (double[] c : cases) {
            double spot = c[0];
            int beforeFinalMinute = (int) c[1];
            int trials = 100_000;
            int yes = 0;
            for (int i = 0; i < trials; i++) {
                double price = spot;
                for (int k = 0; k < beforeFinalMinute; k++) {
                    price += sigma * rng.nextGaussian();
                }
                double sum = 0;
                for (int k = 0; k < 60; k++) {
                    price += sigma * rng.nextGaussian();
                    sum += price;
                }
                if (Math.round(sum / 60 * 100) / 100.0 >= strike) {
                    yes++;
                }
            }
            double empirical = (double) yes / trials;
            double model = TwapSettlementModel.probYesBeforeFinalMinute(spot, strike, sigma, beforeFinalMinute);
            assertEquals(empirical, model, 0.006, "spot=" + spot + " t=" + beforeFinalMinute);
        }
    }

    @Test
    void requiredRemainingAverageIsTheDeficitSpreadOverRemainingTicks() {
        // 40 ticks averaging 99,990 vs strike 100,000: remaining 20 must average
        // (60 * 99,999.995 - 40 * 99,990) / 20 = 100,019.985 — about 3x the 10$ deficit
        assertEquals(100_019.985, TwapSettlementModel.requiredRemainingAverage(99_990, 40, 100_000), 1e-6);
    }

    @Test
    void allSixtyTicksKnownIsDeterministicWithCentRounding() {
        assertEquals(1.0, TwapSettlementModel.probYes(99_999.995, 60, 0, 100_000, 10)); // rounds up to strike
        assertEquals(0.0, TwapSettlementModel.probYes(99_999.99, 60, 0, 100_000, 10));
    }

    @Test
    void maxPriceKeepsEdgeAfterQuadraticFee() {
        // P = 0.90, edge 0.03: at 0.85, fee = 0.07 * 0.85 * 0.15 = 0.0089 -> 0.90 - 0.85 - 0.0089 = 0.041 OK
        // at 0.87, fee = 0.0079 -> 0.0221 < 0.03 -> too expensive; 0.86 -> 0.0316 OK
        assertEquals(0.86, TwapSettlementModel.maxPriceWithEdge(0.90, 0.03, 0.07, 0.97), 1e-9);
        assertEquals(0.0, TwapSettlementModel.maxPriceWithEdge(0.02, 0.03, 0.07, 0.97), 1e-9);
        assertEquals(0.97, TwapSettlementModel.maxPriceWithEdge(1.0, 0.0, 0.07, 0.97), 1e-9); // capped
    }
}
