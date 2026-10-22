package com.service;

import com.Interface.PriceUpdatable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class BtcPriceHubTest {
    private final List<Double> received = new ArrayList<>();
    private BtcPriceHub hub;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        PriceUpdatable strategy = received::add;
        ObjectProvider<PriceUpdatable> consumers = mock(ObjectProvider.class);
        doAnswer(inv -> {
            ((Consumer<PriceUpdatable>) inv.getArgument(0)).accept(strategy);
            return null;
        }).when(consumers).forEach(any());
        hub = new BtcPriceHub(consumers);
        ReflectionTestUtils.setField(hub, "maxTickAgeMs", 5000L);
        ReflectionTestUtils.setField(hub, "brtiFreshSeconds", 5L);
    }

    @Test
    void exchangeMedianIsUsedOnlyUntilBrtiArrives() {
        hub.onExchangeMedian(100.0);              // no BRTI yet -> fallback goes through
        assertTrue(hub.onBrti(101.0, Instant.now()));
        hub.onExchangeMedian(102.0);              // BRTI is fresh -> fallback ignored
        assertEquals(List.of(100.0, 101.0), received);
    }

    @Test
    void fallbackResumesWhenBrtiGoesQuiet() {
        hub.onBrti(101.0, Instant.now());
        ReflectionTestUtils.setField(hub, "lastBrtiMillis", System.currentTimeMillis() - 6_000);
        hub.onExchangeMedian(103.0);
        assertEquals(List.of(101.0, 103.0), received);
    }

    @Test
    void dropsStaleOrInvalidBrtiTicks() {
        assertFalse(hub.onBrti(101.0, Instant.now().minusSeconds(10))); // queued while socket was down
        assertFalse(hub.onBrti(null, Instant.now()));
        assertFalse(hub.onBrti(-1.0, Instant.now()));
        assertTrue(hub.onBrti(101.0, null));                           // no timestamp: accepted
        assertEquals(List.of(101.0), received);
    }
}
