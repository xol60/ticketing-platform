package com.ticketing.gateway.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.actuate.data.redis.RedisReactiveHealthIndicator;
import org.springframework.boot.actuate.health.ReactiveHealthIndicator;
import org.springframework.boot.autoconfigure.data.redis.RedisProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;

@Configuration
public class SecurityRedisConfig {

    @Bean
    public SecurityRedis securityRedis(@Value("${security-redis.host}") String host,
                                       @Value("${security-redis.port}") int port,
                                       RedisProperties mainRedis) {
        // Same budget as the main Redis (spring.data.redis.timeout): a hung instance
        // must not hold a request for Lettuce's default 60 s.
        Duration timeout = mainRedis.getTimeout() != null ? mainRedis.getTimeout() : Duration.ofSeconds(2);
        return new SecurityRedis(host, port, timeout);
    }

    /** Shows up as "securityRedis" in /actuator/health, next to the main "redis". */
    @Bean
    public ReactiveHealthIndicator securityRedisHealthIndicator(SecurityRedis securityRedis) {
        return new RedisReactiveHealthIndicator(securityRedis.connectionFactory());
    }
}
