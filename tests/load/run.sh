#!/usr/bin/env bash
# Runs a k6 script from tests/load inside the platform's Docker network, so it
# reaches the services by name (order-service:8083, api-gateway:8090) without
# going through nginx's per-IP limits.
#
#   tests/load/run.sh prepare
#   tests/load/run.sh orders -e MODE=direct -e EVENT_ID=...
#
# Everything after the script name is passed to `k6 run` as is.
set -euo pipefail
cd "$(dirname "$0")"

script="$1"
shift

docker run --rm \
  --network ticketing-platform_ticketing-net \
  -v "$PWD:/scripts:ro" -w /scripts \
  grafana/k6 run "$@" "/scripts/${script}.js"
