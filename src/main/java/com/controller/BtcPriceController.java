package com.controller;

import com.model.BtcPricePayload;
import com.service.ApplyStrat;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api")
@RequiredArgsConstructor
public class BtcPriceController {

    private final ApplyStrat applyStrat;

    @PostMapping("/btc-price")
    public ResponseEntity<?> receiveBtcPrice(@RequestBody BtcPricePayload payload) {
        System.out.println("Received BtcPrice payload: " + payload);
        applyStrat.updateBrtiPrice(payload.getPrice());
        return ResponseEntity.ok().build();
    }
}