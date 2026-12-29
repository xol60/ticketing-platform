# Payment Service

**Port:** 8087

Handles payment charging and refunds as part of the saga flow. The Kafka consumer thread
never blocks on the external gateway — the worker threads of **`PaymentRetryWatchdog`**
call the gateway off the Kafka threads and retry with backoff. On unrecoverable failure, the event
is routed to a Dead Letter Queue. All operations are idempotent.

---

## Responsibilities

- Receive `PaymentChargeCommand` and `PaymentCancelCommand` on the unified `payment.cmd` topic
- Persist payment intent quickly (consumer thread returns in ~3 ms)
- Charge via the external gateway from the watchdog's worker threads (8 by default)
- Publish `payment.succeeded` / `payment.failed` / `payment.refunded` back to the saga
- Route unrecoverable failures (after retries exhausted) to `payment.dlq` + admin alert

---

## Internal architecture

```
PaymentCommandConsumer  (Kafka: payment.cmd)
  └─ PaymentService.processPayment(cmd)        — Charge command
        ├─ idempotency check (existing payment for orderId?)
        ├─ INSERT payments { status=PENDING, nextRetryAt=now }
        └─ return ~3 ms  →  consumer thread released

  └─ PaymentService.cancelPayment(cmd)         — Cancel command
        ├─ load payment; if SUCCESS → mark REFUND_REQUESTED → a worker refunds it
        └─ if still PENDING → mark CANCELLATION_REQUESTED → the watchdog ends it FAILED, uncharged

PaymentRetryWatchdog  (SmartLifecycle: N worker threads for the life of the app)
  └─ N workers (payment.watchdog.workers, default 8), each looping on its own;
     nothing due → sleep payment.watchdog.idle-poll-ms (200) and look again:
        PaymentService.processNextDue()
        ├─ TX 1: lockNextDue(now) — SELECT … FOR UPDATE SKIP LOCKED LIMIT 1
        │        (partial index idx_payments_retry_due; other workers skip this row)
        │        CANCELLATION_REQUESTED → FAILED, uncharged
        │        past chargeDeadline    → FAILED (TICKET_HOLD_EXPIRED) + payment.failed
        │        (both only if no charge is in doubt; else gateway.find() first, see below)
        │        REFUND_REQUESTED       → claim-lease, gateway.refund(), then REFUNDED
        │        otherwise claim-lease (set nextRetryAt = now + 30s) — survives pod crash
        │                  and charge_in_doubt = true
        ├─ gateway.charge(orderId, attempt)  — off Kafka thread, no DB connection held
        └─ TX 2: charged   → SUCCESS, (after commit) publish payment.succeeded
                 charged but cancelled meanwhile → REFUND_REQUESTED
                 declined, attempts < MAX → schedule next backoff (5s, 15s)
                 declined, attempts ≥ MAX → mark FAILED + payment.dlq + admin alert
                 no answer → stays in doubt, ask again in 5s under the same attempt number
```

### Why the watchdog matters

The original design called `gateway.charge() + Thread.sleep(retry_backoff)` directly
inside the Kafka consumer thread. With 3 consumer threads (`concurrency=3`) blocking
on 1–7 seconds of sleep, the **entire `payment.cmd` partition froze**. After moving the
gateway call to the watchdog:

| Metric                          | Before    | After    |
| ------------------------------- | --------- | -------- |
| Per-partition consumer throughput | ~15 msg/s | ~300 msg/s |
| Tail-latency p99 (other orders) | 5–7 s     | < 200 ms |

### Claim-lease pattern

A worker takes a payment with `SELECT … FOR UPDATE SKIP LOCKED`, so two workers (in this
pod or another) never take the same row at the same moment. Before that transaction
commits, it sets `nextRetryAt = now + 30s`. This is a **lease**: the row is not due again
while the gateway call runs, and if the pod crashes mid-charge, the row becomes due again
after 30 seconds. The lease must be longer than the slowest gateway call.

