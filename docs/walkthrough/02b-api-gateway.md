# B2b · api-gateway

**Vai trò:** mọi request `/api/*` từ nginx đi qua đây trước khi tới service. Nó gắn mã truy vết, giới hạn tần suất, **xác thực và phân quyền**, chặn service đang hỏng, rồi định tuyến. Sau gateway, service nội bộ **không tự kiểm tra JWT** — chúng tin các header gateway gắn vào.

19 file, 1.817 dòng, cổng `8090`. Cấu hình ở [`application.yml`](../../api-gateway/src/main/resources/application.yml).

---

## 0 · Nền — Netty và lập trình reactive

Gateway viết bằng **Spring Cloud Gateway**, chạy trên **Netty** chứ không phải Tomcat. Netty cũng là vòng lặp sự kiện như nginx: vài luồng cố định, không tạo luồng cho từng kết nối. Tên luồng hiện trong log:

```
[reactor-http-nio-6] INFO RequestLoggingFilter - method=POST path=/api/auth/register ...
```

Vì vậy mã toàn là `Mono`/`Flux` thay vì giá trị trả về trực tiếp. `Mono<X>` nghĩa là *"X sẽ có sau"* — gọi Redis không đứng chờ, mà đăng ký việc cần làm khi có kết quả rồi trả luồng về cho vòng lặp. Cùng một ràng buộc như worker nginx: **không được chặn**.

---

## 1 · Chuỗi filter

Mỗi request đi qua năm `GlobalFilter`, thứ tự do `getOrder()` quyết định — số nhỏ chạy trước:

```
HIGHEST_PRECEDENCE + 0   TraceIdFilter          gan ma truy vet
                 + 1     RateLimitFilter        dem request
                 + 2     AuthFilter             xac thuc + phan quyen
                 + 3     CircuitBreakerFilter   chan service dang hong
                 + 4     RequestLoggingFilter   ghi log
                         → RouteConfig chon service, goi xuong
```

Mỗi filter có cùng chữ ký:

```java
public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain)
```

`exchange` chứa request và response. Cho đi tiếp: `return chain.filter(exchange)`. Chặn: tự ghi response và **không gọi** `chain`.

---

## 2 · Luồng truy vết — `TraceIdFilter`

[`filter/TraceIdFilter.java`](../../api-gateway/src/main/java/com/ticketing/gateway/filter/TraceIdFilter.java)

```java
String traceId = request.getHeaders().getFirst("X-Trace-Id");
if (traceId == null || traceId.isBlank()) traceId = UUID.randomUUID().toString();

exchange.getAttributes().put("X-Trace-Id", traceId);        // filter phia sau doc
request.mutate().header("X-Trace-Id", traceId);             // service phia duoi doc
response.getHeaders().add("X-Trace-Id", traceId);           // client doc
```

Ba chỗ lưu cho ba người đọc: filter sau đọc **attribute**, service đọc **header request**, client đọc **header response**. Mỗi service phía dưới có `MdcTraceFilter` (xem [17-common-lib](17-common-lib.md)) để đưa id này vào log.

---

## 3 · Luồng giới hạn tần suất — `RateLimitFilter` → `SlidingWindowRateLimiter`

[`filter/RateLimitFilter.java`](../../api-gateway/src/main/java/com/ticketing/gateway/filter/RateLimitFilter.java)

```java
if (!properties.getRateLimit().isEnabled()) return chain.filter(exchange);   // cong tac tong

String ip        = resolveIp(exchange);         // phan tu dau cua X-Forwarded-For
String userId    = headers.getFirst("X-User-Id");
String windowKey = (userId != null) ? ip + ":" + userId : ip;

return rateLimiter.isAllowed(windowKey, path)
        .flatMap(allowed -> allowed ? chain.filter(exchange) : rejectWith429(...));
```

Filter này chạy **trước** `AuthFilter`, lúc đó `X-User-Id` chưa được gắn — nên trên thực tế khoá đếm là IP.

### Cửa sổ trượt bằng Redis sorted set

