package com.service;

import com.model.kalshi.*;
import com.util.KalshiSigner;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

@Service
public class KalshiService {
    private final RestTemplate restTemplate = new RestTemplate();

    private final KalshiSigner kalshiSigner;

    @Value("${betting.baseurl}")
    private String bettingBaseUrl;

    @Value("${betting.getEvent}")
    private String bettingGetEvent;

    @Value("${betting.createOrder}")
    private String createOrderPath;

    @Value("${betting.accessKey}")
    private String apiKeyId;

    public KalshiService(KalshiSigner kalshiSigner) {
        this.kalshiSigner = kalshiSigner;
    }

    private HttpHeaders buildAuthHeaders(String method, String path) throws Exception {
        KalshiAuthHeader auth = kalshiSigner.generateAuthHeader(apiKeyId, method, path);

        HttpHeaders headers = new HttpHeaders();
        headers.set("KALSHI-ACCESS-KEY",       auth.getKALSHI_ACCESS_KEY());
        headers.set("KALSHI-ACCESS-SIGNATURE", auth.getKALSHI_ACCESS_SIGNATURE());
        headers.set("KALSHI-ACCESS-TIMESTAMP", auth.getKALSHI_ACCESS_TIMESTAMP());
        headers.setContentType(MediaType.APPLICATION_JSON);
        return headers;
    }
    public GetEventResponse getBTCEvent(String eventTicker) {
        String url =
                bettingBaseUrl + bettingGetEvent+ eventTicker;

        ResponseEntity<GetEventResponse> response =
                restTemplate.exchange(
                        url,
                        HttpMethod.GET,
                        new HttpEntity<>(new HttpHeaders()),
                        GetEventResponse.class
                );

        GetEventResponse body = response.getBody();

        if (body == null ||
                body.getEvent() == null) {

            return null;
        }

        return new GetEventResponse();
    }

    public String fifteenMinBetFormat(
            LocalDateTime dateTime,
            double strikePrice
    ) {

        DateTimeFormatter formatter =
                DateTimeFormatter.ofPattern("ddMMMyy'H'HH")
                        .withLocale(Locale.ENGLISH);

        String formattedDate =
                dateTime.format(formatter).toUpperCase();

        return String.format(
                "KXBTCD-%s-T%.0f",
                formattedDate,
                strikePrice
        );
    }


    public boolean getOdds(){

        return false;
    }

    public boolean getMultiplier(){
        return false;
    }

    public Order getEventOrder(){

        return new Order();
    }


    public Order createOrder(CreateOrderRequest orderRequest) throws Exception {
        String url = bettingBaseUrl + createOrderPath;

        ResponseEntity<CreateOrderResponse> response = restTemplate.exchange(
                url,
                HttpMethod.POST,
                new HttpEntity<>(orderRequest, buildAuthHeaders("POST", createOrderPath)),
                CreateOrderResponse.class
        );

        CreateOrderResponse body = response.getBody();
        if (body == null || body.getOrder() == null) return null;
        return body.getOrder();
    }
}
