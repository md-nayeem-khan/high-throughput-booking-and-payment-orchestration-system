# Performance and Database Tuning

What was measured, what was slow, what changed, and how to measure it again. The targets are those of [capacity-and-slo.md](capacity-and-slo.md): P99 of creating a booking under 300 ms, more than 99 % of requests successful, 1,000 requests a second at the normal peak.

**Read the numbers for what they are.** Everything here ran on one laptop (2 cores / 4 threads, 8 GB, with a desktop session running): PostgreSQL in Docker, the services on the host, and the load generator on the same machine. The query plans and their *relative* timings carry over to production; the absolute latencies and the throughput of the load test do not. They are a baseline to compare the next run on the same machine with, not a capacity statement. The capacity statement comes from a run against staging (`.github/workflows/ci-cd.yml`, the load-test job, and [load-tests/README.md](../load-tests/README.md)).

## Summary

| Finding | Where | Before | After | Change |
|---|---|---|---|---|
| The reconciliation read the oldest 100 captured payments on every run (a sequential scan and sort of the table) and never looked past them | payment-service, orchestration-service | 0.9 to 1.4 s a run, and orphans after the first 100 were never found | 0.3 ms a page; walks forward from a saved cursor | keyset pages on `(updated_at, id)`, partial index, `job_cursors` |
| The hourly idempotency-key cleanup deleted every expired key in one statement, through a full scan | booking-service, payment-service | 20 to 69 s in one transaction (3 M keys, 0.8 M expired) | 60 to 270 ms a batch of 5,000; at most 2 s for a batch on a loaded laptop | index on `created_at`, batched deletes by row address |
| The cache warm-up counted every reservation ever made on each start | inventory-service | 2 to 10 s of database time per pod start | 42 ms | materialized view `item_popularity`, refreshed every 10 minutes |
| A user's page of bookings was sorted after the index scan (the index lacked `id`) | booking-service | 2.1 ms (cold) | 0.2 to 0.7 ms, no sort | `(user_id, created_at DESC, id DESC)` replaces `(user_id, created_at DESC)` |
| The outbox purge deleted every old row in one statement | every service with an outbox | one long transaction | batches of 5,000 along the primary key | batched `purgePublished` |
| An unused repository query (`findByBookingIdOrderByCreatedAtDesc`) would have scanned 1.5 M sagas | orchestration-service | 0.5 s if anyone called it | removed | |
| The JVM picked the serial collector in the dev and staging pods (1,280 MiB limit is below the 1,792 MB "server class" threshold) and sized its threads for every core of the node | all images, Helm | serial GC; GC and fork-join threads for N node cores | G1, 100 ms pause goal; 2 CPUs | Dockerfiles, `serviceDefaults.jvmOptions` |
| Connection pool sizes were fixed in each `application.yml` | all services | fixed | `DB_POOL_SIZE` | |

Already fine at these volumes, and left alone: the hold-limit check on every booking (0.6 ms), the expiry sweep (1.4 ms), a partner's page (index only), the saga recovery sweep and saga metrics (partial indexes, under 1.5 ms), the active-saga lookup on saga start (the partial unique index, under 10 ms cold).

---

## 1. Query plans under production-like volumes

### Method

[load-tests/database](../load-tests/database) builds a throwaway PostgreSQL 15 with the services' migrations and generated data:

| Database | Rows |
|---|---|
| booking_db | 2.0 M bookings (200,000 users, 90 days, 10 % made by 50 partners, 600 live holds), 3.0 M idempotency keys over 10 days |
| payment_db | 1.5 M payments (1.275 M captured), 3.0 M idempotency keys |
| saga_db | 1.5 M sagas, 400 unfinished, 12 waiting for a person |
| inventory_db | 10,000 items, 3.0 M reservations, skewed (a few items get most) |

`explain.sql` runs each query the services send on a hot path or in a job as `EXPLAIN (ANALYZE, BUFFERS)`, twice; the tables below give the second run (warm cache) and the first where it says more.

```bash
sh load-tests/database/run.sh            # create, migrate, seed (30-60 min), explain into target/explain-*.txt
sh load-tests/database/run.sh explain    # again, after changing a migration or a query
docker rm -f perf-pg
```

### Results

