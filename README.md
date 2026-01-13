# High-Throughput Booking and Payment Orchestration System

> A production-grade design for a distributed booking and payment platform: atomic inventory holds under flash-sale contention, saga-orchestrated payments with a defined pivot and crash-safe gateway idempotency, transactional outbox messaging, and provider-reconciled money handling. Documented decision-first — every load-bearing choice is an ADR with rejected alternatives.

[![Java](https://img.shields.io/badge/Java-17-orange.svg)](https://openjdk.java.net/)
[![Spring Boot](https://img.shields.io/badge/Spring%20Boot-3.2-brightgreen.svg)](https://spring.io/projects/spring-boot)
[![PostgreSQL](https://img.shields.io/badge/PostgreSQL-15-blue.svg)](https://www.postgresql.org/)
[![Kafka](https://img.shields.io/badge/Apache%20Kafka-3.6%20(KRaft)-black.svg)](https://kafka.apache.org/)
[![Redis](https://img.shields.io/badge/Redis-7.2-red.svg)](https://redis.io/)

---

## Project Overview

This system addresses the hard problems of high-scale booking platforms (travel, ticketing, ride-hailing): **inventory that must never oversell**, **payments that must never duplicate or orphan**, and **flash-sale concurrency** that concentrates thousands of requests per second on a single item. The design demonstrates:

- **Two-step booking flow** — an instant, database-only inventory hold (`201`, P99 < 300 ms), then asynchronous payment orchestration (`202` + poll). No user request ever blocks on the payment gateway ([ADR-002](docs/architecture-decision-records.md)).
- **Overselling prevented in the database** — single-statement conditional UPDATEs with a CHECK-constraint backstop; the application never arbitrates inventory from memory ([ADR-004](docs/architecture-decision-records.md)).
- **Saga orchestration with a pivot** — backward compensation (void, release) before inventory confirmation; forward-only recovery (capture retries) after it ([payment-orchestration.md](architecture/payment-orchestration.md)).
- **Crash-safe payments** — deterministic gateway idempotency keys persisted *before* every gateway call, with a documented crash-point matrix; ambiguous timeouts resolve via status-query/webhook race with auto-void of late authorizations.
- **Effectively-once processing** — at-least-once delivery everywhere, made safe by transactional outbox, consumer dedup, and CAS state guards ([ADR-008/009](docs/architecture-decision-records.md)). (No false "exactly-once" claims.)
- **Money as money** — integer minor units end-to-end, append-only double-entry ledger, daily three-way reconciliation against the provider's settlement records ([ADR-012/013](docs/architecture-decision-records.md)).

**The funnel insight that makes the numbers work**: payment volume is bounded by *inventory*, not request rate — 10,000 req/s at the front door compresses to double-digit payments/s against a 100 req/s gateway budget. The math: [capacity-and-slo.md](docs/capacity-and-slo.md).

---

## Design Highlights

### Correctness
- Atomic conditional-UPDATE inventory holds; invariant `reserved + sold ≤ total_capacity` enforced in Postgres
- DB-first idempotency with in-flight state (`INSERT … ON CONFLICT` gate): concurrent duplicates get `409 + Retry-After`, completed duplicates replay the stored response — Redis is a cache, never the correctness layer
- One timeout hierarchy (gateway 8 s ⊂ step budgets ⊂ 10-minute hold window) and an expiry/saga **interlock** that makes charged-without-inventory impossible (worst case: an auto-void)
- Transactional outbox in every service — state change and event commit atomically; the outbox protects against **broker** outages and dual-write loss (it requires the DB to be up, as it should)

### Resilience
- Circuit breakers, bulkheads, and a client-side **gateway budget limiter** (90 req/s, priority: auth > void > capture > refund)
- Per-consumer dead-letter topics with a redrive runbook; compensation dead-letters page immediately
- Explicit degradation ladder — what sheds first, per level, with triggers ([failure-scenarios.md §7](docs/failure-scenarios.md))
- RPO 0 on booking/payment databases (synchronous standby); failover ≤ 60 s

### Scale
- Stateless services; saga execution spread across **all** orchestrator pods via Kafka partitioning (no leader bottleneck)
- PgBouncer in front of every database with documented pool arithmetic (no 1,000-connection surprises)
- Flash-sale admission control per item; sold-out rejection is one failed UPDATE or a cached marker
- Hot-item ceiling stated honestly (single-row TPS) with the sub-pooling escape hatch on the roadmap

---

## Tech Stack

**Services**: Java 17, Spring Boot 3.2 (MVC — thread model justified in [ADR-003](docs/architecture-decision-records.md)), Spring Cloud Gateway ([ADR-011](docs/architecture-decision-records.md)), Resilience4j, ShedLock (all scheduled jobs), Flyway (expand/contract migrations)
**Data**: PostgreSQL 15 (Patroni; sync standby on money paths) + PgBouncer, Redis 7.2 (caches/rate limits — never source of truth)
**Messaging**: Kafka 3.6 in KRaft mode, Avro + Schema Registry (BACKWARD compatibility), transactional outbox with `SKIP LOCKED` relay
**Observability**: Prometheus + Grafana, OpenTelemetry/Jaeger (trace context through Kafka headers), ELK
**Platform**: Docker Compose (local), Kubernetes-ready (probes, resource limits, HPA + lag-based scaling)

---

## Architecture Summary

Six components: **Gateway** (auth, rate limits, flash-sale admission), **Booking** (holds, lifecycle, expiry sweep), **Inventory** (conditional-UPDATE state machine), **Payment** (record-then-call gateway adapter, HMAC webhooks, ledger), **Orchestration** (saga executor on all pods, reconciliation), **Notification** (event-driven, never a saga step).

Synchronous REST is reserved for queries and the hold path; all saga traffic rides Kafka commands/replies through the outbox. Consistency: strong inside each service, saga-bounded eventual across them, read-your-writes by primary routing for a user's own bookings.

Deep dives: [architecture/](architecture/) — [system-architecture.md](architecture/system-architecture.md) · [payment-orchestration.md](architecture/payment-orchestration.md) · [sequence-diagrams.md](architecture/sequence-diagrams.md) · [data-model-and-flow.md](architecture/data-model-and-flow.md)

---

## Design Targets

*(Targets, not measured benchmarks — this repository is currently documentation-first; CI load-test gates that enforce these numbers are specified in [future-improvements.md §4.2](docs/future-improvements.md).)*

| Metric | Target | Defined in |
|---|---|---|
| Peak front-door throughput | 10,000 req/s | [capacity-and-slo.md](docs/capacity-and-slo.md) |
| Hold API (`POST /bookings`) P99 | < 300 ms | capacity-and-slo.md §3 |
| Payment confirmation P50 / P99 | ≤ 3 s / ≤ 30 s | capacity-and-slo.md §3 |
| Browse+hold availability | 99.9 % | composed budget, §3 |
| Payment journey availability | 99.4 % (gateway SLA dominates — stated, not hidden) | §3 |
| Overselling / duplicate charges | 0 — invariants, any occurrence is Sev-1 | §3 |
| RPO (booking/payment DBs) / RTO | 0 / ≤ 60 s | §4 |

---

## Documentation Index

| Document | Contents |
|---|---|
| [Problem Statement](docs/problem-statement.md) | Requirements (FR/NFR), scope boundaries with reasons, success metrics |
| [System Architecture](architecture/system-architecture.md) | Topology, responsibilities, communication patterns |
| [Data Model & Flow](architecture/data-model-and-flow.md) | Full DDL, inventory state machine, event schemas, consistency models |
| [Payment Orchestration](architecture/payment-orchestration.md) | Saga pivot, key lifecycle + crash matrix, webhooks, reconciliation, ledger |
| [Sequence Diagrams](architecture/sequence-diagrams.md) | Six Mermaid flows incl. expiry interlock and crash recovery |
| [API Contract](docs/api-contract.md) | RFC 7807 errors, idempotency semantics, pagination, retry guidance |
| [Capacity & SLOs](docs/capacity-and-slo.md) | **Single source of numbers**: traffic funnel, flash-sale math, SLO composition, storage, pool arithmetic |
| [Failure Scenarios](docs/failure-scenarios.md) | Per-scenario detection/recovery/alerts, degradation ladder, runbooks |
| [Architecture Decision Records (ADRs)](docs/architecture-decision-records.md) | 14 decisions with rejected alternatives and CAP/PACELC positions |
| [Assumptions](docs/assumptions.md) | Business/technical/security assumptions the design depends on |
| [Future Improvements](docs/future-improvements.md) | Roadmap: sub-pooling, sharding, multi-region, Temporal evaluation |

---

## How to Read This Design

This is a documentation-first repository — there is no runnable code yet (implementation milestones are tracked in [future-improvements.md](docs/future-improvements.md)). Suggested reading order:

1. [Problem Statement](docs/problem-statement.md) — requirements, scope, success metrics
2. [System Architecture](architecture/system-architecture.md) — topology and service responsibilities
3. [Data Model & Flow](architecture/data-model-and-flow.md) — schemas, state machines, consistency
4. [Payment Orchestration](architecture/payment-orchestration.md) — saga, pivot, idempotency, crash matrix
5. [Sequence Diagrams](architecture/sequence-diagrams.md) — the six critical flows, visualized
6. [API Contract](docs/api-contract.md) — the external REST surface
7. [Capacity & SLOs](docs/capacity-and-slo.md) — every load-bearing number
8. [Failure Scenarios](docs/failure-scenarios.md) — what breaks, detection, recovery, runbooks
9. [Architecture Decision Records](docs/architecture-decision-records.md) — why, with rejected alternatives
10. [Assumptions](docs/assumptions.md) — what the design takes as given
11. [Future Improvements](docs/future-improvements.md) — the roadmap

**Short on time?** Read 1, 2, and 4 — then skim the ADRs.

---

## Testing Strategy

- **Unit**: JUnit 5 + Mockito; coverage target > 80 % (NFR7.4)
- **Integration**: Testcontainers (PostgreSQL, Kafka, Redis) — outbox relay, idempotency gate, and state-guard behavior are integration-tested, not mocked
- **Contract**: Spring Cloud Contract on every PR
- **Load**: k6/Gatling scenarios mirroring the capacity model (baseline / spike / flash-sale funnel); CI gates per future-improvements §4.2
- **Chaos**: failure-catalog scenarios (§9 matrix) exercised via Toxiproxy locally, Chaos Mesh in-cluster

---

## Contributing

Portfolio project — feedback and design discussion welcome via issues.

## License

MIT — see [LICENSE](LICENSE).

## Author

**Md. Nayeem Khan** — Senior Software Engineer
[linkedin.com/in/mdnayeemkhan](https://linkedin.com/in/mdnayeemkhan/) · [nayeemkhan.dev](https://www.nayeemkhan.dev/) · nayeem1505@gmail.com
