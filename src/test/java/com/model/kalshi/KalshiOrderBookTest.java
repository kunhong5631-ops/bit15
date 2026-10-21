package com.model.kalshi;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.*;

class KalshiOrderBookTest {

    private static BigDecimal d(String v) {
        return new BigDecimal(v);
    }

    @Test
    void bestAndLowestBidIncludeSubPennyLevels() {
        KalshiOrderBook book = new KalshiOrderBook("T");
        book.setLevel("no", d("0.0010"), d("100"));
        book.setLevel("no", d("0.2500"), d("5"));
        book.setLevel("yes", d("0.7000"), d("3"));

        assertEquals(0, d("0.25").compareTo(book.bestBid("no")));
        assertEquals(0, d("0.001").compareTo(book.lowestBid("no")));
        assertEquals(0, d("0.70").compareTo(book.bestBid("yes")));
        assertEquals(0, d("0.75").compareTo(book.bestYesAsk()));
    }

    @Test
    void deltaRemovingALevelEmptiesTheSide() {
        KalshiOrderBook book = new KalshiOrderBook("T");
        book.setLevel("no", d("0.25"), d("5"));
        book.applyDelta("no", d("0.25"), d("-5"));

        assertNull(book.bestBid("no"));
        assertNull(book.lowestBid("no"));
        assertNull(book.bestYesAsk());
    }
}
