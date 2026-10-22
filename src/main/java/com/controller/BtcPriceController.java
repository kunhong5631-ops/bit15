package com.controller;

import com.model.BtcPricePayload;
import com.service.BtcPriceHub;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.OffsetDateTime;

/**
 * REST fallback for BRTI ticks. The scraper normally uses the WebSocket at /ws/btc-price
 * (BtcPriceSocketHandler); both feed the same BtcPriceHub.
 */
@RestController
@RequestMapping("/api")
@RequiredArgsConstructor
public class BtcPriceController {
    private final BtcPriceHub priceHub;

    @PostMapping("/btc-price")
    public ResponseEntity<?> receiveBtcPrice(@RequestBody BtcPricePayload payload) {
        OffsetDateTime sentAt;
        try {
            sentAt = payload.getTimestamp() == null ? null : OffsetDateTime.parse(payload.getTimestamp());
        } catch (Exception e) {
            return ResponseEntity.badRequest().body("bad timestamp: " + payload.getTimestamp());
        }
        boolean accepted = priceHub.onBrti(payload.getPrice(), sentAt == null ? null : sentAt.toInstant());
        return accepted ? ResponseEntity.ok().build() : ResponseEntity.unprocessableEntity().build();
    }
}
