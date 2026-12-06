#!/usr/bin/env bash
# Reproduces the ticket-hold bug with ONE order whose payment is slow. No load.
#
# The slow payment: payment-service is frozen (docker pause) for SLOW seconds,
# starting right before the order is placed. The saga's "process payment"
# command then gets no answer for that long, as if the call to the payment
# gateway hung. Meanwhile the ticket's hold (reservedUntil = reserve time + 120 s)
# runs out and ticket-service's watchdog (every 60 s) is free to release it.
# Then payment-service is unfrozen and the order runs to its end.
#
# What must hold, however the bug gets fixed: nobody pays for a ticket they do
# not get.
#   PASS  order CONFIRMED, payment SUCCESS, the ticket CONFIRMED for this order
#   PASS  order FAILED/CANCELLED, payment FAILED (or never created): never charged
#   FAIL  anything else, e.g. charged, then refunded because the hold ran out,
#         or a payment left stuck in PENDING / CANCELLATION_REQUESTED
#   FAIL  also when the saga ignored ("No saga state found") the release of this order's ticket
#
#   tests/repro/slow-payment.sh <EVENT_ID>          SLOW=200  PRICE=100.00
#
# SLOW picks the moment payment-service comes back. The hold ends at +120 s; the
# watchdog releases at +180..240 s (60 s grace + its 60 s tick; before the fix
# +120..180 s). SLOW=200 failed before the fix on every run. To force one path:
#   SLOW=150  back after the hold ended, before any release: the charge deadline
#   SLOW=260  back after the release: the saga must have heard of it
# Keep SLOW under 300: past that the saga's own stuck-saga watchdog steps in.
#
# Exit 0 = pass, 1 = bug reproduced, 2 = the scenario could not run.
set -euo pipefail

event_id="${1:?usage: $0 <EVENT_ID>}"
SLOW="${SLOW:-200}"        # seconds payment-service stays frozen (see above)
PRICE="${PRICE:-100.00}"   # face price × 1.0 on the load-test event
uuid='^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'

die() { echo "KHÔNG CHẠY ĐƯỢC: $*" >&2; exit 2; }
sql() { docker exec postgres-master psql -U ticketing -d "$1" -tA -F'|' -c "$2"; }

[[ $event_id =~ $uuid ]] || die "EVENT_ID is not a UUID: $event_id"
[[ $(docker inspect -f '{{.State.Status}}' payment-service) == running ]] \
  || die "payment-service is not running"

