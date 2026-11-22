# B1 · Bản đồ và môi trường quan sát

**Vai trò của bước này:** chưa đọc logic nghiệp vụ. Trước hết phải biết hệ thống gồm những mảnh nào, bật được một phần của nó, và có công cụ để **nhìn thấy** một request đi qua. Mọi bước sau đều dùng lại bốn công cụ ở mục 3.

Kiểm trên máy thật ngày 2026-10-26: Docker VM 8 CPU · 7,65 GB RAM.

---

## 0 · Kiến thức nền cho bước này

Chỉ những khái niệm gặp ngay trong bài:

| Khái niệm | Nghĩa ở đây |
|---|---|
| **image** | Bản đóng gói của một service (code đã build + JDK). Build một lần, chạy nhiều lần. |
| **container** | Một image đang chạy. Mỗi service là một container. |
| **volume** | Ổ đĩa gắn vào container, sống sót khi container bị xoá. Dữ liệu Postgres, Kafka nằm ở đây. |
| **`depends_on`** | Trong `docker-compose.yml`: "bật X thì phải bật Y trước". Kèm `condition: service_healthy` thì chờ Y báo khoẻ mới bật X. |
| **master / slave** | Hai Postgres. Mọi lệnh ghi vào master; master chép liên tục sang slave (replication); slave chỉ cho đọc. |
| **topic / partition** | Kafka chia một topic thành nhiều partition. Trong một nhóm consumer, mỗi partition chỉ giao cho **một** luồng. Số partition là trần của số luồng làm việc song song. |
| **retention** | Kafka tự xoá message cũ sau một khoảng thời gian (mặc định 7 ngày). |

---

## 1 · 27 container, bốn nhóm

[`docker-compose.yml`](../../docker-compose.yml) khai báo 27 container chạy mặc định, cộng 2 container chỉ bật khi chọn profile.

| Nhóm | Container | Để làm gì |
|---|---|---|
| **Hạ tầng** (6) | `postgres-master`, `postgres-slave`, `redis`, `kafka`, `kafka-init`, `elasticsearch` | Nơi lưu và truyền dữ liệu. `kafka-init` chạy một lần để tạo topic rồi **tự thoát** — trạng thái `Exited` là bình thường. |
| **Ứng dụng** (14) | `nginx`, `ticketing-ui`, `api-gateway` + 11 service | Code của project. |
| **Observability** (7) | `prometheus`, `grafana`, `loki`, `promtail`, `cadvisor`, `kafka-exporter`, `postgres-exporter` | Đo đạc và gom log. Hệ thống chạy được khi không có nhóm này. |
| **AI** (2, profile) | `ollama`, `ollama-init` | Chỉ dùng trên Linux. Trên macOS Ollama chạy **ngoài Docker** để dùng được GPU Apple. |

Ai phụ thuộc ai (rút từ `depends_on`):

```
nginx ──► api-gateway ──► redis
   └────► ticketing-ui

auth · ticket · order · pricing · reservation ·       ──► postgres-master
payment · secondary-market · notification             ──► postgres-slave   (đọc)
                                                      ──► redis
                                                      ──► kafka-init ──► kafka

saga-orchestrator ──► postgres-master, redis, kafka-init      (không cần slave)
agent-service     ──► postgres-master, redis, kafka-init      (+ Ollama trên host)
search-service    ──► elasticsearch, kafka-init               (không dùng Postgres)
```

Có **11 database logic** trên một Postgres:

```
auth_db  ticket_db  order_db  saga_db  pricing_db  payment_db
reservation_db  secondary_market_db  notification_db  agent_db  ticketing
```

Mỗi service một database, dùng chung một tiến trình Postgres. `ticketing` là database mặc định của container, không service nào dùng. search-service không có database — nó dùng Elasticsearch.

---

## 2 · Bật một tập con, không bật cả 27

Lần chạy đủ 27 container trước đây, một service mất **571 giây** để khởi động: 7,65 GB RAM chia cho mười mấy JVM là không đủ. Lần này chỉ bật phần cần cho B1–B3:

