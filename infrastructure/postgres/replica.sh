#!/bin/sh
# A hot standby of the local PostgreSQL (docker-compose.yml, profile "replicas"): on its first
# start a base backup of the primary, then the primary's WAL as it streams. Development only.
#
# Without a replication slot, a replica stopped for long may find the WAL it needs recycled
# (the primary keeps wal_keep_size, 512 MB): then remove its volume and start it again.
set -eu

PGDATA=${PGDATA:-/var/lib/postgresql/data/pgdata}

if [ ! -s "$PGDATA/PG_VERSION" ]; then
  echo "Cloning ${PRIMARY_HOST} into ${PGDATA}"
  # -R writes standby.signal and the connection to the primary
  pg_basebackup -h "$PRIMARY_HOST" -U postgres -D "$PGDATA" -R -X stream --checkpoint=fast
  chmod 700 "$PGDATA"
fi

# A standby needs at least the primary's max_connections
exec postgres -D "$PGDATA" -c max_connections=200 -c hot_standby=on
