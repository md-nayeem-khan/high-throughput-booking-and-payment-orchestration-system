#!/bin/sh
# Verifies the steady state after a chaos experiment: every service is available, the outbox is
# drained and no saga is left in progress. Exits non-zero if that is not so within TIMEOUT seconds.
#   NAMESPACE (booking-platform)  TIMEOUT (300)  SMOKE_URL (optional: a URL that must answer 200)
# Works with Deployments and with the Rollouts of the blue-green setup (rollouts.enabled).
set -eu
NAMESPACE="${NAMESPACE:-booking-platform}"
TIMEOUT="${TIMEOUT:-300}"
deadline=$(( $(date +%s) + TIMEOUT ))

fail() { echo "FAILED: $*" >&2; exit 1; }
remaining() { echo $(( deadline - $(date +%s) )); }

echo "1/3 every service available"
for deployment in $(kubectl -n "$NAMESPACE" get deployments -l app.kubernetes.io/part-of=booking-platform -o name); do
  kubectl -n "$NAMESPACE" rollout status "$deployment" --timeout="$(remaining)s" >/dev/null \
    || fail "$deployment is not available"
  echo "   $deployment ok"
done
if kubectl api-resources --api-group=argoproj.io -o name 2>/dev/null | grep -q '^rollouts'; then
  for rollout in $(kubectl -n "$NAMESPACE" get rollouts.argoproj.io -o name); do
    until [ "$(kubectl -n "$NAMESPACE" get "$rollout" -o jsonpath='{.status.phase}')" = Healthy ]; do
      [ "$(remaining)" -gt 0 ] || fail "$rollout is not healthy"
      sleep 5
    done
    echo "   $rollout ok"
  done
fi

# The Prometheus text of a service, through a port-forward: the images have no shell or wget to
# exec, and a port-forward is not subject to the NetworkPolicies
metrics_of() {
  service="$1" port="$2" local_port=$(( 20000 + $(od -An -N2 -tu2 /dev/urandom | tr -d ' ') % 20000 ))
  kubectl -n "$NAMESPACE" port-forward "svc/$service" "$local_port:$port" >/dev/null 2>&1 &
  forward=$!
  body=""
  for _ in 1 2 3 4 5 6 7 8 9 10; do
    body=$(curl -fsS --max-time 5 "http://127.0.0.1:$local_port/actuator/prometheus" 2>/dev/null) && break
    sleep 1
  done
  kill "$forward" 2>/dev/null || true
  printf '%s' "$body"
}

echo "2/3 the outbox and the sagas settle"
# Gauges of the services (docs/observability.md); both count rows of the service's database, so
# any one pod reports the whole service
until [ "$(remaining)" -le 0 ]; do
  pending=0
  open=0
  unreadable=""
  for target in booking-service:8001 payment-service:8003 inventory-service:8002 orchestration-service:8004; do
    service=${target%%:*}
    port=${target##*:}
    metrics=$(metrics_of "$service" "$port")
    if [ -z "$metrics" ]; then
      unreadable="$unreadable $service"
      continue
    fi
    pending=$(( pending + $(echo "$metrics" | awk '/^outbox_pending/ {s+=$2} END {printf "%d", s}') ))
    open=$(( open + $(echo "$metrics" | awk '/^saga_in_progress/ {s+=$2} END {printf "%d", s}') ))
  done
  if [ -z "$unreadable" ] && [ "$pending" -eq 0 ] && [ "$open" -eq 0 ]; then
    echo "   outbox empty, no saga in progress"
    settled=yes
    break
  fi
  # A service whose metrics cannot be read has not shown that it settled
  echo "   waiting: $pending events in the outbox, $open sagas in progress${unreadable:+, no metrics from$unreadable}"
  sleep 10
done
[ "${settled:-no}" = yes ] || fail "the outbox or the sagas did not settle in ${TIMEOUT}s"

echo "3/3 smoke test"
if [ -n "${SMOKE_URL:-}" ]; then
  kubectl -n "$NAMESPACE" run chaos-smoke --rm -i --restart=Never --image=curlimages/curl:8.6.0 \
    --labels=app.kubernetes.io/name=smoke-test -- \
    curl -fsS --max-time 10 "$SMOKE_URL" >/dev/null || fail "$SMOKE_URL does not answer"
  echo "   $SMOKE_URL ok"
else
  echo "   skipped (set SMOKE_URL)"
fi
echo "recovered"
