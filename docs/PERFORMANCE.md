# Performance, Scaling & Consumer Concurrency

How the platform handles load, scales out, and behaves when a consumer thread
stalls. Cross-cutting because it touches every service that consumes Kafka.

---

## Throughput at a single-replica baseline

| Layer                          | Capacity                                                      | Limited by                                |
| ------------------------------ | ------------------------------------------------------------- | ----------------------------------------- |
| Order API ingress              | ~2,000 req/s                                                  | Nginx `limit_req` (200r/s/IP × keepalive) |
| Kafka consumer (per listener)  | ~600 msg/s @ concurrency=3; ~2,000 msg/s on `ticket.cmd` @ concurrency=10 | threads × ~5 ms DB tx        |
| End-to-end saga (10 hops)      | < 1 s p50, < 2 s p99                                          | Race-test measured                        |
| Payment watchdog workers       | 8 payments in flight; an idle worker looks again every 200 ms | `payment.watchdog.workers`, master pool 10 |
| SSE connections per pod        | ~10,000                                                       | Nginx `worker_connections × cores`        |

> Measured on a dev machine (2026-12-06): see **Measured limits on a dev machine** right below.

---

## Measured limits on a dev machine (2026-12-06)

The table above is a design estimate. This section records **measured** numbers
from k6 and Prometheus on one dev machine, after the race-test fixes. Where the
two disagree, trust this section for the dev machine.

### 1. Summary

- **The bottleneck is CPU.** The whole system tops out at about **250–260
  orders/s** on this machine. The theoretical ceiling is 317 orders/s if all 8
  vCPUs were fully usable.
- **Below ~150 orders/s**, an order finishes the whole saga in **0.2–0.3 s**,
  provided its payment succeeds on the first try.
- **Above the ceiling**, orders are neither lost nor failed, but they queue. The
  wait grows with how long the overload lasts.
- **About 0.8% of orders FAIL** at every load level. That is exactly the
  payment gateway's simulated decline rate, not a system error.
- All of the above holds for **short overloads** (30–60 s). Section 9 lists what
  would break under a long one.

### 2. Test environment

| Component | Setup |
|---|---|
| Machine | MacBook M1 Pro, 8 cores: 6 performance + 2 efficiency |
| Docker VM | 8 vCPUs (every core of the machine), 7.65 GiB RAM |
| Containers running | order, saga, ticket, reservation, pricing, payment (1 replica each); Postgres master + slave; Kafka; Redis; Prometheus; postgres-exporter; kafka-exporter |
| Postgres | One instance, `postgres-master`, holds all 6 databases, so every commit goes through one shared WAL |
| Kafka | 1 broker. Every saga topic has 10 partitions |
| Listeners | concurrency 3, except `ticket.cmd` at 10 |
| Saga ack mode | MANUAL. Run A used the old MANUAL_IMMEDIATE |
| Load source | k6 runs **inside the same VM** and calls order-service directly (`MODE=direct`), bypassing nginx and api-gateway |

Procedure for each run:

```bash
# 1. Fresh tickets for every run (N × 2,000 tickets), then export them for k6
tests/load/run.sh prepare -e SECTIONS=N
tests/load/export-tickets.sh <EVENT_ID>
# 2. After any service restart: warm up the JIT on a spare event, then wait until
#    rate(jvm_compilation_time_ms_total[60s]) / 1000 < 0.1 core for every service
tests/load/run.sh orders -e MODE=direct -e WARMUP=40 -e WARMUP_HOLD=180 -e STEPS=10 -e HOLD=10 -e REST=0
# 3. Right before the measured run: force a checkpoint so one doesn't start mid-run
docker exec postgres-master psql -U ticketing -d postgres -c CHECKPOINT
# 4. Measured run: 30 s warm-up at 5/s, then 30 s per step
tests/load/run.sh orders -e MODE=direct -e STEPS=100,150,200,250 -e HOLD=30 -e REST=0
```

