# Read Replicas and Cache Warming

Reads that may be a moment old go to two read replicas per database, so that the primary keeps its capacity for writes and for reads that must be current. A periodic job keeps the availability of the items most likely to be read next in the cache. For the database layout see [ADR-007](architecture-decision-records.md#adr-007-postgresql-per-service); for the cache, [observability.md](observability.md) and the cache section of the design.

## 1. Topology

| Environment | Primary | Replicas | Failover |
|---|---|---|---|
| Local (`docker compose --profile replicas up -d`) | `postgres` | `postgres-replica-1`, `postgres-replica-2` (host ports 15433, 15434) | none |
| Dev, staging (Helm, `postgresql.readReplicas: 2` in staging) | StatefulSet `postgresql` | StatefulSet `postgresql-replica`, pods `-0` and `-1` | none |
| Production | Patroni leader, through HAProxy port 5000 | Patroni's two replicas, HAProxy ports 5001 and 5002 | Patroni, automatic |

All replicas are hot standbys by streaming replication: a base backup of the primary (`pg_basebackup`), then its WAL as it is written. They hold every database of the primary, so each service has two replicas of its own database.

### Production: Patroni

[infrastructure/postgres/patroni](../infrastructure/postgres/patroni) has the configuration of a member (`patroni.yml`) and of the HAProxy in front of the cluster (`haproxy.cfg`):

- Three members in etcd: a leader, a **synchronous** replica (a commit returns once it has the WAL: no committed transaction is lost in a failover, as ADR-007 requires) and an asynchronous one.
- Failover is automatic within about 30 s (`ttl`); a replica more than 1 MB behind is never promoted (`maximum_lag_on_failover`). The old leader rejoins as a replica with `pg_rewind`.
- HAProxy asks each member's Patroni REST API for its role: port 5000 is always the leader; ports 5001 and 5002 are each "a replica within 1 MB of the leader", preferring a different member. After a failover the same ports lead to the new roles, so no service changes its configuration.
- `values-prod.yaml`: `externalPostgresql.host` is the leader's address and `externalPostgresql.replicaHosts` the two replica ports.

Runbook commands (`patronictl list`, `switchover`, `failover`) are in [runbook.md §3](runbook.md#3-postgresql).

## 2. Which reads go to a replica

Only methods annotated `@ReplicaRead` (common module, `com.booking.orchestration.common.datasource`) ever read from a replica. A read-only transaction alone is not enough: every Spring Data `find` runs in one, and code that reads what it has just written expects to find it.

| Service | Read | Annotation |
|---|---|---|
| booking-service | `GET /api/v1/bookings/{id}`, `GET /api/v1/bookings` (`BookingService.get`, `list`) | `@ReplicaRead` |
| payment-service | `GET /api/v1/payments/{id}`, `GET /api/v1/payments?bookingId=` | `@ReplicaRead` |
| payment-service | `GET /api/v1/internal/payments/captured` (the reconciliation; payments older than 2 minutes) | `@ReplicaRead(ownWrites = false)` |
| inventory-service | the cache warming's reads (`ItemReads`) | `@ReplicaRead(ownWrites = false)` |

Everything else, writes included, goes to the primary. Orchestration and notification do not read replicas: their reads follow their own writes (saga state, delivery attempts). Inside a read-write transaction a `@ReplicaRead` method joins it, on the primary.

## 3. Consistency

A read marked `@ReplicaRead` goes to a replica only if:

1. **The replica is at most `max-lag` behind** (1 s). Changes made by someone else (a saga confirming a booking, another user) may therefore show up to 1 s late on these reads, never more.
2. **The replica has the caller's own recent writes** (read-your-writes). When a read-write transaction of an authenticated caller commits, the time is kept for a minute in Redis (`platform:db:wrote:<service>:<caller>`), shared by the service's pods; that caller's reads then go to a replica that has replayed past that time plus 250 ms of clock skew, or to the primary. Reads marked `ownWrites = false` skip this check: they look only at data older than `max-lag`.

With no replica fit, the primary serves the read. If Redis is down, a caller's last write cannot be known and their reads go to the primary. Each decision is counted in `platform_db_reads_total{target, reason}` (`ok`, `no-replica`, `read-your-writes`).

### How lag is measured

Every second, `ReplicaLagMonitor` notes the primary's WAL position (`pg_current_wal_lsn()`) with the time, then asks each replica how far it has replayed (`pg_last_wal_replay_lsn()`). A replica that has replayed the position noted at time T has every transaction committed before T: it is *caught up to* T, and its lag is the time since then. Unlike `now() - pg_last_xact_replay_timestamp()`, this does not report a growing lag when the primary is idle. The same instant answers read-your-writes exactly: a caller who committed at W may read from a replica caught up to W or later.

A replica that cannot be reached, or has not been checked for 3 seconds, gets no reads. A replica that reports it is not in recovery (it was promoted) lacks nothing and keeps its reads.

## 4. Configuration

| Property | Default | |
|---|---|---|
| `platform.datasource.read-replicas.hosts` (`DB_REPLICA_HOSTS`) | empty: no replicas | `host[:port],...`; each replica's JDBC URL is the primary's with this host (same database, user, parameters) |
| `...max-lag` | `1s` | Further behind, no reads |
| `...check-interval` | `1s` | How often lag is measured |
| `...pool-size` | `5` | Connections per replica pool (`hikaricp_*{pool="<service>-replica-N"}`) |
| `...read-your-writes` | `1m` | How long a caller's last write is remembered |
| `...clock-skew` | `250ms` | Added to a write's time, since one pod writes and another reads |

Locally:

```bash
docker compose --profile replicas up -d postgres-replica-1 postgres-replica-2
# Services in containers: in .env
DB_REPLICA_HOSTS=postgres-replica-1:5432,postgres-replica-2:5432
# Services on the host
DB_REPLICA_HOSTS=localhost:15433,localhost:15434 ./mvnw -pl services/booking-service spring-boot:run
```

With Vault, the short-lived database user is created on the primary and reaches the replicas by replication; when it is rotated, every pool (primary and replicas) changes to the new one.

## 5. Monitoring

| Metric | Meaning |
|---|---|
| `platform_db_replica_lag_seconds{application, replica}` | Lag at the last check; target under 1 s |
| `platform_db_replica_up{application, replica}` | 1 if the last check reached it |
| `platform_db_reads_total{target, reason}` | Where marked reads went, and why not to a replica |
| `hikaricp_connections_*{pool="<service>-replica-N"}` | Each replica's pool |

Alerts (P2, to Slack: the reads have gone to the primary, nothing is lost): `ReplicaLagHigh` (over 1 s for 2 minutes) and `ReplicaUnreachable` (2 minutes) — [alerts.yml](../observability/prometheus/alerts.yml). On the database side, Patroni's REST API (`/cluster`) and `pg_stat_replication` on the leader show the same from the other end.

## 6. Cache warming

The inventory availability cache (Caffeine in each pod, then Redis) holds what `GET /api/v1/inventory/{id}` shows. `AvailabilityCache` loads it ahead of the reads:

- **At start** (`CacheWarmup`), the 1,000 likeliest items (`platform.cache.warm-count`), all of them.
- **Every 2 minutes** (`inventory.cache-warming.interval`), the same ranking, but only the items not cached or expiring within 3 minutes (`inventory.cache-warming.refresh-ahead`; Redis TTL is 5 minutes). One pod's run refreshes the entries for all, so the others find little left to do. The job reports as `cache-warming` in the scheduled-job metrics.

**The ranking** (`DemandForecast`): each pod counts the availability reads per item and adds them every minute to a Redis sorted set per hour (`inventory:{demand}:<hour>`, kept 8 days). The forecast for the coming hour weighs

| Hour | Weight | Catches |
|---|---|---|
| this hour so far | 1.0 | what is busy now |
| the last hour | 0.5 | |
| the coming hour, yesterday | 0.3 | the time of day: an evening on-sale is warm before its first read |
| the coming hour, a week ago | 0.2 | the day of the week |

and is then completed with the most booked items (the `item_popularity` view, [performance.md](performance.md#popularity-as-a-materialized-view)) up to 1,000. Without Redis, each pod forecasts from its own counts.

**Safe against replicas a moment behind.** The warming reads from a replica, in batches of 500, and puts the results in the cache with `TieredCache.prime`: an entry carries the version of the item, and Redis refuses a version older than the one it has seen, so a warm-up never replaces a newer state written through by a change. Priming does not tell the other pods to drop their copy, since nothing changed.

## Related

[performance.md](performance.md) · [runbook.md](runbook.md#3-postgresql) · [capacity-and-slo.md](capacity-and-slo.md) · [ADR-007](architecture-decision-records.md#adr-007-postgresql-per-service)
