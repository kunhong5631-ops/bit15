package com.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.*;

/** Parsers use messages captured from the live feeds. */
class BtcPriceStreamTest {
    private final ObjectMapper mapper = new ObjectMapper();

    private JsonNode json(String s) throws Exception {
        return mapper.readTree(s);
    }

    @Test
    void parsesCoinbaseTickerAndIgnoresSubscriptionAck() throws Exception {
        assertEquals(82731.45, BtcPriceStream.parseCoinbase(json(
                "{\"type\":\"ticker\",\"sequence\":138063399266,\"product_id\":\"BTC-USD\",\"price\":\"82731.45\",\"best_bid\":\"82731.45\"}")));
        assertNull(BtcPriceStream.parseCoinbase(json(
                "{\"type\":\"subscriptions\",\"channels\":[{\"name\":\"ticker\",\"product_ids\":[\"BTC-USD\"]}]}")));
    }

    @Test
    void parsesKrakenTickerAndIgnoresStatusAndAck() throws Exception {
        assertEquals(82725.1, BtcPriceStream.parseKraken(json(
                "{\"channel\":\"ticker\",\"type\":\"snapshot\",\"data\":[{\"symbol\":\"BTC/USD\",\"bid\":82725.5,\"ask\":82725.6,\"last\":82725.1}]}")));
        assertNull(BtcPriceStream.parseKraken(json(
                "{\"channel\":\"status\",\"type\":\"update\",\"data\":[{\"version\":\"2.0.10\",\"system\":\"online\"}]}")));
        assertNull(BtcPriceStream.parseKraken(json(
                "{\"method\":\"subscribe\",\"result\":{\"channel\":\"ticker\",\"symbol\":\"BTC/USD\"},\"success\":true}")));
    }

    @Test
    void parsesBitstampTradeAsNumberOrStringAndIgnoresAck() throws Exception {
        assertEquals(82730.0, BtcPriceStream.parseBitstamp(json(
                "{\"event\":\"trade\",\"channel\":\"live_trades_btcusd\",\"data\":{\"price\":82730.0}}")));
        assertEquals(82730.5, BtcPriceStream.parseBitstamp(json(
                "{\"event\":\"trade\",\"channel\":\"live_trades_btcusd\",\"data\":{\"price\":\"82730.5\"}}")));
        assertNull(BtcPriceStream.parseBitstamp(json(
                "{\"event\":\"bts:subscription_succeeded\",\"channel\":\"live_trades_btcusd\",\"data\":{}}")));
    }

    @Test
    void currentPriceIsMedianOfFreshQuotesOnly() {
        BtcPriceStream stream = new BtcPriceStream(null, mapper, null);
        ReflectionTestUtils.setField(stream, "maxAgeSeconds", 30L);
        long now = 1_000_000L;
        assertNull(stream.currentPrice(now));

        stream.record("coinbase", 100.0, now - 1_000);
        stream.record("kraken", 102.0, now - 2_000);
        stream.record("bitstamp", 500.0, now - 31_000); // stale, ignored
        assertEquals(101.0, stream.currentPrice(now));

        stream.record("bitstamp", 101.5, now);
        assertEquals(101.5, stream.currentPrice(now));
    }
}
