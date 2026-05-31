//package com.service;
//
//import org.junit.jupiter.api.Test;
//import org.junit.jupiter.api.extension.ExtendWith;
//import org.mockito.InjectMocks;
//import org.mockito.Mock;
//import org.mockito.junit.jupiter.MockitoExtension;
//import org.springframework.beans.factory.annotation.Value;
//import org.springframework.test.util.ReflectionTestUtils;
//
//import static org.mockito.Mockito.when;
//
//@ExtendWith(MockitoExtension.class)
//class MarketSimulationTest {
//
//    @Mock
//    private FetchCrypto fetchCrypto;
//
//    @InjectMocks
//    private ApplyStrat applyStrat;
//
//
//
//    @Test
//    void simulateFullDay() throws Exception {
//        MarketSimulator simulator = new MarketSimulator("btc_14day.json");
//        ReflectionTestUtils.setField(applyStrat, "buyPercentDiff", 0.4);
//
//        // Track the last quarter price manually
//        double[] quarterPrice = {0.0};
//
//        when(fetchCrypto.getBitcoinPrice())
//                .thenAnswer(invocation -> {
//                    double price = simulator.nextPrice();
//                    quarterPrice[0] = price; // capture every call
//                    return price;
//                });
//
//        int cycle = 1;
//        while (simulator.hasNext()) {
//            System.out.println("\n===== CYCLE " + cycle++ + " =====");
//
//            applyStrat.runOnQuarter();         // entry 0 → captured in quarterPrice[0]
//            if (!simulator.hasNext()) break;
//
//            // reset capture before offset call so we don't overwrite entry 0
//            double baselinePrice = quarterPrice[0];
//
//            applyStrat.runOnOffset();          // entry 1 → compare & decide
//            if (!simulator.hasNext()) break;
//
//            double skippedPrice = simulator.nextPrice();
//            System.out.printf("[ENTRY 2 - SKIPPED] Price: $%.2f%n", skippedPrice);
//            System.out.println("[true or false]: " + (baselinePrice > skippedPrice
//                    ? "Entry 2 ($" + String.format("%.2f", skippedPrice) + ") is Below Entry 0 ($" + String.format("%.2f", baselinePrice) + ")"
//                    : "Entry 2 ($" + String.format("%.2f", skippedPrice) + ") is Above Entry 0 ($" + String.format("%.2f", baselinePrice) + ")")
//            );
//        }
//    }
//}