# Capacity Model and SLOs

## Purpose

This document is the **single source of truth for every load-bearing number** in the system: traffic model, conversion funnel, flash-sale math, latency/availability SLOs and their composition, storage projections, and connection-pool arithmetic. Other documents reference these values; they do not restate them. If a number here changes, it changes everywhere.

Timeout values are the one exception: the authoritative timeout hierarchy lives in [payment-orchestration.md](../architecture/payment-orchestration.md#5-timeout-hierarchy-and-the-expiry-interlock) because each timeout is defined by its position in the saga.

---

## 1. Business Volume and Traffic Model

### Baseline volume

| Quantity | Value | Derivation |
|---|---|---|
| Confirmed bookings | **10 M / month** | Business input |
| Average confirmed rate | ~3.9 /s | 10 M ÷ (30 × 86,400) |
| Peak-hour confirmed rate | ~32 /s | ~8× average (evening peaks, promos) |
| Year 1 / 2 / 3 bookings | 120 M / 250 M / 500 M per year | Growth plan |

### Normal peak-hour API traffic (~1,000 req/s total)

| Traffic class | Rate | Notes |
|---|---|---|
| Inventory/browse reads | 700 /s | ~85–90 % Redis cache hit |
| Booking status polls | 150 /s | Served from status cache (see §5) |
| Hold attempts (`POST /bookings`) | 100 /s | DB-only path (ADR-002) |
| Payment initiations | 40 /s | `202` enqueue |
| Other (cancel, history, admin) | ~20 /s | |

### Conversion funnel (normal peak hour) — closes the request-vs-booking ambiguity

```
100 /s  hold attempts
 └─ 60 /s holds created          (40 /s rejected: sold out, validation, hold-cap)
     └─ 40 /s payments initiated (20 /s abandoned before paying; holds expire)
         └─ 32 /s confirmed      (8 /s declined/failed after retries)
```

Stated assumptions: 60 % of attempts get a hold; ~67 % of holds proceed to payment; 80 % of payment initiations confirm. **Every initiation is exactly one authorize call**, so the gateway-budget table below must (and does) charge auths at the initiation rate. **"Requests" and "bookings" are different units everywhere in these docs** — the earlier 1,000 req/s vs 10 M bookings/month figures are reconciled by this funnel.

### Gateway call budget (normal peak)

Payment-gateway rate limit: **100 req/s** (account-level, per [assumptions.md](assumptions.md) TA6).

| Call type | Rate | Priority |
|---|---|---|
| Authorize | 40 /s (= initiation rate) | 1 (user is waiting) |
| Void | ~2 /s | 2 (releases customer funds) |
| Capture | 32 /s average (= confirm rate), **shaped** | 3 (deferrable minutes; retry-forward) |
| Refund / status queries | ~5 /s | 4 |

The Payment Service enforces a client-side limiter at **90 /s** (10 % headroom) with the priority order above; captures are the shock absorber — they may lag by minutes without user impact (ADR-005, payment-orchestration.md). Total steady demand ≈ 79 /s < 90 /s (≈ 12 % headroom before shaping even engages). This budget is monitored; sustained > 80 % triggers capacity review with the provider.

---

## 2. Flash-Sale Model (Worked Example)

**Scenario**: one item, 20,000 units, on-sale spike of **10,000 req/s** front-door arrivals.

**The central insight: payment volume is bounded by inventory, not by request rate.** Sold-out rejection is one failed conditional UPDATE (ADR-004) or a cached sold-out marker — the cheapest operation in the system. Only successful holds (≤ 20,000, total) ever generate payment work.

| Stage | Mechanism | Numbers |
|---|---|---|
| Front door | SCG per-item token bucket (ADR-011): **500 hold-admissions/s per item**; excess gets `429 + Retry-After` (jittered 1–3 s) | 10,000 /s arrive → 500 /s admitted → 9,500 /s rejected in < 5 ms each |
| Hold creation | Atomic conditional UPDATE on the hot row | 500 /s ≪ single-row ceiling (order of a few thousand TPS); sell-out in ≈ 20,000 ÷ 500 = **40 s** |
| Post-sell-out | Sold-out marker cached (Redis + gateway local, 1 s TTL) | The 10 k req/s wave gets `409 SOLD_OUT` without touching Postgres |
| Payment surge | Initiations arrive far faster than 90 /s → `saga-commands` topic absorbs the backlog | Worst case all 20,000 pay at once: drain 20,000 ÷ 90 ≈ **222 s ≈ 3.7 min** — comfortably inside the 10-minute hold window |
| Status polling | 20,000 holders polling every 2 s (`Retry-After`-guided) | ≤ 10,000 polls/s served from the Redis status projection, not Postgres |

**Guardrails**: queue-depth alert on `saga-commands` lag (page if projected drain time > 6 min — hold expiry risk); the 500/s admission rate is per-item configuration, chosen to keep hot-row utilization < 30 % of ceiling; hold-cap per user (3 active holds, 1 per item) blunts bot hoarding (see failure-scenarios.md).

**Known limit (stated, not hidden)**: a single item's hold throughput is bounded by one Postgres row. If a future sale needs > ~2,000 holds/s on one item, the roadmap answer is inventory sub-pooling (split the row into N buckets); see future-improvements.md.

### Peak thread math (closes the old in-flight-request impossibility)

Hold path in-flight (Little's law: arrival rate × **mean** residence time) = 10,000 req/s × ~100 ms mean ≈ **1,000 concurrent requests** system-wide — and during a flash sale most requests are < 5 ms admission rejections, pulling the true mean far lower still. Even pricing *every* request at the 300 ms P99 (a deliberate over-bound; concurrency is governed by the mean, not the tail) caps it at 3,000. Capacity: 20 booking pods × 200 Tomcat threads = 4,000 threads — ~4× headroom at the realistic figure, ≥ 1.3× even at the pessimistic bound, because no request thread ever waits on the gateway (ADR-002/003). The prior sync design needed 30,000–50,000 in-flight requests; that is why it was replaced.

---

## 3. SLOs

### Latency (per API, measured at the gateway)

| Operation | P50 | P99 |
|---|---|---|
| `POST /bookings` (hold) | < 80 ms | **< 300 ms** |
| `GET /inventory/{itemId}` | < 10 ms | < 50 ms |
| `POST /bookings/{id}/payment` (enqueue) | < 50 ms | < 150 ms |
| `GET /bookings/{id}` (status poll) | < 10 ms | < 50 ms |
| Payment confirmation, end-to-end (initiation → terminal state observable) | ≤ 3 s | ≤ 30 s (includes transient-retry budget) |

### Availability (per journey, 30-day windows)

| Journey | SLO | Error budget |
|---|---|---|
| Browse + hold (no gateway dependency) | **99.9 %** | 43.2 min/month |
| Payment confirmation (gateway-dependent) | **99.4 % composed** / internal-cause budget 99.9 % | see composition below |
| Status/history reads | 99.9 % | 43.2 min/month |

### Correctness invariants (not SLOs — any violation is a Sev-1)

- Overselling: **zero** (`reserved + sold ≤ total_capacity`, enforced in-database)
- Duplicate charge: **zero** (idempotency ADR-009 + gateway keys, payment-orchestration.md)
- Committed-transaction loss on money paths: **zero** (RPO 0, §4)

### Funnel success SLO (fixes the old unmeasurable ">99 % of attempts")

`booking_success = confirmed / (payment_initiations − user_declines − user_abandons)` ≥ **99.5 %**. Sold-out rejections and card declines are *correct behavior*, counted separately (`bookings_rejected_soldout_total`, `payments_declined_total`) and excluded from the SLO denominator. Flash-sale addendum: 5xx rate < 1 % at the gateway during declared sales.

### Availability composition (the math, previously missing)

Hold journey (serial): SCG 99.99 × Booking svc 99.99 × Booking DB 99.97 × Inventory svc 99.99 × Inventory DB 99.97 ≈ **99.91 %** — the 99.9 % SLO holds, with the budget dominated by database events (13 min/month each; Patroni failover ≈ 60 s per event). Redis does not appear: its loss degrades latency, not availability (ADR-009, failure-scenarios.md).

Payment journey: hold-journey factors × Kafka 99.95 × Payment svc/DB 99.99/99.97 × **gateway 99.5** ≈ **99.4 %**. The gateway SLA dominates; this is stated rather than hidden. Our *internally-caused* unavailability budget for this journey remains 99.9 %.

---

## 4. Durability: RPO / RTO per Datastore

| Datastore | Replication | RPO | RTO | Rationale |
|---|---|---|---|---|
| Payment DB, Booking DB | 1 synchronous standby (`synchronous_commit=on`) + 1 async | **0** | ≤ 60 s (Patroni) | Money paths; NFR "zero loss of committed transactions" is now real, not aspirational |
| Inventory DB, Saga DB | Async standby | ≤ 5 s (replication lag bound) | ≤ 60 s | Holds are reconstructible: post-failover, reconciliation replays recent booking/saga events against inventory (state-guarded, idempotent — [payment-orchestration.md §8](../architecture/payment-orchestration.md)); sagas re-drive from last persisted step |
| Notification DB | Async standby | ≤ 5 min | ≤ 5 min | Re-send tolerance |
| Kafka | RF 3, `acks=all`, min.insync.replicas 2 | 0 for acked messages | broker restart | |
| Redis | Replica + AOF everysec | cache — loss is a non-event | n/a | Never the source of truth (ADR-009) |

PITR backups (15-min granularity) exist on all databases as **disaster recovery of last resort** (region loss, operator error) — they are not the RPO story and the docs no longer imply otherwise. Sync-standby write-latency cost on money paths: ~1–2 ms per commit, accepted (ADR-007).

---

## 5. Read Paths and Caching

| Read | Source | Consistency note |
|---|---|---|
| Inventory availability (browse) | Redis (write-through on every inventory mutation, 5-min TTL backstop, jittered ±20 %) | Advisory only — **the reserve decision is always the database's** (ADR-004); a stale cache can cost a wasted attempt, never an oversell |
| Booking status poll (`GET /bookings/{id}`) | Redis status projection maintained by a **booking-events consumer** (outbox-backed — a state change can never miss the projection, unlike a dual write; typical lag < 1 s), 60 s TTL backstop; projection miss falls through to the primary | Fresh-write polls simply miss and hit the primary; a crash can never leave a *stale* entry pinned past the TTL |
| A user's own booking detail/history | **Primary** | Read-your-writes by routing rule — this and the projection above are the only RYW mechanisms (the old `created_at < 5 s` heuristic and "gateway routing" claims are retired) |
| History, admin, analytics | Read replicas | Bounded staleness acceptable; monotonicity via replica pinning per session |

Stampede protection (all caches): single-flight request coalescing per key in each instance, jittered TTLs, 1 s negative caching for sold-out/missing keys. Details: failure-scenarios.md §4.3.

---

## 6. Storage Projections

Single per-record model — every sizing table in every document derives from this one. (The former system-architecture.md table claiming 500 GB at 1 M bookings/month contradicted this by ~3 orders of magnitude and has been removed.)

### Per-booking write amplification

| Table | Rows per booking | Bytes/row (incl. per-row overhead) |
|---|---|---|
| `bookings` | 1 | 600 |
| `booking_history` | 3 | 300 |
| `inventory_reservations` | 1.5 (incl. expired/released) | 250 |
| `payments` | 1.3 (retry attempts) | 600 |
| `payment_transactions` | 2.6 | 450 |
| `ledger_entries` | 4 | 180 |
| `saga_instances` | 1.1 | 1,000 |
| `saga_steps` | 5 | 500 |
| `notifications` | 1.5 | 250 |
| `outbox`, `processed_events`, `idempotency_keys` | purged ≤ 7 days | steady-state negligible |

### Projection (data only; ×1.5 for indexes)

| Database | Year 1 (120 M bookings) | Year 3 (cumulative 870 M) |
|---|---|---|
| Booking DB | ~180 GB | ~1.3 TB |
| Inventory DB | ~45 GB | ~330 GB |
| Payment DB (incl. ledger) | ~320 GB | ~2.3 TB |
| Saga DB | ~430 GB | ~3.1 TB |
| Notification DB | ~45 GB | ~330 GB |
| **Total (with indexes)** | **~1.5 TB** | **~11 TB** |

### Retention and archival

| Data | Hot retention | Then |
|---|---|---|
| Saga instances/steps | 90 days (monthly partitions) | Parquet to object storage, 7 years |
| Bookings/history | 24 months (monthly partitions, pg_partman) | Cold partitions detached to object storage |
| Payments, transactions, ledger | 7 years online/cold tiered | Financial-records requirement; ledger is append-only, never purged in place |
| Kafka topics | 7 days | Outbox + recon store are the durable record, not the broker |
| Payment audit logs | 13 months hot | PCI requirement (overrides the general 30-day log retention) |

Scaling path: vertical + partitioning through Year 2; if writes outgrow a single primary, shard Booking/Payment by `user_id` hash — noting explicitly that user-hash sharding does **not** help hot items (that is admission control + sub-pooling, §2).

---

## 7. Connection-Pool Arithmetic

Rule: every service connects through **PgBouncer (transaction mode)** in front of its database. Postgres `max_connections = 200`; PgBouncer `default_pool_size = 50` server connections (≈ 2 × primary cores), `max_client_conn = 2,000`.

| Service | Pods (max) | HikariCP per pod | Client conns (max) | Server conns |
|---|---|---|---|---|
| Booking | 20 | 10 | 200 | 50 |
| Inventory | 15 | 10 | 150 | 50 |
| Payment | 10 | 10 | 100 | 50 |
| Orchestration | 10 | 10 | 100 | 50 |
| Notification | 5 | 5 | 25 | 20 |

Invariant checked in CI config review: `pods_max × hikari_pool ≤ pgbouncer.max_client_conn`, and Hikari `connection-timeout = 3 s` (fail fast; see failure-scenarios.md §4). The previous design (20 conns × 50 pods = 1,000 direct connections) is exactly the anti-pattern this table replaces.

### Kafka sizing

Peak message rate (flash sale): saga traffic ≈ 500 holds/s × ~8 messages + domain events ≈ **6 k msg/s** — trivial for 3 brokers. 12 partitions per topic bounds consumer parallelism at 12 pods per group; revisit partition count before exceeding that.

---

## 8. Instance Counts (peak)

| Component | Normal | Flash sale | Scaling signal |
|---|---|---|---|
| Spring Cloud Gateway | 5 | 10 | RPS/pod (~1.5 k) |
| Booking Service | 8 | 20 | CPU + P99 |
| Inventory Service | 5 | 10 | CPU |
| Payment Service | 4 | 8 | saga-command lag (its consumers do the gateway calls) |
| Orchestration Service | 4 | 10 | saga-command/reply lag |
| Notification Service | 3 | 5 | topic lag |

All services are stateless (state lives in Postgres/Kafka/Redis); HPA on CPU plus lag-based scaling for consumers.
