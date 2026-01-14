# Failure Scenarios and Recovery Strategies

## Purpose

Catalog of production failure modes: detection, impact, concrete recovery mechanism, prevention, and the alert that fires. Every scenario names its mechanism — there are no placeholder sections. Cross-references: [payment-orchestration.md](../architecture/payment-orchestration.md) (saga/timeouts/webhooks), [capacity-and-slo.md](capacity-and-slo.md) (budgets), [data-model-and-flow.md](../architecture/data-model-and-flow.md) (schemas/state guards).

---

## 1. Payment Failures

### 1.1 Gateway timeout — ambiguous outcome

**Failure**: authorize/capture call exceeds 8 s; we do not know whether it landed.

**Detection**: HTTP timeout in the Payment Service worker; `payment_gateway_timeout_total` rate; circuit-breaker state change.

**Impact**: bounded, by design — the user is on the async path ([ADR-002](architecture-decision-records.md)) polling status, so nobody hangs on a spinner; the attempt sits in `AUTH_UNKNOWN`.

**Recovery (the designed procedure, [payment-orchestration.md §4](../architecture/payment-orchestration.md))**: payment CAS → `AUTH_UNKNOWN`; status queries at 10/30/60 s race the gateway webhook; first resolver wins by CAS. Past the 120 s resolution deadline: reply `AuthorizationFailed` (user unblocked, attempt terminal, hold retained for retry) and leave an open resolution task — a late-discovered auth is **auto-voided**. Worst case for the customer: a pending hold that drops off. Never a charge without a booking.

**Prevention**: 8 s timeout sized from gateway P99.9; circuit breaker (50 % failures over 20 calls → open, half-open probe 30 s) stops hammering a down gateway; bulkhead worker pool isolates gateway calls; the 90 req/s budget limiter prevents self-inflicted rate-limit "timeouts".

```yaml
alert: PaymentGatewayTimeoutSpike
expr: rate(payment_gateway_timeout_total[5m]) / rate(payment_gateway_calls_total[5m]) > 0.05
severity: critical
```

### 1.2 Payment captured but confirmation lost (crash between steps)

**Failure**: any component dies between gateway success and downstream state commit.

**Detection**: saga recovery sweep (no transition > 5 min); reconciliation hourly sweep (`CAPTURED` payment without `CONFIRMED` booking; `AUTHORIZED` > 30 min without saga progress).