| Query | Runs | Before | After |
|---|---|---|---|
| **P1** reconciliation page (`/internal/payments/captured`) | every 5 min, every orchestration pod | Parallel Seq Scan of 1.5 M rows + top-N sort: **879 ms** (1,396 ms cold) | Index Scan on `idx_payments_captured`, stops after 100 rows: **0.33 ms** (32 ms cold) |
| **P1** the page after a cursor | | 352 ms (Seq Scan) | 1.4 ms |
| **B5/P3** idempotency cleanup | hourly, every booking and payment pod | one `DELETE` of 0.8 M rows after a Seq Scan of 3 M: **68.6 s** (booking), **20.2 s** (payment), one transaction | 5,000 rows a statement through `idx_idempotency_created` and a TID scan: **58 ms / 75 ms** warm, 267 / 191 ms cold; the whole 0.8 M in 158 batches, longest **2.0 s** |
| **I1** cache warm-up, `mostBooked(1000)` | each inventory pod start | Parallel Seq Scan of 3 M reservations + hash aggregate: **2.0 s** (10.0 s cold) | 10,000 rows of `item_popularity` + top-N sort: **42 ms** (77 ms cold) |
| **I2** `REFRESH MATERIALIZED VIEW CONCURRENTLY item_popularity` | every 10 min, one pod (advisory lock) | (new) | 9.9 s, reads never blocked |
| **B4** a user's page | each `GET /api/v1/bookings` | Bitmap Index Scan + sort: 2.1 ms cold | Index Scan, no sort: 0.20 ms (0.72 cold) |
| **B1** hold limits | each booking | 0.63 ms | 0.61 ms (now on `idx_bookings_user_page`) |
| **B2** expiry sweep | every minute | 1.4 ms | unchanged |
| **S1-S3** saga metrics and recovery | every 15 s | 0.5 to 1.5 ms (partial indexes) | unchanged |

The figures of the cleanup are of the laptop's disk: most of the 2 s of the longest batch is writing WAL. What matters is the shape: a lock held for seconds per batch instead of a minute, and work that stops when the batch is full instead of scanning the table.

### Building the indexes in production

On the seeded tables the new indexes took 14 s (`idx_payments_captured`) to 73 s (`idx_idempotency_created` on booking_db) to build. A plain `CREATE INDEX` blocks writes to the table for that long, so each migration's header has the `CREATE INDEX CONCURRENTLY` to run ahead of the release; the migration then finds the index and does nothing (`IF NOT EXISTS`). Flyway cannot run `CONCURRENTLY` itself: it waits for every open transaction, including Flyway's own.

## 2. What changed, and why

### Reconciliation: keyset pagination and a cursor

`PaymentReconciliation` asked Payment for "the captured payments older than two minutes, oldest first, 100 of them". Captured is where a paid booking's payment stays, so after a few hundred bookings the first 100 were always the same healthy payments: an orphan captured later was never looked at. It now:

1. reads `job_cursors` (saga_db) for the last payment it settled or found in order;
2. asks for the page after it: `GET /api/v1/internal/payments/captured?afterUpdatedAt=…&afterId=…`, a keyset page on `(updated_at, id)`, served by the partial index `idx_payments_captured`;
3. goes on page after page (up to `saga.reconciliation.max-pages`, 50) until a short page;
4. moves the cursor forward to the last payment before the first it could not settle (its saga is still running, or a participant failed), so the next run starts there. The update only ever moves the cursor forward, so pods running the job at once cannot move it back.

The first run after the release starts from the oldest captured payment and catches up 5,000 a run. To skip the history, insert a cursor before deploying: `INSERT INTO job_cursors (job, position_at, position_id) VALUES ('payment-reconciliation', now() - interval '1 day', '00000000-0000-0000-0000-000000000000');`.

### Batched cleanups

```sql
DELETE FROM idempotency_keys WHERE ctid = ANY (ARRAY(
  SELECT ctid FROM idempotency_keys WHERE created_at < now() - interval '7 days'
  ORDER BY created_at LIMIT 5000));
```

repeated until a batch comes back short. The `ORDER BY` makes the planner walk the new index (without it, it chose a sequential scan for the 27 % of the table that qualifies and took 9 to 14 s to find 5,000 rows); deleting by `ctid` avoids 5,000 primary-key lookups. A row updated meanwhile has a new `ctid` and is left for the next batch. The outbox purge does the same along the primary key, which is already in publishing order.

### Popularity as a materialized view