[`ratelimit/SlidingWindowRateLimiter.java`](../../api-gateway/src/main/java/com/ticketing/gateway/ratelimit/SlidingWindowRateLimiter.java) chạy một script Lua:

```lua
local windowStart = now - window * 1000
redis.call('ZREMRANGEBYSCORE', key, '-inf', windowStart)            -- 1. xoa request ngoai cua so
local count = redis.call('ZCARD', key)                               -- 2. dem con lai
if count >= limit then return 0 end                                  -- 3. day → tu choi
redis.call('ZADD', key, now, now .. '-' .. math.random(1000000))     -- 4. ghi request nay
redis.call('PEXPIRE', key, window * 1000)                            -- 5. tu xoa khi im lang
return 1
```

Mỗi request là **một phần tử** trong sorted set `rl:{khoa}`, điểm là thời điểm tính bằng mili-giây. Cửa sổ "trượt" vì bước 1 luôn cắt theo `now`.

- **Vì sao Lua:** năm lệnh chạy **nguyên tử** trong Redis. Gọi lần lượt từ Java thì hai request cùng lúc có thể cùng đếm ra 19, cùng thấy còn chỗ, cùng ghi — thành 21.
- **Vì sao `now .. '-' .. random`:** phần tử sorted set phải khác nhau; hai request cùng mili-giây sẽ ghi đè nhau nếu chỉ dùng `now`.
- **Redis lỗi:** `onErrorResume` trả `true` — cho qua.

```yaml
rate-limit:
  enabled: ${GATEWAY_RATE_LIMIT_ENABLED:true}
  requests-per-second: 20
  window-seconds: 60
  path-overrides:
    /api/auth:    5
    /api/agent:   2
    /api/search: 60
```

`resolveLimit(path)` lấy override khớp tiền tố đầu tiên, không có thì dùng mặc định. Script so số phần tử **trong cửa sổ 60 giây** với giới hạn — nên `20` là 20 request mỗi 60 giây cho một khoá. `burst-capacity` không được script dùng.

---

## 4 · Luồng xác thực — `AuthFilter`

[`filter/AuthFilter.java`](../../api-gateway/src/main/java/com/ticketing/gateway/filter/AuthFilter.java)

### Bước 1 — đường công khai

```java
if (isPublicPath(path))                          return chain.filter(exchange);
if (GET.equals(method) && isPublicGetPath(path)) return chain.filter(exchange);
```

```yaml
public-paths:              # moi method
  - /api/agent/search
  - /api/agent/chat
  - /api/auth/login
  - /api/auth/register
  - /api/auth/refresh
  - /actuator/health
  - /actuator/circuit-breakers
  - /health

public-get-paths:          # chi GET; POST/PUT/DELETE cung duong van phai xac thuc
  - /api/tickets/events
  - /api/tickets
  - /api/search/
  - /api/secondary/listings
  - /api/pricing/rules
```

Tách hai danh sách để **xem** sự kiện không cần đăng nhập, nhưng **tạo** sự kiện trên cùng đường dẫn thì cần.

### Bước 2–4 — đọc token, giải quyết thành danh tính

```java
String authHeader = headers.getFirst(AUTHORIZATION);
if (authHeader == null || !authHeader.startsWith("Bearer ")) return rejectWith401(...);

return tokenCacheService.resolve(authHeader.substring(7))
        .map(Optional::of)
        .defaultIfEmpty(Optional.empty())
        .flatMap(maybeIdentity -> {
            if (maybeIdentity.isEmpty()) return rejectWith401(...);
            ...
        });
```

`resolve()` trả `Mono` **rỗng** khi token không hợp lệ. `Optional` + `defaultIfEmpty` xử lý trường hợp rỗng **bên trong** cùng một `flatMap`: nếu dùng `switchIfEmpty` phía sau, nhánh từ chối — vốn cũng hoàn tất rỗng — sẽ kích hoạt nó thêm lần nữa và ghi **response thứ hai** lên response đã gửi.

### Bước 5 — phân quyền, luật đầu tiên khớp quyết định

