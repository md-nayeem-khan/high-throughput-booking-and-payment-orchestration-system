#!/bin/bash
# Creates the topics of architecture/data-model-and-flow.md, each with its dead-letter topic.
# Safe to run again: existing topics are left as they are.
set -euo pipefail

: "${BOOTSTRAP_SERVERS:?}"

PARTITIONS=12
REPLICATION_FACTOR=3
MIN_INSYNC_REPLICAS=2
RETENTION_MS=$((7 * 24 * 60 * 60 * 1000))

TOPICS=(
  booking-events
  payment-events
  inventory-events
  saga-commands.booking
  saga-commands.inventory
  saga-commands.payment
  saga-replies
  notification-requests
)

# Dead letters keep the partition number of the failed record, so they need as many partitions
for topic in "${TOPICS[@]}"; do
  for name in "$topic" "$topic.DLT"; do
    kafka-topics --bootstrap-server "$BOOTSTRAP_SERVERS" --create --if-not-exists \
      --topic "$name" \
      --partitions "$PARTITIONS" \
      --replication-factor "$REPLICATION_FACTOR" \
      --config "min.insync.replicas=$MIN_INSYNC_REPLICAS" \
      --config "retention.ms=$RETENTION_MS"
  done
done
