//package com.service;
//
//import com.fasterxml.jackson.databind.JsonNode;
//import com.fasterxml.jackson.databind.ObjectMapper;
//import org.junit.jupiter.api.BeforeEach;
//import org.junit.jupiter.api.Test;
//import org.junit.jupiter.api.extension.ExtendWith;
//import org.mockito.InjectMocks;
//import org.mockito.Mock;
//import org.mockito.junit.jupiter.MockitoExtension;
//import org.springframework.core.io.ClassPathResource;
//import org.springframework.test.util.ReflectionTestUtils;
//
//import java.io.File;
//
//import static org.mockito.Mockito.*;
//
//@ExtendWith(MockitoExtension.class)
//class ApplyStratTest {
//
//    @Mock
//    private FetchCrypto fetchCrypto;
//
//    @InjectMocks
//    private ApplyStrat applyStrat;
//
//    @BeforeEach
//    void setup() {
//        // Inject your @Value field manually in tests
//        ReflectionTestUtils.setField(applyStrat, "buyPercentDiff", 0.5);
//    }
//
//    @Test
//    void testShouldBuy_whenPriceRisesEnough() {
//        // Baseline at :00/:15/:30/:45
//        when(fetchCrypto.getBitcoinPrice())
//                .thenReturn(67000.0)   // first call → quarter job
//                .thenReturn(67400.0);  // second call → offset job (+0.6%, above 0.5% threshold)
//
//        applyStrat.runOnQuarter(); // sets offsetPrice = 67000
//        applyStrat.runOnOffset();  // compares 67400 vs 67000 → buy yes
//    }
//
//    @Test
//    void testShouldNotBuy_whenPriceFlatlines() {
//        when(fetchCrypto.getBitcoinPrice())
//                .thenReturn(67000.0)
//                .thenReturn(67050.0);  // +0.07%, below threshold
//
//        applyStrat.runOnQuarter();
//        applyStrat.runOnOffset();  // should print "No room to flex"
//    }
//
//    @Test
//    void testShouldNotBuy_whenPriceDrops() {
//        when(fetchCrypto.getBitcoinPrice())
//                .thenReturn(67000.0)
//                .thenReturn(66500.0);  // -0.75%, negative diff
//
//        applyStrat.runOnQuarter();
//        applyStrat.runOnOffset();  // percentDiff is negative → buy no
//    }
//    @Test
//    void testWithRealHistoricalData() throws Exception {
//        ObjectMapper mapper = new ObjectMapper();
//        File file = new ClassPathResource("btc_1day.json").getFile();
//        JsonNode prices = mapper.readTree(file).get("prices");
//
//        // Simulate a quarter/offset pair using real consecutive prices
//        double quarterPrice = prices.get(0).get(1).asDouble();
//        double offsetPrice  = prices.get(1).get(1).asDouble(); // next interval
//
//        when(fetchCrypto.getBitcoinPrice())
//                .thenReturn(quarterPrice)
//                .thenReturn(offsetPrice);
//
//        applyStrat.runOnQuarter();
//        applyStrat.runOnOffset();
//    }
//}