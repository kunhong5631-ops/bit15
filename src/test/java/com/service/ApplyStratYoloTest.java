//package com.service;
//
//import com.model.kalshi.*;
//import org.junit.jupiter.api.BeforeEach;
//import org.junit.jupiter.api.Test;
//import org.junit.jupiter.api.extension.ExtendWith;
//import org.mockito.InjectMocks;
//import org.mockito.Mock;
//import org.mockito.junit.jupiter.MockitoExtension;
//import org.springframework.test.util.ReflectionTestUtils;
//
//import java.util.List;
//
//import static org.mockito.Mockito.*;
//
//@ExtendWith(MockitoExtension.class)
//class ApplyStratYoloTest {
//
//    @Mock private FetchCrypto   fetchCrypto;
//    @Mock private KalshiService kalshiService;
//
//    @InjectMocks
//    private ApplyStrat applyStrat;
//
//    private Market mockMarket;
//
//    @BeforeEach
//    void setUp() {
//        ReflectionTestUtils.setField(applyStrat, "yoloPriceRange",   20);
//        ReflectionTestUtils.setField(applyStrat, "yoloMultiplier",   2.0);
//        ReflectionTestUtils.setField(applyStrat, "baselinePrice",    50_000.0);
//        ReflectionTestUtils.setField(applyStrat, "yoloPriceToSpend", 10);
//
//        mockMarket = new Market();
//        mockMarket.setTicker("KXBTC15M-26MAY281345");
//        mockMarket.setYes_ask_dollars("0.60");
//        mockMarket.setNo_ask_dollars("0.60");
//
//        GetEventResponse mockEventResponse = new GetEventResponse();
//        mockEventResponse.setMarkets(List.of(mockMarket));
//
//        lenient().when(kalshiService.latestBtc15MinEventTicker()).thenReturn("KXBTC15M-26MAY281345");
//        lenient().when(kalshiService.getBTCEvent("KXBTC15M-26MAY281345")).thenReturn(mockEventResponse);
//    }
//
//
//    @Test
//    void yolo_withinRange_yesHighMultiplier_buyYes() {
//        when(fetchCrypto.getBitcoinPrice()).thenReturn(50_020.0);
//        mockMarket.setYes_ask_dollars("0.98");
//        mockMarket.setNo_ask_dollars("0.02");
//
//        applyStrat.runYolo();
//
//        verify(kalshiService).createOrder(
//                argThat(req ->
//                        req.getTicker().equals("KXBTC15M-26MAY281345") &&
//                                req.getSide().equals("no") &&
//                                req.getAction().equals("buy") &&
//                                req.getCount().equals(500)
//                )
//        );
//        // no should NOT be bought
//        verify(kalshiService, never()).createOrder(
//                argThat(req -> req.getSide().equals("yes"))
//        );
//    }
//
//    @Test
//    void yolo_withinRange_noHighMultiplier_noBuy() {
//        when(fetchCrypto.getBitcoinPrice()).thenReturn(50_020.0);
//        mockMarket.setYes_ask_dollars("0.50");
//        mockMarket.setNo_ask_dollars("0.50");
//
//        applyStrat.runYolo();
//
//        verify(kalshiService, never()).createOrder(any());
//    }
//
//    @Test
//    void yolo_notWithinRange_noBuy_reguardlessOfHighMultiplier() {
//        when(fetchCrypto.getBitcoinPrice()).thenReturn(50_030.0);
//        // both below 2.0x threshold
//        mockMarket.setYes_ask_dollars("0.98");
//        mockMarket.setNo_ask_dollars("0.02");
//
//        applyStrat.runYolo();
//
//        verify(kalshiService, never()).createOrder(any());
//    }
//
//    @Test
//    void yolo_nullMarket_skipsGracefully() {
//        when(kalshiService.getBTCEvent(any())).thenReturn(null);
//
//        applyStrat.runYolo();
//
//        verify(kalshiService, never()).createOrder(any());
//        verify(fetchCrypto,   never()).getBitcoinPrice();
//    }
//
//    @Test
//    void yolo_nullBaseline_skipsGracefully() {
//        ReflectionTestUtils.setField(applyStrat, "baselinePrice", null);
//
//        applyStrat.runYolo();
//
//        verify(kalshiService, never()).createOrder(any());
//        verify(fetchCrypto,   never()).getBitcoinPrice();
//    }
//}