[`config/GatewayProperties.java:71`](../../api-gateway/src/main/java/com/ticketing/gateway/config/GatewayProperties.java)

```java
new RoleRule(List.of(), "/api/admin/",        List.of("ADMIN")),
new RoleRule(List.of(), "/api/agent/tags",    List.of("ADMIN")),
new RoleRule(List.of(), "/api/agent/events",  List.of("ADMIN")),
new RoleRule(List.of(), "/api/agent/review",  List.of("ADMIN")),
new RoleRule(List.of(), "/api/agent/reindex", List.of("ADMIN")),
new RoleRule(List.of("POST","PUT","PATCH","DELETE"), "/api/pricing/rules", List.of("EVENT_OWNER","ADMIN")),
new RoleRule(List.of("POST","PUT","PATCH","DELETE"), "/api/tickets",       List.of("EVENT_OWNER","ADMIN"))
```

```java
public boolean matches(String path, String method) {
    return path.startsWith(pathPrefix) && (methods.isEmpty() || methods.contains(method));
}
```

Duyệt từ trên xuống, gặp luật khớp đầu tiên thì kiểm vai trò rồi `break`. Không luật nào khớp → đã đăng nhập là đủ. `methods` rỗng = mọi method.

### Bước 6–7 — gỡ JWT, gắn danh tính

```java
request.mutate().headers(h -> {
    h.remove(AUTHORIZATION);                     // JWT khong di tiep xuong
    h.set("X-User-Id",   identity.getUserId());
    h.set("X-User-Role", identity.getRole());
    h.set("X-Tenant-Id", identity.getTenantId() ?: "default");
    h.set("X-Trace-Id",  traceId);
});
```

Từ đây trở xuống, service chỉ đọc `X-User-Id` — không thư viện JWT, không khoá bí mật.

Nếu đường dẫn là `/api/auth/logout`, sau khi service trả về gateway gọi thêm `tokenCacheService.revoke(token)` để xoá token khỏi cache ngay.

`AuthFilter` đứng **trước** circuit breaker có chủ ý: request bị từ chối 401 không tiêu tốn ngân sách lỗi của breaker, và việc ghi response từ chối không đua với operator của breaker.

---

## 5 · Luồng giải quyết token — `TokenCacheService`

[`cache/TokenCacheService.java`](../../api-gateway/src/main/java/com/ticketing/gateway/cache/TokenCacheService.java)

```java
String cacheKey = jwtService.cacheKey(rawToken);

return Mono.justOrEmpty(l1.get(cacheKey))                          // 1. L1
        .switchIfEmpty(
            l2.get(cacheKey)                                       // 2. L2
              .doOnNext(id -> l1.put(cacheKey, id))                //    ghi nguoc vao L1
              .switchIfEmpty(coldValidate(rawToken, cacheKey))     // 3. giai ma that
        )
        .flatMap(id -> validateGeneration(id, cacheKey));          // 4. kiem the he
```

`switchIfEmpty` = *"tầng trên rỗng thì thử tầng dưới"*.

### Khoá cache là hash, không phải token

```java
public String cacheKey(String token) { return "token:" + sha256Hex(token); }
```

Token gốc **không bao giờ** được lưu vào Redis. Ai đọc được Redis cũng không lấy được token để dùng.

### L1 — bộ nhớ trong gateway

[`cache/L1TokenCache.java`](../../api-gateway/src/main/java/com/ticketing/gateway/cache/L1TokenCache.java)

```java
new LinkedHashMap<>(maxSize, 0.75f, true) {           // true = sap theo lan TRUY CAP
    protected boolean removeEldestEntry(Map.Entry e) {
        return size() > maxSize;                       // vuot 5000 → bo phan tu lau khong dung nhat
    }
}
```

`accessOrder = true` + `removeEldestEntry` = một **LRU** trong vài dòng, bọc `synchronizedMap` để an toàn giữa các luồng Netty. Hết hạn sau `min(30 giây, thời gian token còn sống)`.

### L2 — Redis, chia sẻ giữa các gateway

