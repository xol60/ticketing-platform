package com.ticketing.gateway.filter;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ticketing.gateway.cache.TokenCacheService;
import com.ticketing.gateway.config.GatewayProperties;
import com.ticketing.gateway.security.TokenIdentity;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cloud.gateway.config.GlobalCorsProperties;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpCookie;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.net.InetSocketAddress;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * Filter order 3 — authentication.
 *
 * <p>Runs BEFORE {@link CircuitBreakerFilter} (order 4) on purpose: an auth
 * rejection (401/403) must terminate the request here, outside the circuit
 * breaker's reactive operator. If auth ran inside the CB wrapper, writing the
 * rejection response would race the operator's terminal-signal handling and
 * intermittently surface as a torn 502. Authenticating first also avoids
 * spending circuit-breaker budget on requests that never reach a downstream.
 *
 * Pipeline:
 *   0. Remove the access-token cookie from what is forwarded — on every path
 *   1. Skip if path is public (no auth required)
 *   2. Take the token from the Authorization header, else from the cookie
 *   3. Cookie-carried write from a foreign Origin → 403 (CSRF)
 *   4. Resolve via TokenCacheService (L1 → L2 → cold JWT validation)
 *   5. Reject with 401 if not resolved
 *   6. Enforce config-driven role rules (403 on mismatch)
 *   7. Strip original Authorization header
 *   8. Inject X-User-Id, X-User-Role, X-Tenant-Id, X-Trace-Id into forwarded request
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AuthFilter implements GlobalFilter, Ordered {

    private final TokenCacheService    tokenCacheService;
    private final GatewayProperties    properties;
    private final ObjectMapper         objectMapper;
    private final GlobalCorsProperties globalCors;

    /** Where the token came from. Only a cookie can be attached by another site's page. */
    private record Credential(String token, boolean fromCookie) {}

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE + 2; // before CircuitBreakerFilter (+3)
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        ServerHttpRequest original = exchange.getRequest();
        String path = RoutedPath.of(original);
        HttpMethod method = original.getMethod();

        // The raw JWT stops here, on every path, public ones included: no
        // service behind the gateway receives it, so none can log or leak it.
        ServerWebExchange forwarded = exchange.mutate()
                .request(withoutAccessCookie(original))
                .build();

        // Skip public paths entirely (all methods)
        if (isPublicPath(path)) {
            return chain.filter(forwarded);
        }
        // Skip public GET endpoints — read-only browse traffic (events list,
        // ticket list per event, search, market listings, public price rules).
        // Mutating verbs on the same prefix still go through full auth.
        if (HttpMethod.GET.equals(method) && isPublicGetPath(path)) {
            return chain.filter(forwarded);
        }

        String traceId = (String) exchange.getAttributes()
                .get(TraceIdFilter.TRACE_ID_ATTR);

        Credential credential = extractCredential(original);
        if (credential == null) {
            log.debug("No access token in header or cookie, path={}", original.getPath());
            return rejectWith401(exchange, traceId, "Missing credentials");
        }

        // CSRF. The browser attaches the cookie even to a request that another
        // site's page started; it cannot attach a header that way. So a write
        // carried by the cookie must come from a page we trust.
        if (credential.fromCookie() && isUnsafe(method) && !isTrustedOrigin(original)) {
            log.warn("Cross-site write refused: {} {} origin={}", method, original.getPath(),
                    original.getHeaders().getOrigin());
            return rejectWith403(exchange, traceId, "Cross-site request refused");
        }

        String token = credential.token();

        String methodName = method != null ? method.name() : "";

        // NB: wrap the identity in Optional + defaultIfEmpty rather than using
        // switchIfEmpty after the flatMap. A reject path returns Mono<Void> which
        // completes empty, so a trailing switchIfEmpty would ALSO fire and write a
        // second response onto the already-committed one (UnsupportedOperationException
        // "response already committed" + truncated body). Handling the empty-token
        // case inside a single flatMap guarantees exactly one response is written.
        return tokenCacheService.resolve(token)
                .map(Optional::of)
                .defaultIfEmpty(Optional.empty())
                .flatMap(maybeIdentity -> {
                    if (maybeIdentity.isEmpty()) {
                        return rejectWith401(exchange, traceId, "Invalid or expired token");
                    }
                    TokenIdentity identity = maybeIdentity.get();

                    // Config-driven role gate — first matching rule decides.
                    for (GatewayProperties.RoleRule rule : properties.getRoleRules()) {
                        if (rule.matches(path, methodName)) {
                            if (!rule.allows(identity.getRole())) {
                                log.warn("Forbidden: userId={} role={} {} {} requires={}",
                                        identity.getUserId(), identity.getRole(),
                                        methodName, original.getPath(), rule.getRoles());
                                return rejectWith403(exchange, traceId, "Insufficient role");
                            }
                            break; // first matching rule is authoritative
                        }
                    }
                    return forwardWithIdentity(forwarded, chain, identity, traceId, token);
                });
    }

    /**
     * The Authorization header if present, else the access-token cookie.
     * A present header is final, even when malformed: no fallback to the
     * cookie, so a request cannot pick its credential by sending a bad header.
     */
    private Credential extractCredential(ServerHttpRequest request) {
        String authHeader = request.getHeaders().getFirst(HttpHeaders.AUTHORIZATION);
        if (authHeader != null) {
            return authHeader.startsWith("Bearer ")
                    ? new Credential(authHeader.substring(7), false)
                    : null;
        }
        HttpCookie cookie = request.getCookies().getFirst(properties.getJwt().getCookieName());
        if (cookie == null || cookie.getValue().isBlank()) {
            return null;
        }
        return new Credential(cookie.getValue(), true);
    }

    /** The request as it will be forwarded: same Cookie header, minus the access token. */
    private ServerHttpRequest withoutAccessCookie(ServerHttpRequest request) {
        String name = properties.getJwt().getCookieName();
        if (!request.getCookies().containsKey(name)) {
            return request;
        }
        String remaining = request.getCookies().values().stream()
                .flatMap(List::stream)
                .filter(cookie -> !cookie.getName().equals(name))
                .map(cookie -> cookie.getName() + "=" + cookie.getValue())
                .collect(Collectors.joining("; "));
        return request.mutate()
                .headers(headers -> {
                    if (remaining.isEmpty()) {
                        headers.remove(HttpHeaders.COOKIE);
                    } else {
                        headers.set(HttpHeaders.COOKIE, remaining);
                    }
                })
                .build();
    }

    /** Methods that change state. GET and HEAD must not, so they need no CSRF check. */
    private static boolean isUnsafe(HttpMethod method) {
        return !(HttpMethod.GET.equals(method) || HttpMethod.HEAD.equals(method)
                || HttpMethod.OPTIONS.equals(method) || HttpMethod.TRACE.equals(method));
    }

    /**
     * Browsers send Origin on every POST, PUT, PATCH and DELETE, and a page
     * cannot forge it. Trusted: the same host this request was addressed to
     * (the UI, served by nginx on the same origin as /api), or an origin the
     * CORS policy allows. No Origin on a cookie-carried write means it did not
     * come from a page of ours.
     */
    private boolean isTrustedOrigin(ServerHttpRequest request) {
        String origin = request.getHeaders().getOrigin();
        if (origin == null) {
            return false;
        }
        String originHost;
        try {
            originHost = URI.create(origin).getHost();
        } catch (IllegalArgumentException e) {
            return false;
        }
        InetSocketAddress host = request.getHeaders().getHost();
        if (originHost != null && host != null && originHost.equalsIgnoreCase(host.getHostString())) {
            return true;
        }
        CorsConfiguration cors = globalCors.getCorsConfigurations().get("/**");
        return cors != null && cors.checkOrigin(origin) != null;
    }

    private Mono<Void> forwardWithIdentity(ServerWebExchange exchange,
                                           GatewayFilterChain chain,
                                           TokenIdentity identity,
                                           String traceId,
                                           String rawToken) {
        log.debug("Auth OK userId={} role={} trace={}",
                identity.getUserId(), identity.getRole(), traceId);

        // Build mutated request: strip JWT, inject trusted headers
        var mutatedRequest = exchange.getRequest().mutate()
                .headers(headers -> {
                    headers.remove(HttpHeaders.AUTHORIZATION);  // strip JWT
                    headers.set("X-User-Id",   identity.getUserId());
                    headers.set("X-User-Role", identity.getRole());
                    headers.set("X-Tenant-Id",
                            Optional.ofNullable(identity.getTenantId()).orElse("default"));
                    headers.set("X-Trace-Id",
                            Optional.ofNullable(traceId).orElse(""));
                })
                .build();

        Mono<Void> downstream = chain.filter(exchange.mutate().request(mutatedRequest).build());

        // On logout, regardless of whether auth-service succeeds or fails,
        // evict the token from both L1 and L2 cache immediately —
        // prevents a revoked token from remaining alive in cache for up to 30 seconds.
        if (isLogoutPath(RoutedPath.of(exchange.getRequest()))) {
            return downstream.then(tokenCacheService.revoke(rawToken))
                    .doOnSuccess(v -> log.info("Cache invalidated on logout userId={}", identity.getUserId()));
        }

        return downstream;
    }

    private boolean isLogoutPath(String path) {
        return path.startsWith("/api/auth/logout");
    }

    private Mono<Void> rejectWith401(ServerWebExchange exchange,
                                     String traceId, String reason) {
        exchange.getResponse().setStatusCode(HttpStatus.UNAUTHORIZED);
        exchange.getResponse().getHeaders().setContentType(MediaType.APPLICATION_JSON);

        try {
            byte[] body = objectMapper.writeValueAsBytes(Map.of(
                    "success", false,
                    "message", reason,
                    "traceId", Optional.ofNullable(traceId).orElse("")
            ));
            DataBuffer buffer = exchange.getResponse().bufferFactory().wrap(body);
            return exchange.getResponse().writeWith(Mono.just(buffer));
        } catch (Exception e) {
            return exchange.getResponse().setComplete();
        }
    }

    private Mono<Void> rejectWith403(ServerWebExchange exchange, String traceId, String reason) {
        exchange.getResponse().setStatusCode(HttpStatus.FORBIDDEN);
        exchange.getResponse().getHeaders().setContentType(MediaType.APPLICATION_JSON);
        try {
            byte[] body = objectMapper.writeValueAsBytes(Map.of(
                    "success", false,
                    "message", reason,
                    "traceId", Optional.ofNullable(traceId).orElse("")
            ));
            DataBuffer buffer = exchange.getResponse().bufferFactory().wrap(body);
            return exchange.getResponse().writeWith(Mono.just(buffer));
        } catch (Exception e) {
            return exchange.getResponse().setComplete();
        }
    }

    private boolean isPublicPath(String path) {
        return properties.getPublicPaths().stream()
                .anyMatch(path::startsWith);
    }

    /** True if {@code path} matches any prefix in {@code publicGetPaths} (read-only browse). */
    private boolean isPublicGetPath(String path) {
        return properties.getPublicGetPaths().stream()
                .anyMatch(path::startsWith);
    }
}
