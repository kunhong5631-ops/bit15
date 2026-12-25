package com.service;

import com.model.kalshi.CreateOrderV2Request;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Checks the outcome-side -> V2 (YES-leg) translation that every strategy relies on. */
class OrderExecutorTest {
    private KalshiService kalshiService;
    private OrderExecutor orderExecutor;

    @BeforeEach
    void setUp() {
        kalshiService = mock(KalshiService.class);
        orderExecutor = new OrderExecutor(kalshiService);
    }

    private CreateOrderV2Request submitted(String side, String action, String price) {
        orderExecutor.submit("KXBTC15M-TEST", side, action, 10, new BigDecimal(price), OrderExecutor.IMMEDIATE_OR_CANCEL);
        ArgumentCaptor<CreateOrderV2Request> captor = ArgumentCaptor.forClass(CreateOrderV2Request.class);
        verify(kalshiService).createOrder(captor.capture());
        return captor.getValue();
    }

    @Test
    void buyYesIsYesBidAtSamePrice() {
        CreateOrderV2Request req = submitted("yes", "buy", "0.30");
        assertEquals("bid", req.getSide());
        assertEquals("0.3000", req.getPrice());
        assertEquals("10.00", req.getCount());
        assertNull(req.getReduceOnly());
    }

    @Test
    void buyNoIsYesAskAtOneMinusPrice() {
        CreateOrderV2Request req = submitted("no", "buy", "0.30");
        assertEquals("ask", req.getSide());
        assertEquals("0.7000", req.getPrice());
        assertNull(req.getReduceOnly());
    }

    @Test
    void exchangeIndexIsLeftForKalshiToRoute() {
        assertNull(submitted("yes", "buy", "0.30").getExchangeIndex());
    }

    @Test
    void restingSellIsNotReduceOnlyBecauseKalshiRejectsIt() {
        orderExecutor.submit("KXBTC15M-TEST", "yes", "sell", 10, new BigDecimal("0.40"), OrderExecutor.GOOD_TILL_CANCELED);
        ArgumentCaptor<CreateOrderV2Request> captor = ArgumentCaptor.forClass(CreateOrderV2Request.class);
        verify(kalshiService).createOrder(captor.capture());
        assertNull(captor.getValue().getReduceOnly());
    }

    @Test
    void sellYesIsReduceOnlyYesAsk() {
        CreateOrderV2Request req = submitted("yes", "sell", "0.40");
        assertEquals("ask", req.getSide());
        assertEquals("0.4000", req.getPrice());
        assertEquals(Boolean.TRUE, req.getReduceOnly());
    }

    @Test
    void sellNoIsReduceOnlyYesBidAtOneMinusPrice() {
        CreateOrderV2Request req = submitted("no", "sell", "0.40");
        assertEquals("bid", req.getSide());
        assertEquals("0.6000", req.getPrice());
        assertEquals(Boolean.TRUE, req.getReduceOnly());
        assertEquals(OrderExecutor.IMMEDIATE_OR_CANCEL, req.getTimeInForce());
        assertNotNull(req.getClientOrderId());
    }

    @Test
    void fillPriceConvertsKalshisYesLegPriceToTheTradedSide() {
        // Real demo fill: NO bought at an ask of 0.022, Kalshi reported average_fill_price 0.9780
        com.model.kalshi.CreateOrderV2Response r = new com.model.kalshi.CreateOrderV2Response();
        r.setAverageFillPrice("0.9780");
        assertEquals(0, new BigDecimal("0.022").compareTo(OrderExecutor.fillPrice("no", r)));
        assertEquals(0, new BigDecimal("0.978").compareTo(OrderExecutor.fillPrice("yes", r)));
        r.setAverageFillPrice(null);
        assertNull(OrderExecutor.fillPrice("no", r));
    }

    @Test
    void aRejectionStaysARejectionAndNoAnswerCarriesTheClientOrderId() {
        when(kalshiService.createOrder(any())).thenThrow(new OrderRejectedException("Order failed 4xx: insufficient_balance"));
        assertThrows(OrderRejectedException.class, () -> submitted("yes", "buy", "0.30"));

        reset(kalshiService);
        when(kalshiService.createOrder(any())).thenThrow(new RuntimeException("ReadTimeout"));
        OrderOutcomeUnknownException e = assertThrows(OrderOutcomeUnknownException.class,
                () -> orderExecutor.submit("KXBTC15M-TEST", "yes", "buy", 10, new BigDecimal("0.30"), OrderExecutor.IMMEDIATE_OR_CANCEL));
        ArgumentCaptor<CreateOrderV2Request> captor = ArgumentCaptor.forClass(CreateOrderV2Request.class);
        verify(kalshiService).createOrder(captor.capture());
        assertEquals(captor.getValue().getClientOrderId(), e.getClientOrderId());
        assertEquals("ReadTimeout", e.getMessage());
    }
}
