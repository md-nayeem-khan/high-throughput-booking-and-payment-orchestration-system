#!/usr/bin/env sh
# Deploys a version to an environment, blue-green, and waits until every service has switched.
#   scripts/deploy.sh <dev|staging|prod> <image tag>     deploy
#   scripts/deploy.sh --rollback <dev|staging|prod>      back to the previous release
#
# Helm updates the Rollouts; Argo Rollouts then starts each new version beside the running one, runs
# the smoke-test analysis against its preview Service, switches the active Service to it and watches
# its error rate. A failed analysis aborts the rollout: traffic stays on (or returns to) the old
# version. If any service does not become healthy, the whole release is rolled back here.
# Needs kubectl (connected to the cluster), helm and the kubectl-argo-rollouts plugin.
set -eu
cd "$(dirname "$0")/.."

NAMESPACE="${NAMESPACE:-booking-platform}"
RELEASE="${RELEASE:-booking-platform}"
CHART=infrastructure/helm/booking-platform
TIMEOUT="${TIMEOUT:-15m}"

values_for() {
  case "$1" in
    dev | staging | prod) echo "$CHART/values-$1.yaml" ;;
    *)
      echo "unknown environment: $1 (dev, staging or prod)" >&2
      exit 2
      ;;
  esac
}

rollback() {
  echo ">> rolling back $RELEASE in $NAMESPACE to the previous release"
  # The old pods are still running (scaleDownDelaySeconds), so Argo Rollouts switches back at once,
  # without a new analysis
  helm rollback "$RELEASE" -n "$NAMESPACE" --wait --timeout "$TIMEOUT"
  wait_for_rollouts
}

rollouts() {
  # None where Argo Rollouts is not installed (rollouts.enabled false): Helm waited for everything
  if kubectl api-resources --api-group=argoproj.io -o name 2>/dev/null | grep -q '^rollouts'; then
    kubectl -n "$NAMESPACE" get rollouts.argoproj.io -o name
  fi
}

wait_for_rollouts() {
  failed=""
  for rollout in $(rollouts); do
    name="${rollout#*/}"
    echo ">> waiting for $name"
    if ! kubectl argo rollouts status "$name" -n "$NAMESPACE" --timeout "$TIMEOUT"; then
      failed="$failed $name"
    fi
  done
  if [ -n "$failed" ]; then
    echo "not healthy:$failed"
    return 1
  fi
}

if [ "${1:-}" = "--rollback" ]; then
  environment="${2:?usage: deploy.sh --rollback <environment>}"
  values_for "$environment" >/dev/null
  rollback
  exit $?
fi

environment="${1:?usage: deploy.sh <environment> <image tag>}"
tag="${2:?usage: deploy.sh <environment> <image tag>}"
values="$(values_for "$environment")"

echo ">> deploying $tag to $environment ($NAMESPACE)"
# --wait covers what Helm knows (StatefulSets, Deployments, the topics job); the Rollouts are
# awaited below
helm upgrade --install "$RELEASE" "$CHART" -n "$NAMESPACE" --create-namespace \
  -f "$values" --set global.image.tag="$tag" \
  --set-file monitoring.prometheusRule.rules=observability/prometheus/alerts.yml \
  --wait --timeout "$TIMEOUT"

if ! wait_for_rollouts; then
  for rollout in $(rollouts); do
    kubectl argo rollouts abort "${rollout#*/}" -n "$NAMESPACE" || true
  done
  rollback || true
  exit 1
fi
echo ">> $tag is live in $environment"
