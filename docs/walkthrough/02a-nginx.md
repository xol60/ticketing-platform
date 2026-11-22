# B2a · nginx

**Vai trò:** tiến trình duy nhất mở cổng ra ngoài (`:80`). Mọi thứ từ trình duyệt đi qua nó trước — nó quyết định request nào sang **api-gateway** (API), request nào sang **ticketing-ui** (React).

Toàn bộ nằm trong một file: [`docker/nginx/nginx.conf`](../../docker/nginx/nginx.conf), 157 dòng. Không có mã Java.

```
trinh duyet
    │  :80
    ▼
  nginx ──── /api/*  ──────►  api-gateway:8090  ──►  cac service
    │
    └──────── /      ──────►  ticketing-ui:80   (React SPA)
```

---

## 1 · Mô hình tiến trình — dòng 1–6

```nginx
worker_processes auto;
events {
    worker_connections 4096;
    use epoll;
    multi_accept on;
}
```

```
nginx: master process          doc cau hinh, quan ly worker, KHONG xu ly request
 ├─ nginx: worker process      1 process · 1 luong · 1 vong lap epoll
 ├─ nginx: worker process
 └─ nginx: worker process      so luong = so loi CPU
```

- **Mỗi worker là một tiến trình (process) riêng**, và bên trong chỉ có **một luồng** xử lý request. Đơn vị song song là process, không phải thread.
- Worker **không tạo luồng cho từng kết nối**. Nó gọi `epoll_wait()` — lời gọi này ngủ cho tới khi kernel có kết nối sẵn sàng, rồi trả về **đúng danh sách những kết nối đó**. Chi phí tỉ lệ với số kết nối *đang có dữ liệu*, không phải tổng số kết nối đang mở; giữ hàng nghìn kết nối nhàn rỗi gần như không tốn gì.
- `worker_connections 4096` — mỗi worker giữ tối đa 4.096 kết nối. Tổng sức chứa ≈ số lõi × 4.096.
- `multi_accept on` — có nhiều kết nối mới cùng lúc thì nhận hết một lượt.

Vì sao process mà không phải thread:

- **Không chia sẻ bộ nhớ → không cần khoá.** Chỗ nào cần chia sẻ thì khai báo tường minh — như vùng `10m` của `limit_req_zone` bên dưới.
- **Cô lập lỗi.** Một worker chết, master sinh worker mới, các worker khác không bị ảnh hưởng.

Hệ quả phải nhớ: **một luồng đơn nghĩa là không được phép chặn.** Một thao tác đứng chờ bên trong worker làm *mọi* kết nối của worker đó đứng theo. Vì vậy mọi thứ trong nginx đều bất đồng bộ.

---

## 2 · Thiết lập chung — dòng 8–26

Mọi thứ trong khối `http { }` áp dụng cho tất cả server bên dưới.

**Log** — dòng 13–18

```nginx
log_format main '$remote_addr ... "$request" $status ... trace="$http_x_trace_id" rt=$request_time';
access_log /var/log/nginx/access.log main;
```

Mỗi request một dòng: IP, request, mã trạng thái, thời gian xử lý (`rt`), mã truy vết.

**Hiệu năng** — dòng 21–26

| directive | tác dụng |
|---|---|
| `sendfile on` | gửi file tĩnh thẳng từ kernel, không chép qua bộ nhớ nginx |
| `tcp_nopush on` | gom header và phần đầu file thành một gói |
| `tcp_nodelay on` | gửi gói nhỏ ngay, không chờ gom |
| `keepalive_timeout 65` | giữ kết nối với trình duyệt 65 giây để tái sử dụng |
| `gzip on` | nén JSON, JS, CSS trước khi gửi |

---

## 3 · Chống gửi chậm (slow-loris) — dòng 33–38

Slow-loris mở kết nối rồi **gửi dữ liệu cực chậm** — vài byte mỗi 30 giây — để giữ chỗ trong worker.

```nginx
client_header_timeout      10s;
client_body_timeout        10s;
send_timeout               10s;
reset_timedout_connection  on;
client_header_buffer_size  1k;
large_client_header_buffers 4 8k;
```

- Header phải tới đủ trong 10 giây; mỗi **phần** body và mỗi **phần** response cũng vậy. Chậm hơn là bị cắt.
- `reset_timedout_connection on` — cắt bằng gói **RST** thay vì FIN, kernel giải phóng tài nguyên ngay.
- Buffer header nhỏ (1k, tối đa 4 × 8k) — header quá khổ bị từ chối sớm.

---

## 4 · Ba bộ đếm — dòng 41–43