```bash
docker compose up -d nginx auth-service
```

Chỉ gọi tên hai container đích, `depends_on` tự kéo theo 7 container còn lại. Kết quả: 8 container chạy (+ `kafka-init` đã thoát), **99 giây** cho tất cả, auth-service sẵn sàng sau **11 giây**.

Tập con cho từng giai đoạn:

| Bước | Thêm vào |
|---|---|
| B1–B3 | `nginx`, `auth-service` (kéo theo gateway, ui, postgres ×2, redis, kafka) |
| B4 | `ticket-service`, `pricing-service` (ticket hỏi pricing hệ số giá khi liệt kê vé) |
| B5–B11 | `order-service`, `saga-orchestrator`, `payment-service`, `reservation-service` (order hỏi reservation trước khi tạo đơn), `notification-service` |
| B13 | `search-service` (kéo theo elasticsearch) |
| B14–B16 | `agent-service` + `ollama serve` trên máy host |

### Kiểm image có cũ hơn code không

Container chạy **image**, không chạy code trong thư mục. Sửa code mà không build lại thì container vẫn chạy bản cũ. Cách kiểm:

```bash
docker image inspect ticketing-platform-api-gateway --format '{{.Created}}'
git log -1 --format=%cI -- api-gateway common-lib
```

Lần này image `api-gateway` build ngày 04/09, còn commit `1a3cb34` ngày 05/09 đã thêm hai luật phân quyền vào [`GatewayProperties.java`](../../api-gateway/src/main/java/com/ticketing/gateway/config/GatewayProperties.java): `/api/agent/events` và `/api/agent/review` chỉ cho ADMIN. Container cũ **không có** hai luật đó. Đã build lại trước khi quan sát:

```bash
docker compose build api-gateway
```

---

## 3 · Bốn công cụ quan sát

### 3.1 · Health — service có đang sống không

```bash
curl http://localhost/actuator/health
```

Trả về JSON của gateway: `"status":"UP"`, kèm từng thành phần nó phụ thuộc (`redis: UP`, `diskSpace`...). Gọi thẳng một service bên trong mạng Docker:

```bash
docker exec auth-service wget -qO- http://localhost:8081/actuator/health
```

### 3.2 · Mã truy vết — theo một request qua từng chặng

Đây là công cụ chính của cả walkthrough. Gửi request kèm mã tự đặt:

```bash
curl -X POST http://localhost/api/auth/register \
  -H "Content-Type: application/json" \
  -H "X-Trace-Id: b1-trace-1792967098" \
  -d '{"email":"b1user1792967098@demo.io","username":"b1user1792967098","password":"Test1234!"}'
```

Rồi tìm mã đó trong log từng container:

```bash
docker logs nginx        2>&1 | grep b1-trace-1792967098
docker logs api-gateway  2>&1 | grep b1-trace-1792967098
docker logs auth-service 2>&1 | grep b1-trace-1792967098
```

Kết quả thật:

```
nginx         "POST /api/auth/register HTTP/1.1" 201 275 ... trace="b1-trace-1792967098" rt=0.540

api-gateway   22:24:58.595 [reactor-http-nio-4]   RequestLoggingFilter - method=POST
              path=/api/auth/register status=201 duration=513ms userId=anon trace=b1-trace-1792967098

auth-service  22:24:58.564 [http-nio-8081-exec-2] AuthService traceId=b1-trace-1792967098 -
              User registered id=612614ce-...
```

Một mã, ba chặng. Ai làm gì:

- **nginx** ghi header `X-Trace-Id` mà trình duyệt gửi (`trace="$http_x_trace_id"` trong `log_format`).
- **gateway** — [`TraceIdFilter`](../../api-gateway/src/main/java/com/ticketing/gateway/filter/TraceIdFilter.java) giữ mã nếu request đã có, tự sinh UUID nếu chưa, rồi gắn vào request gửi xuống service.
- **auth-service** — `MdcTraceFilter` trong common-lib đọc header đó, đưa vào MDC của SLF4J, nên mọi dòng log trong request in ra `traceId=...`.

