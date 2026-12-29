# API Gateway

**Port:** 8090 (Nginx sits in front on port 80)

Spring Cloud Gateway — the single entry point for all client traffic. Handles JWT authentication, request tracing, rate limiting, and circuit breaking before forwarding requests to downstream services.

---

## Responsibilities

- **Routing** — path-based routing to each microservice
- **JWT Authentication** — validates tokens once; sets `X-User-Id`, `X-User-Role` headers for downstream services
- **Request tracing** — generates `X-Trace-Id` and propagates it on every request
- **Rate limiting** — sliding window counter per client IP stored in Redis (configurable requests/second)
- **Circuit breaking** — Resilience4j circuit breaker per upstream service

---

## Internal Architecture

```
Incoming request
  → TraceIdFilter          (inject/propagate X-Trace-Id)
  → SlidingWindowRateLimiter (Redis key: "rl:{ip}")
  → AuthFilter             (skip public paths; validate JWT from header/Redis)
  → Spring Cloud Gateway routing
  → downstream service
```

### Authentication flow

1. `AuthFilter` checks whether the path is in the public whitelist (e.g. `/api/auth/login`).
   It reads the path as the router does (`RoutedPath`: each segment decoded, `;` parameters
   dropped). On the raw path, `/api/%61dmin/...` or `/api/admin;x/...` would skip the role
   check and still reach the admin endpoint. The rate limiter and circuit breaker use the
   same path; logs keep the raw one, because a decoded path can forge a log line.
2. For protected paths, the JWT is taken from the `Authorization: Bearer <token>` header, else
   from the `access_token` cookie. A write carried by the cookie must come from a trusted
   `Origin`, otherwise it gets `403`.
3. The signature is verified (HMAC-SHA256) using the shared `JWT_SECRET`.
4. The filter checks a Redis revocation set — if the token's `jti` is revoked, the request is rejected with `401`.
5. On success, `X-User-Id` and `X-User-Role` are forwarded downstream. The raw JWT is stripped.

### Rate limiting

Redis sliding window per client IP (`rl:{ip}`). Not per user: the limiter runs before
authentication, and the `X-User-Id` it could read there is whatever the client sent. Requests exceeding the window return `429 Too Many Requests`. Window size and limit are configurable via `application.yml`.

---

## Routes

| Path prefix | Downstream service | Auth required |
|-------------|-------------------|---------------|
| `/api/auth/**` | auth-service:8081 | No |
| `/api/tickets/**` | ticket-service:8082 | Yes |
| `/api/orders/**` | order-service:8083 | Yes |
| `/api/pricing/**` | pricing-service:8085 | Yes |
| `/api/reservations/**` | reservation-service:8086 | Yes |
| `/api/payments/**` | payment-service:8087 | Yes |
| `/api/secondary/**` | secondary-market-service:8088 | Yes |

Internal endpoints (`/internal/**`) are never exposed by the gateway.

---

## Normal Flow

1. Client sends `POST /api/orders` with `Authorization: Bearer <jwt>`
2. TraceIdFilter injects `X-Trace-Id` (UUID)
3. RateLimitFilter checks the sliding window — allow or `429`
4. AuthFilter validates JWT; injects `X-User-Id: <userId>` header
5. Gateway forwards to `order-service:8083/api/orders`
6. Response returned to client

---

## Failure Flows

| Scenario | Behaviour |
|----------|-----------|
| Invalid / expired JWT | `401 Unauthorized` |
| Revoked token (in Redis) | `401 Unauthorized` |
| Rate limit exceeded | `429 Too Many Requests` |
| Downstream service down | Circuit breaker opens → `503 Service Unavailable` |
| Downstream timeout | `504 Gateway Timeout` |

---

## Configuration

```yaml
gateway:
  jwt-secret: ${JWT_SECRET}
  rate-limit:
    capacity: 20        # max burst
    refill-per-second: 5
  public-paths:
    - /api/auth/**
```

Spring Cloud Gateway's own settings (Gateway 4.3, Spring Cloud 2025.0) sit
under `spring.cloud.gateway.server.webflux` — the old `spring.cloud.gateway.*`
names are deprecated:

```yaml
spring.cloud.gateway.server.webflux:
  httpclient:
    connect-timeout: 5000
    response-timeout: 30s
  trusted-proxies: ${GATEWAY_TRUSTED_PROXIES:<private and loopback addresses>}
  globalcors:
    corsConfigurations:
      "[/**]":
        allowedOriginPatterns: ${GATEWAY_CORS_ALLOWED_ORIGINS:http://localhost:[*],http://127.0.0.1:[*]}
```

| Variable | Default | Purpose |
| --- | --- | --- |
| `GATEWAY_TRUSTED_PROXIES` | private + loopback addresses (regex) | Callers whose `X-Forwarded-*` headers are kept. Since Gateway 4.3 the headers are stripped from any other caller before the request goes downstream, and every `X-Forwarded-For` value must match the regex too, so a public client address is dropped and only nginx's remains |
| `GATEWAY_CORS_ALLOWED_ORIGINS` | `http://localhost:[*],http://127.0.0.1:[*]` | Other origins allowed to read credentialed responses; `AuthFilter` uses the same list for its Origin check on cookie requests |

**Client IP.** Because of that filtering, `X-Forwarded-For` does not carry a public
client address past the gateway. nginx also sets `X-Real-IP` to its TCP peer on every
`/api` location (overwriting any value the client sent), and the gateway passes that
header unchanged. `RateLimitFilter` and auth-service (the IP stored with each login and
refresh) read `X-Real-IP` first, then the first `X-Forwarded-For` entry, then the socket
address — `common-lib` `ClientIp`. `ClientIpForwardingTest` pins the gateway behaviour.

---

## Dependencies

- **Redis** — rate limit counters, token revocation set
- **All downstream services** — routes requests to each
