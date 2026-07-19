package com.controller;

import com.Interface.PriceUpdatable;
import com.model.BtcPricePayload;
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
    private final PriceUpdatable priceUpdatable;

    @PostMapping("/btc-price")
    public ResponseEntity<?> receiveBtcPrice(@RequestBody BtcPricePayload payload) {
        priceUpdatable.updateBrtiPrice(payload.getPrice());
        return ResponseEntity.ok().build();
    }
}