Ba chi tiết đọc được ngay từ ba dòng log:

1. **Hai kiểu luồng khác nhau.** Gateway chạy trên `reactor-http-nio-4` — một trong vài luồng vòng lặp sự kiện của Netty, phục vụ mọi kết nối. auth-service chạy trên `http-nio-8081-exec-2` — một luồng trong pool của Tomcat, mỗi request giữ một luồng tới khi xong. Hai mô hình này là chủ đề của B2.
2. **Gateway ghi log sau service** (`.595` so với `.564`), dù request qua gateway trước. `RequestLoggingFilter` ghi khi response **đã xong**, để biết được mã trạng thái và thời gian.
3. **513 ms cho một lần đăng ký.** Phần lớn là băm mật khẩu: hash bắt đầu bằng `$2a$12$` — BCrypt cost 12, chậm có chủ đích để chống dò mật khẩu.

### 3.3 · `psql` — xem dữ liệu thật

```bash
docker exec postgres-master psql -U ticketing -d auth_db \
  -c "SELECT username, role, created_at FROM users WHERE username='b1user1792967098'"
```

Cùng câu đó trên slave trả về đúng hàng ấy — replication đã chép sang. Thử ghi vào slave:

```
docker exec postgres-slave psql -U ticketing -d auth_db -c "UPDATE users SET role='ADMIN' ..."
ERROR:  cannot execute UPDATE in a read-only transaction
```

Trạng thái replication xem trên master:

```bash
docker exec postgres-master psql -U ticketing -d postgres \
  -c "SELECT application_name, state, replay_lag FROM pg_stat_replication"
```

`state = streaming` là đang chép liên tục. `replay_lag` rỗng là slave không chậm chút nào.

### 3.4 · Kafka — xem topic và message

```bash
# liệt kê topic kèm số partition
docker exec kafka kafka-topics --bootstrap-server localhost:9092 --describe

# đọc message trên một topic, in cả partition và key
docker exec kafka kafka-console-consumer --bootstrap-server localhost:9092 \
  --topic order.created --from-beginning \
  --property print.key=true --property print.partition=true
```

Lúc này `order.created` rỗng: message của các phiên trước đã quá hạn retention. B5 sẽ mở consumer **trước** rồi mới đặt đơn để thấy message chạy qua.

Đăng ký và đăng nhập **không gửi gì lên Kafka**. auth-service chỉ phụ thuộc Kafka vì một trường hợp: phát hiện refresh token bị dùng lại — dấu hiệu token bị đánh cắp — thì gửi cảnh báo lên `auth.security.alert` ([`AuthService.java`](../../auth-service/src/main/java/com/ticketing/auth/service/AuthService.java) dòng 118). B3 sẽ kích hoạt nó.

---

## 4 · Lệch giữa tài liệu và thực tế

### 4.1 · Topic có 3 partition, không phải 10

README nói các topic của saga có 10 partition, `ticket.cmd` chạy 10 luồng — mỗi luồng một partition. Broker trên máy này:

```
ticket.cmd:3  order.created:3  payment.cmd:3  ...  event.search.indexed:10  event.hotness.changed:10
```

Nguyên nhân nằm ở [`create-topics.sh`](../../docker/kafka/create-topics.sh), hai nhánh mâu thuẫn:

- Dòng 37: `PARTITIONS=10` — topic **mới** được tạo với 10 partition.
- Dòng 141–152: khối "nâng cấp topic đã tồn tại" gọi `ensure_partitions "$topic" 3`, comment còn ghi *"must match concurrency=3"*.

Lịch sử: commit `7419922` (11/05) chuyển sang 3 luồng và thêm khối nâng về 3. Sau đó project chuyển sang 10 partition nhưng khối này không được sửa theo. Volume Kafka trên máy này có từ trước, nên các topic mãi ở 3. Chỉ hai topic tạo muộn mới có 10.

