package com.ticketing.gateway.cache;

import com.ticketing.gateway.security.TokenIdentity;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.ReactiveRedisTemplate;
import org.springframework.data.redis.core.ReactiveValueOperations;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The cache Redis being down must cost a cache miss, never a failed request. */
class L2TokenCacheTest {

    private static final String KEY = "token:abc";

    @Test
    @SuppressWarnings("unchecked")
    void everyFailureReadsAsAMiss() {
        ReactiveRedisTemplate<String, TokenIdentity> template = mock(ReactiveRedisTemplate.class);
        ReactiveValueOperations<String, TokenIdentity> ops = mock(ReactiveValueOperations.class);
        var down = new RedisConnectionFailureException("cache Redis down");
        when(template.opsForValue()).thenReturn(ops);
        when(ops.get(KEY)).thenReturn(Mono.error(down));
        when(ops.set(eq(KEY), any(), any(Duration.class))).thenReturn(Mono.error(down));
        when(template.delete(KEY)).thenReturn(Mono.error(down));

        var cache = new L2TokenCache(template);
        var identity = new TokenIdentity("u1", "USER", "default", Instant.now().plusSeconds(600), 0L);

        assertThat(cache.get(KEY).block()).isNull();
        assertThat(cache.put(KEY, identity).block()).isFalse();
        assertThat(cache.invalidate(KEY).block()).isFalse();
    }
}