ticket=$(sql ticket_db "SELECT id FROM tickets
                        WHERE event_id = '$event_id' AND status = 'AVAILABLE' LIMIT 1")
[[ $ticket =~ $uuid ]] || die "no AVAILABLE ticket left in event $event_id"

since=$(date -u +%Y-%m-%dT%H:%M:%SZ)   # for docker logs --since
start=$(date +%s)
elapsed() { printf '+%3ds' $(( $(date +%s) - start )); }

# ── 1. Make the payment slow ────────────────────────────────────────────────
# From here on payment-service gets unfrozen whatever happens (error, Ctrl-C).
trap 'docker unpause payment-service >/dev/null 2>&1 || true' EXIT
trap 'exit 130' INT TERM
docker pause payment-service >/dev/null
echo "$(elapsed)  payment-service đóng băng ${SLOW}s"

# ── 2. One order, straight to order-service (as the gateway would send it) ──
body=$(docker exec order-service wget -q -O - -T 30 \
  --header 'Content-Type: application/json' \
  --header 'X-User-Id: repro-slow-payment' \
  --header "X-Trace-Id: repro-slow-payment-$start" \
  --post-data "{\"ticketId\":\"$ticket\",\"requestedPrice\":\"$PRICE\"}" \
  http://localhost:8083/api/orders) || die "POST /api/orders did not return 2xx"
order=$(jq -r '.data.id' <<<"$body")
saga=$(jq -r '.data.sagaId' <<<"$body")
[[ $order =~ $uuid && $saga =~ $uuid ]] || die "unexpected response: $body"
echo "$(elapsed)  đặt đơn  orderId=$order"
echo "                    sagaId =$saga"
echo "                    ticket =$ticket"

# ── 3. While the payment hangs: watch the ticket and the saga ───────────────
last=""
while (( $(date +%s) - start < SLOW )); do
  t=$(sql ticket_db "SELECT status,
                            coalesce(left(locked_by_order_id, 8), '-'),
                            coalesce(round(extract(epoch FROM reserved_until - now()))::int::text, '-')
                     FROM tickets WHERE id = '$ticket'")
  s=$(sql saga_db "SELECT status FROM saga_states WHERE saga_id = '$saga'")
  IFS='|' read -r t_status t_by t_left <<<"$t"
  if [[ $t_status == RESERVED ]]; then
    now="vé RESERVED (giữ cho đơn $t_by…, hạn còn ${t_left}s) | saga ${s:-chưa có}"
  else
    now="vé $t_status | saga ${s:-chưa có}"
  fi
  # Print only when something other than the countdown changed
  key="$t_status $t_by $s"
  if [[ $key != "$last" ]]; then
    echo "$(elapsed)  $now"
    last=$key
  fi
  sleep 5
done

docker unpause payment-service >/dev/null
echo "$(elapsed)  payment-service chạy lại"

# ── 4. Let the order finish ─────────────────────────────────────────────────
deadline=$(( $(date +%s) + 90 ))
while :; do
  o_status=$(sql order_db "SELECT status FROM orders WHERE id = '$order'")
  [[ $o_status =~ ^(CONFIRMED|FAILED|CANCELLED)$ ]] && break
  (( $(date +%s) < deadline )) || die "order still $o_status 90 s after payment-service came back"
  sleep 2
done
# The order can end before payment-service has even read its charge command
# (the saga fails it as soon as it hears the ticket was released), and a failed
# order can still have a refund on the way. So wait for the payment itself to
# settle: FAILED or REFUNDED, or SUCCESS on a confirmed order.
deadline=$(( $(date +%s) + 60 ))
while :; do
  p_status=$(sql payment_db "SELECT status FROM payments WHERE order_id = '$order'")
  [[ $p_status =~ ^(FAILED|REFUNDED)$ || ( $p_status == SUCCESS && $o_status == CONFIRMED ) ]] && break
  (( $(date +%s) < deadline )) || break
  sleep 2
done
echo "$(elapsed)  đơn kết thúc: $o_status"

# ── 5. What happened ────────────────────────────────────────────────────────
IFS='|' read -r o_status o_reason <<<"$(sql order_db \
  "SELECT status, coalesce(failure_reason, '') FROM orders WHERE id = '$order'")"
IFS='|' read -r p_status p_attempts p_reason <<<"$(sql payment_db \
  "SELECT status, attempt_count, coalesce(failure_reason, '') FROM payments WHERE order_id = '$order'")"
IFS='|' read -r t_status t_by <<<"$(sql ticket_db \
  "SELECT status, coalesce(locked_by_order_id, '') FROM tickets WHERE id = '$ticket'")"
s_status=$(sql saga_db "SELECT status FROM saga_states WHERE saga_id = '$saga'")

released=$(docker logs ticket-service --since "$since" 2>&1 \
  | grep -o "Watchdog releasing: ticketId=$ticket orderId=[^ ]*" || true)
ignored=$(docker logs saga-orchestrator --since "$since" 2>&1 \
  | grep -o "No saga state found for sagaId=$order[^,]*" || true)

echo
echo "đơn      $o_status ${o_reason:+($o_reason)}"
echo "payment  ${p_status:-không có} ${p_attempts:+(lần thử: $p_attempts)} ${p_reason:+($p_reason)}"
echo "vé       $t_status ${t_by:+(của đơn ${t_by:0:8}…)}"
echo "saga     ${s_status:-không có}"
echo "log ticket-service:      ${released:-(watchdog không nhả vé này)}"
echo "log saga-orchestrator:   ${ignored:-(không có dòng bỏ qua sự kiện)}"
echo

# ── 6. Verdict ──────────────────────────────────────────────────────────────
fail=0
if [[ $o_status == CONFIRMED && $p_status == SUCCESS \
      && $t_status == CONFIRMED && $t_by == "$order" ]]; then
  echo "ĐẠT  người mua trả tiền và nhận được vé"
elif [[ $o_status =~ ^(FAILED|CANCELLED)$ && $p_status =~ ^(FAILED)?$ ]]; then
  echo "ĐẠT  đơn không thành nhưng chưa hề bị trừ tiền"
else
  echo "LỖI  đơn $o_status, payment ${p_status:-không có}, vé $t_status: bị trừ tiền mà không có vé, hoặc payment chưa xong"
  fail=1
fi
if [[ -n $ignored ]]; then
  echo "LỖI  vé của đơn bị nhả nhưng saga không biết: sự kiện mang sagaId = orderId"
  fail=1
fi
exit $fail
