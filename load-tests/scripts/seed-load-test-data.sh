#!/usr/bin/env sh
# Adds the item the simulations book, with more capacity than they can use. Safe to run again.
# By default into the local inventory database of docker-compose.yml; with NAMESPACE set, into the
# PostgreSQL pod of the Helm chart in that namespace (staging, before the pipeline's load test).
set -eu
sql="INSERT INTO inventory (item_id, name, total_capacity, price_minor, event_date)
   VALUES ('load-test-item', 'Load test item', 100000000, 1000, now() + interval '365 days')
   ON CONFLICT (item_id) DO UPDATE SET total_capacity = EXCLUDED.total_capacity"

if [ -n "${NAMESPACE:-}" ]; then
  kubectl -n "$NAMESPACE" exec -i postgresql-0 -- \
    psql -U inventory_user -d inventory_db -v ON_ERROR_STOP=1 -c "$sql"
else
  docker compose exec -T postgres psql -U inventory_user -d inventory_db -v ON_ERROR_STOP=1 -c "$sql"
fi
