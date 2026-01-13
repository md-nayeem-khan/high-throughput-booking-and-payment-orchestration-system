#!/bin/sh
# Creates one database and owner per service (database-per-service, ADR-007).
# Runs only when the data volume is empty. Local development credentials only.
set -eu

for name in booking inventory payment saga notification; do
  psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname postgres <<SQL
CREATE USER ${name}_user WITH PASSWORD '${name}_pass';
CREATE DATABASE ${name}_db OWNER ${name}_user;
REVOKE CONNECT ON DATABASE ${name}_db FROM PUBLIC;
SQL
done
