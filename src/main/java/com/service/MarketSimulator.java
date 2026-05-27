package com.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.core.io.ClassPathResource;

import java.io.File;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

public class MarketSimulator {

    public record PricePoint(long timestamp, double price) {}

    private final List<PricePoint> prices;
    private int index = 0;

    public MarketSimulator(String jsonFile) throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        File file = new ClassPathResource(jsonFile).getFile();
        JsonNode priceArray = mapper.readTree(file).get("prices");

        prices = new ArrayList<>();
        for (JsonNode point : priceArray) {
            prices.add(new PricePoint(
                    point.get(0).asLong(),
                    point.get(1).asDouble()
            ));
        }
    }

    // Call this each time fetchCrypto.getBitcoinPrice() would be called
    public double nextPrice() {
        if (index >= prices.size()) {
            throw new RuntimeException("No more price data — end of simulation");
        }
        PricePoint current = prices.get(index++);
        return current.price();
    }

    public boolean hasNext() {
        return index < prices.size();
    }

    public int totalPoints() {
        return prices.size();
    }
}