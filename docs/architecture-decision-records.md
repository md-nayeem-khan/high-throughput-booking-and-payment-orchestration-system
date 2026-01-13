# Architecture Decision Records (ADRs)

## Purpose

This document captures every load-bearing architectural decision as an ADR: context, decision, alternatives considered with reasons for rejection, consequences accepted, and the CAP/PACELC position where relevant. Decisions are numbered and referenced from all other documents as `ADR-NNN`.

Canonical numbers (throughput, latencies, timeouts, storage) live in [capacity-and-slo.md](capacity-and-slo.md) and are referenced — not restated — here.

---

## ADR-001: Orchestration-Based Saga for Distributed Transactions

**Status**: Accepted

### Context

A booking spans three services (Booking, Inventory, Payment) plus an external gateway. We need atomicity of outcome — a customer must never end up charged without a booking, or booked without payment — without cross-service ACID transactions.

### Decision

Orchestration-based Saga with a central Orchestration Service owning saga state, a defined **pivot step** (see [payment-orchestration.md](../architecture/payment-orchestration.md)), backward compensation before the pivot, and forward recovery after it.

### Alternatives Rejected

| Alternative | Why rejected |
|---|---|
| Two-Phase Commit (2PC/XA) | Blocking protocol; coordinator SPOF; locks held across a 2–3 s external gateway call would serialize the system; no XA support at the payment gateway anyway — the boundary that matters most cannot participate |
| Choreography-based saga | No single place to answer "where is booking X stuck?"; compensation logic smeared across services; cyclic event dependencies as steps grow |
| Event Sourcing + CQRS as the core model | Audit value is real but schema-evolution and rebuild complexity are unjustified; we get the audit trail more cheaply via the outbox event stream and the payment ledger (ADR-008, ADR-012) |

### Consequences

- Cross-service state is eventually consistent (bounded by the saga, target ≤ 5 s after payment outcome; see capacity doc).
- Every step must be idempotent and every pre-pivot step needs a compensator (specified per step in payment-orchestration.md).
- The orchestrator is on the booking-confirmation path — its execution model is horizontally scaled, not leader-bound (ADR-005).

### CAP/PACELC

Cross-service: **PA/EL** — under partition we favor availability of the hold path and resolve payment state asynchronously; else we favor latency over cross-service consistency. Within each service boundary: **PC/EC** (single Postgres, ACID).

---

## ADR-002: Asynchronous Two-Step Booking API (Hold, then Pay)

**Status**: Accepted — supersedes the earlier synchronous end-to-end flow

### Context

The earlier design held the client's HTTP request open through inventory reservation, gateway authorization, confirmation, and capture (P50 3.2 s against a 3 s API timeout — self-contradictory), and required tens of thousands of in-flight requests at peak. The payment gateway allows far less throughput than the front door receives (see capacity doc funnel).

### Decision

Two client-visible steps:

1. `POST /api/v1/bookings` — **synchronous and database-only**: validate, atomically reserve inventory (ADR-004), persist booking `PENDING_PAYMENT`, return `201` with the hold deadline. No gateway call on this path. P99 < 300 ms.
2. `POST /api/v1/bookings/{id}/payment` — enqueue payment processing, return `202 Accepted`. The saga (ADR-001) authorizes, confirms, and captures asynchronously. The client polls `GET /api/v1/bookings/{id}` for the terminal state and also receives a notification.

Full contract in [api-contract.md](api-contract.md).

### Alternatives Rejected

| Alternative | Why rejected |
|---|---|
| Synchronous through capture (original) | Median latency exceeds its own timeout; 10k req/s × ~4 s ≈ 40k in-flight requests — impossible on servlet threads and wasteful on any stack; gateway becomes a front-door bottleneck |
| Synchronous through authorization only | Still parks request threads on a 2–3 s (P99 8 s) external call; at peak this is the same thread-math failure with a smaller constant |
| Fully event-driven client API (no sync step) | Losing the synchronous hold means users don't get an immediate "seat is yours for 10 minutes" answer — the one response that must be instant |

### Consequences

