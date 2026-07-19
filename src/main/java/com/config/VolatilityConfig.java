package com.config;

import com.service.VolatilityEstimator;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

@Configuration
public class VolatilityConfig {
    @Bean
    @Profile("one-hour")
    public VolatilityEstimator hourlyVolatilityEstimator(
            @Value("${strat.hourly.volWindowSeconds}") int windowSeconds,
            @Value("${strat.hourly.volMinTicks}") int minTicks) {
        return new VolatilityEstimator(windowSeconds, minTicks);
    }
}