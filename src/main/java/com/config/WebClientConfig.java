package com.config;

import com.util.KalshiSigner;
import io.netty.channel.ChannelOption;
import io.netty.handler.timeout.ReadTimeoutHandler;
import io.netty.handler.timeout.WriteTimeoutHandler;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.web.reactive.function.client.ClientRequest;
import org.springframework.web.reactive.function.client.ExchangeFilterFunction;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.HttpClient;
import reactor.netty.resources.ConnectionProvider;

import java.time.Duration;

@Slf4j
@Configuration
public class WebClientConfig {

    @Value("${api.coinMarketCapUrl}")
    private String coinMarketCapUrl;
    @Value("${api.coinMarketCapUrlKey}")
    private String cmcApiKey;

    @Value("${api.coinBaseUrl}")
    private String coinBaseUrl;

    @Value("${api.krakenUrl}")
    private String krakenUrl;

    @Value("${api.bitStampUrl}")
    private String bitStampUrl;

//    @Value("${betting.baseurl}")
//    private String baseUrl;

    @Value("${betting.demoBaseUrl}")
    private String demoBaseUrl;

//    @Value("${betting.accessKey}")
//    private String apiKeyId;

    @Value("${betting.demoAccessKey}")
    private String demoAccessKey;


    private final KalshiSigner kalshiSigner;

    public WebClientConfig(KalshiSigner kalshiSigner) {
        this.kalshiSigner = kalshiSigner;
    }

    @Bean("cmcWebClient")
    public WebClient cmcWebClient() {
        return WebClient.builder()
                .baseUrl(coinMarketCapUrl)
                .defaultHeader("X-CMC_PRO_API_KEY", cmcApiKey)
                .build();
    }
    @Bean("coinBaseWebClient")
    public WebClient coinbaseWebClient() {
        return WebClient.builder()
                .baseUrl(coinBaseUrl)
                .defaultHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                .build();
    }
    @Bean("krakenWebClient")
    public WebClient krakenWebClient() {
        return WebClient.builder()
                .baseUrl(krakenUrl)
                .defaultHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                .build();
    }
    @Bean("bitStampWebClient")
    public WebClient bitstampWebClient() {
        return WebClient.builder()
                .baseUrl(bitStampUrl)
                .defaultHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                .build();
    }

    @Bean("kalshiWebClient")
    public WebClient kalshiWebClient() {
        ConnectionProvider provider = ConnectionProvider.builder("kalshi-pool")
                .maxConnections(50)
                .maxIdleTime(Duration.ofSeconds(20))
                .maxLifeTime(Duration.ofSeconds(60))
                .pendingAcquireTimeout(Duration.ofSeconds(10))
                .build();

        HttpClient httpClient = HttpClient.create(provider)
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 5000)
                .responseTimeout(Duration.ofSeconds(5))
                .doOnConnected(conn ->
                        conn.addHandlerLast(new ReadTimeoutHandler(5))
                                .addHandlerLast(new WriteTimeoutHandler(5))
                );

        return WebClient.builder()
                .baseUrl(demoBaseUrl)
                .clientConnector(new ReactorClientHttpConnector(httpClient))
                .defaultHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                .filter(kalshiSigningFilter())
                .codecs(config -> config.defaultCodecs()
                        .maxInMemorySize(1024 * 1024))
                .build();
    }

    private ExchangeFilterFunction kalshiSigningFilter() {
        return ExchangeFilterFunction.ofRequestProcessor(request -> {
            try {
                String method = request.method().name();
                String path   = request.url().getPath();

                var auth = kalshiSigner.generateAuthHeader(demoAccessKey, method, path);
//                log.info("Signature : " + auth.getSignature());
                log.info("Timestamp : " + auth.getTimestamp());

                ClientRequest signed = ClientRequest.from(request)
                    .header("KALSHI-ACCESS-KEY",       auth.getAccessKey())
                    .header("KALSHI-ACCESS-SIGNATURE", auth.getSignature())
                    .header("KALSHI-ACCESS-TIMESTAMP", auth.getTimestamp())
                    .build();

                return Mono.just(signed);

            } catch (Exception e) {
                return Mono.error(new RuntimeException("Failed to sign Kalshi request", e));
            }
        });
}
}