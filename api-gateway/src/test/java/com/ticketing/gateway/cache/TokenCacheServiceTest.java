package com.ticketing.gateway.cache;

import com.ticketing.gateway.security.JwtService;
import com.ticketing.gateway.security.RevocationStore;
import com.ticketing.gateway.security.TokenIdentity;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class TokenCacheServiceTest {

    private static final String KEY = "token:abc";

    private final L1TokenCache    l1          = mock(L1TokenCache.class);
    private final L2TokenCache    l2          = mock(L2TokenCache.class);
    private final JwtService      jwt         = mock(JwtService.class);
    private final TokenGenCache   generations = mock(TokenGenCache.class);
    private final RevocationStore revocations = mock(RevocationStore.class);

    private final TokenCacheService service =
            new TokenCacheService(l1, l2, jwt, generations, revocations);

    private final TokenIdentity identity =
            new TokenIdentity("u1", "USER", "default", Instant.now().plusSeconds(600), 0L);

    @BeforeEach
    void setUp() {
        when(jwt.cacheKey("raw")).thenReturn(KEY);
        when(l1.get(KEY)).thenReturn(Optional.empty());
        when(generations.getGeneration("u1")).thenReturn(Mono.just(0L));
    }

    /**
     * Logout could not evict the L2 entry because the cache Redis was down at the
     * time. The entry is still there, the signature is still valid — only the
     * mark in the security Redis says no, and that must be enough.
     */
    @Test
    void revokedTokenIsRejectedEvenWhenTheCacheStillHoldsIt() {
        when(l2.get(KEY)).thenReturn(Mono.just(identity));
        when(revocations.isRevoked(KEY)).thenReturn(Mono.just(true));
        when(jwt.validate("raw")).thenReturn(Optional.of(identity));

        assertThat(service.resolve("raw").block()).isNull();
        verify(l1, never()).put(any(), any());
    }

    @Test
    void l2HitIsServedWithoutRevalidatingTheJwt() {
        when(l2.get(KEY)).thenReturn(Mono.just(identity));
        when(revocations.isRevoked(KEY)).thenReturn(Mono.just(false));

        assertThat(service.resolve("raw").block()).isSameAs(identity);
        verify(l1).put(KEY, identity);
        verify(jwt, never()).validate(any());
    }

    /** L2TokenCache turns a cache outage into an empty result; the cold path takes over. */
    @Test
    void cacheMissFallsThroughToFullValidation() {
        when(l2.get(KEY)).thenReturn(Mono.empty());
        when(jwt.validate("raw")).thenReturn(Optional.of(identity));
        when(revocations.isRevoked(KEY)).thenReturn(Mono.just(false));
        when(l2.put(KEY, identity)).thenReturn(Mono.just(false));

        assertThat(service.resolve("raw").block()).isSameAs(identity);
    }
}
