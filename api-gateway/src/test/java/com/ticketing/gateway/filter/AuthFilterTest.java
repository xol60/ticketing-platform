package com.ticketing.gateway.filter;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ticketing.gateway.cache.TokenCacheService;
import com.ticketing.gateway.config.GatewayProperties;
import com.ticketing.gateway.security.TokenIdentity;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.cloud.gateway.config.GlobalCorsProperties;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.http.HttpCookie;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.cors.CorsConfiguration;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class AuthFilterTest {

    private static final String ACCESS = "access_token";

    private final TokenCacheService tokenCache = mock(TokenCacheService.class);
    private final AtomicReference<ServerHttpRequest> forwarded = new AtomicReference<>();
    private final GatewayFilterChain chain = exchange -> {
        forwarded.set(exchange.getRequest());
        return Mono.empty();
    };
    private AuthFilter filter;

    @BeforeEach
    void setUp() {
        GlobalCorsProperties cors = new GlobalCorsProperties();
        CorsConfiguration config = new CorsConfiguration();
        config.setAllowedOriginPatterns(List.of("http://localhost:[*]"));
        cors.getCorsConfigurations().put("/**", config);

        filter = new AuthFilter(tokenCache, new GatewayProperties(), new ObjectMapper(), cors);

        when(tokenCache.resolve(anyString())).thenReturn(Mono.empty());
        when(tokenCache.resolve("good-token")).thenReturn(Mono.just(
                new TokenIdentity("user-1", "USER", null, Instant.now().plusSeconds(600), 0L)));
        when(tokenCache.resolve("admin-token")).thenReturn(Mono.just(
                new TokenIdentity("boss", "ADMIN", null, Instant.now().plusSeconds(600), 0L)));
    }

    /** Sends the path exactly as written: get(String) would encode its % signs. */
    private MockServerWebExchange run(HttpMethod method, String rawPath, String token) {
        return run(MockServerHttpRequest.method(method, URI.create(rawPath))
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .build());
    }

    private MockServerWebExchange run(MockServerHttpRequest request) {
        MockServerWebExchange exchange = MockServerWebExchange.from(request);
        filter.filter(exchange, chain).block();
        return exchange;
    }

    private static String forwardedCookies(ServerHttpRequest request) {
        List<String> values = request.getHeaders().get(HttpHeaders.COOKIE);
        return values == null ? "" : String.join("; ", values);
    }

    @Test
    void cookieAuthenticatesAndTheJwtIsNotForwarded() {
        run(MockServerHttpRequest.get("/api/orders/1")
                .cookie(new HttpCookie(ACCESS, "good-token"), new HttpCookie("theme", "dark"))
                .build());

        assertThat(forwarded.get()).isNotNull();
        assertThat(forwarded.get().getHeaders().getFirst("X-User-Id")).isEqualTo("user-1");
        assertThat(forwardedCookies(forwarded.get()))
                .contains("theme=dark")
                .doesNotContain("good-token");
        assertThat(forwarded.get().getHeaders().containsKey(HttpHeaders.AUTHORIZATION)).isFalse();
    }

    @Test
    void headerIsUsedWhenPresent() {
        run(MockServerHttpRequest.get("/api/orders/1")
                .header(HttpHeaders.AUTHORIZATION, "Bearer good-token")
                .cookie(new HttpCookie(ACCESS, "stale-token"))
                .build());

        assertThat(forwarded.get()).isNotNull();
        verify(tokenCache).resolve("good-token");
        verify(tokenCache, never()).resolve("stale-token");
    }

    @Test
    void malformedHeaderDoesNotFallBackToTheCookie() {
        MockServerWebExchange exchange = run(MockServerHttpRequest.get("/api/orders/1")
                .header(HttpHeaders.AUTHORIZATION, "Basic abc")
                .cookie(new HttpCookie(ACCESS, "good-token"))
                .build());

        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(forwarded.get()).isNull();
    }

    @Test
    void noCredentialIs401() {
        MockServerWebExchange exchange = run(MockServerHttpRequest.get("/api/orders/1").build());

        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void cookieWriteWithoutOriginIsRefused() {
        MockServerWebExchange exchange = run(MockServerHttpRequest.post("/api/orders")
                .cookie(new HttpCookie(ACCESS, "good-token"))
                .build());

        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(forwarded.get()).isNull();
        verify(tokenCache, never()).resolve(anyString());
    }

    @Test
    void cookieWriteFromAForeignSiteIsRefused() {
        MockServerWebExchange exchange = run(MockServerHttpRequest.post("/api/orders")
                .header(HttpHeaders.HOST, "tickets.example.com")
                .header(HttpHeaders.ORIGIN, "https://evil.example")
                .cookie(new HttpCookie(ACCESS, "good-token"))
                .build());

        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(forwarded.get()).isNull();
    }

    @Test
    void cookieWriteFromTheSameHostPasses() {
        run(MockServerHttpRequest.post("/api/orders")
                .header(HttpHeaders.HOST, "tickets.example.com")
                .header(HttpHeaders.ORIGIN, "https://tickets.example.com")
                .cookie(new HttpCookie(ACCESS, "good-token"))
                .build());

        assertThat(forwarded.get()).isNotNull();
    }

    @Test
    void cookieWriteFromACorsTrustedOriginPasses() {
        run(MockServerHttpRequest.post("/api/orders")
                .header(HttpHeaders.HOST, "gateway.internal")
                .header(HttpHeaders.ORIGIN, "http://localhost:3000")
                .cookie(new HttpCookie(ACCESS, "good-token"))
                .build());

        assertThat(forwarded.get()).isNotNull();
    }

    @Test
    void headerWriteNeedsNoOrigin() {
        run(MockServerHttpRequest.post("/api/orders")
                .header(HttpHeaders.AUTHORIZATION, "Bearer good-token")
                .build());

        assertThat(forwarded.get()).isNotNull();
    }

    /** overture-mcp reads these without a login. */
    @Test
    void anyoneCanReadTheEventLabels() {
        run(MockServerHttpRequest.get("/api/agent/search/labels").build());
        assertThat(forwarded.get()).isNotNull();
    }

    @Test
    void publicPathStillDropsTheAccessCookie() {
        run(MockServerHttpRequest.post("/api/auth/refresh")
                .cookie(new HttpCookie(ACCESS, "good-token"), new HttpCookie("refresh_token", "raw"))
                .build());

        assertThat(forwardedCookies(forwarded.get()))
                .contains("refresh_token=raw")
                .doesNotContain(ACCESS);
        verify(tokenCache, never()).resolve(anyString());
    }

    /** The router decodes each segment and ignores ";...", so all of these reach an admin page. */
    @ParameterizedTest
    @ValueSource(strings = {
            "/api/admin/orders", "/api/%61dmin/orders", "/%61pi/admin/orders",
            "/api/admin;x/orders", "/api;x/%61dmin;y=1/orders"})
    void adminPagesNeedTheAdminRoleHoweverThePathIsWritten(String rawPath) {
        MockServerWebExchange refused = run(HttpMethod.GET, rawPath, "good-token");
        assertThat(refused.getResponse().getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(forwarded.get()).isNull();

        run(HttpMethod.GET, rawPath, "admin-token");
        assertThat(forwarded.get()).isNotNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"/api/tickets/events", "/api/%74ickets/events", "/api/pricing;x/rules"})
    void aBuyerCannotChangeEventsOrPricesHoweverThePathIsWritten(String rawPath) {
        MockServerWebExchange refused = run(HttpMethod.POST, rawPath, "good-token");
        assertThat(refused.getResponse().getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(forwarded.get()).isNull();
    }

    /** Otherwise the token would stay usable in the gateway's cache after the logout. */
    @ParameterizedTest
    @ValueSource(strings = {"/api/auth/logout", "/api/auth/logou%74"})
    void logoutForgetsTheTokenHoweverThePathIsWritten(String rawPath) {
        when(tokenCache.revoke("good-token")).thenReturn(Mono.empty());

        run(HttpMethod.POST, rawPath, "good-token");

        verify(tokenCache).revoke("good-token");
    }

    @Test
    void theServiceGetsThePathAsTheCallerWroteIt() {
        run(HttpMethod.GET, "/api/orders/a%20b", "good-token");
        assertThat(forwarded.get().getPath().value()).isEqualTo("/api/orders/a%20b");
    }
}
