package com.controller;

import com.Interface.PriceUpdatable;
import com.model.BtcPricePayload;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api")
@RequiredArgsConstructor
public class BtcPriceController {
    /** Every active strategy that wants BTC prices — may be none (e.g. only ApplyStrat3 running). */
    private final ObjectProvider<PriceUpdatable> priceUpdatables;

    @PostMapping("/btc-price")
    public ResponseEntity<?> receiveBtcPrice(@RequestBody BtcPricePayload payload) {
        priceUpdatables.forEach(p -> p.updateBrtiPrice(payload.getPrice()));
        return ResponseEntity.ok().build();
    }
}