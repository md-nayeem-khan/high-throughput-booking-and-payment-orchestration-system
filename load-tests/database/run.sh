#!/usr/bin/env sh
# The query plans of docs/performance.md under production-like volumes: a throwaway PostgreSQL 15 with
# the services' migrations, about 4 GB of generated rows (seed.sql: 30 to 60 minutes on a laptop),
# then EXPLAIN (ANALYZE, BUFFERS) of the hot and job queries (explain.sql) into target/explain-<db>.txt.
#   sh load-tests/database/run.sh            create, migrate, seed, explain
#   sh load-tests/database/run.sh explain    explain again (after a change to a migration or a query)
#   docker rm -f perf-pg                     remove it
set -eu
cd "$(dirname "$0")/../.."
container=perf-pg
psql() { docker exec -i "$container" psql -q -U postgres -v ON_ERROR_STOP=1 "$@"; }

if [ "${1:-}" != explain ]; then
  docker run -d --name "$container" -p 127.0.0.1:25432:5432 -e POSTGRES_PASSWORD=perf --shm-size=512m \
    postgres:15-alpine -c shared_buffers=512MB -c max_wal_size=4GB >/dev/null
  until docker exec "$container" pg_isready -U postgres -q 2>/dev/null; do sleep 1; done
  sleep 2 # the entrypoint restarts the server once after initdb
  until docker exec "$container" pg_isready -U postgres -q 2>/dev/null; do sleep 1; done
  for pair in booking:booking-service payment:payment-service saga:orchestration-service \
              inventory:inventory-service; do
    db=${pair%%:*}; service=${pair#*:}
    psql -c "CREATE DATABASE ${db}_db"
    # Flyway's order: by version number
    for migration in $(ls services/$service/src/main/resources/db/migration/V*.sql | sort -t V -k2 -n); do
      psql -d "${db}_db" < "$migration"
    done
    echo "seeding ${db}_db"
    psql -d "${db}_db" -v "db_$db=1" < load-tests/database/seed.sql
  done
fi

mkdir -p target
for db in booking payment saga inventory; do
  psql -d "${db}_db" -c "VACUUM ANALYZE"
  psql -d "${db}_db" -v "db_$db=1" < load-tests/database/explain.sql > "target/explain-$db.txt" 2>&1
  echo "target/explain-$db.txt"
done
