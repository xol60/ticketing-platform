package com.ticketing.auth.security;

import com.ticketing.auth.config.AuthProperties;
import com.ticketing.auth.config.SecurityRedis;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Optional;

/**
 * Remembers, for a short window, which raw refresh token a rotation produced:
 * {@code refresh_grace:{sha256 of the rotated token}} → raw successor.
 *
 * <p>Two tabs share one cookie jar. When both send the old token at once, the
 * second must get the <em>same</em> successor as the first: if it got its own,
 * whichever {@code Set-Cookie} arrived last would win, and the loser would be
 * revoked as superseded — the next refresh would then read as theft.
 *
 * <p>The raw token is stored because a cookie can only be set from the raw
 * value; the database keeps hashes only. The entry lives for seconds, in the
 * security Redis. Best effort: a failed read is treated as "no entry", which
 * falls back to minting a replacement — still correct, only less tidy.
 */
@Slf4j
@Component
public class RefreshGraceStore {

    private static final String PREFIX = "refresh_grace:";

    private final StringRedisTemplate redis;
    private final Duration            window;

    public RefreshGraceStore(SecurityRedis securityRedis, AuthProperties properties) {
        this.redis  = securityRedis.template();
        this.window = Duration.ofSeconds(properties.getToken().getReuseGraceSeconds());
    }

    public void remember(String rotatedTokenHash, String rawSuccessor) {
        try {
            redis.opsForValue().set(PREFIX + rotatedTokenHash, rawSuccessor, window);
        } catch (Exception e) {
            log.warn("Refresh grace entry not stored: {}", e.getMessage());
        }
    }

    public Optional<String> successorOf(String rotatedTokenHash) {
        try {
            return Optional.ofNullable(redis.opsForValue().get(PREFIX + rotatedTokenHash));
        } catch (Exception e) {
            log.warn("Refresh grace lookup failed, treating as absent: {}", e.getMessage());
            return Optional.empty();
        }
    }
}
