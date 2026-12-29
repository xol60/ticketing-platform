# Walkthrough — kế hoạch đọc hiểu Overture từ con số 0

Mục tiêu: hiểu **code chạy thế nào bên trong**, không chỉ biết hệ thống làm gì từ bên ngoài. Người đọc giả định chưa biết gì về project.

## Cách học mỗi bước

Đi theo **dòng chảy của dữ liệu**, không theo thư mục. Mỗi bước có bốn phần:

1. **Vì sao phần này tồn tại** — bài toán nó giải.
2. **Đọc code** theo đúng thứ tự một request đi qua.
3. **Thí nghiệm sống** — gửi request thật, lần theo `X-Trace-Id` trong log, xem bảng Postgres, xem message trên Kafka.
4. **Câu hỏi tự kiểm tra.**

Phải học bằng cách chạy, vì nhiều service **không có test nào**: gateway, payment, reservation, secondary-market, notification.

## Bức tranh

- **Nghiệp vụ:** bán vé sự kiện. Mua một vé là một **saga** đi qua bốn database (giữ vé → khoá giá → thanh toán → xác nhận), các bước nói chuyện qua **Kafka**.
- **Đường vào:** trình duyệt → nginx → api-gateway (xác thực, phân quyền, rate limit, circuit breaker) → 11 service Spring Boot.
- **Hai read model** nghe cùng topic `event.search.indexed`: search-service (Elasticsearch) và agent-service (chatbot gợi ý, LLM chạy local qua Ollama).
- **Quy mô:** ~31.000 dòng backend (agent-service chiếm ~30%), ~4.500 dòng React.

---

## Tiến độ

| Bước | Nội dung | Bài viết | Trạng thái |
|---|---|---|---|
| B0 | Kiến thức nền | (trong bài B1, mục 0) | xong |
| B1 | Bản đồ và môi trường quan sát | [01-ban-do-moi-truong.md](01-ban-do-moi-truong.md) | xong 2026-10-26 |
| B2 | Login, từ trình duyệt tới Postgres | [02a-nginx.md](02a-nginx.md) · [02b-api-gateway.md](02b-api-gateway.md) · 02c (auth-service, chưa viết) | 02a, 02b đã có |
| B3 | Danh tính và phân quyền | 03-auth-service.md | |
| B4 | Event và Ticket | | |
| B5 | Kafka trong project | | |
| B6 | Cửa vào đơn hàng | | |
| B7 | Saga orchestrator | | |
| B8 | Bên nhận lệnh: ticket-service | | |
| B9 | Pricing | | |
| B10 | Payment | | |
| B11 | Compensation | | |
| B12 | Reservation, Secondary market, Notification | | |
| B13 | search-service | | |
| B14 | agent ①: ingestion | | |
| B15 | agent ②: hội thoại | | |
| B16 | agent ③: curation | | |
| B17 | Cơ chế dùng chung và vận hành | [17-common-lib.md](17-common-lib.md) (đã có phần common-lib) | một phần |
| B18 | Frontend | | |
| B19 | Bài tổng hợp | | |

Kích thước: **S** nhỏ · **M** vừa · **L** lớn.

---

## Giai đoạn 0 — Chuẩn bị

**B0. Kiến thức nền** (S)
Ở mức cơ bản: Spring Boot (Controller/Service/Repository, `@Transactional`), JPA + Flyway, Kafka (topic, partition, consumer group, offset, manual ack), Redis (SETNX, TTL), Docker Compose. Lập trình reactive (gateway) và embedding (agent) giải thích khi gặp.

**B1. Bản đồ và môi trường quan sát** (S)
- Đọc: `README.md` (kiến trúc, cổng, bảng 27 topic), `docker-compose.yml` (26 container, 4 nhóm: hạ tầng, ứng dụng, observability, AI).
- Thử: dựng **tập con** đủ cho giai đoạn 1–4 (không cần ES, agent, Ollama, observability).
- Công cụ: `X-Trace-Id` + `docker logs | grep`, `psql` vào từng DB, `kafka-console-consumer`, `/actuator/health`.
- Đích: tự gửi một request và thấy cùng traceId trong log của hai service.

## Giai đoạn 1 — Bộ khung: một request đi hết đường

**B2. Login, từ trình duyệt tới Postgres** (M)
- Đọc theo thứ tự: `ticketing-ui/src/api/client.ts` → `docker/nginx/nginx.conf` → chuỗi filter gateway → `AuthController` → `AuthService` → `UserRepository` → `auth_db`.
- Nắm được: **khuôn chung** cả 11 service dùng (controller/service/domain/dto/config/kafka), cùng `ApiResponse`, `GlobalExceptionHandler`, `ErrorCode`.

**B3. Danh tính và phân quyền** (M)
- Phía phát: `JwtTokenService`, refresh token, `TokenRevocationStore` (cơ chế `gen`).
- Phía kiểm: `TokenCacheService` (L1/L2), `RoleRule` trong `AuthFilter`.
- Nắm được: vì sao service phía sau tin hẳn `X-User-Id`/`X-User-Role` mà không tự kiểm JWT.
- Thử: decode JWT; logout rồi dùng lại token cũ; USER gọi `/api/admin` → 403.

## Giai đoạn 2 — Danh mục

