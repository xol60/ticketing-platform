package com.ticketing.gateway.cache;

import com.ticketing.gateway.security.TokenIdentity;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.ReactiveRedisTemplate;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.time.Duration;

/**
 * L2 cache: Redis distributed store shared across all gateway pods.
 *
 * Characteristics:
 *  - ~1 ms network hop (vs 0 ms L1)
 *  - TTL = remaining JWT lifetime, so entries auto-expire with their tokens
 *  - On hit: writes back to L1 so next request from same pod is free
 *
 * It is only a cache, kept in the main Redis, which may evict or be down. Every
 * failure here therefore reads as a miss and the request falls through to full
 * JWT validation, instead of failing it. Revocation marks are not cache and are
 * not kept here — see {@link com.ticketing.gateway.security.RevocationStore}.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class L2TokenCache {

    private final ReactiveRedisTemplate<String, TokenIdentity> tokenRedisTemplate;

    public Mono<TokenIdentity> get(String key) {
        return tokenRedisTemplate.opsForValue().get(key)
                .doOnNext(v -> log.debug("L2 cache hit for key={}", key))
                .switchIfEmpty(Mono.fromRunnable(() -> log.debug("L2 cache miss for key={}", key)))
                .cast(TokenIdentity.class)
                .onErrorResume(e -> {
                    log.warn("L2 cache read failed, treating as a miss: {}", e.toString());
                    return Mono.empty();
                });
    }

    public Mono<Boolean> put(String key, TokenIdentity identity) {
        long ttl = identity.remainingTtlSeconds();
        if (ttl <= 0) {
            return Mono.just(false);
        }
        return tokenRedisTemplate.opsForValue()
                .set(key, identity, Duration.ofSeconds(ttl))
                .doOnNext(ok -> log.debug("L2 cache stored key={} ttl={}s", key, ttl))
                .onErrorResume(e -> {
                    log.warn("L2 cache write failed, skipping: {}", e.toString());
                    return Mono.just(false);
                });
    }

    public Mono<Boolean> invalidate(String key) {
        return tokenRedisTemplate.delete(key)
                .map(count -> count > 0)
                .onErrorResume(e -> {
                    // A stale entry may survive; TokenCacheService checks revocation
                    // on every L2 hit, so a revoked token still cannot pass through it.
                    log.warn("L2 cache evict failed: {}", e.toString());
                    return Mono.just(false);
                });
    }
}