`@Version` covers the other race: a cancel and a worker saving the same row at once. The
one that commits second fails the version check and runs again on the new state
(`inTxRetryingOnConflict`), so a cancel is never lost.

### No answer is not a no

The gateway and our database cannot commit together: a timeout, a crash or a failed
commit can leave a charge made and not written down. Three things keep the money right:

- **`charge_in_doubt`** is committed before a charge is sent and cleared only by the commit
  that records the answer. Still set when a worker takes the row again = the answer was lost.
- **The attempt number is the idempotency key.** A charge in doubt is asked for again as the
  same (order, attempt), which the gateway answers without charging twice. Only a declined
  card gets a new number.
- **Ask before ending.** If the charge is no longer wanted (cancelled, hold over),
  `gateway.find()` says whether it was made: made → refund, never made → FAILED. While the
  gateway cannot be reached the payment stays open.

Refunds follow the same rule: `REFUND_REQUESTED` is committed first, workers call
`gateway.refund()` every 30s until it goes through, and only then is the row `REFUNDED`.

### Idempotency

Before saving, `processPayment` checks whether a payment record already exists for
`orderId`. If one does (Kafka at-least-once redelivery), the command is skipped whatever
the record's status: no reset, no new charge, nothing re-published. The worker that
settles the payment sends its event.

### DLQ (Dead Letter Queue)

After `MAX_ATTEMPTS=3` failures (configurable backoff: 5 s, 15 s), the payment is marked
FAILED and the event is republished to `payment.dlq` (single partition for global
chronological replay). `notification-service` consumes the DLQ and sends an admin alert.

---

## API endpoints

| Method | Path                            | Auth | Description                   |
| ------ | ------------------------------- | ---- | ----------------------------- |
| `GET`  | `/api/payments/{orderId}`        | Yes  | Get the payment of the caller's own order; 404 otherwise |
| `GET`  | `/api/payments/{orderId}/status` | Yes  | Get only its status, same rule |
| `GET`  | `/internal/payments/{orderId}`   | No (network boundary; nginx forwards only `/api/`) | Plain `PaymentResponse` or 404; saga-orchestrator asks when `payment.succeeded`/`failed` never arrived |

Both read a Redis copy first (`payment:view:{orderId}`, 5 min), else the read replica.
SUCCESS, FAILED, REFUND_REQUESTED and REFUNDED are copied; PENDING and
CANCELLATION_REQUESTED are always read from the database. A status change writes the copy after its commit, and the copy
keeps the row's `@Version`: an older write never replaces a newer one, so a late
reader cannot put SUCCESS back over REFUNDED (`PaymentReadCache`).

---

## Kafka topics

| Topic               | Direction | Carries                                            | Partitions |
| ------------------- | --------- | -------------------------------------------------- | ---------- |
| `payment.cmd`       | Subscribe | PaymentChargeCommand / PaymentCancelCommand (unified, orderId key) | 10 |
| `payment.succeeded` | Publish   | PaymentSucceededEvent (with PAY-xxx reference)     | 10         |
| `payment.failed`    | Publish   | PaymentFailedEvent — saga compensates              | 10         |
| `payment.refunded`  | Publish   | PaymentRefundedEvent (after Cancel)                | 10         |
| `payment.dlq`       | Publish   | PaymentFailedEvent (retries exhausted)             | **1**      |
| `notification.send` | Publish   | NotificationSendCommand (admin alert on DLQ)       | 10         |

Single-partition `payment.dlq` preserves strict chronological ordering across all orders
so admins can reconstruct the failure timeline.

---

## Normal flow

