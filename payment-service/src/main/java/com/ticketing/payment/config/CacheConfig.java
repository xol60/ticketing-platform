package com.ticketing.payment.config;

import com.github.benmanes.caffeine.cache.Caffeine;
import com.ticketing.common.cache.JitteredExpiry;
import org.springframework.cache.CacheManager;
import org.springframework.cache.caffeine.CaffeineCacheManager;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;

/**
 * L1 Caffeine cache configuration for payments.
 * TTL = 60 s ± 10 % per entry (JitteredExpiry), max = 500 entries.
 * NOTE: @EnableCaching lives on PaymentServiceApplication.
 */
@Configuration
public class CacheConfig {

    @Bean
    public CacheManager cacheManager() {
        var manager = new CaffeineCacheManager("payments");
        manager.setCaffeine(
                Caffeine.newBuilder()
                        .expireAfter(JitteredExpiry.of(Duration.ofSeconds(60)))
                        .maximumSize(500)
                        .recordStats()
        );
        return manager;
    }
}