**Recovery — forward, not compensating**: this can only happen **after the pivot**, so the saga re-drives forward: `ConfirmBooking` is a local CAS (idempotent, replayable); capture replays reuse the persisted gateway key ([crash-point matrix](../architecture/payment-orchestration.md#3-gateway-idempotency-key-lifecycle), [Diagram 6](../architecture/sequence-diagrams.md)). Pre-pivot crashes re-drive the pending step the same way; the outbox guarantees no transition event was lost.

**Prevention**: outbox atomicity (state + event in one transaction, [ADR-008](architecture-decision-records.md)); record-then-call for every gateway operation; graceful shutdown (readiness gate + drain) shrinks — but does not need to eliminate — the crash windows, because every window has a replay answer.

```yaml
alert: CapturedWithoutConfirmedBooking
expr: recon_captured_without_booking_total > 0
severity: critical
```

### 1.3 Duplicate payment request (client retry / double click)

**Failure**: same logical request arrives twice — network retry, double-click, or a replay days later.

**Recovery/prevention (layered, [ADR-009](architecture-decision-records.md))**:
1. **Atomic idempotency gate** — `INSERT … ON CONFLICT` on `(user_id, idempotency_key)`. Concurrent duplicate sees `IN_PROGRESS` → `409 + Retry-After` (the concurrent-execution window is closed *before* any work happens). Later duplicate sees `COMPLETED` → stored response replayed. Key reuse with a different body → `422`.
2. **One live attempt per booking** — partial unique index `uq_payments_active`.
3. **Gateway key dedup** — even a duplicate that somehow reached the gateway replays the original result (`pay-{paymentId}-auth`).

The DB gate is the correctness layer; Redis only caches `COMPLETED` responses (see 4.3).

```yaml
alert: IdempotencyReplayRateHigh
expr: rate(idempotency_replay_total[10m]) / rate(http_mutating_requests_total[10m]) > 0.25
severity: info   # elevated client-side retry storms; not a correctness risk
```

---

## 2. Inventory Consistency

### 2.1 Concurrent grab of the last unit

**Failure mode addressed by construction**: N requests race for the final unit.

**Mechanism**: the reserve is a single conditional `UPDATE … WHERE reserved + sold + q <= total_capacity` ([ADR-004](architecture-decision-records.md)) — Postgres serializes writers on the row lock for microseconds; exactly one wins; the rest get zero-rows-updated → `409 SOLD_OUT`. There is no read-then-write window, no version-retry storm, and the `chk_no_oversell` CHECK constraint backstops any future code defect. *(The old scenario listed "negative inventory in DB" as a detector — impossible under the constraint; detection is now drift-based.)*

**Detection (defense in depth, not primary)**: nightly drift audit — `sold` vs. count of `CONFIRMED` reservations, `reserved` vs. count of `RESERVED`; any CHECK-constraint violation in logs (should be zero forever) is a Sev-1 signal of a code path bypassing the conditional update.

**Flash-sale posture**: per-item admission (500 holds/s) keeps hot-row utilization < 30 % of ceiling; post-sell-out requests are rejected from the cached sold-out marker without touching Postgres ([capacity-and-slo.md §2](capacity-and-slo.md)).

```yaml
alert: InventoryDriftDetected
expr: inventory_drift_units != 0
severity: critical
```

### 2.2 Reservation leak (hold never released)

**Failure**: compensation didn't run — orchestrator lost the saga, an event was never produced, or a release command dead-lettered.

**Detection**: reservation sweep — `idx_reservations_sweep` finds rows `RESERVED` past `expires_at + 5 min` (the +5 min defers to the expiry interlock, which owns the first 10 minutes); recon hourly check; drift audit.

**Recovery**: the sweep emits `ExpireBookingRequested` into the same interlock as normal expiry ([payment-orchestration.md §5](../architecture/payment-orchestration.md)) — it never frees inventory directly, so a leaked-looking hold whose payment is mid-flight is still handled correctly. Release itself is a state-guarded transition (`RESERVED→EXPIRED`), so replays are no-ops.

**Prevention**: outbox (compensation commands can't be lost between DB and broker); DLT + page on compensation exhaustion (§3.3); `UNIQUE(booking_id)` on reservations makes reserve idempotent so retried creates can't double-hold.

```yaml
alert: StaleReservations
expr: inventory_reservations_stale_total > 10
severity: warning
```

---

## 3. Messaging Failures

### 3.1 Consumer crash with uncommitted offset (duplicate delivery)

**Failure**: consumer applies its effect, dies before committing the offset; message redelivered.

**Recovery — the idempotent-consumer mechanism (concrete)**: every consumer transaction is `BEGIN → INSERT processed_events(event_id, consumer) → apply state change (CAS-guarded) → COMMIT → ack offset`. Redelivery hits the `processed_events` PK conflict → skip and ack. If the crash occurred *before* the commit, nothing happened — redelivery is a clean first processing. Both orders are safe; there is no window.

**Detection**: `processed_events` conflict counter (normal, low), consumer rebalance metrics, lag spikes after restarts.

```yaml
alert: ConsumerLagHigh
expr: kafka_consumer_lag_seconds > 10
severity: warning
```

### 3.2 Kafka unavailable (broker loss, partition leaderless)

**Failure**: producers cannot publish; consumers stall.

**Impact — bounded by the outbox**: services keep committing state + outbox rows locally; **nothing is lost and no dual-write occurs** ([ADR-008](architecture-decision-records.md)). The relay backlog grows; sagas already in flight pause; the **hold path keeps working** (it is REST + local DB). User effect: confirmations delayed, holds still granted.

**Recovery**: relay drains the backlog in `id` order when brokers return; consumers resume from committed offsets; duplicate publishes from relay crash-replay are absorbed by `processed_events`.

**Guardrail**: if outbox backlog implies drain time approaching the hold window, admission control tightens payment initiations (`503 + Retry-After`) before holds expire en masse.

```yaml
alert: OutboxBacklogGrowing
expr: outbox_unpublished_rows > 50000 or outbox_oldest_unpublished_age_seconds > 120
severity: critical
```

### 3.3 Poison message / dead-letter topology

**Topology**: every consumer group has `<topic>.DLT`. Processing failure → 3 in-consumer retries (backoff 1 s/5 s/25 s) → publish to DLT with failure headers (exception, offset, consumer) → ack original (unblocks the partition — one poison message must not stall a saga partition).

**Who watches**: DLT depth > 0 for 15 min → ticket; any *compensation* command on a DLT → **page immediately** (money/inventory at stake). Redrive runbook: inspect headers → fix cause → replay via redrive tool into the original topic (consumers' dedup + CAS guards make replays safe) → verify recon clean.

```yaml
alert: CompensationDeadLettered
expr: dlt_messages_total{category="compensation"} > 0
severity: critical   # page
```

---

## 4. Datastore Failures

### 4.1 PostgreSQL primary failover

**Failure**: money-path primary dies.

**Impact**: writes to that service fail for the failover window (≤ 60 s, Patroni). **RPO 0 on Booking/Payment DBs** — the sync standby has every committed transaction ([capacity-and-slo.md §4](capacity-and-slo.md)); no committed booking or payment is ever replayed from backup.

**Application behavior during the window**: Hikari `connection-timeout 3 s` fails fast; hold requests return `503 + Retry-After 10`; saga consumers pause (messages wait — at-least-once absorbs the outage); nothing needs manual intervention post-failover.

```yaml
alert: PostgresPrimaryDown
expr: pg_up{role="primary"} == 0
severity: critical
```

### 4.2 Connection pool exhaustion

**Failure**: all server connections busy; requests queue at PgBouncer.

**Detection**: `pgbouncer_waiting_clients` and Hikari pending threads; P99 inflation.

**Recovery**: fail fast (3 s acquire timeout) rather than convoying; identify the culprit (leak detection at 60 s hold; `pg_stat_activity` for long transactions — the runbook query in §10); kill offending queries; scale read replicas if the load is legitimate reads misrouted to the primary.

**Prevention — the arithmetic is designed, not discovered** ([capacity-and-slo.md §7](capacity-and-slo.md)): pods × Hikari ≤ PgBouncer `max_client_conn`; server pool 50 ≪ Postgres `max_connections 200`; statement timeout 3 s on OLTP paths; **no external calls inside DB transactions anywhere** (transaction-boundary rules, [data-model-and-flow.md](../architecture/data-model-and-flow.md)) — the classic cause of pool exhaustion is structurally absent.

```yaml
alert: PgBouncerSaturation
expr: pgbouncer_active_server_connections / pgbouncer_pool_size > 0.9
severity: warning
```

### 4.3 Redis outage (full cluster loss) — *previously undocumented*

**Impact by function — correctness unaffected, by design**:

| Redis role | Behavior when down |
|---|---|
| Idempotency response cache | Falls through to the DB gate ([ADR-009](architecture-decision-records.md)) — slower replays, zero correctness change |
| Inventory/browse cache | Misses go to read replicas — see stampede protection below |
| Status projection (polling) | Polls hit read replicas; raise `Retry-After` 2 s → 5 s via config to shed poll volume |
| Rate limiting / admission | **Fail-open with alert** (availability over throttling), *except* per-item flash-sale admission, which **fails closed** to a conservative static limit (200 holds/s) — an unprotected hot row is the one thing we won't risk |

**Stampede protection (always on, not just during outages)**: per-key single-flight coalescing in each instance (one loader per key, others wait); jittered TTLs (±20 %) so keys don't expire in phase; 1 s negative caching for sold-out/missing keys. A cold-cache restart therefore ramps smoothly instead of dogpiling the replicas.

```yaml
alert: RedisDown
expr: redis_up == 0
severity: critical
```

The gateway counts every request it lets through without a working limiter, whatever the cause. After repeated failures a circuit breaker skips Redis altogether, so an outage does not add latency to each request.

```yaml
alert: RateLimitingFailedOpen
expr: sum(rate(gateway_rate_limit_requests_total{outcome="error"}[1m])) > 0
severity: critical
```

### 4.4 Read-replica lag

**Impact**: history/admin reads go stale; user-facing correctness is unaffected because a user's own bookings read from the **primary** and reserve decisions never consult replicas ([capacity-and-slo.md §5](capacity-and-slo.md)).

**Recovery**: lag > 10 s → route that replica out (health check includes `pg_last_wal_replay_lsn` delta); lag > 60 s → all replica traffic to remaining replicas or primary with load shedding on analytics endpoints.

---

## 5. Distributed-System Failures

### 5.1 Network partition

**Prevention-first**: quorum everywhere — Patroni + Postgres fencing (old primary demoted; split-brain writes impossible), Kafka `min.insync.replicas=2` (minority partition can't ack), Kubernetes leader election for ShedLock DB-backed locks (lock table lives in Postgres, so scheduling authority follows DB quorum).

**Detection**: inter-service error/latency spike per zone; replication disconnects; partial health-check failures with asymmetric reachability.

**Mitigation during**: minority-side pods fail their DB health checks → removed from load balancing → clients land on the quorum side; sagas on the minority side simply stall and re-drive after healing (at-least-once + state guards make this boring, which is the point).

**Recovery**: restore network; verify no fencing violations (`pg_rewind` status); run the drift audit + recon sweep once; exit incident when recon is clean. This scenario is semi-automated: the *system* self-protects; the *verification* is human.

### 5.2 Orchestrator outage (all pods)

**Impact — partial by design**: the **hold path continues** (Booking + Inventory only); payment initiations queue in `saga-commands`; in-flight sagas freeze. Holds approaching expiry are safe: expiry is orchestrator-owned, so nothing releases inventory out from under a frozen saga — on recovery, expiry requests process through the normal interlock, and genuinely-late auths get voided ([payment-orchestration.md §5](../architecture/payment-orchestration.md)).

**Recovery**: pods return → consumer group rebalances → command backlog drains (watch the drain-time guardrail) → recovery sweep re-drives anything that missed its window.

```yaml
alert: SagaProcessingStalled
expr: rate(saga_transitions_total[5m]) == 0 and saga_active_count > 0
severity: critical
```

### 5.3 Stuck saga (no transition, pods healthy)

**Detection**: `idx_saga_stuck` sweep — non-terminal, `next_action_at` overdue by 5 min → re-drive last unanswered command; overdue 15 min → **page** with saga id, step, and last reply. Scheduled waits are not "stuck": the capture retry-forward schedule advances `next_action_at` to each planned retry, so a saga in a designed 1 h/6 h backoff is never hammered or paged by this sweep, and `MANUAL_REVIEW` alerts via its own queue-depth ticket instead ([data-model-and-flow.md](../architecture/data-model-and-flow.md#orchestration-service-schema)).

**Resolution tooling (designed, not improvised)**: admin endpoints on the orchestrator — inspect saga timeline (`saga_steps`), force-retry a step, force-compensate (pre-pivot only; post-pivot the tool offers forward options + `MANUAL_REVIEW`), and annotate for audit. Every manual action emits the same events as the automated path, so recon stays truthful.

---

## 6. Webhook Storm / Replay Attack

**Failure**: gateway redelivery storm, or an attacker replaying captured webhook payloads.

**Defenses** ([payment-orchestration.md §7](../architecture/payment-orchestration.md)): HMAC signature (constant-time compare) + ±5 min timestamp tolerance bounds the replay window; `webhook_events` PK dedup makes replays no-ops; webhook ingress has its own rate limit and worker pool (a storm cannot evict user-facing capacity); CAS guards mean even a *validly-signed but stale* event cannot regress payment state.

```yaml
alert: WebhookSignatureFailures
expr: rate(webhook_signature_invalid_total[5m]) * 60 > 10   # > 10 failures/minute
severity: critical   # key rotation drift or active attack
```

---

## 7. Degradation Ladder (what sheds first — the designed answer to "graceful degradation")

| Level | Trigger | Action | User experience |
|---|---|---|---|
| 0 | Normal | — | Full service |
| 1 | Notification/analytics backlog | Shed non-critical consumers (pause analytics, batch notifications) | None visible |
| 2 | Read pressure / Redis loss | Poll `Retry-After` 2→5 s; browse from replicas; admission tightens to static limits | Slower refresh |
| 3 | Payment path impaired (gateway or Kafka degraded) | Holds still granted; payment initiations `503 + Retry-After`; banner via status field | Can hold, pay shortly after |
| 4 | Booking/Inventory DB write path down | Holds fail fast `503 + Retry-After`; **reads continue** from caches/replicas; no partial writes possible | Browse-only mode |

Each level is a feature flag, flipped automatically by its trigger metric and manually reversible. The ladder is exercised in chaos drills (future-improvements.md).

---

## 8. Deployment and Schema-Migration Failures

**The blue-green × Flyway interplay (previously unspecified)**: during any deploy, two app versions run against **one** schema. Therefore every migration is **expand/contract**: (1) *expand* — add nullable columns/new tables/indexes `CONCURRENTLY` (no table rewrites, no long locks); deploy code that writes both shapes; (2) *migrate* — backfill in batches (throttled, off-peak); (3) *contract* — only after the old version is retired and a full rollback horizon has passed, drop old columns in a later release. Rollback is therefore always app-only (≤ 5 min); **schema rollback is never required** and never performed under incident pressure.

**Failed-deploy detection**: canary error-rate/latency gates; automatic rollback on SLO-burn alerts; migrations run before rollout and are verified idempotent (Flyway checksums in CI against a production-schema clone).

---

## 9. Failure Summary Matrix

| Scenario | Detection | Recovery | Automation |
|---|---|---|---|
| Gateway timeout (ambiguous) | < 8 s | ≤ 120 s resolution; late auth auto-void | Full |
| Captured w/o confirmation | ≤ 5 min (sweep) | Forward re-drive | Full |
| Duplicate request | Immediate (gate) | Replay stored response | Full |
| Last-unit race | N/A — prevented by construction | — | Full |
| Reservation leak | ≤ 5 min past window | Interlocked release | Full |
| Consumer duplicate delivery | Immediate (dedup PK) | Skip | Full |
| Kafka outage | < 1 min | Outbox drain on recovery | Full |
| Poison message | 3 retries | DLT + redrive runbook | Semi (redrive is human) |
| PG primary failover | < 10 s | ≤ 60 s, RPO 0 | Infra |
| Pool saturation | < 1 min | Fail-fast + runbook | Semi |
| Redis loss | < 1 min | Degrade per table §4.3 | Full |
| Orchestrator outage | < 1 min | Backlog drain + re-drive | Full |
| Network partition | < 1 min | Quorum/fencing; human verification | Semi |
| Webhook storm/replay | Immediate | Dedup/no-op | Full |

---

## 10. Runbook: Common Commands

```bash
# Pods and health
kubectl get pods -n booking-system
kubectl logs -f deployment/orchestration-service --tail=100
curl http://api-gateway:8010/actuator/health

# Postgres: replication + long transactions
psql -c "SELECT application_name, sync_state, replay_lag FROM pg_stat_replication;"
psql -c "SELECT pid, now()-xact_start AS age, state, left(query,80) FROM pg_stat_activity
         WHERE state <> 'idle' ORDER BY age DESC LIMIT 10;"

# Outbox backlog per service
psql -c "SELECT count(*), min(created_at) FROM outbox WHERE published_at IS NULL;"

# Kafka: lag and DLTs
kafka-consumer-groups --bootstrap-server kafka:9092 --describe --group orchestrator
kafka-console-consumer --bootstrap-server kafka:9092 --topic saga-commands.payment.DLT --from-beginning

# Stuck sagas (scheduled backoffs advance next_action_at, so they don't appear here)
psql -c "SELECT id, booking_id, status, next_action_at FROM saga_instances
         WHERE status NOT IN ('COMPLETED','COMPENSATED','AUTH_FAILED','MANUAL_REVIEW')
         AND next_action_at < now() - interval '15 minutes';"
```

## Related Documents

[payment-orchestration.md](../architecture/payment-orchestration.md) · [capacity-and-slo.md](capacity-and-slo.md) · [architecture-decision-records.md](architecture-decision-records.md) · [sequence-diagrams.md](../architecture/sequence-diagrams.md)
