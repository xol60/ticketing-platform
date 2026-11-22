package com.ticketing.auth.config;

import org.springframework.beans.factory.DisposableBean;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;

/**
 * The Redis instance that holds security state: {@code token_gen:{userId}} and
 * {@code revoked:token:*}. It runs with {@code maxmemory-policy noeviction}
 * (docker/redis/redis-security.conf); the main Redis is a cache and may drop
 * any key, and a dropped {@code token_gen} brings a killed access token back.
 *
 * <p>Deliberately <em>not</em> a {@code RedisConnectionFactory} bean. With two
 * factory beans, every class injecting {@code StringRedisTemplate} by type would
 * need a {@code @Qualifier} — which Lombok's {@code @RequiredArgsConstructor}
 * drops without a word — and the one that lost it would silently land on the
 * cache. Asking for this type is the only way to reach the security instance.
 * The api-gateway has the same class for the same reason.
 */
public final class SecurityRedis implements DisposableBean {

    private final LettuceConnectionFactory factory;
    private final StringRedisTemplate      template;

    public SecurityRedis(String host, int port, Duration commandTimeout) {
        this.factory = new LettuceConnectionFactory(
                new RedisStandaloneConfiguration(host, port),
                LettuceClientConfiguration.builder().commandTimeout(commandTimeout).build());
        // Not a bean, so the container won't start it: do it here. Starting creates
        // the client only — the first command opens the connection.
        this.factory.afterPropertiesSet();
        this.template = new StringRedisTemplate(factory);
    }

    public StringRedisTemplate template() {
        return template;
    }

    /** For the health check only — everything else goes through {@link #template()}. */
    RedisConnectionFactory connectionFactory() {
        return factory;
    }

    @Override
    public void destroy() {
        factory.destroy();
    }
}
