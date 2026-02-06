#!/usr/bin/env sh
# Smoke tests of a deployed environment through its public address (the ingress and the gateway):
# the edge answers, it refuses what it must refuse, and it does not expose the internal APIs.
# Usage: scripts/smoke-test.sh https://api.staging.booking.example.com
# Exits non-zero at the first failed check. RETRIES (default 5) covers a gateway still warming up.
set -eu

base="${1:?usage: smoke-test.sh <base-url>}"
base="${base%/}"
retries="${RETRIES:-5}"
failures=0

# check <expected status> <method> <path> [curl options...]
check() {
  expected="$1" method="$2" path="$3"
  shift 3
  attempt=1
  while :; do
    status=$(curl -s -o /dev/null -w '%{http_code}' --max-time 10 -X "$method" "$@" "$base$path" || echo 000)
    if [ "$status" = "$expected" ]; then
      echo "ok    $method $path -> $status"
      return 0
    fi
    if [ "$attempt" -ge "$retries" ]; then
      echo "FAIL  $method $path -> $status, expected $expected"
      failures=$((failures + 1))
      return 0
    fi
    attempt=$((attempt + 1))
    sleep 3
  done
}

echo "Smoke tests against $base"
# The API needs a token: the gateway's security chain is in place
check 401 GET /api/v1/bookings
check 401 GET /api/v1/inventory/smoke-test-item
# The provider's webhooks reach the Payment Service, which refuses a forged signature
check 401 POST /api/v1/payment-webhooks -H 'Gateway-Signature: t=0,v1=0' -H 'Content-Type: application/json' -d '{}'

# With a token (SMOKE_TOKEN, a USER's): the services answer behind the gateway, and the internal
# APIs are not routed. Without one every path is a 401, which shows nothing about routing.
if [ -n "${SMOKE_TOKEN:-}" ]; then
  auth="Authorization: Bearer $SMOKE_TOKEN"
  check 200 GET /api/v1/bookings -H "$auth"
  check 404 POST /api/v1/payments -H "$auth" -H 'Content-Type: application/json' -d '{}'
  check 404 GET /api/v1/internal/bookings/00000000-0000-0000-0000-000000000000 -H "$auth"
else
  echo "skip  authenticated checks (SMOKE_TOKEN not set)"
fi

if [ "$failures" -gt 0 ]; then
  echo "$failures smoke test(s) failed"
  exit 1
fi
echo "All smoke tests passed"
