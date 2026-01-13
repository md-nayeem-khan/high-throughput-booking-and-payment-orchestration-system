# Problem Statement

## Executive Summary

This document defines the business problem, functional requirements, and non-functional constraints for the High-Throughput Booking and Payment Orchestration System. Quantities (traffic, latency, storage, availability budgets) are defined once in [capacity-and-slo.md](capacity-and-slo.md); this document states the requirements and points at those numbers rather than duplicating them.

---

## Business Context

### Industry Problem

Modern booking platforms (travel accommodations, ride-hailing, event ticketing, restaurant reservations) face a critical challenge: **managing scarce inventory under high concurrent demand while ensuring payment reliability**. Key pain points:

1. **Inventory Overselling** — concurrent purchases of the last unit; race conditions; financial and reputational cost of cancelling oversold bookings.
2. **Payment Inconsistencies** — ambiguous gateway outcomes (timeouts), duplicate charges from retries, orphaned payments (charged, no booking), inventory locked by failed payments.
3. **Concurrency at Peak** — flash sales concentrating thousands of requests per second on a single item; database contention; retry storms.
4. **Distributed Coordination** — booking, inventory, and payment state spread across services; partial failures requiring compensation; ambiguity windows that must never resolve to customer harm.

### Real-World Impact

- **Revenue loss**: oversold inventory requires refunds, upgrades, or compensation.
- **Trust erosion**: duplicate charges and phantom confirmations are the fastest way to lose a customer.
- **Operational cost**: manual reconciliation of payment/inventory mismatches.
- **Compliance risk**: mishandled card data (PCI-DSS scope is deliberately minimized — see NFR6).

### Target Scenarios

Travel platforms (hotel/flight/car), ride-hailing prepayment, event ticketing with hard capacity, restaurant reservations with prepayment.

---

## Functional Requirements

### FR1: Booking Management