```nginx
limit_req_zone  $binary_remote_addr zone=global:10m rate=200r/s;
limit_req_zone  $binary_remote_addr zone=auth:10m   rate=10r/s;
limit_conn_zone $binary_remote_addr zone=conn:10m;
```

Ba dòng này **chỉ khai báo chỗ đếm**; giới hạn thật áp ở `server` và `location` bên dưới.

| phần | nghĩa |
|---|---|
| `$binary_remote_addr` | khoá đếm — IP của kết nối TCP, dạng nhị phân. Client **không giả được** |
| `zone=...` | tên vùng để chỗ khác gọi tới |
| `10m` | **10 MB bộ nhớ chia sẻ** giữa mọi worker — không phải thời gian. Quyết định nhớ được bao nhiêu IP (~160.000 trên máy 64-bit). Hết chỗ thì IP mới nhận `503` |

### `limit_req` — đếm tốc độ

Thuật toán **leaky bucket**: request đổ vào xô, xô rò ra đều đặn với tốc độ `rate`. Có đơn vị "mỗi giây".

### `limit_conn` — đếm số kết nối đang mở cùng lúc

Không có `rate`, không có cửa sổ thời gian. Một con số tức thời:

```
ket noi bat dau xu ly request   →  dem[IP] + 1
ket noi xu ly xong              →  dem[IP] - 1
dem[IP] = 20                    →  ket noi thu 21 nhan 503
```

Một kết nối chỉ được tính khi **đã đọc xong toàn bộ header và đang có request được xử lý**. Kết nối keepalive rảnh không tính; kết nối đang nhỏ giọt header cũng không tính — thứ cắt nó là `client_header_timeout`.

```
gui HEADER cham     →  client_header_timeout 10s                 cat
gui BODY cham       →  client_body_timeout 10s   + limit_conn 20  cat + chan so luong
doc RESPONSE cham   →  send_timeout 10s          + limit_conn 20  cat + chan so luong
```

---

## 5 · Upstream — dòng 46–54

```nginx
upstream api_gateway {
    server api-gateway:8090;
    keepalive 64;
}
upstream ticketing_ui {
    server ticketing-ui:80;
    keepalive 16;
}
```

`upstream` đặt tên cho nhóm máy chủ phía sau. `api-gateway:8090` là tên container, Docker tự phân giải qua DNS nội bộ.

`keepalive 64` — giữ sẵn tối đa 64 kết nối **mở** tới gateway để dùng lại, khỏi bắt tay TCP mỗi request. Chỉ hoạt động khi đi kèm hai dòng lặp lại trong mọi location:

```nginx
proxy_http_version 1.1;
proxy_set_header   Connection "";
```

Mặc định nginx nói **HTTP/1.0** với upstream và gửi `Connection: close`. Hai dòng trên chuyển sang HTTP/1.1 và xoá header `close`, để kết nối được giữ lại.

---

## 6 · Server — dòng 57–70

```nginx
server {
    listen 80;
    server_name _;
    client_max_body_size 1m;
    limit_conn conn 20;
    limit_req  zone=global burst=50 nodelay;
```

- `server_name _` — nhận mọi tên miền.
- `client_max_body_size 1m` — body lớn hơn 1 MB bị trả `413` ngay tại nginx.
- `limit_conn conn 20` — mỗi IP tối đa **20 kết nối** cùng lúc. Trình duyệt thật dùng 6–8.
- `limit_req zone=global burst=50 nodelay` — 200 request/giây, cho phép **dồn thêm 50**. `nodelay`: 50 request dồn được xử lý **ngay**, không bị xếp hàng; vượt nữa thì `503`.

Hai giới hạn này ở cấp `server` nên áp cho **mọi** location.

---

## 7 · Location — nginx chọn khối nào

Thứ tự viết trong file **không quyết định**:

```
1. Tim moi location dang TIEN TO khop voi URI → nho cai DAI NHAT
2. Cai dai nhat co ^~  → dung luon
3. Khong co ^~ → duyet cac location REGEX (~ hoac ~*) theo thu tu trong file
   → regex dau tien khop THANG
4. Khong regex nao khop → dung tien to dai nhat o buoc 1
```

### Header gửi xuống — giống nhau ở mọi khối API

```nginx
proxy_set_header Host              $host;
proxy_set_header X-Real-IP         $remote_addr;
proxy_set_header X-Forwarded-For   $proxy_add_x_forwarded_for;
proxy_set_header X-Forwarded-Proto $scheme;
```

Gateway chỉ thấy **nginx** gọi nó; bốn header này mang thông tin gốc:

| header | mang theo |
|---|---|
| `Host` | tên miền trình duyệt đã gõ |
| `X-Real-IP` | IP thật của client |
| `X-Forwarded-For` | chuỗi IP qua các proxy — nginx **nối thêm** IP client vào cuối |
| `X-Forwarded-Proto` | `http` hay `https` |