**B4. Event và Ticket** (L)
- Đọc: `EventService` (vòng đời, owner), phần catalog của `TicketService` (class lớn nhất repo, 803 dòng), migration V1–V7.
- Cơ chế: cache hai tầng (Caffeine + Redis) với `sync=true` chống stampede; đọc master/slave qua `DataSourceRoutingContext` + `ReplicationConsistencyAspect`; watchdog event "hot".
- Thử: tạo event, xem nó đi qua `event.search.indexed`; gọi cùng một trang hai lần để thấy cache.

## Giai đoạn 3 — Mua vé: trái tim hệ thống

**B5. Kafka trong project** (M)
- Đọc: `Topics`, `DomainEvent` (`@JsonTypeInfo`), `KafkaConfig` (manual ack, concurrency).
- Nắm được: vì sao key là `orderId`; vì sao gộp lệnh vào `ticket.cmd`/`payment.cmd`.
- Thử: nghe `order.created` + `ticket.cmd` trước khi đặt một đơn.

**B6. Cửa vào đơn hàng** (M)
- Đọc: `IdempotencyFilter` → `OrderService.createOrder`: Tier 1 cache Caffeine, Tier 2 Redis SETNX `order-intent`, guard check, INSERT + `OrderCreatedEvent`. SSE: `OrderSseRegistry` ↔ `useOrderStream`.
- Thử: 20 POST cùng một vé, xem 19 cái bị chặn ở tầng nào.

**B7. Saga orchestrator** (L)
- Đọc: `SagaStatus` (9 trạng thái), `SagaStateStore` (Postgres trước, Redis sau), `SagaEventConsumer` (11 listener) → `SagaOrchestrator`.
- Thử: theo một `sagaId` qua từng trạng thái trong `saga_db`.

**B8. Bên nhận lệnh: ticket-service** (M)
- Đọc: `TicketCommandConsumer` (concurrency 10), `handleReserveCommand` (SETNX `ticket:lock`, `@Version`, xử lý message giao lại), `TicketReleaseWatchdog`, outbox "lai" `OutboxAwarePublisher`.

**B9. Pricing** (M)
- Đọc: `PricingService`: surge, `lockPrice` so giá tại thời điểm đặt (Case B khớp / Case C đã đổi), `AWAITING_PRICE_CONFIRMATION`, confirm/cancel giá, watchdog 30s, SSE giá.

**B10. Payment** (M)
- Đọc: `PaymentService` (charge/cancel/refund theo trạng thái), `ExternalPaymentGateway` (giao diện) và `SimulatedPaymentGateway` (giả lập), `PaymentRetryWatchdog` (claim-lease), DLQ.

**B11. Compensation** (M — tổng kết giai đoạn 3)
- Đọc: `compensateSaga`, ba flow, nhánh payment fail, saga kẹt.
- Thử: chạy `tests/stress-test.sh`, tự viết query kiểm tra bốn DB khớp nhau.

## Giai đoạn 4 — Luồng phụ

**B12. Reservation, Secondary market, Notification** (M)
- Reservation: waitlist Redis, promote khi `ticket.released`, `promotion-check` mà order gọi.
- Secondary market: bán lại vé, dùng lại saga qua `order.created`.
- Notification: một service nghe nhiều topic, nhận DLQ và cảnh báo bảo mật.

## Giai đoạn 5 — Read models

**B13. search-service** (S) — `EventIndexConsumer` → Elasticsearch; đa trường, fuzzy, autocomplete.

**B14. agent ①: ingestion** (L) — `IngestionExtractor` (Ollama) → `FacetValidator` (4 cổng cố định) → embedding → `DimGate` → `TagMatcher` → pgvector. Đọc 13 migration theo thứ tự như lịch sử quyết định.

**B15. agent ②: hội thoại** (L) — `ChatService` (máy trạng thái) → `QueryExtractor` → `DateResolver` → `SearchService` (SQL + `NOT EXISTS` + vector) → `Ranker`. Thử bằng `tests/run-chat-eval.py`.

**B16. agent ③: curation** (S) — `TagCurationService`, hàng chờ review, backfill khi khởi động; vì sao tag do người viết.

## Giai đoạn 6 — Xuyên suốt

**B17. Cơ chế dùng chung và vận hành** (M) — common-lib sâu ([17-common-lib.md](17-common-lib.md)), `docs/IDEMPOTENCY.md`, `docs/PERFORMANCE.md`, Prometheus/Grafana/Loki.

**B18. Frontend** (M) — router + guard, `AuthContext` + interceptor tự refresh, page ↔ `api/`, SSE, `lib/idempotency.ts`, trang chat agent.

**B19. Bài tổng hợp** (L) — một thay đổi xuyên hệ thống, gợi ý admin "huỷ event": gateway, ticket-service, Kafka fan-out, search index, UI.

---

## Điểm cần kiểm khi đi qua

- **README nói hơi quá.** "Không có HTTP giữa các service trong business workflow" đúng **bên trong saga**, nhưng ở rìa vẫn có HTTP đồng bộ: `createOrder` gọi ticket-service và reservation-service để kiểm tra; ticket gọi pricing lấy hệ số giá khi liệt kê vé; pricing và secondary gọi ticket để kiểm tra event. Hệ quả có thể có: reservation-service chết thì không tạo được đơn — kiểm ở B6.
- **Partition thực tế là 3, không phải 10** (phát hiện ở B1 §4.1): khối nâng cấp trong `create-topics.sh` kéo topic cũ về 3. Kiểm số luồng thật sự làm việc trên `ticket.cmd` ở B5 và B8.
- **Docs được verify lần cuối 2026-09-14**, sau đó có commit "fix build problem". Mỗi bước đối chiếu lại với code hiện tại.
