package com.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class BrtiIndexStreamTest {
    private final BrtiIndexStream stream = new BrtiIndexStream(null, new ObjectMapper());

    @Test
    void parsesKalshiDocExampleIncludingFinalMinuteAverage() {
        // Example message from docs.kalshi.com/websockets/cfbenchmarks-value
        stream.onMessage("""
                {"type":"cfbenchmarks_value","sending_ts_ms":1669149841234,"sid":1,"seq":42,
                 "msg":{"index_id":"BRTI","received_at":1710000000123,
                  "data":"{\\"type\\":\\"value\\",\\"id\\":\\"BRTI\\",\\"time\\":1710000000123,\\"value\\":\\"68000.12\\"}",
                  "avg_60s_data":{"value":"68000.12000000","window_size":3,"window_start_ts_ms":1709999940123,"window_end_ts_exclusive":1710000000123},
                  "last_60s_windowed_average_15min":{"value":"68000.23000000","window_size":14,"window_start_ts_ms":1709999980000,"window_end_ts_exclusive":1710000000123}}}
                """);
        assertEquals(68000.12, stream.latest().value());
        assertEquals(1710000000123L, stream.latest().timeMs());
        assertEquals(68000.23, stream.finalMinute().avg());
        assertEquals(14, stream.finalMinute().count());
    }

    @Test
    void finalMinuteIsAbsentOutsideTheLastMinuteAndOtherIndicesIgnored() {
        stream.onMessage("""
                {"type":"cfbenchmarks_value","sid":1,"seq":1,"msg":{"index_id":"ETHUSD_RTI","received_at":1,
                 "data":"{\\"type\\":\\"value\\",\\"id\\":\\"ETHUSD_RTI\\",\\"time\\":1,\\"value\\":\\"3000\\"}",
                 "avg_60s_data":{"value":"3000","window_size":1,"window_start_ts_ms":0,"window_end_ts_exclusive":1}}}
                """);
        assertNull(stream.latest());
        stream.onMessage("""
                {"type":"cfbenchmarks_value","sid":1,"seq":2,"msg":{"index_id":"BRTI","received_at":5,
                 "data":"{\\"type\\":\\"value\\",\\"id\\":\\"BRTI\\",\\"time\\":5,\\"value\\":\\"68000\\"}",
                 "avg_60s_data":{"value":"68000","window_size":1,"window_start_ts_ms":0,"window_end_ts_exclusive":5}}}
                """);
        assertEquals(68000.0, stream.latest().value());
        assertNull(stream.finalMinute());
    }

    @Test
    void volatilityIsRootMeanSquaredLogReturnPerSecond() {
        long t = 1_000_000;
        double price = 100_000;
        stream.record(new BrtiIndexStream.Tick(t, price));
        for (int i = 1; i <= 200; i++) {
            price *= (i % 2 == 0) ? Math.exp(0.0001) : Math.exp(-0.0001); // +/- 1bp each second
            stream.record(new BrtiIndexStream.Tick(t + i * 1000L, price));
        }
        assertEquals(0.0001, stream.sigmaLogPerSecond(300, 120), 1e-9);
        assertNull(stream.sigmaLogPerSecond(300, 500)); // not enough returns
    }

    /** `seconds` one-second ticks of a random walk with this one-second volatility, continuing at `price`. */
    private double walk(java.util.Random random, long fromSecond, int seconds, double sigma, double price) {
        for (int i = 0; i < seconds; i++) {
            price *= Math.exp(sigma * random.nextGaussian());
            stream.record(new BrtiIndexStream.Tick((fromSecond + i) * 1000, price));
        }
        return price;
    }

    @Test
    void quietnessComparesTheLastHourWithTheLastDay() {
        java.util.Random random = new java.util.Random(1);
        double price = walk(random, 1_700_000_000L, 23 * 3600, 4e-5, 50_000);
        walk(random, 1_700_000_000L + 23 * 3600, 3600, 2e-5, price);
        // the day is about twice as lively as the last hour: ln 2 = 0.69
        assertEquals(0.67, stream.quietness(), 0.15);
    }

    @Test
    void quietnessNeedsAboutADayOfPrices() {
        walk(new java.util.Random(1), 1_700_000_000L, 12 * 3600, 4e-5, 50_000);
        assertNull(stream.quietness());
    }
}
