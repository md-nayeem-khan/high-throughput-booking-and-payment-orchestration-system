# Operations Runbook

What to do when something is wrong in staging or production, with the commands. For why the system behaves as it does under each failure, see [failure-scenarios.md](failure-scenarios.md); for the metrics and dashboards, [observability.md](observability.md); for each alert, the paging policy and on-call, [alerting.md](alerting.md).

**Before an incident, check you have:** `kubectl` with a context for the cluster, the [`kubectl-argo-rollouts`](https://argoproj.github.io/argo-rollouts/installation/#kubectl-plugin-installation) plugin, `helm` 3, and access to Grafana, Jaeger and Kibana. Everything runs in namespace `booking-platform`; the commands below assume:

```bash
export NS=booking-platform
alias k="kubectl -n $NS"
```

| Workload | Kind (staging, prod) | Kind (dev) | Ports |
|---|---|---|---|
| `api-gateway`, `booking-service`, `inventory-service`, `payment-service`, `orchestration-service`, `notification-service` | Argo `Rollout` | `Deployment` | API 8000-8005; gateway management 8010 |
| `postgresql` (in-chart; production uses an external Patroni cluster or a managed database) | `StatefulSet` | `StatefulSet` | 5432 |
| `kafka` | `StatefulSet` (3 brokers in prod) | `StatefulSet` | 9092 |
| `redis` | `StatefulSet` | `StatefulSet` | 6379 |
| `schema-registry` | `Deployment` | `Deployment` | 8081 |

---

## 1. Incident response

### Severity

| Severity | Means | Examples | Response |
|---|---|---|---|
| **SEV-1** | Money or bookings wrong, or the booking path down for everyone | charged without a booking, double sale, error rate > 5 %, all bookings failing | page now, incident commander, status page, all hands until mitigated |
| **SEV-2** | Booking path degraded, or one function down | P99 over SLO, payments failing for some, circuit open on Inventory, sagas waiting for a person | page, fix within the hour |
| **SEV-3** | No customer impact yet, but heading there | outbox backlog growing, a job failing, a broker down with replicas left | ticket, fix in working hours |
| **SEV-4** | Cosmetic, or a risk to note | a noisy alert, a dashboard gap | backlog |

Anything that touches correctness of money (a payment captured without a confirmed booking, a refund that did not happen, an inventory count that went negative) is SEV-1 even if only one customer is affected: [capacity-and-slo.md §3](capacity-and-slo.md) lists these invariants.

### Roles

- **Incident commander (IC)**: the on-call engineer who acknowledged the page, until they hand over. Decides; does not type commands in a SEV-1.
- **Operations**: runs the commands, says what they will run before running it.
- **Communications**: updates the status page and stakeholders every 30 minutes (SEV-1) or hourly (SEV-2).
- **Scribe**: writes the timeline in the incident channel as it happens: times in UTC, what was seen, what was done.

In a small team one person holds several roles; in a SEV-1, get a second person anyway.

### The first ten minutes

1. **Acknowledge** the page, so it does not escalate, and open an incident channel `#inc-<yyyymmdd>-<topic>`.
2. **Assess the impact**: Grafana *System Overview* (error rate and P99 per service, instances up) and *Booking Funnel* (success rate). Is it all users or some? Which service?
3. **Set the severity** and announce it with the IC's name.
4. **Look for a recent change**: `helm history booking-platform -n $NS` and `k get rollouts`. A release in the last hour is the first suspect; rolling it back is the cheapest mitigation ([§6](#6-deployment-rollback)).
5. **Mitigate before you diagnose**: roll back, scale up, open a circuit by taking a broken dependency out. Root cause can wait; customers cannot.
6. **Communicate**: first status update within 15 minutes for SEV-1.

```mermaid
flowchart TD
    A[Alert or report] --> B{Booking path failing?<br/>System Overview: 5xx, success rate}
    B -- no --> C{Payments or sagas affected?<br/>Payment Pipeline, Saga Monitoring}
    B -- yes --> D{Release in the last hour?<br/>helm history}
    D -- yes --> E[Roll back: §6] --> V[Verify: error rate back to normal]
    D -- no --> F{Which dependency?<br/>/actuator/health/dependencies}
    F -- database --> G[§3 PostgreSQL]
    F -- Kafka --> H[§4 Kafka]
    F -- Redis --> I[§5 Redis: correctness unaffected,<br/>expect latency]
    F -- none, pods crashing --> J[§2 restart, check OOMKilled and logs]
    C -- yes --> K[§7 Sagas and payments]
    C -- no --> L[SEV-3/4: ticket, fix in hours]
```

### Communication template

```
[SEV-n] <one line: what users see>
Impact: <who, since when (UTC), what fraction>
Status: investigating | mitigated | resolved
Next: <what we are doing>; next update at <time UTC>
IC: <name>
```

### After the incident

Within five working days, a blameless postmortem for every SEV-1 and SEV-2: timeline, impact (bookings and payments affected, from the database, not estimates), root cause, what went well, and actions with owners. Every action is an issue. If an alert was missing or late, one action is the alert.

---

## 2. Restarting a service

Restarts are safe: a pod stops taking traffic (readiness goes `REFUSING_TRAFFIC`), finishes the requests it has (up to 30 s) and stops; Kubernetes starts the new one before removing the old (`maxUnavailable: 0`). Scheduled jobs run on every pod and are idempotent (a version check lets only one pod act on a row), and every message consumer drops what it has already seen.

```bash
# Staging and production (Argo Rollouts): restarts the pods one by one
kubectl argo rollouts restart booking-service -n $NS
kubectl argo rollouts get rollout booking-service -n $NS --watch

# Development (Deployments)
k rollout restart deployment/booking-service
k rollout status deployment/booking-service

# One bad pod only (stuck, leaking): delete it, its ReplicaSet makes a new one
k delete pod <pod>
```

**Before restarting**, take what you need to find the cause later, because a restart throws it away:

```bash
k logs <pod> --previous                  # the last run, if it crashed
k describe pod <pod>                     # OOMKilled? failed probes? evicted?
# thread dump, if it hangs (pool waits, deadlocks); GC.heap_info if memory grows
k debug <pod> --image=eclipse-temurin:17-jdk --target=<container> -- jcmd 1 Thread.print > threads.txt
```

The images are distroless (no shell, no JDK tools), so `k debug` attaches a container with the JDK that shares the pod's process namespace; `<container>` is the service's name.

**Scaling** (the HPA keeps between its minimum and maximum; set the minimum to go higher for a known peak):

```bash
k get hpa
k patch hpa booking-service -p '{"spec":{"minReplicas":10}}'   # put back after the peak, or redeploy
```

**Restart did not help?** A service that crashes again at once usually cannot reach its database (readiness includes `db`) or failed a migration at start. Read `k logs <pod> --previous | head -100`, then [§3](#3-postgresql).

---

## 3. PostgreSQL

Each service has its own database on the same server: `booking_db`, `inventory_db`, `payment_db`, `saga_db`, `notification_db`, owned by `<name>_user`. With Vault, the services' users are short-lived (`v-…`); for a session of your own, use the admin user.

```bash
# In-chart instance (dev, staging)
k exec -it postgresql-0 -- psql -U postgres
# Production: the external cluster's admin endpoint, through your bastion
```

### Health

```sql
-- Who is connected, per database and state
SELECT datname, usename, state, count(*) FROM pg_stat_activity GROUP BY 1, 2, 3 ORDER BY 4 DESC;
-- The longest-running transactions: anything over a few seconds on the OLTP databases is wrong
SELECT pid, datname, now() - xact_start AS age, state, wait_event_type, left(query, 100)
  FROM pg_stat_activity WHERE xact_start IS NOT NULL ORDER BY age DESC LIMIT 10;
-- Who blocks whom
SELECT blocked.pid AS blocked, blocking.pid AS blocking, left(blocked.query, 60) AS waiting_query
  FROM pg_stat_activity blocked
  JOIN pg_stat_activity blocking ON blocking.pid = ANY(pg_blocking_pids(blocked.pid));
-- Replication (on the primary)
SELECT application_name, state, sync_state, replay_lag FROM pg_stat_replication;
```

Stop a runaway query with `SELECT pg_cancel_backend(<pid>);`, and only if that does not end it, `pg_terminate_backend(<pid>)`. The services retry what was cut off where it is safe to (`@DatabaseRetry`, idempotent writes).

### Connection pool exhausted

Symptoms: `hikaricp_connections_pending` > 0 on the *Infrastructure* dashboard, P99 rising, `503 SERVICE_UNAVAILABLE` with `Retry-After`, logs with `Connection is not available, request timed out`.

```mermaid
flowchart TD
    A[Pool pending > 0] --> B{Long transactions in pg_stat_activity?}
    B -- yes --> C[Cancel them; find the code path from the query text and a trace]
    B -- no --> D{Total connections near max_connections 200?}
    D -- yes --> E[Too many pods × pool size: lower maximum-pool-size or scale the database;<br/>capacity-and-slo.md §7]
    D -- no --> F{Load legitimately higher?<br/>request rate on System Overview}
    F -- yes --> G[Scale the service; the database has room]
    F -- no --> H[Slow queries: pg_stat_statements, EXPLAIN ANALYZE]
```

### Failover

- **Production (Patroni or managed)**: failover is automatic, within 60 s, with no committed transaction lost (synchronous standby, [ADR-007](architecture-decision-records.md#adr-007-postgresql-per-service)). The services see a burst of failed connections, answer `503` with `Retry-After` for the window and recover without a restart. With Patroni: `patronictl -c /etc/patroni.yml list` shows the leader and lag; `patronictl switchover` moves the leader for maintenance (planned, no loss); `patronictl failover` forces it when the leader is gone. On a managed database use its console.
- **In-chart instance (dev, staging)**: there is no standby to promote (the read replicas of `postgresql.readReplicas` are not promoted). If `postgresql-0` is down, Kubernetes restarts it on its volume; if the volume is lost, restore from backup (below).

After any failover: check that the services are ready (`k get pods`), that *Saga Monitoring* shows sagas finishing again, and that `OutboxBacklog` clears.

### Read replicas

Reads marked `@ReplicaRead` go to two replicas per database ([read-replicas.md](read-replicas.md)); a replica more than 1 s behind or unreachable gets none, and the primary serves them. So `ReplicaLagHigh` and `ReplicaUnreachable` cost primary capacity, not correctness.

```bash
# Lag as the services see it, in Prometheus: max by (application, replica) (platform_db_replica_lag_seconds)
# In-chart replicas: replaying, and how far
k exec -it postgresql-replica-0 -- psql -U postgres -c "SELECT pg_is_in_recovery(), pg_last_wal_replay_lsn(), now() - pg_last_xact_replay_timestamp() AS since_last_replayed"
# Production: Patroni's view (Lag in MB per member)
patronictl -c /etc/patroni.yml list
```

- **Behind because of a long query on the replica** (replay waits for it, up to `max_standby_streaming_delay`, 30 s): find it in the replica's `pg_stat_activity` and cancel it.
- **Behind because of write load or disk**: the replica's disk and CPU; it catches up by itself once the burst ends.
- **An in-chart replica that no longer finds its WAL** (`requested WAL segment ... has already been removed` in its log, after being down longer than `postgresql.walKeepSize` covers): delete its volume and pod; it starts again from a new base backup: `k delete pvc data-postgresql-replica-0 && k delete pod postgresql-replica-0`.

### Backup and restore (in-chart instance)

```bash
k exec postgresql-0 -- pg_dump -U postgres -Fc booking_db > booking_db.dump
k exec -i postgresql-0 -- pg_restore -U postgres -d booking_db --clean --if-exists < booking_db.dump
```

Production backups are the managed service's or Patroni's (base backups and WAL archiving), with point-in-time recovery; test a restore every quarter.

### A migration failed at start

The pod logs `FlywayException` and does not become ready; the old version keeps serving (blue-green, or `maxUnavailable: 0`). Roll the release back ([§6](#6-deployment-rollback)), fix the migration in a new release, and if Flyway recorded a failed row, remove it: `DELETE FROM flyway_schema_history WHERE success = false;` in that service's database. Never edit a migration that succeeded somewhere: add a new one.

---

## 4. Kafka

Topics (12 partitions, 7 days, each with a `.DLT` dead-letter topic): `booking-events`, `payment-events`, `inventory-events`, `notification-requests`, and the `saga-*` topics. Consumers: group `notification-service` on `notification-requests`; groups `audit-service` and `analytics-service` on the three event topics (all in the Notification Service). The services write events to an **outbox** table in their own database first, and a relay publishes them, so Kafka being down loses nothing: the outbox grows and drains afterwards.

```bash
k exec -it kafka-0 -- bash
kafka-topics --bootstrap-server localhost:9092 --describe --under-replicated-partitions   # empty when healthy
kafka-consumer-groups --bootstrap-server localhost:9092 --describe --group notification-service
kafka-consumer-groups --bootstrap-server localhost:9092 --describe --group audit-service
```

`LAG` is the messages not yet processed per partition; it should hover near 0.

### Consumer lag growing

1. Is the consumer running? `k get pods -l app.kubernetes.io/name=notification-service`. Logs with `Error handler` or repeated retries mean a failing message: it goes to `<topic>.DLT` after the retries, and the lag moves on.
2. Is it slow? Sending e-mail and SMS waits on the providers: the *Infrastructure* dashboard shows the HTTP client latency. Scale the Notification Service up to at most 12 pods (one per partition).
3. A broker down? See below.

### Dead letters

```bash
# What is there (the values are Avro: use the Schema Registry's console consumer)
k exec -it deploy/schema-registry -- kafka-avro-console-consumer \
  --bootstrap-server kafka:9092 --property schema.registry.url=http://localhost:8081 \
  --topic notification-requests.DLT --from-beginning --max-messages 20 --property print.headers=true
```

The headers say why each message failed (`kafka_dlt-exception-message`). Fix the cause first (a bug: release the fix; a provider outage: wait for it). Then replay the **source** topic from before the first failure: every consumer drops what it has seen (`processed_events`), so only the failed messages take effect.

```bash
# Stop the consumer group's members first: a group with members cannot be reset.
# Staging and production: rollout/notification-service; development: deploy/notification-service.
# The HPA leaves a workload scaled to 0 alone.
k scale rollout/notification-service --replicas=0
kafka-consumer-groups --bootstrap-server localhost:9092 --group notification-service \
  --topic notification-requests --reset-offsets --to-datetime 2026-02-07T10:00:00.000 --dry-run
kafka-consumer-groups --bootstrap-server localhost:9092 --group notification-service \
  --topic notification-requests --reset-offsets --to-datetime 2026-02-07T10:00:00.000 --execute
k scale rollout/notification-service --replicas=3          # its HPA minimum
```

### A broker is down

With 3 brokers and `min.insync.replicas=2`, one broker down is invisible to the services (SEV-3); two down stops writes: the outbox absorbs them (`OutboxBacklog` fires) and nothing is lost. Look at `k describe pod kafka-<n>` (OOMKilled? disk full: `k exec kafka-<n> -- df -h /var/lib/kafka`), fix, and let the StatefulSet restart it. When it is back, `--under-replicated-partitions` must become empty.

### Outbox backlog

```sql
-- In the database of the service named in the alert
SELECT count(*), min(created_at) FROM outbox WHERE published_at IS NULL;
```

A backlog with Kafka healthy means the relay is not running or fails on a message: the service's logs say which. The topics are created by the `kafka-topics` Job at every install and upgrade; a missing topic is fixed by `helm upgrade` (or re-running the Job).

---

## 5. Redis

Redis is a cache and the rate limiter's store, never the source of truth ([ADR-009](architecture-decision-records.md#adr-009-database-first-idempotency-with-in-flight-state-redis-as-cache-only)). When it is down, every answer stays correct: idempotency falls back to PostgreSQL, the caches miss to the database, and the gateway **lets requests through without rate limits** (`RateLimitingFailedOpen`). Expect higher database load and latency, not errors.

```bash
k exec -it redis-0 -- redis-cli ping                       # PONG
k exec -it redis-0 -- redis-cli info memory | grep -E 'used_memory_human|maxmemory_human|evicted'
k exec -it redis-0 -- redis-cli info stats | grep -E 'keyspace_(hits|misses)|rejected'
k exec -it redis-0 -- redis-cli --latency -i 1             # Ctrl-C to stop
```

- **Out of memory / evictions climbing**: the caches are sized by TTL and evict least-recently-used keys; rising evictions mean a smaller hit rate, not a failure. Raise `redis.resources.limits.memory` and `maxmemory` in the values.
- **Flushing the cache** is safe (`redis-cli FLUSHDB`) but every service then misses at once; do it only at low traffic, and never during a flash sale. The inventory cache warms the top 1000 items itself at start.
- **Redis restarted**: nothing to do. The rate-limit buckets start full.

---

## 6. Deployment rollback

A release that misbehaves is rolled back first and understood afterwards. Rollback is always safe because migrations only add (expand/contract, [deployment.md §2](deployment.md#what-makes-it-safe-here)): the old version runs on the new schema.

```mermaid
flowchart TD
    A[Bad release suspected] --> B{Rollout still in analysis?<br/>kubectl argo rollouts get rollout X}
    B -- yes --> C[kubectl argo rollouts abort X:<br/>traffic back to the old pods at once]
    B -- no, fully promoted --> D{Old pods still up?<br/>scaleDownDelaySeconds: 10 min staging, 15 prod}
    D -- yes --> E[sh scripts/deploy.sh --rollback prod:<br/>selector switch, seconds]
    D -- no --> F[sh scripts/deploy.sh --rollback prod:<br/>new pods of the old version, minutes]
    C & E & F --> G[Verify: error rate, smoke test]
    G --> H[Pin: no deploy of that commit until fixed]
```

```bash
helm history booking-platform -n $NS                         # revision, chart, commit tag, date
kubectl argo rollouts get rollout booking-service -n $NS     # which version takes traffic
kubectl argo rollouts abort booking-service -n $NS           # one service back, during its analysis
sh scripts/deploy.sh --rollback prod                         # the whole release back one revision
helm rollback booking-platform <revision> -n $NS --wait      # to a specific revision
sh scripts/smoke-test.sh https://api.booking.example.com     # check the public path
```

A rollback through Helm undoes configuration changes too (values). A rollback cannot undo data a broken version wrote: if it wrote bad data, it is a SEV-1 data incident on its own.

---

## 7. Sagas and payments

```bash
# A saga by id (admin token)
curl -H "Authorization: Bearer $ADMIN_TOKEN" https://api.booking.example.com/api/v1/admin/sagas/<sagaId>
```

```sql
-- saga_db: sagas past their next action by 15 minutes (planned backoffs move next_action_at, so they are not here)
SELECT id, booking_id, status, step_attempts, next_action_at, failure_reason FROM saga_instances
 WHERE status NOT IN ('COMPLETED', 'COMPENSATED', 'AUTH_FAILED', 'MANUAL_REVIEW')
   AND next_action_at < now() - interval '15 minutes';
-- Waiting for a person
SELECT id, booking_id, failure_reason, updated_at FROM saga_instances WHERE status = 'MANUAL_REVIEW';
-- The steps of one
SELECT step_name, status, retry_count, error, issued_at, completed_at FROM saga_steps
 WHERE saga_id = '<sagaId>' ORDER BY issued_at;
```

**A saga in `MANUAL_REVIEW`** (alert `SagaNeedsAPerson`) failed a step after the pivot 8 times. Read its steps: if the cause is gone (a participant was down), the recovery sweep will not retry it by itself; decide:

- the booking should stand (payment captured, inventory sold): fix the remaining step's cause and ask the developers to re-drive it;
- the booking should not stand: compensate it, which voids or refunds the payment and releases the inventory: `curl -X POST -H "Authorization: Bearer $ADMIN_TOKEN" -H "Idempotency-Key: $(uuidgen)" https://api.booking.example.com/api/v1/admin/sagas/<sagaId>/compensate`.

Tell the customer through support either way.

**Orphaned payments** (alert `OrphanedPaymentsFound`): the reconciliation job found captured payments without a confirmed booking and refunds them; the alert is to know it happened, and why. Search the logs for `reconciliation` and the payment ids.

**Unknown payment outcomes** (alert `PaymentOutcomeUnknown`): the provider did not answer clearly. The saga asks again under the same gateway key; nothing to do unless they pile up, which means the provider is in trouble: check its status page.

---

## 8. Scheduled jobs

The jobs that matter for correctness report to `job_runs_total{job,outcome}`, `job_items_total{job,result}` and `job_last_success_timestamp_seconds{job}`: `booking-expiration` (every minute, Booking), `saga-recovery` (every 15 s) and `payment-reconciliation` (every five minutes, both Orchestration). `ScheduledJobNotRunning` fires when one has not succeeded for five times its interval or more, `ScheduledJobFailing` when runs or items fail. The other jobs (queued-booking sweep, idempotency-key cleanup, outbox relay and cleanup, pending-notification sweep) show up as their effects: `booking_queue_depth`, `outbox_pending`, notifications stuck in `PENDING`.

Every job runs on every pod and is idempotent, so a job that runs nowhere means no pod of that service is running. A failing job logs `Job <name> failed; the next run tries again` with the exception.

---

## Related

[alerting.md](alerting.md) · [developer-guide.md](developer-guide.md) · [troubleshooting.md](troubleshooting.md) · [failure-scenarios.md](failure-scenarios.md) · [deployment.md](deployment.md) · [observability.md](observability.md) · [pci-dss.md](pci-dss.md) (security incidents)
