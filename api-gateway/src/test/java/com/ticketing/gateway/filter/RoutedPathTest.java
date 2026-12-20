package com.ticketing.gateway.filter;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ticketing.gateway.circuitbreaker.CircuitBreakerManager;
import com.ticketing.gateway.config.GatewayProperties;
import com.ticketing.gateway.ratelimit.SlidingWindowRateLimiter;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import reactor.core.publisher.Mono;

import java.net.URI;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The filters that choose by path must see the path the router sees (see AuthFilterTest too). */
class RoutedPathTest {

    private final MockServerWebExchange encodedLogin = MockServerWebExchange.from(
            MockServerHttpRequest.method(HttpMethod.POST, URI.create("/api/%61uth;x/logi%6e")));

    /** Otherwise an encoded login would get the general limit, not the tight one of /api/auth. */
    @Test
    void theRateLimitIsTheOneOfTheRealPath() {
        GatewayProperties properties = new GatewayProperties();
        properties.getRateLimit().setEnabled(true);
        SlidingWindowRateLimiter limiter = mock(SlidingWindowRateLimiter.class);
        when(limiter.isAllowed(any(), anyString())).thenReturn(Mono.just(true));

        new RateLimitFilter(limiter, new ObjectMapper(), properties)
                .filter(encodedLogin, exchange -> Mono.empty()).block();

        verify(limiter).isAllowed(any(), eq("/api/auth/login"));
    }

    @Test
    void theCircuitBreakerIsTheOneOfTheRealService() {
        CircuitBreakerManager breakers = mock(CircuitBreakerManager.class);
        when(breakers.getForPath(anyString())).thenReturn(CircuitBreaker.ofDefaults("test"));

        new CircuitBreakerFilter(breakers, new ObjectMapper())
                .filter(encodedLogin, exchange -> Mono.empty()).block();

        verify(breakers).getForPath("/api/auth/login");
    }
}
