package com.config;

import com.controller.BtcPriceSocketHandler;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;

@Configuration
@EnableWebSocket
@RequiredArgsConstructor
public class WebSocketConfig implements WebSocketConfigurer {
    private final BtcPriceSocketHandler btcPriceSocketHandler;

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        // Default same-origin check stays on: a web page open in your browser can't connect
        // to localhost and push fake prices. Non-browser clients like the Python scraper pass.
        registry.addHandler(btcPriceSocketHandler, "/ws/btc-price");
    }
}