[`cache/L2TokenCache.java`](../../api-gateway/src/main/java/com/ticketing/gateway/cache/L2TokenCache.java) lưu `TokenIdentity` với TTL bằng **đúng thời gian token còn sống** — token hết hạn thì bản cache tự biến mất.

### Đường lạnh — giải mã thật

[`security/JwtService.java`](../../api-gateway/src/main/java/com/ticketing/gateway/security/JwtService.java)

```java
Claims claims = Jwts.parser()
        .verifyWith(secretKey())              // HMAC-SHA, cung khoa voi auth-service
        .build()
        .parseSignedClaims(token)             // sai chu ky → JwtException
        .getPayload();

new TokenIdentity(claims.getSubject(), claims.get("role"), claims.get("tenantId"),
                  claims.getExpiration(), claims.get("gen") ?: 0L);
```

Rồi `checkRevocation()` hỏi Redis có khoá `revoked:token:{hash}` không. Qua được thì ghi vào L2 rồi L1.

Kiểm thu hồi **chỉ chạy ở đường lạnh**. Token đã nằm trong L1/L2 thì không hỏi lại — nên `revoke()` phải **xoá** token khỏi cả hai tầng. L1 sống ngắn 30 giây để giới hạn thời gian một token đã thu hồi còn nằm trong bộ nhớ của **gateway khác**, nơi lệnh xoá không chạy tới.

### Kiểm thế hệ

```java
tokenGenCache.getGeneration(userId)          // doc token_gen:{userId}, cache 5 giay
        .flatMap(current -> identity.getTokenGeneration() == current
                ? Mono.just(identity)
                : evictAndReturnEmpty());
```

