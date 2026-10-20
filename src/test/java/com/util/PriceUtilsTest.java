package com.util;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class PriceUtilsTest {

    @Test
    void medianOfOddAndEvenLengthsWithoutMutatingInput() {
        double[] odd = {3, 1, 2};
        assertEquals(2.0, PriceUtils.median(odd));
        assertArrayEquals(new double[]{3, 1, 2}, odd);
        assertEquals(2.5, PriceUtils.median(new double[]{4, 1, 3, 2}));
    }

    @Test
    void slippageIsCappedAt98Cents() {
        assertEquals(0.32, PriceUtils.withSlippage(0.30, 0.02), 1e-9);
        assertEquals(0.98, PriceUtils.withSlippage(0.97, 0.02), 1e-9);
    }

    @Test
    void payoutRatioIsInverseOfAsk() {
        assertEquals(4.0, PriceUtils.payoutRatio(0.25), 1e-9);
    }
}