`item_popularity` (bookings ever, bookings in the last 7 days, last booking) is refreshed concurrently by `ItemPopularity` every 10 minutes (`inventory.popularity.refresh-interval`), on one pod at a time: the others find the transaction-level advisory lock taken and skip that run. The warm-up ranks by the last week first, then by all time, so an item that was hot last year no longer takes the place of one that is hot now. A refresh reads the whole reservations table (10 s here), which is why it runs on a timer and not per request.

### Pagination

Every list the API returns is bounded: bookings (`/api/v1/bookings`, keyset on `(created_at, id)` with an opaque cursor, at most 100), notifications (the newest 50, at most 100, `idx_notifications_user_created`), a booking's payment attempts and notifications (a handful each). The internal list of captured payments is now keyset too, at most 500 a page. No endpoint uses `OFFSET`.

## 3. JVM

Set in every Dockerfile (`JAVA_TOOL_OPTIONS`):

| Option | Why |
|---|---|
| `-XX:+UseG1GC -XX:MaxGCPauseMillis=100` | The JVM chooses G1 only on a "server class machine": 2 or more CPUs **and** at least 1,792 MB. The dev and staging pods have a 1,280 MiB limit, so they ran the serial collector, which stops the whole service for every collection. 100 ms is a third of the booking SLO; G1's default goal (200 ms) is two thirds of it. |
| `-XX:InitialRAMPercentage=50 -XX:MaxRAMPercentage=75` | The heap starts at half and grows to three quarters of the container's memory limit, so the first minutes under load do not pay for growing it. The rest (metaspace, code cache, thread stacks, direct buffers for Netty and Kafka) fits in the remaining quarter: about 320 MiB at the 1,280 MiB limit. |
| `-XX:+ExitOnOutOfMemoryError` | A JVM that ran out of memory is not trusted to go on: it exits and Kubernetes restarts it. |

And from the chart, as `JDK_JAVA_OPTIONS` (which the launcher reads after `JAVA_TOOL_OPTIONS`, so it wins): `serviceDefaults.jvmOptions: "-XX:ActiveProcessorCount=2"`. The pods have a CPU request and no CPU limit (throttling hurts latency more than sharing), so the JVM sees every core of the node and sizes its GC threads, the common fork-join pool and Netty's event loops for 16 or 64 CPUs it will never get. Raise it with the CPU request.

GC under the load test (§5) confirmed the choice: see the pause figures there.

## 4. Connection pools and threads

