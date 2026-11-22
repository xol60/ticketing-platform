package com.ticketing.gateway.security;

import com.ticketing.gateway.config.SecurityRedis;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.time.Duration;

/**
 * Per-token revocation marks, {@code revoked:token:{sha256}}, in the security Redis.
 * auth-service writes the same key format on logout.
 *
 * <p>Lives apart from the token cache on purpose: the cache may lose entries and
 * nothing breaks, but a lost mark lets a logged-out token back in.
 */
@Slf4j
@Component
public class RevocationStore {

    private static final String PREFIX = "revoked:";

    private final ReactiveStringRedisTemplate redis;

    public RevocationStore(SecurityRedis securityRedis) {
        this.redis = securityRedis.template();
    }

    /** @param tokenKey {@link JwtService#cacheKey} of the token, i.e. {@code token:{sha256}} */
    public Mono<Boolean> revoke(String tokenKey, long ttlSeconds) {
        return redis.opsForValue()
                .set(PREFIX + tokenKey, "1", Duration.ofSeconds(ttlSeconds))
                .doOnNext(ok -> log.info("Token revoked, key={}", tokenKey));
    }

    public Mono<Boolean> isRevoked(String tokenKey) {
        return redis.hasKey(PREFIX + tokenKey);
    }
}