Hệ quả: **máy dựng mới và máy nâng cấp từ volume cũ chạy khác nhau.** Trên máy này, nếu `ticket-service` mở 10 luồng cho `ticket.cmd` mà topic chỉ có 3 partition thì 7 luồng không có việc. Sẽ kiểm trực tiếp bằng `kafka-consumer-groups --describe` ở B5.

Sửa: vòng `ensure_partitions` dùng `"$PARTITIONS"` thay cho `3`.

### 4.2 · Bảy topic mồ côi

`ticket.reserve.cmd`, `ticket.confirm.cmd`, `ticket.release.cmd`, `payment.charge.cmd`, `pricing.unlock.cmd`, `saga.compensate`, `sale.flash` — không còn trong script, không còn trong `Topics.java`. Xuất hiện lần cuối trong git ngày 15/05, khi các lệnh được gộp vào `ticket.cmd` / `payment.cmd`. Volume cũ giữ lại chúng. Vô hại, nhưng làm số topic là 34 thay vì 27.

### 4.3 · README ghi "9 logical DBs"

Thực tế có 10 database của service (thêm `agent_db`) cộng `ticketing` mặc định.

### 4.4 · Header `X-Trace-Id` bị trả về hai lần

```
X-Trace-Id: b1-trace-1792967098
X-Trace-Id: b1-trace-1792967098
```

`MdcTraceFilter` gắn header vào response của service (common-lib, dòng 64–65). `TraceIdFilter` của gateway gắn thêm một bản bằng `add` (dòng 55) chứ không phải `set`. Gọi thẳng auth-service thì chỉ có một header — đi qua gateway thì thành hai. Dòng gắn header trong `MdcTraceFilter` được thêm ở commit `f45fc36` (09/07). Vô hại về chức năng. Sửa: gateway dùng `set`.

### 4.5 · Đĩa Docker gần đầy

Health báo `diskSpace.free` ≈ 1,2 GB. `df` trong VM: **98%**. Có thể giải phóng: 11 GB build cache, ~20 GB image cũ (200 image, 25 đang dùng), 6,4 GB volume `ollama-models` (không dùng trên macOS). Còn thế này thì các bước build lại sau sẽ hỏng.

---

## 5 · Câu hỏi tự kiểm tra

<details><summary>Không gửi <code>X-Trace-Id</code> thì mã truy vết ở đâu ra?</summary>

Gateway (`TraceIdFilter`) sinh một UUID. Nếu gọi thẳng service, không qua gateway, `MdcTraceFilter` tự sinh — dòng log vẫn có mã để tra.
</details>

<details><summary>Vì sao dòng log của gateway có giờ muộn hơn của auth-service?</summary>

`RequestLoggingFilter` ghi khi response đã hoàn tất, để có mã trạng thái và thời gian xử lý.
</details>

<details><summary>Bật mỗi <code>auth-service</code> mà Kafka cũng chạy — vì sao?</summary>

`depends_on` của auth-service có `kafka-init`, và `kafka-init` phụ thuộc `kafka`. auth-service cần Kafka để gửi cảnh báo khi refresh token bị dùng lại.
</details>

<details><summary>Không service nào ghi vào slave. Vậy dữ liệu trên slave từ đâu?</summary>

Replication: master gửi nhật ký thay đổi (WAL) sang slave liên tục, slave phát lại. `pg_stat_replication.state = streaming`.
</details>

<details><summary><code>ticket.cmd</code> có 3 partition, listener đặt concurrency 10. Bao nhiêu luồng thật sự xử lý message?</summary>

3. Mỗi partition chỉ giao cho một consumer trong nhóm; 7 consumer còn lại không được giao partition nào.
</details>

---

## 6 · Trạng thái cuối bước

```
đang chạy:  nginx, ticketing-ui, api-gateway (đã build lại), auth-service,
            postgres-master, postgres-slave, redis, kafka
đã kiểm:    1 traceId thấy ở 3 chặng · master→slave streaming · 34 topic
chưa sửa:   ensure_partitions về 3 · 7 topic mồ côi · README "9 DBs"
            · X-Trace-Id trùng · đĩa Docker 98%
tiếp theo:  B2 — login, từ trình duyệt tới Postgres
```
