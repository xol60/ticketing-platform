package com.ticketing.secondary.config;

import com.github.benmanes.caffeine.cache.Caffeine;
import com.ticketing.common.cache.JitteredExpiry;
import org.springframework.cache.CacheManager;
import org.springframework.cache.caffeine.CaffeineCacheManager;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;

@Configuration
public class CacheConfig {

    @Bean
    public CacheManager cacheManager() {
        CaffeineCacheManager manager = new CaffeineCacheManager("listings");
        manager.setCaffeine(Caffeine.newBuilder()
                .expireAfter(JitteredExpiry.of(Duration.ofSeconds(30)))
                .maximumSize(1000)
                .recordStats());
        return manager;
    }
}