The pool sizes follow [capacity-and-slo.md §7](capacity-and-slo.md#7-connection-pool-arithmetic): 10 per pod (5 for notifications), behind PgBouncer, `connection-timeout` 3 s so that a starved pool fails fast instead of queueing. They are now `DB_POOL_SIZE` in every service, so an environment can change them without a new image (`services.<name>.env.DB_POOL_SIZE` in the chart); keep `pods × pool ≤ PgBouncer max_client_conn`.

Raising the pool is the last resort, not the first: a pool that runs dry under load means the database is slow or a transaction is long, and more connections move the queue into PostgreSQL. In the load test below the pool did run dry, and the cause was the database's CPU, not the pool size. No service holds a connection across a call to another service: Booking reserves inventory before it opens its transaction, and Orchestration calls participants outside its transactions.

Tomcat keeps its default 200 threads: with a 10-connection pool and a 3 s timeout, more threads only make more requests wait for the same connections.

## 5. Load test and profile

### Setup

Booking and Inventory as jars on the host (`-Xms256m -Xmx512m`, the Dockerfile's G1 options, `-XX:ActiveProcessorCount=2`, a JFR `profile` recording), against the seeded `perf-pg` above (2 M bookings, 10,000 items, 3 M reservations); Kafka, the Schema Registry and Redis from `docker-compose.yml`. Gatling's `NormalLoadSimulation` at `-Dscale=0.05 -Ditems=100` (the 1,000 users of the normal peak scaled to 50, spread over 100 items) for 10 minutes, on the same laptop.

```bash
ITEMS=100 sh load-tests/scripts/seed-load-test-data.sh
cd load-tests
../mvnw gatling:test -Dgatling.simulationClass=com.booking.orchestration.loadtest.NormalLoadSimulation \
  -Dscale=0.05 -Ditems=100
```

### Results

| Request | Count | Failed | p50 | p95 | p99 | Max |
|---|---|---|---|---|---|---|
| Create a booking | 5,747 | 642 | 1,972 ms | 4,336 ms | 5,868 ms | 9,314 ms |
| Get a booking | | | 364 ms | | 2,173 ms | |
| Cancel a booking | | | 1,104 ms | | 3,668 ms | |
| **All** | **17,213** | **669 (3.9 %)** | **1,068 ms** | **3,397 ms** | **4,818 ms** | **9,314 ms** |

28.5 requests a second. Both assertions failed (P99 under 300 ms, more than 99 % successful), as expected on this machine. Of the failures, 628 were creates answered `202 Accepted`: the booking was queued because Inventory did not answer in time or its circuit was open, which is the degraded path working as designed, and 41 were `503`.

### Where the time went

- **Waiting for PostgreSQL.** JFR's *Socket Read* events (reads over 20 ms) add up to 5,830 s of waiting on the database in Booking's threads and 3,540 s in Inventory's during the 610 s run: on average 9.6 and 5.8 threads blocked on a query at any moment, against a pool of 10. Median 35 ms, p99 220 to 235 ms per read; no other dependency (Inventory, Redis, Kafka) shows more than a handful of slow reads. The pool running dry (`Connection is not available, request timed out after 3016ms`) is that queue overflowing.
- **The database was short of CPU, not of indexes.** PostgreSQL, Kafka (which alone took 2.5 cores at times), two services, Gatling and a desktop shared 4 hardware threads. The queries the load test sends are the ones in §1, all under 1 ms on an idle database.
- **No hot spot in the services' own code.** Booking's CPU samples spread over the servlet filters (`CorrelationIdFilter` is the first application frame in 10.7 % of them, almost all of it the filter chain below it), Spring Security, Micrometer (4.8 %) and regular expressions (4 %). In Inventory, `InventoryService.release` and `hold` account for 14.5 % and 11 %, which is the row locking of the reservations they exist for.
- **GC is not the problem.** Booking: 106 collections, 3.8 s of pauses in total, p99 93 ms, longest 141 ms, all within the 100 ms goal but a few. Inventory, at the same 512 MB heap with the warm-up cache in it: p99 320 ms and 15 old-generation collections, longest 736 ms; give it the chart's memory and not 512 MB.
- **One item is a different test.** A first run with every user booking the same item (`load-test-item`, the default) spent its time on that one row's lock: about 79 % of creates were queued. That is a flash sale, which [capacity-and-slo.md](capacity-and-slo.md) covers with its own simulation; `-Ditems` (default 1) spreads normal load across items.

### What it means

On a laptop the database's CPU bounds throughput at about 30 requests a second, and the tail is queueing for it. Nothing in this run points at the services' code, the indexes or the JVM settings; the capacity numbers of the SLO have to come from staging, where PostgreSQL has its own cores. Run the same command against staging (`-DbaseUrl=…`) with `-Dscale=1`, and compare the JFR *Socket Read* totals with these: if the services still wait on PostgreSQL there, the next step is its CPU and PgBouncer's queue, not more connections.

## 6. Profiling a service

Java Flight Recorder is in the JDK and costs about 1 % (`default` settings) to 2 % (`profile`): safe to run in production for a while.

```bash
# In the cluster (distroless image: no shell, so through an ephemeral container with the JDK tools)
k debug -it <pod> --image=eclipse-temurin:17-jdk --target=<service> -- \
  jcmd 1 JFR.start name=perf settings=profile duration=10m filename=/tmp/perf.jfr
k debug -it <pod> --image=eclipse-temurin:17-jdk --target=<service> -- jcmd 1 JFR.dump name=perf
k cp <pod>:/tmp/perf.jfr perf.jfr -c <service>
# On the host
java -XX:StartFlightRecording=settings=profile,filename=perf.jfr,dumponexit=true -jar app.jar
```

Open the file in JDK Mission Control (free) or IntelliJ's profiler: *Method Profiling* for CPU, *Lock Instances* and *Thread Park* for contention, *Garbage Collections* for pauses, *Socket Read* for time spent waiting on the database or another service. JProfiler and VisualVM read the same recordings, or attach directly with their agents when a recording is not enough.

## Related

[capacity-and-slo.md](capacity-and-slo.md) · [load-tests/README.md](../load-tests/README.md) · [observability.md](observability.md) · [runbook.md](runbook.md)
