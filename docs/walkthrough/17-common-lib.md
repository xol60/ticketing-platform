# B17 · `common-lib` and the spine every service stands on

2,133 lines, 48 files, and nothing in it is a feature. It is the four mechanisms
every other service inherits, plus the event contracts they speak to each other
with. Read it first or the eleven services below read as eleven unrelated
codebases.

Verified against a live stack on 2026-09-12: all 26 containers up, 12/12
services reporting `UP`.

---

## What is actually in here

| Package | Lines | What it settles |
| --- | --- | --- |
| `events/` | ~40 files | Every inter-service contract, plus `Topics` |
| `idempotency/` | 335 | HTTP exactly-once for POST, Redis-backed |
| `outbox/` | 291 | Kafka publish that survives a broker outage |
| `exception/` | ~200 | One error envelope and one error vocabulary |
| `observability/` | 74 | `traceId` header → SLF4J MDC |
| `datasource/` | 60 | Per-request master/slave override |
| `dto/ApiResponse` | 60 | The response envelope |
| `agent/Taxonomy` | 203 | The agent's eight dims (agent-only) |

---

## The trace that proves the tooling

Every later stop begins by tracing a real request. This is the check that the
pivot works at all:

```
POST http://localhost/api/auth/register        (nginx :80 → gateway → auth)
→ 201, response header X-Trace-Id: fd88fdc8-…
```

```
api-gateway   RequestLoggingFilter  method=POST path=/api/auth/register
                                    status=201 duration=1288ms userId=anon
                                    trace=fd88fdc8-…
auth-service  AuthService  traceId=fd88fdc8-…  User registered id=da01abf8-…
```

One id, minted at the edge, readable in both services. `MdcTraceFilter` is what
bridges header → MDC; without it the `%X{traceId}` in every service's log
pattern renders empty and cross-service reconstruction is impossible. It mints a
synthetic UUID when the header is absent, so a direct pod-to-pod call is still
pivotable, and clears MDC in a `finally` so the value cannot leak onto the next
request on a reused worker thread.

**Consequence for the walkthrough:** `docker logs <svc> | grep <traceId>` is the
primary instrument at every stop. Not reading code.

---

## Drift found

### The outbox is hybrid, and two documents disagree about it

`OutboxAwarePublisher` states its own position plainly:

> This is deliberately *not* the strict transactional-outbox pattern (which
> writes every event inside the business transaction). We accept a narrow
> event-loss window — process crash between business-tx commit and Kafka publish
> attempt — in exchange for skipping a DB write per published event in the happy
> path.

The algorithm is: send synchronously with a 2-second ack timeout; on **any**
exception, write one row to the service's `outbox_events` table in its own short
transaction, and let a scheduled drainer retry. The happy path adds **zero** DB
writes.

`docs/IDEMPOTENCY.md` calls this a "hybrid transactional outbox" — correct.
Anywhere it is described as a transactional outbox without that qualifier is
overclaiming: the guarantee is *at-least-once after the publish attempt starts*,
not *atomic with the business transaction*.

`ticket-service/README.md` does not mention the outbox at all, which is the
opposite problem — the one service that wires it up is the one that does not
document it.

### `search-service` had not compiled for 13 days

Commit `a7dc67c` (2026-08-30) added `priceMin`, `priceMax` and `ticketCount` to
`EventSearchIndexedEvent` so the agent could filter by price. It updated the
agent's tests. It did not touch `search-service`, the event's other consumer,
whose `EventIndexConsumerTest` still constructed the event with 15 arguments
against an 18-argument constructor.

Nothing caught it because `search-service`'s container image predated the change
and nobody rebuilt it — the running service was a pre-change binary. Fixed by
passing the three new values at both call sites.

Worth noting what the fix revealed: `EventIndexConsumer.toDocument` does **not**
map the three new fields. Search carries no price data even though the event now
delivers it, so the agent can filter by price and search cannot. That is a
capability gap, not a defect.

---

## Three decisions and what they ruled out

### `@JsonTypeInfo(use = Id.CLASS)` on `DomainEvent`

Every event carries its Java class name on the wire. Deserialisation needs no
registry and no switch on a type string.

The cost is explicit: **the fully-qualified class name is part of the wire
format**. Moving or renaming an event class is a breaking change for every
consumer, and a rolling deploy sees both names in flight. The alternative — a
`type` string plus a per-service mapping — trades that for a registry to keep in
sync. For a single-repo platform where all consumers deploy together, the class
name is the cheaper coupling.

Every event also carries `traceId` and `sagaId` in the base class, which is why
the pivot above works across Kafka and not merely across HTTP.

### Idempotency is enabled in exactly two services

`IdempotencyFilter` is `@ConditionalOnProperty` and only `order-service` and
`secondary-market-service` turn it on — the two services whose POSTs move money.
Everywhere else a duplicate POST is either harmless or already guarded by a
unique constraint.

Two details that are load-bearing:

**Keys are namespaced by `userId`, not global.** Two users can send the same key
with zero interference, and a malicious client can only collide with itself.

**Redis unreachable means pass through, not reject.** A Redis outage must not
fail checkout. Worst case is one duplicate per window per affected user; the
alternative is rejecting every checkout while Redis is down.

The third state is the interesting one: same key, *different* body hash returns
**422 `IDEMPOTENCY_KEY_REUSED`**. A replay is a cache hit; a key reused across
two different intents is a client bug, and answering it with the first response
would silently discard the second request.

### Read routing is a ThreadLocal override, not a annotation

`DataSourceRoutingContext` resolves in a fixed priority: explicit override →
transaction `readOnly` flag → master. The override exists for one case —
sticky-master immediately after a write, so a read-your-own-write does not race
replication lag. `ReplicationConsistencyAspect` in each service sets and clears
it.

Clearing is not optional: a leaked ThreadLocal pins every later request on that
worker thread to master, which looks like a performance problem rather than a
correctness one and is therefore hard to find.

---

## Two questions to have answers for

**"You said transactional outbox — is every event written inside the business
transaction?"**

No, and deliberately. It is a synchronous send with a 2-second ack timeout and
an outbox row written only on failure, so the happy path costs no extra DB
write. The window I accept is a process crash between the business commit and
the publish attempt. Strict transactional outbox closes that window at the price
of one write per event; at this platform's volume I chose the window. The
drainer makes everything that reaches the outbox at-least-once, and consumers are
idempotent, so redelivery is safe.

**"What happens if Redis dies mid-checkout?"**

Idempotency fails open — the request runs uncached and logs a WARN. The reasoning
is that the failure mode of failing closed is worse: every checkout rejected
while Redis is down, versus at most one duplicate per key window. Reservation is
a different story, because its queue *is* Redis — a Redis outage there is a
genuine outage, not a degradation, and that is stop 4's problem.

---

## State at the end of this stop

```
26/26 containers up · 12/12 services UP · whole reactor compiles with tests
fixed:  search-service/src/test/.../EventIndexConsumerTest.java  (3 new args)
open:   "transactional outbox" overclaims in prose outside docs/IDEMPOTENCY.md
open:   ticket-service/README.md does not document the outbox it owns
open:   search does not index priceMin/priceMax/ticketCount
next:   stop 1 — api-gateway + auth-service
```
