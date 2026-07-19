//package com.service;
//
//import com.model.kalshi.*;
//import com.model.kalshi.Order;
//import okhttp3.mockwebserver.MockResponse;
//import okhttp3.mockwebserver.MockWebServer;
//import org.junit.jupiter.api.*;
//import org.junit.jupiter.api.extension.ExtendWith;
//import org.mockito.junit.jupiter.MockitoExtension;
//import org.springframework.http.HttpHeaders;
//import org.springframework.http.MediaType;
//import org.springframework.test.util.ReflectionTestUtils;
//import org.springframework.web.reactive.function.client.WebClient;
//
//import java.io.IOException;
//import java.util.List;
//
//import static org.assertj.core.api.Assertions.*;
//
//@ExtendWith(MockitoExtension.class)
//class KalshiServiceTest {
//    private static MockWebServer mockWebServer;
//    private KalshiService kalshiService;
//
//    @BeforeAll
//    static void startServer() throws IOException {
//        mockWebServer = new MockWebServer();
//        mockWebServer.start();
//    }
//
//    @AfterAll
//    static void stopServer() throws IOException {
//        mockWebServer.shutdown();
//    }
//
//    @BeforeEach
//    void setUp() {
//        WebClient webClient = WebClient.builder()
//                .baseUrl(mockWebServer.url("/").toString())
//                .build();
//        kalshiService = new KalshiService(webClient);
//        // inject @Value fields
//        ReflectionTestUtils.setField(kalshiService, "bettingGetEvent", "/events/");
//        ReflectionTestUtils.setField(kalshiService, "createOrderPath", "/portfolio/orders");
//    }
//    // ─── getBTCEvent ──────────────────────────────────────────────────────────
/// /    @Test
/// /    void getBTCOneHourEventTicker() {
/// /        String test = kalshiService.latestBtc1HourEventTicker();
/// /        System.out.println(test);
/// /    }
//
//    @Test
//    void getBTCEvent_success_returnsEvent() {
//        mockWebServer.enqueue(new MockResponse()
//                .setResponseCode(200)
//                .setHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
//                .setBody("""
//                        {
//                          "event": {
//                            "event_ticker": "KXBTC15M-26MAY281345",
//                            "title": "BTC 15min"
//                          },
//                          "markets": [
//                            {
//                              "ticker": "KXBTC15M-26MAY281345-T50000",
//                              "yes_ask_dollars": "0.56",
//                              "no_ask_dollars":  "0.44"
//                            }
//                          ]
//                        }
//                        """));
//        GetEventResponse response = kalshiService.getBTCEvent("KXBTC15M-26MAY281345");
//        assertThat(response).isNotNull();
//        assertThat(response.getEvent().getEvent_ticker()).isEqualTo("KXBTC15M-26MAY281345");
//        assertThat(response.getMarkets()).hasSize(1);
//        assertThat(response.getMarkets().getFirst().getYes_ask_dollars()).isEqualTo("0.56");
//    }
//
//    @Test
//    void getBTCEvent_404_throwsException() {
//        mockWebServer.enqueue(new MockResponse()
//                .setResponseCode(404)
//                .setHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
//                .setBody("""
//                        { "error": "event not found" }
//                        """));
//        assertThatThrownBy(() -> kalshiService.getBTCEvent("KXBTC15M-INVALID"))
//                .isInstanceOf(RuntimeException.class)
//                .hasMessageContaining("Kalshi 4xx");
//    }
//
//    @Test
//    void getBTCEvent_500_throwsException() {
//        mockWebServer.enqueue(new MockResponse()
//                .setResponseCode(500)
//                .setHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
//                .setBody("""
//                        { "error": "internal server error" }
//                        """));
//        assertThatThrownBy(() -> kalshiService.getBTCEvent("KXBTC15M-26MAY281345"))
//                .isInstanceOf(RuntimeException.class)
//                .hasMessageContaining("Kalshi 5xx");
//    }
//    // ─── latestBtc15MinEventTicker ────────────────────────────────────────────
//
//    @Test
//    void latestBtc15MinEventTicker_returnsCorrectFormat() {
//        String ticker = kalshiService.latestBtc15MinEventTicker();
//        assertThat(ticker).startsWith("KXBTC15M-");
//        // matches KXBTC15M-26MAY281345
//        assertThat(ticker).matches("KXBTC15M-\\d{2}[A-Z]{3}\\d{2}\\d{4}");
//    }
//
//    @Test
//    void latestBtc15MinEventTicker_minuteIsAlwaysOnQuarter() {
//        String ticker = kalshiService.latestBtc15MinEventTicker();
//        // last 4 chars are HHMM — extract MM
//        String minutes = ticker.substring(ticker.length() - 2);
//        int mm = Integer.parseInt(minutes);
//        assertThat(mm).isIn(0, 15, 30, 45);
//    }
//    // ─── getLastTenBtc15MinResults ────────────────────────────────────────────
//
//    @Test
//    void getLastTenBtc15MinResults_success_returnsList() {
//        mockWebServer.enqueue(new MockResponse()
//                .setResponseCode(200)
//                .setHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
//                .setBody("""
//                        {
//                          "markets": [
//                            { "ticker": "KXBTC15M-26MAY281200-T50000", "expiration_value": "up" },
//                            { "ticker": "KXBTC15M-26MAY281215-T50000", "expiration_value": "down" }
//                          ],
//                          "cursor": ""
//                        }
//                        """));
//        List<Market> markets = kalshiService.getLastTenBtc15MinResults();
//        assertThat(markets).hasSize(2);
//        assertThat(markets.get(0).getResult()).isEqualTo("up");
//        assertThat(markets.get(1).getResult()).isEqualTo("down");
//    }
//
//    @Test
//    void getLastTenBtc15MinResults_emptyList_returnsEmpty() {
//        mockWebServer.enqueue(new MockResponse()
//                .setResponseCode(200)
//                .setHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
//                .setBody("""
//                        { "markets": [], "cursor": "" }
//                        """));
//        List<Market> markets = kalshiService.getLastTenBtc15MinResults();
//        assertThat(markets).isEmpty();
//    }
//    // ─── createOrder ──────────────────────────────────────────────────────────
//
//    @Test
//    void createOrder_success_returnsOrder() {
//        mockWebServer.enqueue(new MockResponse()
//                .setResponseCode(200)
//                .setHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
//                .setBody("""
//                        {
//                          "order": {
//                            "order_id":         "abc-123",
//                            "ticker":           "KXBTC15M-26MAY281345-T50000",
//                            "side":             "yes",
//                            "action":           "buy",
//                            "count":            5,
//                            "yes_price":        56,
//                            "status":           "filled"
//                          }
//                        }
//                        """));
//        CreateOrderRequest request = new CreateOrderRequest(
//                "KXBTC15M-26MAY281345-T50000", "yes", "buy"
//        );
//        Order order = kalshiService.createOrder(request);
//        assertThat(order).isNotNull();
//        assertThat(order.getOrderId()).isEqualTo("abc-123");
//        assertThat(order.getStatus()).isEqualTo("filled");
//    }
//
//    @Test
//    void createOrder_400_throwsException() {
//        mockWebServer.enqueue(new MockResponse()
//                .setResponseCode(400)
//                .setHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
//                .setBody("""
//                        { "error": "insufficient balance" }
//                        """));
//        CreateOrderRequest request = new CreateOrderRequest(
//                "KXBTC15M-26MAY281345-T50000", "yes", "buy"
//        );
//        assertThatThrownBy(() -> kalshiService.createOrder(request))
//                .isInstanceOf(RuntimeException.class)
//                .hasMessageContaining("Order failed 4xx");
//    }
//    // ─── getEventOrder ────────────────────────────────────────────────────────
//
//    @Test
//    void getEventOrder_success_returnsOrder() {
//        mockWebServer.enqueue(new MockResponse()
//                .setResponseCode(200)
//                .setHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
//                .setBody("""
//                        {
//                          "order": {
//                            "order_id": "abc-123",
//                            "status":   "filled",
//                            "side":     "yes"
//                          }
//                        }
//                        """));
//        Order order = kalshiService.getEventOrder("abc-123");
//        assertThat(order).isNotNull();
//        assertThat(order.getOrderId()).isEqualTo("abc-123");
//        assertThat(order.getStatus()).isEqualTo("filled");
//    }
//
//    @Test
//    void getEventOrder_notFound_throwsException() {
//        mockWebServer.enqueue(new MockResponse()
//                .setResponseCode(404)
//                .setHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
//                .setBody("""
//                        { "error": "order not found" }
//                        """));
//        assertThatThrownBy(() -> kalshiService.getEventOrder("bad-id"))
//                .isInstanceOf(RuntimeException.class);
//    }
//}