Before running, also check macOS memory compression (`vm_stat`, the "Pages
occupied by compressor" line). About 3.5–4 GB is normal. At 6.5–7 GB every JVM
slows down badly (see run 10).

### 3. Runs

| Run | Start (UTC) | Saga ack mode | Steps (orders/s) | Conditions |
|---|---|---|---|---|
| 10 | 11:00 | MANUAL | 10 → 300 | Mac short on RAM: GC 3–8× slower, every service used 35–43% more CPU per request. Numbers worse than reality |
| A | 11:17 | MANUAL_IMMEDIATE | 100 → 250 | Clean |
| B | 11:25 | MANUAL | 100 → 250 | A Postgres checkpoint started in the 200/s step |
| B2 | 11:30 | MANUAL | 100 → 250 | CHECKPOINT forced first; a browser was reopened during the 150/s step |

### 4. Theoretical ceiling per resource

**Formula (utilization law).** A resource has `c` servers: cores, listener
threads or connections. Each order uses `D` seconds of it. A resource cannot be
more than 100% busy, so:

```
throughput × D ≤ c    →    max throughput = c / D
```

The whole system's ceiling is the resource with the smallest `c / D`. `D` was
measured in run B's 100/s step, before contention set in, so these ceilings are
**optimistic**.

| Resource | c | D per order | Ceiling |
|---|---|---|---|
| **VM CPU** (all containers, including Postgres, Kafka, k6) | 8 vCPUs | 25.2 ms CPU | **317 orders/s** |
| Listener `ticket.cmd` (ticket-service) | 10 threads | 2 messages × 7.5 ms | ~560 orders/s |
| Listener `order.confirmed` (order-service) | 3 threads | 3.7 ms | ~650 orders/s |
| Listener `ticket.confirmed` (saga) | 3 threads | 3.2 ms | ~760 orders/s |
| Listener `payment.succeeded` (saga) | 3 threads | 3.0 ms | ~800 orders/s |
| Listener `order.created` (saga) | 3 threads | 2.9 ms | ~850 orders/s |
| Listener `payment.cmd` (payment-service) | 3 threads | 3.0 ms | ~850 orders/s |
| Other listeners on the saga path | 3 threads | 2.3–2.5 ms | ~1,000–1,100 orders/s |
| Saga DB pool | 10 conns | 7.8 ms held | ~1,280 orders/s |
| Payment DB pool | 10 conns | 6.5 ms | ~1,530 orders/s |
| Order DB pool | 10 conns | 4.0 ms | ~2,500 orders/s |
| Ticket DB pool | 20 conns | 3.8 ms | ~5,300 orders/s |

**Why a listener doesn't reach `c × 1000 / ms`.** A topic's 10 partitions split
across 3 threads as 4 + 3 + 3. The thread holding 4 partitions gets ~41% of the
messages and fills up first. For `order.created`, the ceiling is
1000 / 2.87 / 0.41 ≈ 850 orders/s, not 3 × 1000 / 2.87 ≈ 1,045. On `ticket.cmd`
each thread holds one partition, and the busiest gets ~12% of the messages
because keys don't hash perfectly evenly.

**Where the CPU per order goes** (run B, 100/s step):

| Process | CPU ms per order |
|---|---|
| saga-orchestrator | 3.9 |
| order-service | 2.3 |
| ticket-service | 1.9 |
| payment-service | 1.8 |
| reservation-service | 1.2 |
| pricing-service | 1.0 |
| **6 JVMs total** | **12.0** |
| Outside the JVMs: Postgres, Kafka, Redis, k6, Docker | 13.2 |
| **Whole VM** | **25.2** |

Each order also makes ~16.7 Postgres commits: saga_db 6.0 · payment_db 3.8 ·
ticket_db 3.0 · order_db 2.0 · pricing_db 1.0 · reservation_db 1.0.

### 5. Why the real ceiling is only ~250–260 orders/s

- The VM's 8 vCPUs are all 8 of the Mac's cores, including 2 much slower
  efficiency cores. macOS shares them too: WindowServer, Spotlight and
  siriinferenced all took CPU during the runs.
- In the 250/s step (run B) the VM used ~6.5 cores while the Mac's load average
  was 11 on 8 cores. More processes were waiting for CPU than there were cores.
- With ~6.5 usable cores: 6.5 / 0.0252 ≈ **258 orders/s**, which matches the
  measured saturation point.

CPU contention makes each message slower even though the code doesn't change.
The saga's `order.created` listener in run B:

| Load | ms per message | VM CPU |
|---|---|---|
| 100/s | 2.9 | 2.5 cores |
| 150/s | 6.5 | 5.0 cores |
| 250/s | 12.6 | 6.5 cores |

At 250/s: 238 messages/s × 12.6 ms ≈ 3 busy threads, so all 3 threads are 100%
busy (Little's law). This listener builds lag first because it has only 3
threads, but the root cause is the shared CPU running out.

Saturated throughput of `order.created` in the 250/s step:

| Run | Ack mode | messages/s | ms per message |
|---|---|---|---|
| 8 (earlier, quieter machine) | MANUAL_IMMEDIATE | 224 | 12.3 |
| A | MANUAL_IMMEDIATE | 143 | 21 |
| B | MANUAL | 238 | 12.6 |
| B2 | MANUAL | 214 | 13.9 |

### 6. How long an order waits

The wait is measured from order creation (`orders.created_at`) to the order
becoming CONFIRMED (`orders.updated_at`). There are two kinds of wait:

- **Wait by design.** The fake payment gateway (`SimulatedPaymentGateway`)
  declines 20% of charge attempts. Payment tries at most 3 times, pausing 5 s and
  then 15 s between tries (`PaymentService.BACKOFF_S`). So ~20% of orders wait
  ≥ 5 s longer and ~4% wait ~20 s longer, even on an idle system. That is why p95
  over all orders is always ≥ 5.4 s and p99 always ≥ 20.5 s.
- **Wait caused by the system.** The table below counts only orders whose payment
  succeeded on the first try (`payments.attempt_count = 1`). Each cell is
  p50 / p95 in seconds:

| Load | A | B | B2 | 10 |
|---|---|---|---|---|
| ≤ 100/s | 0.2 / 0.3 | 0.2 / 0.3 | 0.2 / 0.3 | 0.2 / 0.3 |
| 150/s | 0.2 / 0.4 | 0.3 / 0.8 | 1.4 / 5.5 ⚠ | 0.5 / 2.3 |
| 200/s | 0.8 / 5.2 | 6.8 / 16.1 ⚠ | 0.7 / 1.6 | 4.4 / 16.6 |
| 250/s | 10.7 / 22.3 | 9.4 / 24.2 | 4.5 / 13.2 | 25.3 / 50.9 |
| 300/s | – | – | – | 41.9 / 61.0 |

⚠ marks a step disturbed by something outside the system (see section 3).

Under overload, most of the wait happens **before the ticket is held**, in the
`order.created` queue. For example, in run A's 250/s step the order → reserved
leg had a p50 of 8.8 s out of a 10.7 s total p50.

HTTP response time of `POST /api/orders`, p95 in ms:

| Load | A | B | B2 |
|---|---|---|---|
| 100/s | 8 | 12 | 17 |
| 150/s | 17 | 31 | 1,450 ⚠ |
| 200/s | 33 | 910 ⚠ | 42 |
| 250/s | 386 | 73 | 50 |

The last order placed in each run finished 33 s (A), 34 s (B), 29 s (B2) and
69 s (run 10) after it was placed. These figures may include a 20 s payment
retry wait. The p50 of the last 200 orders was 12.7 / 11.2 / 6.4 / 40.1 s.

### 7. When load exceeds the ceiling

Every second, `(load − capacity)` more messages join the queue, and a later
order waits for everything ahead of it:

```
extra wait of the last order ≈ (load / capacity − 1) × overload duration
```

Examples at a sustained 250/s:

| Capacity | After 1 min | After 10 min | After 1 h |
|---|---|---|---|
| 238/s (run B) | +3 s | +30 s | +3 min |
| 143/s (run A) | +45 s | +7.5 min | +45 min |

Checked against run B:
- The 200/s step stalled at 127/s and left ~2,200 messages behind.
- The 250/s step added ~360 more.
- ~2,550 / 238 ≈ 10.7 s. Measured p50: 9.4–11.2 s.

Once load drops below the ceiling, the backlog drains at `(capacity − load)`.
The formula treats capacity as fixed; in practice it can drop further once the
CPU runs out.

### 8. Errors and correctness

| Run | HTTP errors | FAILED orders |
|---|---|---|
| A | 0 / 21,154 | 163 (0.77%) |
| B | 0 / 21,153 | 157 (0.74%) |
| B2 | 1 / 21,140, plus 14 k6 iterations not sent in time during the stall | 173 (0.82%) |
| 10 | 0 / 36,457 | 304 (0.83%) |

- **FAILED orders match the designed rate exactly.** The fake gateway declines
  20% per attempt with at most 3 attempts, so the failure rate is 0.2³ = 0.8%. No
  order failed for any other reason.
- **Correctness held in every run.**
  - CONFIRMED orders = CONFIRMED tickets = SUCCESS payments = distinct tickets,
    so no ticket was sold twice.
  - FAILED orders = FAILED payments.
  - No ticket hold expired.
  - No order was left stuck once the queues drained.
- **Why overload doesn't cause errors.** `POST /api/orders` writes the order and
  returns 201 right away; the rest runs asynchronously through Kafka. The backlog
  sits on Kafka's disk, and offsets are committed only after a message is
  handled. So no message is lost and no service runs out of RAM.

### 9. What would break under a long overload

Not tested; inferred from the code:

1. **HTTP shares the CPU.** Before returning 201, `POST` calls ticket-service and
   reservation-service for checks and then writes to order_db. If the CPU stays
   exhausted, this slows down until it times out, which is a real error. The
   first signs already showed up in B2.
2. **The 120 s ticket hold.**
   - `reservedUntil` = hold time + 120 s. Past that, payment won't charge and the
     order FAILS with `TICKET_HOLD_EXPIRED` (see `TicketReleaseWatchdog`).
   - Today the queue sits before the hold, so the clock isn't running while an
     order waits.
   - If the bottleneck moves past the hold, overload turns into FAILED orders.
     For example, raising `order.created` concurrency would shift the queue to
     `ticket.cmd` or payment.
3. **The saga catches errors and still acks.**
   - When a handler throws, `SagaEventConsumer` logs it and still calls
     `ack.acknowledge()`. The event is skipped and the saga is stuck.
   - The saga DB pool has 10 connections, and a thread waits at most 5 s for one
     (`connection-timeout: 5000`). The pool is shared by 11 listeners × 3 threads
     = 33 threads.
   - Raising concurrency to 10 makes that 110 threads. Waits over 5 s become far
     more likely, and then events are really lost.
   - This has not happened in any run.
4. **Real users.** If an order stays PENDING for minutes, users click again or
   leave. Clicking again adds even more load.

### 10. Not yet measured or not certain

- **CPU wait vs Postgres WAL write (fsync) wait is not separated.** Postgres has
  no computed ceiling either: at 250/s, ~4,200 commits/s go through one WAL.
  Postgres groups many commits into one write, so there is no simple hard limit.
- **CPU per order varies between runs.** At the same 100/s, run A used 31.2 ms
  and run B 25.2 ms. Unchanged services varied too, so part of this is noise
  from the machine. The CPU ceiling is therefore somewhere around 255–317
  orders/s (on 8 vCPUs).
- **The effect of MANUAL ack mode is not certain.** B and B2 beat A, but run 8,
  with the old mode on a quieter machine, also reached 224 messages/s.
- **No overload longer than 60 s** has been tested.
- **k6 runs in the same VM**, so the system's own ceiling is slightly higher.

### 11. How to recompute

Take every quantity from Prometheus over one step's 30 s window, then divide by
that step's orders/s:

| Quantity | PromQL |
|---|---|
| Orders/s | `sum(increase(spring_kafka_listener_seconds_count{instance="saga-orchestrator:8084",name=~".*#<N>-.*"}[30s])) / 30` |
| CPU of one service (cores) | `avg_over_time(process_cpu_usage[30s]) * 8` |
| CPU of the whole VM (cores) | `avg_over_time(system_cpu_usage{instance="saga-orchestrator:8084"}[30s]) * 8` |
| Busy listener threads | `increase(spring_kafka_listener_seconds_sum[30s]) / 30`, grouped by `name` |
| Busy DB connections | `increase(hikaricp_connections_usage_seconds_sum[30s]) / 30` |
| Postgres commits per second | `sum by (datname) (rate(pg_stat_database_xact_commit[30s]))` |

Two notes:
- `#<N>` is the container number of the saga's `order.created` listener. It
  changes on every restart; find it in the saga log, on the line
  `Adding newly assigned partitions: order.created-`.
- Saga and payment metrics carry no `application` label, so filter them by
  `instance`.

Wait times come from order_db (`orders.created_at`, `orders.updated_at`). To keep
only orders paid on the first try, use `payments.attempt_count` in payment_db.

### 12. Ways to raise the ceiling

- **Use less CPU per order.** Going from 25 ms to 20 ms raises the ceiling by
  ~25%. Start by finding where the 13 ms outside the JVMs goes.
- **Add CPU**, with a bigger machine or by spreading services over several
  machines. More replicas on the same machine won't help, because they share its
  CPU. The *Horizontal scaling* table below assumes each pod has its own CPU.
- **Raising listener concurrency** only raises the listener's ceiling; it cannot
  pass the CPU ceiling. Do it after fixing 9.3, and watch expired holds (9.2)
  while doing it.
- **Reject early**: a rate limiter at the gateway returning 429, or a virtual
  waiting room, keeps the system below its ceiling.

---

## Where the bottleneck sits

```
Redis read       <  1 ms
Kafka roundtrip  1–2 ms
DB transaction   5–15 ms     ← actual bottleneck
Payment gateway  50–200 ms   ← OFFLOADED to watchdog, off consumer thread
```

Originally bottlenecked at the payment gateway because `gateway.charge() +
Thread.sleep()` ran on the Kafka consumer thread, freezing the partition.
Refactored to a claim-lease pattern in
[`PaymentRetryWatchdog`](../payment-service/src/main/java/com/ticketing/payment/watchdog/PaymentRetryWatchdog.java) —
consumer throughput jumped from ~15 → ~300 msg/s per partition.

---

## Horizontal scaling — pure ops, no code change

Every service is stateless at the JVM level (state lives in Postgres / Redis /
Kafka), so adding replicas is a Kafka rebalance:

| Action         | How                                                                 | Effect                                |
| -------------- | ------------------------------------------------------------------- | ------------------------------------- |
| Scale-out (HA) | `docker compose up -d --scale ticket-service=3`                     | Same throughput, 2-pod loss tolerance |
| Scale-up (TPS) | Bump partitions in `create-topics.sh` (idempotent), then scale pods | Linear up to partition count          |
| More DB reads  | Add a second `postgres-slave` + update routing                      | 2× read QPS                           |
| More Redis ops | Switch to Redis cluster (3 master + 3 replica)                      | 100k → 1M ops/s                       |

**Hard constraint:** `partitions ≥ total_consumer_threads` per service. The
`ensure_partitions` helper in `create-topics.sh` is idempotent so bumps
don't require redeploy.

---

## Why partitions = 10 even when consumers run with `concurrency=3`

Kafka allows a single consumer thread to read from multiple partitions, so 3
threads on a 10-partition topic isn't waste — each thread serves 3-4
partitions, round-robined. Pre-provisioning 10 gives us:

1. **A scaling ceiling.** Adding pods later increases consumer threads up to
   the partition count without re-sharding the topic.
2. **No need to re-key.** Raising the partition count later would change
   which partition each `orderId` hashes to, breaking per-order ordering
   during the transition. Picking 10 up front avoids ever doing that.
3. **Uniformity.** ticket.cmd's hot consumer actually uses all 10; we
   apply the same count to every saga-flow topic so partition counts
   don't vary per topic.

Two topics intentionally stay at 1 partition: `payment.dlq` (chronological
DLQ replay) and `auth.security.alert` (global ordering for forensics).

---

## Consumer concurrency and stalls — the slow-lane design

A common question: with `concurrency=3` on the typical listener, doesn't a
single stuck thread (Postgres connection wait, GC pause, network hang) drop
that listener to 66 % throughput? Yes — and that's the intended shape of
the failure mode, not a defect.

### Concurrency is per `@KafkaListener`, not per service

Each annotated listener gets its own container; the container factory's
concurrency setting applies per container. So saga-orchestrator's 11
listeners × 3 threads = 33 total consumer threads, but each individual
listener is still a 3-thread pool. A thread stuck inside the
`TICKET_RESERVED` listener costs 1/3 of *that listener's* throughput; the
adjacent `PAYMENT_SUCCEEDED` listener (different container, different
threads) keeps going at full rate.

### Why one listener (`ticket.cmd`) bumps to 10 and everything else stays at 3

`ticket.cmd` is the hot path: every order goes through it three times
(Reserve / Confirm / Release), it's the most contended topic, and a stall
there visibly slows checkout. We give it one thread per partition (10 of
10) so each partition has dedicated capacity. Every other listener handles
lower per-listener volume; 3 threads each owning ~3-4 partitions of a
10-partition topic is enough headroom, and over-provisioning consumer
threads wastes memory and connection-pool slots.

### What "stuck" actually does

When one thread of a 3-thread listener stalls:

| Effect | What happens |
| ------ | ------------ |
| The ~3-4 partitions assigned to that thread | Stop being processed entirely |
| The other ~6-7 partitions on the other threads of the same listener | Keep flowing at full rate |
| That listener's throughput | Drops to roughly 2/3 of nominal |
| Consumer lag | Builds monotonically on the stuck partitions of that one topic |
| Other `@KafkaListener`s on the same service | Unaffected — separate containers, separate threads |
| Other services / the user-facing POST | Unaffected |

It's a deterministic, scoped degradation — a **slow lane**, not a full
outage. The user-facing `POST /api/orders` doesn't move because the saga is
async under it; the symptom surfaces as "my order is PENDING for longer
than usual" on the tracker page.

### Why a stuck thread can't cascade into a full outage

Five properties combine so the 66 % drop is the worst case, not a death-spiral
precursor:

1. **Tight transactional scope.** Handlers use `TransactionTemplate` around
   the actual UPDATE, not `@Transactional` on the whole method. Connections
   are checked out for ~5 ms per message, so the consumer pool can't
   exhaust the connection pool from contention.
2. **Non-blocking concurrency primitives.** SETNX + `@Version` instead of
   `SELECT … FOR UPDATE`. Application-level hot-row contention cannot park
   a thread — only genuine infrastructure trouble can.
3. **`next_retry_at` for slow downstreams.** Payment retries don't sit on
   the consumer thread waiting for backoff. The handler stores
   `status=PENDING_RETRY, next_retry_at=now+backoff`, acks the message, and
   a `@Scheduled` job picks the retry up on its own threadpool.
4. **DLQ on retry exhaustion.** When payment retries run out, the message
   moves to `payment.dlq` for human inspection. The consumer doesn't loop
   forever on a permanently broken message.
5. **Watchdogs as the time bound.** Even if a saga genuinely wedges, the
   stuck-reservation watchdog releases the ticket within 60-120 s, so the
   stall is bounded in *time* rather than just *space*.

### When you'd diverge from this design

Three signals would push toward something different:

| Signal | What to do |
| ------ | ---------- |
| Lag grows during normal load (not stalls) | Bump partition count + consumer concurrency; cheapest scale knob |
| Handler genuinely needs to wait on slow I/O | Reactive consumer (`reactor-kafka`) so one thread handles many in-flight messages; cost is reactive-everywhere |
| Single hot key creates partition skew | Add a sharding suffix to the key; cost is losing strict per-original-key ordering |

Nothing in the current load profile triggers any of those. The 66 % drop on
a stalled thread is acceptable because it's bounded, visible (lag metric
spikes on one partition), and recoverable — the slow-lane shape we
designed for.

---

## Cross-instance synchronization

Two pods consuming different partitions can race on the same `orderId` or
the same DB row. Every such race closes at a **durable boundary** — DB,
Kafka, or Redis. **All mechanisms are non-blocking** — no
`SELECT … FOR UPDATE`, no app-level `synchronized` blocks. Both would tie
up Kafka consumer threads, and per-listener thread counts are sized tight
(3 per listener everywhere, 10 on the one hot `ticket.cmd` listener), so a
parked thread is a visible loss of capacity on that listener's topic.

| Mechanism                             | Closes which race                                       |
| ------------------------------------- | ------------------------------------------------------- |
| Redis `SETNX` distributed lock        | Two pods racing to reserve the same ticket; two pods promoting the same waitlist head |
| Optimistic `@Version` on entities     | Belt-and-suspenders: catches concurrent UPDATE if Redis fails or its TTL expires mid-flight |
| UNIQUE partial index                  | DB-level overselling / double-listing                   |
| Kafka consumer-group assignment       | Two pods consuming the same partition (broker enforced) |
| `orderId` partition key               | `Release` overtaking `Reserve` across pods              |
| Claim-lease (`nextRetryAt` window)    | Two payment pods double-charging the same payment       |
| Write-through saga state (PG → Redis) | Lost progress on Redis flush or pod restart             |
| Idempotency (sagaId / payment state)  | Duplicate processing on Kafka redelivery                |
| `order-intent:{ticketId}` SETNX       | Many users racing `POST /api/orders` on the same ticket — 19 of 20 fast-fail in <1 ms before DB or Kafka touch |
| order-service local Caffeine cache    | Same-pod retry where a recent `ticket.reserved` event already propagated — rejected in µs, no Redis call |

---

## Cache stampede protection (read paths)

Hot read paths use `@Cacheable(sync = true)` so concurrent misses on the
same key coalesce into a single backend lookup per JVM. Without this, a
TTL expiry on a popular key can cause N concurrent requests to all hit
the underlying source (DB, ES, downstream HTTP) simultaneously — the
classic "thundering herd."

```
With sync=true (measured on /api/search/events/suggest):
  10 concurrent GET on a fresh key  →  3 misses + 9 hits
  effective backend calls: 1                    ← coalesced

Without sync (naive @Cacheable):
  10 concurrent GET on a fresh key  →  10 misses
  effective backend calls: 10                   ← stampede
```

Applied across:

| Service | Method | Backend protected |
|---|---|---|
| ticket-service | `getTicket`, `getTicketsByEvent` | Postgres |
| ticket-service | `PricingClient.getCurrentMultiplier` | pricing-service HTTP |
| pricing-service | `getRule` | Postgres |
| pricing-service | `TicketValidationClient.getTicketSummary` | ticket-service HTTP |
| search-service | `EventSearchService.suggest` | Elasticsearch |
| order-service | `getOrder` | Postgres |
| payment-service | `getPaymentByOrderId` | Postgres |
| secondary-market-service | `getListingsByEvent` | Postgres |

Coalescing is **per-JVM**, not cross-JVM. With 3 pods of one service on a
fresh cache, you might see 3 backend calls instead of 1 — still a
30× reduction vs the un-protected case at typical pod counts. Cross-JVM
coordination via Redis SETNX is overkill at the current scale; the
sync-per-JVM gain dwarfs the cross-pod residual.

**Trade-off Spring imposes**: `sync=true` is incompatible with `unless`.
Two affected annotations had `unless` removed because the negative-skip
behaviour was already handled by Spring's `Optional<T>` unwrap (empty
Optionals never enter the cache regardless of the `unless` clause), or
the return type made the guard dead-code-defensive. Where `condition`
filtering is load-bearing (e.g. `EventSearchService.suggest`'s admission
filter for cache-pollution defence), it's kept alongside `sync=true`.
