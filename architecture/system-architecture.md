# System Architecture

## Overview

Service topology, responsibilities, and communication patterns. Decisions are recorded as ADRs in [architecture-decision-records.md](../docs/architecture-decision-records.md); all numbers (traffic, pods, pools, storage, SLOs) are authoritative in [capacity-and-slo.md](../docs/capacity-and-slo.md).

---

## System Architecture

```mermaid
flowchart TB
    subgraph Clients
        W[Web App] --- M[Mobile App] --- PA[Partner API] --- AD[Admin Portal]
    end

    Clients --> G["Spring Cloud Gateway (ADR-011)\nJWT · RBAC · rate limits · flash-sale admission\nIdempotency-Key presence check"]

    subgraph Services
        B["Booking Service\nholds · lifecycle · expiry sweep (ShedLock)\nidempotency gate · status reads"]
        I["Inventory Service\nconditional-UPDATE reserve/confirm/release (ADR-004)\nadmin capacity (optimistic lock)"]
        P["Payment Service\ngateway adapter (record-then-call, budget limiter 90/s)\nwebhook ingestion (HMAC) · ledger"]
        O["Orchestration Service\nsaga executor on ALL pods (ADR-005)\nrecovery/expiry interlock · reconciliation module"]
        N["Notification Service\nemail/SMS · event-driven only (never a saga step)"]
    end

    G --> B
    G -->|browse| I
    B -->|"REST reserve (query-class, 2 s)"| I

    subgraph Kafka["Kafka (KRaft, RF3, acks=all)"]
        T1[booking-events / payment-events / inventory-events]
        T2[saga-commands.* / saga-replies]
        T3[notification-requests · *.DLT]
    end

    B <-->|outbox relay| Kafka
    I <-->|outbox relay| Kafka
    P <-->|outbox relay| Kafka
    O <-->|outbox relay| Kafka
    Kafka --> N

    B --- BD[("booking_db\nsync standby · PgBouncer")]
    I --- ID[("inventory_db\nPgBouncer")]
    P --- PD[("payment_db + ledger\nsync standby · PgBouncer")]
    O --- OD[("saga_db + recon store\nPgBouncer")]
    N --- ND[("notification_db")]

    P <-->|"authorize/capture/void/refund + status"| X["External Payment Gateway"]
    X -->|"webhooks (HMAC, via gateway route)"| P

    R[("Redis\ncaches · status projection · rate limits\nnever source of truth (ADR-009)")]
    B -.-> R
    I -.-> R
    G -.-> R

    FUT["(future consumers: Analytics, Audit)"]
    Kafka -.-> FUT
```

---

## Service Responsibilities

### Spring Cloud Gateway ([ADR-011](../docs/architecture-decision-records.md))