- **FR1.1** Users can create a booking for one inventory item type with a quantity, receiving an immediate hold with a stated deadline (`expires_at`, 10 minutes — the payment window; see [timeout hierarchy](../architecture/payment-orchestration.md#5-timeout-hierarchy-and-the-expiry-interlock)).
- **FR1.2** Inventory is validated and reserved **atomically at creation** ([ADR-004](architecture-decision-records.md)); a booking is never created without a hold.
- **FR1.3** Booking states: `PENDING_PAYMENT → CONFIRMED → COMPLETED`, with terminal branches `CANCELLED` (user cancels before paying) and `EXPIRED` (window elapsed, or payment attempts exhausted — reason recorded). `CONFIRMED → CANCELLED` exists only as a manual admin operation in this scope.
- **FR1.4** Cancelling a `PENDING_PAYMENT` booking releases its hold immediately — except while a payment attempt is in flight, when cancellation is rejected (`409 PAYMENT_IN_PROGRESS`) until the attempt's outcome is recorded; this gate is what keeps a cancel from racing the saga's confirmation window ([api-contract.md](api-contract.md)).
- **FR1.5** Bookings not confirmed within the payment window are expired automatically, with inventory released via the [expiry/saga interlock](../architecture/payment-orchestration.md#5-timeout-hierarchy-and-the-expiry-interlock) — never by direct sweep-side inventory writes.

### FR2: Inventory Management

- **FR2.1** Inventory counters remain exact under arbitrary concurrency.
- **FR2.2** Overselling is impossible: `reserved + sold ≤ total_capacity` is enforced **in the database** (conditional updates + CHECK constraint), not in application memory.
- **FR2.3** Holds (temporary reservations) support confirm, release, and expire transitions, each idempotent via state guards ([data-model-and-flow.md](../architecture/data-model-and-flow.md)).
- **FR2.4** All inventory mutations are single-statement atomic operations per item.
- **FR2.5** Reservation history is retained for audit (per-row state + timestamps).

### FR3: Payment Processing

- **FR3.1** Payments are processed through an external gateway using authorization + capture (two-phase).
- **FR3.2** Every payment operation is idempotent at two layers: client-facing `Idempotency-Key` ([ADR-009](architecture-decision-records.md)) and deterministic gateway keys persisted **before** each gateway call ([key lifecycle](../architecture/payment-orchestration.md#3-gateway-idempotency-key-lifecycle)).
- **FR3.3** A failed or declined payment never yields a confirmed booking; a declined attempt retains the hold and permits up to 3 attempts within the payment window.
- **FR3.4** Ambiguous gateway outcomes (timeouts) resolve via status query + webhook within a bounded deadline, and a late-discovered authorization is auto-voided — the customer is never charged without a confirmed booking ([resolution procedure](../architecture/payment-orchestration.md#4-ambiguous-outcome-resolution-timeout--unknown-5xx)).
- **FR3.5** Every money movement is recorded in an append-only double-entry ledger and reconciled daily against the provider's settlement records ([ADR-013](architecture-decision-records.md)).

### FR4: Distributed Transaction Orchestration

- **FR4.1** Booking confirmation is coordinated by an orchestrated saga ([ADR-001](architecture-decision-records.md)) with a defined **pivot**: before inventory confirmation, failures compensate backward (void, release, expire); after it, the saga only moves forward (capture retries against the valid authorization).
- **FR4.2** Every pre-pivot step has an idempotent compensator; compensation exhaustion dead-letters and pages a human.
- **FR4.3** Saga state is persisted per transition; crashed sagas are re-driven safely (gateway key dedup + participant state guards).
- **FR4.4** All saga messaging is at-least-once with consumer-side deduplication — "exactly-once" always means **effectively-once** in this system.
- **FR4.5** Every state change emits a domain event through the transactional outbox ([ADR-008](architecture-decision-records.md)) — atomically with the state change itself.

### FR5: User Notifications

- **FR5.1–5.3** Users are notified on confirmation, payment failure (with remaining attempts), and impending expiry.
- **FR5.4** Notification delivery is event-driven and is **never a saga step** — it cannot block or fail a booking.

### FR6: Query and Reporting

- **FR6.1** Booking status is pollable with cache-backed reads suitable for flash-sale volumes ([capacity-and-slo.md §5](capacity-and-slo.md)).
- **FR6.2** Users list their booking history (cursor-paginated, [api-contract.md](api-contract.md)).
- **FR6.3** Inventory availability queries are cache-served and advisory; the reserve decision is always the database's.
- **FR6.4** Administrative reporting is served from read replicas and the reconciliation store — never by cross-service database queries.

---

## Non-Functional Requirements

All numeric targets are authoritative in [capacity-and-slo.md](capacity-and-slo.md); headline values repeated here for orientation.

### NFR1: Performance

- **NFR1.1** Peak front-door throughput: **10,000 requests/second** (flash sale). *(Terminology fixed: this is throughput; peak concurrent in-flight requests ≈ 1,000 by Little's law, pessimistically bounded at 3,000 — see the thread math in capacity-and-slo.md §2.)*
- **NFR1.2** Hold API (`POST /bookings`): P99 < 300 ms — real, because the hold path contains no gateway call ([ADR-002](architecture-decision-records.md)).
- **NFR1.3** Inventory reads: P99 < 50 ms. **NFR1.4** Payment enqueue: P99 < 150 ms; end-to-end confirmation P50 ≤ 3 s / P99 ≤ 30 s.
- **NFR1.5** All services scale horizontally; per-item hold throughput is bounded by the hot-row ceiling and admission-controlled (stated limit, capacity-and-slo.md §2).

### NFR2: Availability

- **NFR2.1** Per-journey SLOs: browse+hold **99.9 %**; payment confirmation **99.4 % composed** (the 99.5 % gateway SLA dominates and is not hidden inside our number — composition math in capacity-and-slo.md §3).
- **NFR2.2** No single point of failure among components we operate; the orchestrator executes sagas on all pods (no leader-bound execution, [ADR-005](architecture-decision-records.md)).
- **NFR2.3** Health probes gate traffic; graceful shutdown drains in-flight work.
- **NFR2.4** Zero-downtime deployments with expand/contract schema migrations ([failure-scenarios.md §8](failure-scenarios.md)).
- **NFR2.5** Degradation is explicit and ordered (shed notifications/analytics → cached browse continues → holds fail fast with `503 + Retry-After`); a database outage degrades the write path but never corrupts state ([degradation ladder](failure-scenarios.md)).

### NFR3: Consistency

- **NFR3.1** Strong consistency within each service boundary (ACID).
- **NFR3.2** Cross-service consistency is saga-bounded eventual, target ≤ 5 s after payment outcome.
- **NFR3.3** Payment↔booking association resolves to a consistent terminal state in bounded time for every failure mode (the matrix in [payment-orchestration.md](../architecture/payment-orchestration.md)).
- **NFR3.4** Duplicate payments: impossible by layered idempotency (invariant, not target).
- **NFR3.5** Event ordering is guaranteed **per partition key only**; consumers must converge via state guards — cross-topic ordering is explicitly *not* promised. *(The earlier blanket "causal consistency" claim is retired.)*

### NFR4: Reliability

- **NFR4.1** Effectively-once payment processing (at-least-once delivery + idempotent application — stated honestly).
- **NFR4.2** Funnel success SLO ≥ 99.5 % (definition and exclusions in capacity-and-slo.md §3 — sold-out rejections and card declines are correct behavior, not failures).
- **NFR4.3** Transient failures retry with exponential backoff + jitter inside the [timeout hierarchy](../architecture/payment-orchestration.md); retry safety is enforced per operation by idempotency keys and state guards.
- **NFR4.4** Crashed components recover automatically (saga re-drive ≤ 5 min; DB failover ≤ 60 s).
- **NFR4.5** **RPO 0 for Booking and Payment databases** (synchronous standby, [capacity-and-slo.md §4](capacity-and-slo.md)) — the "zero data loss" requirement is now backed by a mechanism, and the PITR backup (15-min granularity) is disaster recovery of last resort, not the durability story. *(This resolves the former RPO-vs-zero-loss contradiction.)*

### NFR5: Observability

- **NFR5.1** End-to-end trace propagation across REST and Kafka hops (correlation id = bookingId-anchored).
- **NFR5.2–5.3** Business metrics (funnel stages, decline rate, saga completion time, gateway budget utilization) and RED metrics per API.
- **NFR5.4** Structured JSON logs, centrally aggregated; PII masked.
- **NFR5.5** Paging alerts defined per scenario with thresholds ([failure-scenarios.md](failure-scenarios.md), [payment-orchestration.md §9](../architecture/payment-orchestration.md)).

### NFR6: Security

- **NFR6.1** PCI scope minimized: card data is tokenized client-side with the gateway (SAQ-A-style integration); **no PAN or CVV ever transits or rests in this system**; gateway payloads are field-whitelisted before persistence.
- **NFR6.2** AuthN/AuthZ at the gateway (JWT/OIDC, RBAC); mTLS between services.
- **NFR6.3** Idempotency keys: 128-bit, CSPRNG-generated, scoped per user.
- **NFR6.4** TLS 1.3 in transit; AES-256 at rest; secrets in Vault/cloud secret manager.
- **NFR6.5** Abuse controls: per-user/IP rate limits, per-item flash-sale admission control, **per-user concurrent-hold caps** (3 active, 1 per item) against bot-driven inventory hoarding, HMAC-verified webhooks with replay protection.

### NFR7: Maintainability

Bounded contexts with single-owner data; versioned APIs ([api-contract.md](api-contract.md)); Flyway migrations, backward-compatible expand/contract only; > 80 % test coverage; decisions recorded as ADRs ([architecture-decision-records.md](architecture-decision-records.md)).

---

## Success Metrics

| Metric | Target | Definition |
|---|---|---|
| Funnel success (system) | ≥ 99.5 % | `confirmed / (initiations − user declines − user abandons)` — capacity-and-slo.md §3 |
| Overselling incidents | 0 (invariant) | Any occurrence is Sev-1 |
| Duplicate charges | 0 (invariant) | Any occurrence is Sev-1 |
| Hold API P99 | < 300 ms | Prometheus histogram at gateway |
| Confirmation P50 / P99 | ≤ 3 s / ≤ 30 s | Initiation → terminal state observable |
| Browse+hold availability | ≥ 99.9 %/30 d | Journey-composed (capacity-and-slo.md §3) |
| Confirmed-without-captured | 0 older than 24 h | Reconciliation sweep |
| MTTR (internally-caused Sev-1) | < 30 min | Honest revision of the old "< 5 min" (DB failover alone is ~1 min; diagnosis time is real) |

---

## Out of Scope (deliberate, with reasons)

| Excluded | Reason / boundary |
|---|---|
| **Customer-initiated refunds** | Manual admin workflow. **In scope**, by contrast: automated *compensation* voids and refunds — the saga cannot function without them ([ADR-013](architecture-decision-records.md)). This boundary replaces the earlier contradictory "refunds out of scope" blanket. |
| Cancelling a `CONFIRMED` booking | Requires refund policy machinery → admin-manual in this scope |
| AuthN/user management | External IdP; system consumes verified JWT claims |
| ML fraud scoring | Rate limits + hold caps only; roadmap ([future-improvements.md](future-improvements.md)) |
| Multi-currency | USD only; money is minor-units throughout so the extension is additive |
| Multi-item carts, partial payments, booking modification | Cancel-and-rebook model |
| Multi-region active-active | Single region; roadmap |
| WebSocket/SSE push for status | Polling with `Retry-After`; roadmap |
| Dynamic pricing | Static per-item price |

---

## System Lifecycle (happy path, matching [Diagram 1](../architecture/sequence-diagrams.md))

1. **Hold** — `POST /bookings`: atomic reserve + booking `PENDING_PAYMENT`, `201` with 10-minute deadline (< 300 ms).
2. **Pay** — `POST /bookings/{id}/payment`: `202`; saga authorizes via gateway asynchronously.
3. **Confirm** — auth success → inventory `reserved→sold` (pivot) → booking `CONFIRMED`; client observes via poll + notification.
4. **Capture** — asynchronous, priority-shaped, retry-forward; ledger posts on capture.
5. **Complete** — post-service-delivery transition.

Failure branches (decline/retry, timeout resolution, expiry interlock, crash recovery) are specified in [sequence-diagrams.md](../architecture/sequence-diagrams.md) 2–6 and [failure-scenarios.md](failure-scenarios.md).

---

## Related Documents

[capacity-and-slo.md](capacity-and-slo.md) · [assumptions.md](assumptions.md) · [architecture-decision-records.md](architecture-decision-records.md) (ADRs) · [api-contract.md](api-contract.md) · [failure-scenarios.md](failure-scenarios.md) · [system-architecture.md](../architecture/system-architecture.md) · [payment-orchestration.md](../architecture/payment-orchestration.md)
