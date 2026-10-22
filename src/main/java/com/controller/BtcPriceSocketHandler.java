package com.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.model.BtcPricePayload;
import com.service.BtcPriceHub;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.time.Instant;
import java.time.OffsetDateTime;

/**
 * ws://host:port/ws/btc-price — receives BRTI ticks pushed by the local scraper (brtibitcoin.py):
 * {"price": 82731.45, "timestamp": "2026-10-21T01:02:03.123456+00:00", "source": "cfbenchmarks-brti"}
 * Bad messages are logged and skipped; the connection stays open.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class BtcPriceSocketHandler extends TextWebSocketHandler {
    private final BtcPriceHub priceHub;
    private final ObjectMapper objectMapper;

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        log.info("BTC price socket — scraper connected from {}", session.getRemoteAddress());
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) {
        BtcPricePayload payload;
        Instant sentAt;
        try {
            payload = objectMapper.readValue(message.getPayload(), BtcPricePayload.class);
            sentAt = payload.getTimestamp() == null ? null : OffsetDateTime.parse(payload.getTimestamp()).toInstant();
        } catch (Exception e) {
            log.warn("BTC price socket — ignoring bad message: {}", message.getPayload());
            return;
        }
        priceHub.onBrti(payload.getPrice(), sentAt);
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        log.info("BTC price socket — scraper disconnected ({})", status);
    }
}