Single entry point: JWT validation (JWKS cached — IdP outage doesn't block API calls), RBAC by claims, rate limiting (per-user/per-IP, Redis token bucket, fail-open with alert), **per-item flash-sale admission control** (capacity doc §2), `Idempotency-Key` presence enforcement, routing. Stateless; 5–10 pods.

### Booking Service

- **Hold path** (`POST /bookings`): idempotency gate → REST reserve call to Inventory (outside any DB transaction — [transaction boundaries](data-model-and-flow.md#write-path-create-booking--confirmed)) → booking `PENDING_PAYMENT` + outbox, all local ACID.
- Payment initiation (`202` + `StartPaymentSaga` via outbox), status reads (Redis projection / primary), history (cursor pagination), cancel (CAS-guarded).
- **Expiry sweep** (ShedLock, 30 s): emits `ExpireBookingRequested` — never touches inventory directly ([interlock](payment-orchestration.md#5-timeout-hierarchy-and-the-expiry-interlock)).
- Owns: `bookings`, `booking_history`, `idempotency_keys`, `outbox`, `processed_events`.

### Inventory Service

- Reserve/confirm/release/expire as **single-statement conditional UPDATEs** with the in-database invariant `reserved + sold ≤ total_capacity` ([ADR-004](../docs/architecture-decision-records.md), [state table](data-model-and-flow.md#inventory-state-transitions-the-authoritative-table--adr-004)); saga participant via `saga-commands.inventory`.
- Reservation-leak sweep (ShedLock) routes through the same expiry interlock.
- Admin capacity edits via optimistic lock. Advisory availability reads via Redis write-through cache.

### Payment Service

- Gateway adapter: **record-then-call** with deterministic idempotency keys ([lifecycle + crash matrix](payment-orchestration.md#3-gateway-idempotency-key-lifecycle)), client-side budget limiter 90 req/s with priority classes, circuit breaker, bulkhead worker pool.
- Ambiguous-outcome resolution (status query vs. webhook race, CAS-settled).
- **Webhook ingestion**: HMAC verification, event-id dedup, stale-transition no-ops ([design](payment-orchestration.md#7-webhook-ingestion)).
- **Append-only double-entry ledger**; posts on capture/refund ([ADR-013](../docs/architecture-decision-records.md)).
- Owns: `payments`, `payment_transactions`, `ledger_entries`, `webhook_events`, `idempotency_keys`.

### Orchestration Service

- Saga executor — **all pods consume** `saga-replies`/command outcomes as one consumer group, partitioned by `sagaId` ([ADR-005](../docs/architecture-decision-records.md)); per-key ordering makes each saga single-threaded. No leader-bound execution.
- ShedLock-guarded sweeps: saga recovery (5 min re-drive / 15 min page), expiry-interlock processing, reconciliation schedules.
- **Reconciliation module**: event-fed read store, hourly orphan sweeps, daily provider settlement three-way match ([§8](payment-orchestration.md#8-reconciliation-and-ledger)).
- Admin saga tooling (inspect / force-retry / force-compensate pre-pivot).

### Notification Service

Consumes `notification-requests`; email/SMS via provider adapters with retry + DLT. Never on any critical path (FR5.4).

---

## Communication Patterns

| Interaction | Pattern | Why |
|---|---|---|
| Client → services | REST via gateway | Immediate answers for hold/status; `202` + poll for payment ([ADR-002](../docs/architecture-decision-records.md)) |
| Booking → Inventory (reserve, availability) | Synchronous REST (2 s timeout, circuit breaker) | Query-class call needed before responding `201` |
| Saga steps & compensation | **Kafka commands/replies via outbox** | Durable, retryable, horizontally executed ([ADR-005/008](../docs/architecture-decision-records.md)) — compensation is async, consistently (former REST-vs-event drift resolved) |
| Domain events → Notification/Recon | Kafka, at-least-once + dedup | Decoupled, replayable |
| Gateway webhooks → Payment | HTTPS + HMAC | Provider push; unordered by assumption |

**Delivery semantics, once**: at-least-once everywhere; effectively-once via `processed_events` + CAS guards ([data-model-and-flow.md](data-model-and-flow.md)). Ordering per partition key only.

---

## Data Architecture

Database-per-service (ownership table and all DDL: [data-model-and-flow.md](data-model-and-flow.md)). Money-path DBs run synchronous standbys (RPO 0); every service connects through PgBouncer with the pool arithmetic in [capacity-and-slo.md §7](../docs/capacity-and-slo.md). Storage projections and retention: capacity doc §6 *(the sizing table formerly here disagreed with the data-flow projections by ~3 orders of magnitude; there is now exactly one model)*.

Caching (inventory advisory cache, status projection, RYW-by-primary-routing, stampede protection): defined once in [capacity-and-slo.md §5](../docs/capacity-and-slo.md).

---

## Security Architecture

- **Edge**: TLS 1.3; CDN/WAF DDoS absorption; JWT (15-min) validated at the gateway; RBAC (`USER`, `ADMIN`, `PARTNER`, `SUPPORT`) from claims.
- **Inter-service**: mTLS (mesh); services additionally verify caller identity for admin-class operations.
- **Webhooks**: HMAC-SHA256 + timestamp tolerance + event-id dedup; dedicated ingress and rate-limit class ([payment-orchestration.md §7](payment-orchestration.md)).
- **PCI**: client-side tokenization — no PAN/CVV ever enters the system; gateway payloads field-whitelisted before persistence; payment audit logs retained 13 months (NFR6, [assumptions SA2](../docs/assumptions.md)).
- **Abuse**: rate limits, per-item admission, per-user hold caps (3 active / 1 per item).
- **Secrets**: Vault/cloud secret manager; webhook-secret rotation with dual-accept windows.

---

## Deployment

Kubernetes, namespace `booking-system`. Stateless deployments per service (pod counts: [capacity-and-slo.md §8](../docs/capacity-and-slo.md)); PostgreSQL via Patroni (sync standby on money paths); PgBouncer sidecar-or-tier per database; Redis cluster (cache tier); **Kafka on KRaft** (3 brokers, RF 3 — no ZooKeeper). Zero-downtime deploys with expand/contract migrations ([failure-scenarios.md §8](../docs/failure-scenarios.md)); every scheduled job ShedLock-named ([assumptions OA3](../docs/assumptions.md)).

| Service | CPU req/limit | Memory req/limit |
|---|---|---|
| Gateway | 500m / 1000m | 512 MB / 1 GB |
| Booking | 500m / 1500m | 1 GB / 2 GB |
| Inventory | 500m / 1000m | 512 MB / 1 GB |
| Payment | 500m / 1500m | 1 GB / 2 GB |
| Orchestration | 500m / 1000m | 512 MB / 1 GB |
| Notification | 250m / 500m | 256 MB / 512 MB |

---

## Observability

- **Metrics (Prometheus)**: RED per API; funnel stages (holds, initiations, confirms, declines, sold-outs — the SLO inputs, capacity doc §3); saga transition rates + stuck count; gateway budget utilization; outbox backlog; consumer lag; DLT depth; pool saturation.
- **Logs (ELK)**: structured JSON, correlation ids, PII masked; 30-day retention **except payment audit logs at 13 months** (PCI).
- **Traces (OpenTelemetry/Jaeger)**: propagation across REST **and** Kafka hops (trace context in message headers). Sampling: head-based — 100 % of errors, 1 % of successes *(instrumentation covers all requests; sampling decides retention — the former "100 % coverage" vs "1 % sampling" wording conflated the two)*.
- **Paging**: per-scenario alert catalog in [failure-scenarios.md](../docs/failure-scenarios.md) and [payment-orchestration.md §9](payment-orchestration.md).

---

## Key Design Principles

1. **The database arbitrates** — inventory truth is a conditional UPDATE, never application memory or cache.
2. **No dual writes** — every state change and its event commit together (outbox).
3. **At-least-once + idempotent everything** — dedup tables and CAS guards, not delivery-order hopes.
4. **Money moves are recorded before they happen** — record-then-call, append-only ledger, daily provider reconciliation.
5. **Fail fast, degrade in order** — timeouts nest ([hierarchy](payment-orchestration.md#5-timeout-hierarchy-and-the-expiry-interlock)); the degradation ladder is explicit.
6. **One source per number** — capacity doc for quantities, timeout hierarchy for durations, ADRs for decisions.

## Related Documents

[architecture-decision-records.md](../docs/architecture-decision-records.md) · [capacity-and-slo.md](../docs/capacity-and-slo.md) · [payment-orchestration.md](payment-orchestration.md) · [sequence-diagrams.md](sequence-diagrams.md) · [data-model-and-flow.md](data-model-and-flow.md) · [api-contract.md](../docs/api-contract.md) · [failure-scenarios.md](../docs/failure-scenarios.md)
