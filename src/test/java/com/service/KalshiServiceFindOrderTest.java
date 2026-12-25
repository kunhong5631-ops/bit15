package com.service;

import com.model.kalshi.Order;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.Test;
import org.springframework.web.reactive.function.client.WebClient;

import static org.junit.jupiter.api.Assertions.*;

class KalshiServiceFindOrderTest {
    @Test
    void findsAnOrderByItsClientOrderId() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            String body = """
                    {"cursor":"","orders":[
                     {"order_id":"a","client_order_id":"other","ticker":"T-1","status":"executed","fill_count_fp":"5.00"},
                     {"order_id":"b","client_order_id":"mine","ticker":"T-1","status":"canceled","fill_count_fp":"0.50",
                      "taker_fill_cost_dollars":"0.0200","taker_fees_dollars":"0.0014","some_new_field":1}]}""";
            for (int i = 0; i < 2; i++) {
                server.enqueue(new MockResponse().setHeader("Content-Type", "application/json").setBody(body));
            }
            server.enqueue(new MockResponse().setResponseCode(500));
            KalshiService service = new KalshiService(WebClient.create(server.url("/").toString().replaceAll("/$", "")));
            Order order = service.findOrder("T-1", "mine");
            assertEquals("b", order.getOrderId());
            assertEquals("0.50", order.getFillCountFp());
            assertEquals("/trade-api/v2/portfolio/orders?ticker=T-1&limit=1000", server.takeRequest().getPath());
            assertNull(service.findOrder("T-1", "unknown"));
            assertThrows(RuntimeException.class, () -> service.findOrder("T-1", "mine")); // an error is not "no such order"
        }
    }
}
