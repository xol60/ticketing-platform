#!/usr/bin/env bash
# Writes the ids of an event's still-AVAILABLE tickets to tests/load/data/tickets.json,
# the list orders.js buys from. Run it again before each load run: tickets sold
# by the previous run drop out on their own.
#
#   tests/load/export-tickets.sh <EVENT_ID>
set -euo pipefail
cd "$(dirname "$0")"

event_id="$1"
mkdir -p data

docker exec -i postgres-master psql -U ticketing -d ticket_db -tA -v ON_ERROR_STOP=1 \
  -v event_id="$event_id" <<'SQL' > data/tickets.json
SELECT coalesce(json_agg(id ORDER BY section, seat::int), '[]')
FROM tickets
WHERE event_id = :'event_id' AND status = 'AVAILABLE';
SQL

count=$(grep -o '"' data/tickets.json | wc -l | awk '{print $1 / 2}')
echo "${count} available tickets written to tests/load/data/tickets.json"