Mỗi JWT mang claim `gen`. Khi `token_gen:{userId}` trong Redis tăng lên, mọi token cũ của người đó lệch số và bị từ chối — **kể cả token đang nằm trong cache**, vì bước này chạy sau cả L1 lẫn L2. Bộ đếm chỉ tăng ở một chỗ: auth-service phát hiện refresh token bị dùng lại (xem [03-auth-service](03-auth-service.md#5--luồng-đổi-token--post-authrefresh)).

Bước này chạy mỗi request, nên bộ đếm được cache trong bộ nhớ 5 giây.

---

## 6 · Luồng chặn service hỏng — `CircuitBreakerFilter` → `CircuitBreakerManager`

[`circuitbreaker/CircuitBreakerManager.java`](../../api-gateway/src/main/java/com/ticketing/gateway/circuitbreaker/CircuitBreakerManager.java) tạo **một breaker cho mỗi service** lúc khởi động — payment chậm không làm đóng mạch ticket.

```java
if (path.startsWith("/api/orders"))  return "order-service";
if (path.startsWith("/api/agent"))   return "agent-service";
...
return UNMAPPED;   // duong khong khop → breaker rieng, khong gan nham cho service that
```

[`filter/CircuitBreakerFilter.java`](../../api-gateway/src/main/java/com/ticketing/gateway/filter/CircuitBreakerFilter.java) bọc phần còn lại của chuỗi:

```java
return chain.filter(exchange)
        .transformDeferred(CircuitBreakerOperator.of(cb))
        .onErrorResume(CallNotPermittedException.class, ex -> rejectWith503(...))  // mach MO
        .onErrorResume(ex -> rejectWith502(...));                                  // loi khac
```

### Ba trạng thái

```
CLOSED    ── trong 20 loi goi gan nhat: ≥50% loi  hoac  ≥80% cham hon 3 giay ──►  OPEN
OPEN      ── moi request tra 503 ngay, KHONG goi xuong ── sau 30 giay ──►  HALF_OPEN
HALF_OPEN ── cho 3 loi goi thu ── on ──► CLOSED
                               ── loi ─► OPEN
```

```yaml
circuit-breaker:
  failure-rate-threshold:        50
  slow-call-rate-threshold:      80
  slow-call-duration-seconds:     3     # agent-service rieng: 180
  sliding-window-size:           20     # dem theo SO loi goi
  wait-duration-in-open-seconds: 30
  permitted-calls-in-half-open:   3
```

### Chỉ đếm lỗi hạ tầng

```java
.recordExceptions(IOException.class, TimeoutException.class,
                  InternalServerError.class, BadGateway.class,
                  ServiceUnavailable.class, GatewayTimeout.class)          // 500 502 503 504

.ignoreExceptions(BadRequest.class, Unauthorized.class, Forbidden.class,
                  NotFound.class, MethodNotAllowed.class, Conflict.class,
                  UnprocessableEntity.class, TooManyRequests.class)        // 4xx
```

Mặc định Resilience4j coi mọi exception là lỗi. Tính cả 4xx thì năm người liên tiếp gửi đơn sai sẽ đẩy tỉ lệ lỗi qua 50%, mạch mở, và **người dùng hợp lệ bị chặn 30 giây vì lỗi của người khác**. Chỉ đếm những gì nghĩa là *service đang hỏng*: mất kết nối, quá giờ, 5xx.

Trạng thái breaker nằm **trong bộ nhớ từng gateway**, không chia sẻ.

---

## 7 · Luồng định tuyến — `RouteConfig`

[`config/RouteConfig.java`](../../api-gateway/src/main/java/com/ticketing/gateway/config/RouteConfig.java)

```
/api/auth/**                  → auth-service:8081           stripPrefix(1)
/api/admin/users/**           → auth-service:8081
/api/tickets/**               → ticket-service:8082
/api/admin/events|tickets/**  → ticket-service:8082
/api/orders/**                → order-service:8083
/api/admin/orders/**          → order-service:8083
/api/admin/sagas/**           → saga-orchestrator:8084
/api/pricing/stream/**        → ws://pricing-service:8085   WebSocket
/api/pricing/**               → pricing-service:8085
/api/admin/price-rules/**     → pricing-service:8085
/api/reservations/**          → reservation-service:8086
/api/admin/reservations/**    → reservation-service:8086
/api/payments/**              → payment-service:8087
/api/admin/payments/**        → payment-service:8087
/api/secondary/**             → secondary-market-service:8088
/api/admin/listings/**        → secondary-market-service:8088
/api/admin/notifications/**   → notification-service:8089
/api/search/**                → search-service:8091
/api/agent/**                 → agent-service:8092          retry 1 lan neu 502/503
```

```java
.route("auth-service", r -> r
        .path("/api/auth/**")
        .filters(f -> f.stripPrefix(1))          // /api/auth/login → /auth/login
        .uri("http://auth-service:8081"))

.route("agent-service", r -> r
        .path("/api/agent/**")
        .filters(f -> f.retry(c -> c.setRetries(1).setStatuses(BAD_GATEWAY, SERVICE_UNAVAILABLE)))
        .uri("http://agent-service:8092"))
```

`stripPrefix(1)` bỏ đoạn đầu của đường dẫn, vì controller auth map tại `/auth`. Route agent thử lại một lần khi 502/503 — an toàn vì một lượt agent chỉ đọc.

Timeout gọi xuống mặc định: `connect-timeout 5000`, `response-timeout 30s`.

---

## 8 · Một request đi hết đường

`POST /api/orders` kèm `Authorization: Bearer eyJ...`

```
TraceIdFilter          khong co X-Trace-Id → sinh 7f3a...
RateLimitFilter        khoa = IP → Lua: 3 phan tu trong 60s < 20 → cho qua
AuthFilter             /api/orders khong cong khai
                       resolve(token):
                         L1  sha256 → miss
                         L2  Redis  → HIT → ghi nguoc L1
                         gen: token gen=2, Redis token_gen=2 → khop
                       RoleRule: khong luat nao khop /api/orders → dang nhap la du
                       go Authorization, gan X-User-Id / X-User-Role / X-Trace-Id
CircuitBreakerFilter   breaker "order-service" CLOSED → cho qua
RequestLoggingFilter
RouteConfig            → http://order-service:8083/api/orders
                       order-service doc X-User-Id, khong dung toi JWT
```
