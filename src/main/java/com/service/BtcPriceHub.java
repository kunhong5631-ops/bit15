package com.service;

import com.Interface.PriceUpdatable;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Instant;

/**
 * Single entry point for BTC prices; decides which source the strategies see.
 *
 * - BRTI ticks (from the local scraper over /ws/btc-price, or POST /api/btc-price) are primary.
 * - The exchange-median stream (BtcPriceStream) is only forwarded when no BRTI tick has
 *   arrived for brtiFreshSeconds, so strategies keep a price if the scraper dies.
 * - BRTI ticks older than maxTickAgeMs (e.g. queued while a connection was down) are dropped.
 */
@Slf4j
@Service
public class BtcPriceHub {
    private final ObjectProvider<PriceUpdatable> consumers;

    @Value("${btcPrice.maxTickAgeMs}")
    private long maxTickAgeMs;
    @Value("${btcPrice.brtiFreshSeconds}")
    private long brtiFreshSeconds;

    private volatile long lastBrtiMillis;
    private volatile String activeSource;
    private volatile boolean warnedStaleTick;

    public BtcPriceHub(ObjectProvider<PriceUpdatable> consumers) {
        this.consumers = consumers;
    }

    /**
     * A BRTI tick. sentAt is when the scraper read it (null if unknown).
     * Returns false if the tick was rejected.
     */
    public boolean onBrti(Double price, Instant sentAt) {
        if (price == null || !(price > 0)) {
            return false;
        }
        long now = System.currentTimeMillis();
        if (sentAt != null && now - sentAt.toEpochMilli() > maxTickAgeMs) {
            if (!warnedStaleTick) {
                warnedStaleTick = true;
                log.warn("BTC price — dropping BRTI tick {}ms old (max {}ms). If every tick is dropped, "
                        + "the scraper's clock and this machine's clock disagree.", now - sentAt.toEpochMilli(), maxTickAgeMs);
            }
            return false;
        }
        warnedStaleTick = false;
        lastBrtiMillis = now;
        publish("brti", price);
        return true;
    }

    /** Median of exchange trades; used only while BRTI is quiet. */
    public void onExchangeMedian(double price) {
        if (brtiIsFresh()) {
            return;
        }
        publish("exchange median", price);
    }

    public boolean brtiIsFresh() {
        return System.currentTimeMillis() - lastBrtiMillis <= brtiFreshSeconds * 1000;
    }

    private void publish(String source, double price) {
        if (!source.equals(activeSource)) {
            log.info("BTC price — source is now {} (was {})", source, activeSource == null ? "none" : activeSource);
            activeSource = source;
        }
        consumers.forEach(c -> c.updateBrtiPrice(price));
    }
}
