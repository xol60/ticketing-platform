package com.ticketing.auth.security;

import com.ticketing.auth.config.SecurityRedis;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * Per-user token generation counter, {@code token_gen:{userId}}, in the security Redis.
 *
 * <p>Every access token carries the value current when it was issued (claim
 * {@code gen}); the gateway rejects a token whose {@code gen} differs from the
 * counter. {@link #increment} therefore kills every access token the user holds,
 * including ones the server never saw.
 *
 * <p>A missing key reads as 0: no security event has ever fired for this user.
 */
@Component
public class TokenGenerationStore {

    private static final String PREFIX = "token_gen:";

    private final StringRedisTemplate redis;

    public TokenGenerationStore(SecurityRedis securityRedis) {
        this.redis = securityRedis.template();
    }

    /** The generation to embed in a token issued now. */
    public long current(String userId) {
        String value = redis.opsForValue().get(PREFIX + userId);
        return value != null ? Long.parseLong(value) : 0L;
    }

    /** Invalidates every access token issued to the user so far. */
    public void increment(String userId) {
        redis.opsForValue().increment(PREFIX + userId);
    }
}
