package com.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.reactive.function.client.WebClient;

@Configuration
public class WebClientConfig {

    @Value("${api.baseurl}")
    private String cmcBaseUrl;

    @Value("${api.key}")
    private String cmcApiKey;

    @Bean("cmcWebClient")
    public WebClient cmcWebClient() {
        return WebClient.builder()
                .baseUrl(cmcBaseUrl)
                .defaultHeader("X-CMC_PRO_API_KEY", cmcApiKey)
                .build();
    }

}