### Sáu location

| location | dòng | timeout đọc | đặc biệt |
|---|---|---|---|
| `/api/auth/` | 73 | mặc định | thêm `limit_req zone=auth burst=5 nodelay` |
| `/api/agent/` | 94 | **120s** | LLM chạy cục bộ, lần nạp model đầu mất gần 1 phút |
| `/api/` | 107 | 30s | mọi API còn lại |
| `~* /api/.*/stream` | 121 | **3600s** | regex duy nhất — SSE |
| `/actuator/` | 137 | mặc định | `access_log off` |
| `/` | 146 | 30s | → React SPA |

**`/api/auth/`** — đăng nhập, đăng ký. Request phải qua **cả hai** xô: `global` ở cấp server và `auth` ở đây.

**`/api/agent/`** — ba loại timeout:
- `proxy_connect_timeout 5s` — mở kết nối tới gateway
- `proxy_send_timeout 120s` — gửi xong request
- `proxy_read_timeout 120s` — khoảng lặng tối đa **giữa hai lần nhận dữ liệu**, không phải tổng thời gian

**`~* /api/.*/stream`** — dành cho **Server-Sent Events**, như `GET /api/orders/{id}/stream` của trang theo dõi đơn:

```nginx
proxy_buffering off;          # quan trong nhat
proxy_cache     off;
proxy_read_timeout 3600s;
chunked_transfer_encoding on;
```

Mặc định nginx gom response vào bộ đệm rồi mới gửi; với SSE thì trình duyệt không thấy sự kiện nào cho tới khi bộ đệm đầy. `proxy_buffering off` cho mỗi sự kiện đi thẳng xuống. `~*` là regex không phân biệt hoa thường.

**`/`** — tiền tố ngắn nhất, chỉ được chọn khi không có gì dài hơn khớp.

---

## 8 · `global`, `auth`, `limit_conn` — ba bộ đếm, ba mối đe doạ

`global` và `auth` **cùng đếm request theo IP**. Khác nhau ở **request nào rơi vào xô nào, và xô to bao nhiêu**:

| | `global` | `auth` | `limit_conn` |
|---|---|---|---|
| đặt ở | `server` | chỉ `/api/auth/` | `server` |
| đếm | **mọi** request | chỉ đăng nhập/đăng ký/refresh | kết nối **đang mở** |
| ngân sách | 200/s, dồn 50 | 10/s, dồn 5 | 20 cùng lúc |
| chống | một IP dội ngập cả hệ | dò mật khẩu | giữ kết nối chậm |

Vì sao không gộp `global` và `auth`:

```
nguoi dung that mo trang chu
   40 request trong 1 giay  →  global 40/200 ✓   auth: khong bi dung toi   → vao binh thuong

ke do mat khau, 1 IP, 200 request/s vao /api/auth/login
   →  global 200/200 ✓     auth 10/10, phan con lai 503
   → toc do do giam tu 200 xuong 10 lan/giay
```

- Chỉ một xô 200/s → kẻ dò được thử 200 lần mỗi giây.
- Chỉ một xô 10/s → một lần tải SPA bắn hàng chục request (JS, CSS, ảnh, API) và người dùng thật bị chặn ngay.

**Giới hạn theo IP chống DoS từ một nguồn, không chống được DDoS.** DDoS đến từ hàng nghìn IP, mỗi IP ở dưới ngưỡng. Mục tiêu của cấu hình là buộc kẻ tấn công phải có ngân sách của một cuộc DDoS thật — chú thích ở dòng 63–68 viết rõ: cần 100 IP để chiếm 2.000 kết nối. Chống DDoS thật nằm **trước** nginx: CDN, dịch vụ lọc lưu lượng, nhà cung cấp cloud.

---

## 9 · Ba request đi qua

**`POST /api/auth/login`**

```
tien to khop:  /api/auth/   /api/   /
dai nhat:      /api/auth/        (khong ^~)
regex:         /api/.*/stream  → khong khop
→ /api/auth/     qua global 200r/s + auth 10r/s   →  gateway
```

**`GET /api/orders/42/stream`**

```
tien to khop:  /api/   /
dai nhat:      /api/             (khong ^~)
regex:         /api/.*/stream  → KHOP
→ khoi SSE       buffering tat, timeout 3600s     →  gateway
```

Regex thắng dù `/api/` là tiền tố dài nhất — bước 3 của quy tắc chọn.

**`GET /events/42`**

```
tien to khop:  /
regex:         khong khop
→ /             →  ticketing-ui   (React tu xu ly route /events/42)
```
