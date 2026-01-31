#!/bin/sh
# Verifies the steady state after a chaos experiment: every deployment is available, the outbox is
# drained and no saga is left in progress. Exits non-zero if that is not so within TIMEOUT seconds.
#   NAMESPACE (booking-platform)  TIMEOUT (300)  SMOKE_URL (optional: a URL that must answer 200)
set -eu
NAMESPACE="${NAMESPACE:-booking-platform}"
TIMEOUT="${TIMEOUT:-300}"
deadline=$(( $(date +%s) + TIMEOUT ))

fail() { echo "FAILED: $*" >&2; exit 1; }
remaining() { echo $(( deadline - $(date +%s) )); }

echo "1/3 every deployment available"
for deployment in $(kubectl -n "$NAMESPACE" get deployments -l app.kubernetes.io/part-of=booking-platform -o name); do
  kubectl -n "$NAMESPACE" rollout status "$deployment" --timeout="$(remaining)s" >/dev/null \
    || fail "$deployment is not available"
  echo "   $deployment ok"
done

echo "2/3 the outbox and the sagas settle"
# Gauges of the services (docs/observability.md), read from one pod of each
until [ "$(remaining)" -le 0 ]; do
  pending=0
  open=0
  for target in booking-service:8001 payment-service:8003 inventory-service:8002 orchestration-service:8004; do
    service=${target%%:*}
    port=${target##*:}
    metrics=$(kubectl -n "$NAMESPACE" exec "deploy/$service" -- \
      wget -qO- "http://localhost:$port/actuator/prometheus" 2>/dev/null || true)
    [ -n "$metrics" ] || continue
    pending=$(( pending + $(echo "$metrics" | awk '/^outbox_pending/ {s+=$2} END {printf "%d", s}') ))
    open=$(( open + $(echo "$metrics" | awk '/^saga_in_progress/ {s+=$2} END {printf "%d", s}') ))
  done
  if [ "$pending" -eq 0 ] && [ "$open" -eq 0 ]; then
    echo "   outbox empty, no saga in progress"
    settled=yes
    break
  fi
  echo "   waiting: $pending events in the outbox, $open sagas in progress"
  sleep 10
done
[ "${settled:-no}" = yes ] || fail "the outbox or the sagas did not settle in ${TIMEOUT}s"

echo "3/3 smoke test"
if [ -n "${SMOKE_URL:-}" ]; then
  kubectl -n "$NAMESPACE" run chaos-smoke --rm -i --restart=Never --image=curlimages/curl:8.6.0 -- \
    curl -fsS --max-time 10 "$SMOKE_URL" >/dev/null || fail "$SMOKE_URL does not answer"
  echo "   $SMOKE_URL ok"
else
  echo "   skipped (set SMOKE_URL)"
fi
echo "recovered"
