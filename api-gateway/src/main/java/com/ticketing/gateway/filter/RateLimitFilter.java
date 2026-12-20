package com.ticketing.gateway.filter;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ticketing.common.http.ClientIp;
import com.ticketing.gateway.config.GatewayProperties;
import com.ticketing.gateway.ratelimit.SlidingWindowRateLimiter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.net.InetSocketAddress;
import java.util.Map;
import java.util.Optional;

/**
 * Filter order 2 — rate limiter.
 *
 * Rate limit key = IP + ":" + userId (or just IP for unauthenticated requests).
 * Authenticated users get a higher limit via per-user bucketing.
 * Returns 429 with JSON body on breach, including the traceId.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RateLimitFilter implements GlobalFilter, Ordered {

    private final SlidingWindowRateLimiter rateLimiter;
    private final ObjectMapper     objectMapper;
    private final GatewayProperties properties;

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE + 1; // just after TraceIdFilter
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        // Master switch — when disabled, every request bypasses the limiter.
        if (!properties.getRateLimit().isEnabled()) {
            return chain.filter(exchange);
        }

        String ip      = resolveIp(exchange);
        String userId  = exchange.getRequest().getHeaders().getFirst("X-User-Id");
        String path    = exchange.getRequest().getPath().value();
        String traceId = (String) exchange.getAttributes().get(TraceIdFilter.TRACE_ID_ATTR);

        // Bucket: authenticated users get their own bucket (higher limit),
        // anonymous requests share an IP-only bucket (lower limit)
        String windowKey = (userId != null && !userId.isBlank())
                ? ip + ":" + userId
                : ip;

        return rateLimiter.isAllowed(windowKey, RoutedPath.of(exchange.getRequest()))
                .flatMap(allowed -> {
                    if (allowed) {
                        return chain.filter(exchange);
                    }
                    log.warn("Rate limit exceeded for key={} path={} trace={}",
                            windowKey, path, traceId);
                    return rejectWith429(exchange, traceId);
                });
    }

    private Mono<Void> rejectWith429(ServerWebExchange exchange, String traceId) {
        exchange.getResponse().setStatusCode(HttpStatus.TOO_MANY_REQUESTS);
        exchange.getResponse().getHeaders().setContentType(MediaType.APPLICATION_JSON);

        try {
            byte[] body = objectMapper.writeValueAsBytes(Map.of(
                    "success",   false,
                    "message",   "Rate limit exceeded — please slow down",
                    "traceId",   Optional.ofNullable(traceId).orElse(""),
                    "retryAfterSeconds", 60
            ));
            DataBuffer buffer = exchange.getResponse()
                    .bufferFactory().wrap(body);
            return exchange.getResponse().writeWith(Mono.just(buffer));
        } catch (Exception e) {
            return exchange.getResponse().setComplete();
        }
    }

    /**
     * X-Real-IP first: nginx overwrites it with the real peer, whereas the first
     * X-Forwarded-For entry is whatever the client sent, so a client could pick a
     * new address per request and never hit its limit (see ClientIp).
     */
    private String resolveIp(ServerWebExchange exchange) {
        var headers = exchange.getRequest().getHeaders();
        return ClientIp.resolve(
                headers.getFirst(ClientIp.X_REAL_IP),
                headers.getFirst(ClientIp.X_FORWARDED_FOR),
                Optional.ofNullable(exchange.getRequest().getRemoteAddress())
                        .map(InetSocketAddress::getHostString)
                        .orElse(null));
    }
}
