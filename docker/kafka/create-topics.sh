#!/bin/bash
set -e

# ============================================================================
#  Kafka topic provisioning for the ticketing platform
# ============================================================================
#  Runs once at stack startup (kafka-init service in docker-compose).
#  Idempotent: safe to re-run; --if-not-exists skips existing topics, and the
#  ensure_partitions block at the end only raises partition counts (never
#  lowers — Kafka doesn't allow that).
#
#  ── Partitioning strategy ──────────────────────────────────────────────────
#  Every saga-flow topic has 10 partitions to match concurrency=10 on each
#  consumer.  Records are keyed by orderId, so all events for a given order
#  land on the same partition and are processed sequentially by one consumer
#  thread — strict per-order ordering without application-level locking.
#
#  Capacity math: 10 threads × ~200 msg/s ≈ 2k msg/s per service per pod.
#  Scaling further is horizontal (more pods) — the partition cap is what
#  determines the ceiling for a single consumer group.
#
#  Two topics keep 1 partition on purpose:
#    • payment.dlq         — chronological DLQ replay across all orders
#    • auth.security.alert — global ordering for security forensics
#
#  ── Unified command topics ─────────────────────────────────────────────────
#  Ticket and payment services each accept ALL commands on one topic, not
#  one topic per command type.  See README for the full rationale; the short
#  version is:
#    ticket.cmd   carries Reserve / Confirm / Release   keyed by orderId
#    payment.cmd  carries Charge / Cancel               keyed by orderId
#  This way a Release can never overtake its preceding Reserve, and a Cancel
#  can never overtake its preceding Charge — they share a partition.
# ============================================================================

KAFKA=kafka:9092
PARTITIONS=10
REPLICATION=1

# ---------------------------------------------------------------------------
# create_topic — create a topic if it doesn't exist yet.
#   $1  topic name
#   $2  partition count  (default: $PARTITIONS)
# ---------------------------------------------------------------------------
create_topic() {
  local topic=$1
  local partitions=${2:-$PARTITIONS}
  echo "Creating topic: $topic (partitions=$partitions)"
  kafka-topics --bootstrap-server $KAFKA \
    --create --if-not-exists \
    --topic "$topic" \
    --partitions "$partitions" \
    --replication-factor $REPLICATION
}

# ---------------------------------------------------------------------------
# ensure_partitions — idempotently raise the partition count of an existing
#   topic.  Kafka only allows increasing; alter is silently skipped when the
#   topic already has >= the requested count.
#   $1  topic name
#   $2  desired partition count  (default: $PARTITIONS)
# ---------------------------------------------------------------------------
ensure_partitions() {
  local topic=$1
  local partitions=${2:-$PARTITIONS}
  kafka-topics --bootstrap-server $KAFKA \
    --alter \
    --topic "$topic" \
    --partitions "$partitions" 2>/dev/null || true
}

echo "Waiting for Kafka to be ready..."
sleep 5

# ── Ticket domain ────────────────────────────────────────────────────────────
# Commands (unified):
create_topic "ticket.cmd"                 # Reserve / Confirm / Release, keyed by orderId
# Events:
create_topic "ticket.reserved"
create_topic "ticket.released"
create_topic "ticket.confirmed"

# ── Order domain ─────────────────────────────────────────────────────────────
create_topic "order.created"
create_topic "order.confirmed"
create_topic "order.failed"
create_topic "order.cancelled"
create_topic "order.price.changed"
create_topic "order.price.confirm"
create_topic "order.price.cancel"

# ── Pricing domain ───────────────────────────────────────────────────────────
create_topic "pricing.lock.cmd"
create_topic "pricing.locked"
create_topic "pricing.price.changed"
create_topic "pricing.failed"
create_topic "price.updated"              # keyed by eventId — fan-out to SSE clients

# ── Payment domain ───────────────────────────────────────────────────────────
# Commands (unified):
create_topic "payment.cmd"                # Charge / Cancel, keyed by orderId
# Events:
create_topic "payment.succeeded"
create_topic "payment.refunded"
create_topic "payment.failed"
create_topic "payment.dlq" 1              # 1 partition — chronological DLQ replay

# ── Reservation queue ───────────────────────────────────────────────────────
create_topic "reservation.promoted"       # keyed by ticketId

# ── Notification ─────────────────────────────────────────────────────────────
create_topic "notification.send"

# ── Auth / security ──────────────────────────────────────────────────────────
create_topic "auth.security.alert" 1      # 1 partition — global ordering for forensics

# ── Event lifecycle ──────────────────────────────────────────────────────────
create_topic "event.status.changed"       # keyed by eventId

# ── Event search index sync ──────────────────────────────────────────────────
# Carries full searchable payload of an Event from ticket-service (Postgres,
# source of truth) to search-service (Elasticsearch derived index).
# Keyed by eventId so all updates for one event land on the same partition
# and are applied to ES in producer-send order — prevents a stale upsert
# from overtaking a delete and resurrecting a cancelled event in search.
create_topic "event.search.indexed"       # keyed by eventId

# ── Event hotness signal ─────────────────────────────────────────────────────
# Published by ticket-service's EventHotnessWatchdog on HOT-flag transitions
# only (NOT every tick — minimal traffic). Carries {eventId, hot, viewsPerMinute}.
# Consumed by order-service for cache pre-warm signal; future admin observability.
create_topic "event.hotness.changed"      # keyed by eventId

# ---------------------------------------------------------------------------
# Upgrade existing topics created with fewer partitions ($PARTITIONS = 10 now).
# ensure_partitions is a no-op when the topic already has >= the target count.
# Only relevant when reusing a Kafka volume from an older deploy: topics made
# when the default was 1 or 3 keep that count, since --if-not-exists skips them.
# A load test (2026-12-06) found ticket.cmd at 3: only 3 of ticket-service's 10
# consumer threads had a partition to read.
#
# Raise counts only while no order is in flight: records are keyed by orderId,
# and more partitions send an order's next command to a different partition
# than its earlier ones, so a Release could overtake its Reserve. Restart the
# services afterwards so producers and consumers see the new partitions at once
# instead of after their metadata refresh (up to 5 min).
# ---------------------------------------------------------------------------
echo "Ensuring partition counts on existing topics..."

# Saga-flow topics — $PARTITIONS, like the topics created above
for topic in \
    ticket.cmd ticket.reserved ticket.released ticket.confirmed \
    order.created order.confirmed order.failed order.cancelled \
    order.price.changed order.price.confirm order.price.cancel \
    pricing.lock.cmd pricing.locked \
    pricing.price.changed pricing.failed price.updated \
    payment.cmd payment.succeeded payment.refunded payment.failed \
    reservation.promoted notification.send \
    event.status.changed event.search.indexed event.hotness.changed; do
  ensure_partitions "$topic"
done

# Single-partition topics — do NOT alter these:
#   payment.dlq         — chronological DLQ replay
#   auth.security.alert — global ordering for forensics

echo "All topics created/verified successfully"
kafka-topics --bootstrap-server $KAFKA --list
