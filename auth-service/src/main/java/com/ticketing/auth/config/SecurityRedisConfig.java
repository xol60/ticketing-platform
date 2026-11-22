package com.ticketing.auth.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.actuate.data.redis.RedisHealthIndicator;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.boot.autoconfigure.data.redis.RedisProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class SecurityRedisConfig {

    @Bean
    public SecurityRedis securityRedis(@Value("${security-redis.host}") String host,
                                       @Value("${security-redis.port}") int port,
                                       RedisProperties mainRedis) {
        return new SecurityRedis(host, port, RedisConfig.commandTimeout(mainRedis));
    }

    /** Shows up as "securityRedis" in /actuator/health, next to the main "redis". */
    @Bean
    public HealthIndicator securityRedisHealthIndicator(SecurityRedis securityRedis) {
        return new RedisHealthIndicator(securityRedis.connectionFactory());
    }
}
