package com.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.model.BitcoinDataPoint;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

@Service
public class BitcoinTestDataService {

    public List<BitcoinDataPoint> loadTestData() throws Exception {
        ObjectMapper mapper = new ObjectMapper();

        // Put btc_1day.json in src/main/resources/
        File file = new ClassPathResource("btc_1day.json").getFile();
        JsonNode root = mapper.readTree(file);

        JsonNode prices = root.get("prices");
        JsonNode marketCaps = root.get("market_caps");
        JsonNode volumes = root.get("total_volumes");

        List<BitcoinDataPoint> dataPoints = new ArrayList<>();

        for (int i = 0; i < prices.size(); i++) {
            BitcoinDataPoint dp = new BitcoinDataPoint();
            dp.setTimestamp(prices.get(i).get(0).asLong());
            dp.setPrice(prices.get(i).get(1).asDouble());
            dp.setMarketCap(marketCaps.get(i).get(1).asDouble());
            dp.setVolume(volumes.get(i).get(1).asDouble());
            dataPoints.add(dp);
        }

        return dataPoints;
    }
}