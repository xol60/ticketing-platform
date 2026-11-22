package com.ticketing.auth.security;

import com.ticketing.auth.config.SecurityRedis;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * Stores revoked access token hashes in the security Redis.
 *
 * On logout the access token hash is written here with TTL = token remaining lifetime.
 * The API Gateway reads the same key from the same instance when doing token validation.
 *
 * Key format: "revoked:token:{hash}"
 */
@Slf4j
@Component
public class TokenRevocationStore {

    private static final String PREFIX = "revoked:token:";

    private final StringRedisTemplate redisTemplate;

    public TokenRevocationStore(SecurityRedis securityRedis) {
        this.redisTemplate = securityRedis.template();
    }

    public void revoke(String tokenHash, long ttlSeconds) {
        if (ttlSeconds <= 0) return;
        String key = PREFIX + tokenHash;
        redisTemplate.opsForValue().set(key, "1", Duration.ofSeconds(ttlSeconds));
        log.info("Access token revoked, hash={}", tokenHash.substring(0, 12) + "...");
    }

    public boolean isRevoked(String tokenHash) {
        return Boolean.TRUE.equals(redisTemplate.hasKey(PREFIX + tokenHash));
    }
}
