package com.ticketing.gateway.filter;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ticketing.gateway.config.GatewayProperties;
import com.ticketing.gateway.ratelimit.SlidingWindowRateLimiter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import reactor.core.publisher.Mono;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RateLimitFilterTest {

    private static final int LIMIT = 5;

    private final Map<String, Integer> buckets = new HashMap<>();
    private RateLimitFilter filter;

    @BeforeEach
    void setUp() {
        SlidingWindowRateLimiter limiter = mock(SlidingWindowRateLimiter.class);
        when(limiter.isAllowed(anyString(), anyString())).thenAnswer(call ->
                Mono.just(buckets.merge(call.getArgument(0), 1, Integer::sum) <= LIMIT));
        filter = new RateLimitFilter(limiter, new ObjectMapper(), new GatewayProperties());
    }

    /** The filter runs before authentication, so this header is only what the client claims. */
    @Test
    void aMadeUpUserIdDoesNotBuyAFreshBucket() {
        for (int i = 1; i <= LIMIT; i++) {
            assertThat(login("203.0.113.7", "made-up-" + i)).as("request %d", i).isNull();
        }

        assertThat(login("203.0.113.7", "made-up-6")).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(login("198.51.100.9", null)).as("another client").isNull();
    }

    private HttpStatusCode login(String ip, String userId) {
        MockServerHttpRequest.BaseBuilder<?> request = MockServerHttpRequest.post("/api/auth/login")
                .header("X-Real-IP", ip);
        if (userId != null) request.header("X-User-Id", userId);
        MockServerWebExchange exchange = MockServerWebExchange.from(request);
        filter.filter(exchange, passed -> Mono.empty()).block();
        return exchange.getResponse().getStatusCode();
    }
}
