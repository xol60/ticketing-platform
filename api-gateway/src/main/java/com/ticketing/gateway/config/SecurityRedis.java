package com.ticketing.gateway.config;

import org.springframework.beans.factory.DisposableBean;
import org.springframework.data.redis.connection.ReactiveRedisConnectionFactory;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;

import java.time.Duration;

/**
 * The Redis instance that holds security state: {@code token_gen:{userId}} and
 * {@code revoked:*}. It runs with {@code maxmemory-policy noeviction}
 * (docker/redis/redis-security.conf), unlike the main Redis, which is a cache and
 * may drop any key under memory pressure — and a dropped {@code token_gen} brings
 * a killed access token back to life.
 *
 * <p>Deliberately <em>not</em> exposed as a {@code RedisConnectionFactory} bean:
 * <ul>
 *   <li>Spring Boot builds the main Redis factory only while no such bean exists
 *       ({@code @ConditionalOnMissingBean}). A second factory bean would switch
 *       that off, and every {@code spring.data.redis.*} setting — timeout, pool —
 *       would have to be copied by hand.</li>
 *   <li>With two factory beans, a class whose {@code @Qualifier} went missing
 *       (Lombok's {@code @RequiredArgsConstructor} drops it) would silently get
 *       the {@code @Primary} one — the cache — with nothing failing.</li>
 * </ul>
 * Asking for this type is the only way to reach the security instance, so the
 * choice is visible in each constructor and cannot fall back to the cache.
 */
public final class SecurityRedis implements DisposableBean {

    private final LettuceConnectionFactory    factory;
    private final ReactiveStringRedisTemplate template;

    public SecurityRedis(String host, int port, Duration commandTimeout) {
        this.factory = new LettuceConnectionFactory(
                new RedisStandaloneConfiguration(host, port),
                LettuceClientConfiguration.builder().commandTimeout(commandTimeout).build());
        // Not a bean, so the container won't start it: do it here. Starting creates
        // the client only — the first command opens the connection, so the gateway
        // still boots while this Redis is down.
        this.factory.afterPropertiesSet();
        this.template = new ReactiveStringRedisTemplate(factory);
    }

    public ReactiveStringRedisTemplate template() {
        return template;
    }

    /** For the health check only — everything else goes through {@link #template()}. */
    ReactiveRedisConnectionFactory connectionFactory() {
        return factory;
    }

    @Override
    public void destroy() {
        factory.destroy();
    }
}
