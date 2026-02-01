#!/usr/bin/env sh
# Builds the image of every service, tagged with the Git commit it was built from
# (booking-platform/<service>:<short sha>, and :latest). Usage: scripts/docker-build.sh [service ...]
set -eu
cd "$(dirname "$0")/.."

GIT_SHA="${GIT_SHA:-$(git rev-parse --short HEAD)}"
if [ -n "$(git status --porcelain 2>/dev/null)" ]; then
  GIT_SHA="${GIT_SHA}-dirty"
fi
SERVICES="${*:-api-gateway booking-service inventory-service payment-service orchestration-service notification-service}"

for service in $SERVICES; do
  echo ">> $service @ $GIT_SHA"
  DOCKER_BUILDKIT=1 docker build \
    -f "services/$service/Dockerfile" \
    --build-arg "GIT_SHA=$GIT_SHA" \
    -t "booking-platform/$service:$GIT_SHA" \
    -t "booking-platform/$service:latest" \
    .
done
echo "Built with tag $GIT_SHA. To run them: GIT_SHA=$GIT_SHA docker compose --profile apps up -d"