- Clients must implement polling (bounded, with `Retry-After` guidance) or consume notifications; SSE/WebSocket push is roadmap.
- "Booking latency" splits into two SLOs: hold latency (fast, we own it) and confirmation latency (gateway-bounded). See capacity doc.
- The hold window (10 minutes — the [timeout hierarchy](../architecture/payment-orchestration.md#5-timeout-hierarchy-and-the-expiry-interlock)) becomes a first-class product behavior.

---

## ADR-003: Spring MVC (Servlet) over WebFlux

**Status**: Accepted

### Context

Thread model must be chosen explicitly: the JVM either parks a platform thread per in-flight request (servlet) or requires an end-to-end reactive stack (WebFlux).

### Decision

Spring MVC (servlet, Tomcat) for all services.

### Rationale

- After ADR-002, **no request thread ever waits on the payment gateway** — API handlers do only local DB work (tens of ms). Thread-per-request is fine when requests are short.
- The persistence layer is JPA/Hibernate — blocking by nature. WebFlux over blocking JDBC requires bulkhead thread pools anyway and forfeits most of its benefit; R2DBC would sacrifice ecosystem maturity (Flyway integration, locking semantics) on the system's most correctness-critical path.
- Gateway calls run on dedicated bounded worker pools inside the Payment Service's Kafka consumers (bulkhead, ADR-005), where blocking a worker thread is the intended behavior.

### Alternatives Rejected

WebFlux (reactive gains don't materialize over blocking JDBC; harder debugging for marginal benefit); Virtual threads (Project Loom) — attractive, but pinned-thread behavior with `synchronized` in JDBC drivers still carries risk on Java 17/21; noted as a low-cost future migration.

---

## ADR-004: Atomic Conditional UPDATE for Inventory; Optimistic Locking Only for Admin Edits

**Status**: Accepted — supersedes optimistic locking as the overselling defense

### Context

Overselling prevention is the core invariant. The previous design used JPA `@Version` optimistic locking: under flash-sale contention (thousands of req/s against **one row**), nearly every transaction loses the version race, producing a retry storm against the primary. The prior "Redis distributed lock for flash sales" mitigation was undesigned and is removed.

### Decision

Inventory mutations are single-statement **atomic conditional UPDATEs** — for reservation:

```sql
UPDATE inventory
SET    reserved = reserved + :qty, version = version + 1, updated_at = now()
WHERE  item_id = :itemId
AND    reserved + sold + :qty <= total_capacity;
```

Zero rows updated ⇒ sold out ⇒ fail fast. The row lock is held for microseconds; correctness comes from the `WHERE` predicate plus the table CHECK constraint (defense in depth). The full state machine (`reserve`, `confirm`, `release`, `expire` and their column transitions) is specified in [data-model-and-flow.md](../architecture/data-model-and-flow.md).

`@Version` optimistic locking is retained **only** for low-frequency admin capacity edits, where lost-update protection (not throughput) is the concern.

### Alternatives Rejected

| Alternative | Why rejected |
|---|---|
| Optimistic locking for reservations | Read-then-write cycle guarantees version conflicts at high contention; retry storms amplify load exactly when the system is busiest |
| Pessimistic `SELECT FOR UPDATE` | Serializes on the row lock across the whole transaction (which spans more than the decrement); deadlock exposure; worse than conditional UPDATE with no benefit |
| Redis distributed lock (Redlock) | Adds a coordination dependency with well-known safety caveats (lock expiry vs. GC pause, fencing requirements); the database can already arbitrate atomically — a second arbiter can only disagree |
| Serializable isolation | Retry-on-conflict cost across all transactions to fix a single-row problem the conditional UPDATE solves surgically |

### Consequences

- A single hot row bounds hold throughput to the single-row update ceiling of Postgres (order of a few thousand TPS). Admission control caps per-item hold attempts below that ceiling (see capacity doc); this is documented as the known hot-item limit, with per-item inventory sub-pooling as the roadmap escape hatch.
- Sold-out rejection is the cheapest operation in the flash-sale path — one failed UPDATE — which is what makes the funnel math work (capacity doc).

---

## ADR-005: Saga Commands and Replies over Kafka (Not REST Between Saga Participants)

**Status**: Accepted

### Context

The earlier design was ambiguous: diagrams showed synchronous REST saga steps while the communication table said compensation was async — and "3–10 orchestrator pods with leader election" never explained who executes sagas.

### Decision

The orchestrator drives saga steps via Kafka command topics (`saga-commands.*`, partitioned by `sagaId`); participants reply on `saga-replies` (same key). **All orchestrator pods execute sagas** as one consumer group — partition assignment spreads sagas across pods, and per-key ordering keeps each saga single-threaded. Leader election is demoted to what it actually is: ShedLock-guarded background sweeps (expiry, recovery, reconciliation) that must run once per cadence.

Commands and replies are produced through the transactional outbox (ADR-008), so a step transition and its message commit atomically.

### Alternatives Rejected

| Alternative | Why rejected |
|---|---|
| REST calls for saga steps | Couples saga progress to callee liveness; retries and timeouts re-implemented per step; the participant crash-window (processed but response lost) forces idempotency anyway — at which point messaging gives the same semantics with durability for free |
| Single-leader saga execution | One pod cannot execute the peak saga load; leader failover stalls all sagas |

### Consequences

- Adds one hop of latency per step (~10–50 ms) — irrelevant on an asynchronous flow (ADR-002).
- Effectively-once step effects come from at-least-once delivery + consumer-side dedup (`processed_events`, ADR-008), not from Kafka transactions.
- Synchronous REST remains for genuine queries (e.g., Booking enriching a response from Inventory), never for state-changing saga traffic.

---

## ADR-006: Apache Kafka for Event Streaming

**Status**: Accepted

### Context

Domain events (booking/payment/inventory lifecycle), saga command/reply traffic (ADR-005), and notification fan-out need durable, ordered, replayable messaging.

### Decision

Apache Kafka (KRaft mode — no ZooKeeper), replication factor 3, `acks=all`, per-topic partitioning by `bookingId`/`sagaId`.

### Alternatives Rejected

| Alternative | Why rejected |
|---|---|
| RabbitMQ | Strong at task queues and routing; weaker at replayable ordered logs and consumer-group scaling, which the saga transport and audit stream need. (Throughput alone is *not* the discriminator — modern RabbitMQ sustains far more than the "10k msg/s" folklore; our volumes fit either broker.) |
| AWS SQS/SNS | No per-key ordering across the board (FIFO queues cap throughput per group), no replay, vendor lock-in |
| Redis Streams | Persistence and consumer-group semantics not built for a system of record; Redis is already a soft dependency we degrade without (ADR-009) — making it a hard one is backwards |

### Consequences

Operational weight (partition management, rebalancing) accepted; mitigated with a managed service in production deployments. Per-partition ordering only — consumers must never assume cross-topic ordering (guarded by state-machine CAS on the consumer side, see payment-orchestration.md).

---

## ADR-007: PostgreSQL per Service

**Status**: Accepted

### Context

Booking, inventory, payment, and saga state need transactional integrity; each service owns its schema (database-per-service).

### Decision

PostgreSQL 15 for every service datastore. Money-path databases (Booking, Payment) run with a synchronous standby (`synchronous_commit = on`) for **RPO 0**; other services use async replicas. Failover via Patroni (RTO ≈ 60 s). Details and the availability budget: capacity doc.

### Alternatives Rejected

MongoDB (multi-document transactions exist but the workload is relational: constraints, joins within a service, `SKIP LOCKED` queues); Cassandra (no ACID transactions, LWT throughput poor on hot keys — disqualifying for inventory); DynamoDB (conditional writes fit inventory well, but vendor lock-in plus weaker fit for saga/outbox `SKIP LOCKED` patterns; a legitimate alternative worth naming in interviews).

### CAP/PACELC

Each service DB: **PC/EC**. The sync-standby pair chooses consistency over write latency (~1–2 ms penalty) on money paths — stated deliberately.

---

## ADR-008: Transactional Outbox with a Polling Relay

**Status**: Accepted

### Context

Publishing an event after a DB commit (dual write) can lose the event on a crash between commit and publish; publishing before commit can announce state that never existed. The previous docs *named* the outbox everywhere but designed it nowhere, and diagrams showed direct-to-Kafka publishing.

### Decision

Every producing service writes domain events and saga messages to a local `outbox` table **in the same transaction** as the state change. The relay is a **ShedLock-guarded singleton loop per service** (any pod can hold the lease; failover is automatic). Each cycle: a short claim transaction marks a batch in `id` order → publish to Kafka with `acks=all` **outside any DB transaction** (the system's no-external-calls-in-transactions rule applies to the relay too) → a short mark-published transaction; publish-then-crash yields re-publish (at-least-once).

Ordering, stated precisely: the singleton preserves per-aggregate publish order in all normal operation, including clean failover. The one pathological case — a lease takeover racing a stalled-but-*alive* old holder — can transiently reorder or duplicate. That is why the system's ordering stance is layered: the singleton makes reordering **rare**; the consumers' CAS state guards and `processed_events` dedup make it **harmless** — no consumer is permitted to depend on delivery order for correctness. Throughput bound, stated: batch 500 / 200 ms poll ≈ 2,500 msg/s per service, above every service's peak demand (capacity-and-slo.md §7). DDL for both tables: data-model-and-flow.md.

The outbox protects against **broker unavailability and the dual-write crash window**. It does not protect against database unavailability — if the DB is down, the state change fails too, which is the correct outcome.

### Alternatives Rejected

| Alternative | Why rejected |
|---|---|
| Direct publish after commit | The exact dual-write hazard this ADR eliminates |
| Debezium CDC as the relay | Production-grade choice at larger scale (no polling load, lower latency); rejected here to keep the showcase self-contained — one fewer moving system, and the poller's mechanics are themselves demonstrative. Revisit if relay lag exceeds budget |
| Kafka transactions + listen-to-yourself | Ties DB commit availability to broker availability; complex failure modes |

### Consequences

Relay adds bounded staleness (poll interval 200 ms, batch 500). At-least-once everywhere: **every consumer must be idempotent** — this is a system-wide law, enforced by `processed_events` plus CAS state guards.

---

## ADR-009: Database-First Idempotency with In-Flight State; Redis as Cache Only

**Status**: Accepted — supersedes Redis-first idempotency

### Context

Redis-first idempotency had two flaws: a lost Redis key silently re-opened the duplicate-charge window, and because the response was cached only *after* completion, two concurrent requests with the same key both executed.

### Decision

Each service that accepts `Idempotency-Key` owns an `idempotency_keys` table: `UNIQUE (user_id, idempotency_key)`, request hash, state `IN_PROGRESS | COMPLETED`, stored response. `INSERT … ON CONFLICT` is the atomic gate:

- first request inserts `IN_PROGRESS` **with a pre-assigned resource id** (e.g., the `bookingId` the operation will create) and proceeds — every downstream effect keys off that id;
- a concurrent duplicate hits the conflict, sees `IN_PROGRESS`, and receives `409` + `Retry-After`;
- a later duplicate sees `COMPLETED` and receives the stored response verbatim;
- same key with a different request hash ⇒ `422`;
- **crashed-original liveness**: an `IN_PROGRESS` row older than its 60 s lease is taken over by the next retry, which re-executes using the *stored* resource id. Takeover is exactly-once even if the original turns out to be alive (GC pause, network stall) because both executions converge on the same id against a uniqueness fence: booking PK / reservation `booking_id` for creation, and the initiation CAS's `payment_id IS DISTINCT FROM :new` guard for payment initiation (data-model-and-flow.md) — whichever commits first wins; the other classifies as already-done and returns the stored response. Without the lease, a crash mid-request would `409` the client forever.

Redis becomes a read-through cache of `COMPLETED` responses only — a performance layer whose total loss costs latency, never correctness. Keys are scoped **per user**; rows purged after 7 days. Full semantics: api-contract.md.

### Alternatives Rejected

Redis-first with DB constraint as "last resort" (correctness must not depend on the cache); gateway-owned idempotency (the gateway lacks the transactional context to make the check atomic with the state change — it only enforces header presence).

---

## ADR-010: Custom Spring-Based Orchestrator over Temporal/Camunda

**Status**: Accepted (with an honest caveat)

### Context

Durable saga execution — state persistence, timers, retries, compensation — is exactly what workflow engines (Temporal, Camunda 8) provide off the shelf.

### Decision

A custom orchestrator: saga state in Postgres, transitions driven by Kafka replies (ADR-005), timers via ShedLock-guarded sweeps.

### Rationale — and the caveat

This is a showcase whose purpose is to demonstrate the mechanics (state persistence, crash recovery, idempotent retry, pivot semantics) that engines abstract away. **At a production company at this scale, Temporal would be the default choice** and the burden of proof would fall on building custom — we state that plainly rather than pretending the custom build is free. The cost accepted: we own timer correctness, recovery sweeps, and state-machine discipline ourselves; those designs are specified in payment-orchestration.md rather than delegated.

Spring Statemachine is deliberately **not** used: it models in-memory state charts, and persisting/rehydrating it fights the framework; explicit state columns + guarded transitions are simpler and more transparent.

---

## ADR-011: Spring Cloud Gateway over Kong

**Status**: Accepted — resolves the previous Kong-vs-SCG ambiguity

### Decision

Spring Cloud Gateway: JWT validation, per-user/per-IP rate limiting (Redis token bucket, **fail-open** with alerting per failure-scenarios.md), per-item flash-sale admission control, and `Idempotency-Key` presence enforcement.

### Alternatives Rejected

Kong (capable, but a Lua/OpenResty operational island in an otherwise-JVM system; custom admission-control filters are first-class code in SCG rather than plugins); NGINX+custom (rate limiting and routing hand-rolled).

---

## ADR-012: Money as Integer Minor Units

**Status**: Accepted — supersedes `DECIMAL` columns and (critically) `double` in events

### Context

The previous Avro schema carried `totalAmount` as `double` — floating-point money — while databases used `DECIMAL(10,2)`. Gateways (Stripe et al.) speak integer minor units.

### Decision

`BIGINT` minor units (cents) + `CHAR(3)` ISO-4217 currency code in every table; `long` minor units in every event and API payload. One conversion point exists: the human-display layer. Rounding, where future pricing math needs it: round-half-even, applied once at price computation, never on stored values. Ledger entries (ADR-013) are immutable integers.

### Alternatives Rejected

`NUMERIC` in DB + decimal strings on the wire (two representations, conversion scattered); Avro `decimal` logical type (correct but poorly supported across consumer languages; integer cents is simpler and universal for single-currency scope).

---

## ADR-013: Reconciliation via Event-Fed Store + Provider Settlement Matching; Append-Only Ledger

**Status**: Accepted — supersedes the (impossible) cross-database reconciliation SQL

### Context

The previous reconciliation query JOINed `bookings` and `payments` — tables in different databases, forbidden by the architecture itself. And nothing reconciled against the money's source of truth: the gateway.

### Decision

- **Internal**: a reconciliation module (in the Orchestration Service) consumes lifecycle events from all topics into its own read store; hourly orphan detection (payments without confirmed bookings, holds without bookings), daily full sweep. No cross-database queries — ever.
- **Provider**: daily settlement pull from the gateway (balance-transactions API), three-way match: `payments` ↔ `payment_transactions` ↔ gateway records. Breaks produce a report, auto-heal for known patterns (e.g., missed capture webhook ⇒ re-query status), ops queue for the rest.
- **Ledger**: Payment Service maintains append-only double-entry `ledger_entries` (customer funds, platform revenue, gateway clearing). Every authorize/capture/void/refund posts balanced entries. Balances are derivable, never stored-and-mutated. DDL: data-model-and-flow.md.

### Alternatives Rejected

Cross-DB SQL (violates service boundaries; was physically impossible as written); reconciliation from Kafka replay alone (7-day retention is shorter than the dispute window; the read store persists what reconciliation needs).

---

## ADR-014: Service Decomposition by DDD Bounded Context

**Status**: Accepted

Services: Booking (lifecycle), Inventory (capacity), Payment (gateway integration, ledger, webhooks), Orchestration (saga + reconciliation), Notification (delivery). Unchanged rationale: alignment to business capabilities, independent deploy/scale, failure isolation.

**Honest framing for a portfolio system**: the "team autonomy" argument is aspirational here; the real showcase value is demonstrating cross-service consistency machinery. A modular monolith would be the pragmatic day-one choice at a startup — rejected *for this project* because the machinery being demonstrated only exists across process boundaries.

Analytics and Audit consumers shown in diagrams are **future** consumers (marked as such), not current services.

---

## Decision Summary

| ADR | Decision | Key benefit | Main accepted cost |
|---|---|---|---|
| 001 | Orchestrated saga | Visibility, no distributed locks | Compensation code, eventual consistency |
| 002 | Async two-step API | Thread math works; gateway decoupled from front door | Client polling complexity |
| 003 | Spring MVC | Simplicity; fits short DB-only requests | Not reactive; Loom later |
| 004 | Conditional UPDATE | O(1) contention behavior on hot rows | Single-row TPS ceiling (admission-controlled) |
| 005 | Kafka saga transport | Durable, retryable, horizontally executed | Per-step hop latency |
| 006 | Kafka (KRaft) | Replay, ordering, consumer groups | Operational weight |
| 007 | PostgreSQL per service | ACID + sync-standby RPO 0 on money paths | Write latency on money paths; vertical-first scaling |
| 008 | Outbox + polling relay | No dual-write loss | Relay staleness; idempotent consumers mandatory |
| 009 | DB-first idempotency | Correctness independent of cache | +1 insert per mutating request |
| 010 | Custom orchestrator | Demonstrates mechanics | Owning timers/recovery (Temporal is prod default) |
| 011 | Spring Cloud Gateway | One stack; custom admission filters | Less battle-tested than Kong at extreme edge |
| 012 | Integer minor units | Exact money everywhere | Display-layer conversion |
| 013 | Event-fed recon + ledger | Provider truth reconciled; auditability | Extra store + daily job |
| 014 | DDD services | Failure isolation, showcase value | Network hops, operational surface |

## Review Process

ADRs are revisited quarterly, after any Sev-1 incident touching the decision, and whenever an assumption in [assumptions.md](assumptions.md) they depend on changes.