```
1. Saga → payment.cmd PaymentChargeCommand { sagaId, orderId, userId, amount }
2. Consumer thread: idempotency check, INSERT payments(PENDING, nextRetryAt=now), return
3. A free watchdog worker (within ~200 ms; 8 workers, each looping on its own):
     ├─ TX: lock the row (FOR UPDATE SKIP LOCKED), claim lease (nextRetryAt = now + 30s)
     ├─ gateway.charge(orderId, attempt) → returns reference PAY-xxx
     └─ TX: UPDATE payments SET status=SUCCESS, payment_reference=PAY-xxx
4. After that commit: publish payment.succeeded → saga proceeds to confirm ticket
```

## Failure flows

### No answer (network timeout, gateway 5xx, crash, failed commit)

```
outcome unknown → charge_in_doubt stays true, nextRetryAt = now + 5s (after a crash: end of lease)
  → asked again under the SAME attempt number: the gateway returns its first answer
  → cancelled or past the hold meanwhile → gateway.find(): charged → refund, else → FAILED
```

This does not use up an attempt: until the ticket's hold ends, it is asked again.

### Declined card

```
declined → nextRetryAt = now + backoff → new charge under the next attempt number (5s, 15s)
  → third decline → publish payment.failed + payment.dlq + admin notification
```

Every decline is retried, including permanent ones (fraud block); a production version
could tell them apart and stop at the first.

### Refund (saga compensation after charge)

```
Saga → payment.cmd PaymentCancelCommand
  → if payment SUCCESS → REFUND_REQUESTED → worker: gateway.refund(reference), every 30s until
                         it goes through → REFUNDED → publish payment.refunded
  → if payment PENDING → mark CANCELLATION_REQUESTED → a worker ends it FAILED, uncharged
                         (or, if a charge is in flight and succeeds, refunds it)
```

### Duplicate command (Kafka redelivery)

```
PaymentChargeCommand arrives again for same orderId
  → existing payment found (any status)
  → command skipped: no new gateway call, nothing re-published
```

---

## Payment record schema

```sql
id                  UUID PRIMARY KEY
order_id            VARCHAR(255) NOT NULL UNIQUE
user_id             VARCHAR(255) NOT NULL
ticket_id           VARCHAR(255) NOT NULL
saga_id             VARCHAR(36)                        -- for watchdog → publisher path
trace_id            VARCHAR(64)
amount              NUMERIC(19,2) NOT NULL
status              VARCHAR(32)                        -- PENDING | SUCCESS | FAILED | CANCELLATION_REQUESTED | REFUND_REQUESTED | REFUNDED
attempt_count       INT  DEFAULT 0
next_retry_at       TIMESTAMPTZ                        -- when a worker may take it: now, end of backoff, or end of claim lease
charge_deadline     TIMESTAMPTZ                        -- end of the ticket hold; no charge starts after it (V4)
charge_in_doubt     BOOLEAN                            -- attempt sent, answer not recorded yet (V5)
payment_reference   VARCHAR(255)                       -- external transaction ID
failure_reason      VARCHAR(512)
version             BIGINT                             -- @Version optimistic lock
created_at, updated_at TIMESTAMPTZ

-- Partial indexes
idx_payments_retry_due  ON (next_retry_at) WHERE status IN ('PENDING', 'CANCELLATION_REQUESTED', 'REFUND_REQUESTED')  -- watchdog query (V5)
idx_payments_pending    ON (created_at)    WHERE status = 'PENDING'   -- admin view
idx_payments_success    ON (created_at DESC) WHERE status = 'SUCCESS' -- revenue reports
```

---

## Dependencies

- **PostgreSQL** (`payment_db`) — payment records + partial indexes
- **Redis** — copies of settled payments for the read API; master-sticky flags for read routing; the simulated gateway's memory
- **Kafka** — consume `payment.cmd`; publish `payment.succeeded`, `payment.failed`, `payment.refunded`, `payment.dlq`, `notification.send`
- **External payment gateway** — the interface `ExternalPaymentGateway`; for now `SimulatedPaymentGateway` (80% of charges succeed, answers remembered in Redis for 24 h). A real provider must accept an idempotency key and let us look a charge up
