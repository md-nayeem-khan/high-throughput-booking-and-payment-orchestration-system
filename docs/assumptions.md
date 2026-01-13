# Assumptions

## Purpose

This document states the assumptions and boundaries the design depends on. Every assumption is either something we verified with a stakeholder/provider or a stated bet; when one changes, the ADRs that depend on it ([architecture-decision-records.md](architecture-decision-records.md)) must be revisited. Numeric models live in [capacity-and-slo.md](capacity-and-slo.md); timeout values live in the [timeout hierarchy](../architecture/payment-orchestration.md#5-timeout-hierarchy-and-the-expiry-interlock) — this document references both rather than restating them.

---

## Business Assumptions

### BA1: Booking Model

- **Single item type per booking**; multiple units of that item allowed (e.g., 3 rooms).
- **One deadline governs everything**: the inventory hold and the payment window are the same **10-minute** deadline (`expires_at`). *(The former separate 5-minute hold and 10-minute confirmation timeout are unified — one clock, one sweep, one interlock.)*
- Bookings up to 90 days in advance; no minimum order value.

### BA2: Payment Processing

- Single external gateway (Stripe/Braintree pattern); one payment method per booking; full prepayment; USD only.
- **Client-side tokenization**: the client exchanges card data directly with the gateway for a one-time token; this system receives and stores **only the token** — no PAN/CVV ever transits our services (NFR6.1). No cards on file.
- Gateway supports **authorization + capture**, idempotency keys on all mutating calls, and a status-query API addressable by our key/reference.
- **Authorization validity: 7 days** — this bounds the capture retry-forward horizon ([payment-orchestration.md §6](../architecture/payment-orchestration.md)).

### BA3: Inventory

- Finite capacity per item; admin-only capacity changes (optimistic-locked, [ADR-004](architecture-decision-records.md)); all units of an item interchangeable; no intentional overbooking; single logical inventory location.

### BA4: User Behavior

- All requests carry a verified identity (external IdP).
- Clients retry with the same `Idempotency-Key` on network failure (the contract *requires* it — [api-contract.md](api-contract.md)); 10–20 % of mutating requests may be retries.
- Payment declines are common (≈ 20 % of initiations, [funnel](capacity-and-slo.md#1-business-volume-and-traffic-model)); users get **3 attempts** per booking within the window.

### BA5: Business Rules

- No booking modification: cancel and rebook.
- Cancelling `PENDING_PAYMENT`: free, immediate hold release. Cancelling `CONFIRMED`: manual admin workflow (customer refunds out of scope; automated *compensation* voids/refunds in scope — problem-statement.md).
- Third failed payment attempt → early expiry (hold released, reason recorded) rather than squatting on inventory for the rest of the window.

---

## Technical Assumptions

### TA1: Infrastructure

Cloud deployment; Kubernetes; managed PostgreSQL/Kafka/Redis; single region (multi-region is roadmap); resources per [capacity-and-slo.md §8](capacity-and-slo.md).

### TA2: Data Characteristics

- Traffic is **read-dominated** (~85 % reads at the API: browse, polls, history — see the traffic table in capacity-and-slo.md §1). *(The former "60/40 read/write" figure conflated API traffic with DB operations and is retired.)*
- 10 M confirmed bookings/month; request→booking conversion per the stated funnel; peak = 10× normal during flash sales, 15–30 min duration.
- Hot data: last 30 days ≈ 90 % of queries. Kafka retention 7 days (the outbox + recon store are the durable record).

### TA3: Message Delivery

- **At-least-once, everywhere.** Every consumer is idempotent via `processed_events` dedup + CAS state guards ([data-model-and-flow.md](../architecture/data-model-and-flow.md)) — this is a system law, not a per-consumer choice.
- Ordering per partition key only (`bookingId`/`sagaId`); **no cross-topic ordering** is assumed by any consumer.
- Payloads < 1 MB (typical < 10 KB). Consumer lag budget: ≤ 5 s normal (matches the cross-service consistency target NFR3.2); alert at 10 s; flash-sale saga-command backlog governed by the drain-time guardrail (capacity-and-slo.md §2).

### TA4: Databases

- PostgreSQL per service; full ACID within each. No cross-database transactions, no cross-database queries — including reconciliation ([ADR-013](architecture-decision-records.md)).
- **Money-path DBs (Booking, Payment) run a synchronous standby → RPO 0**; others async (RPO ≤ 5 s). Failover RTO ≤ 60 s (Patroni). PITR backups are DR of last resort, *not* the durability mechanism. ([capacity-and-slo.md §4](capacity-and-slo.md))
- All connections via PgBouncer (transaction mode); pool arithmetic in capacity-and-slo.md §7.

### TA5: Consistency

Strong within service; saga-bounded eventual across services (≤ 5 s after payment outcome); read-your-writes via primary routing for a user's own bookings; replica reads pinned per session for monotonicity. (One definition — [capacity-and-slo.md §5](capacity-and-slo.md).)

### TA6: Payment Gateway (external SLA/limits we design against)

| Property | Assumed value | Where it binds |
|---|---|---|
| Availability SLA | 99.5 % | Journey SLO composition |
| Auth latency | P99 ≤ 3 s (we time out at 8 s) | Timeout hierarchy |
| **Rate limit** | **100 req/s account-wide** | We self-limit at 90 req/s with priority classes (auth > void > capture > refund) — [capacity-and-slo.md §1](capacity-and-slo.md). The flash-sale funnel is what makes this compatible with 10 k req/s at the front door. |
| Idempotency | Keys honored on authorize/capture/void/refund; replay returns original result | Crash-point matrix |
| Webhooks | HMAC-signed, at-least-once, **unordered** | Webhook design ([payment-orchestration.md §7](../architecture/payment-orchestration.md)) |
| Settlement export | Daily, itemized | Provider reconciliation |

### TA7: Network

Inter-service latency < 5 ms same-region; service-to-service REST (queries only) timeout 2 s; all other timeouts per the [hierarchy](../architecture/payment-orchestration.md#5-timeout-hierarchy-and-the-expiry-interlock). Circuit breakers on all outbound REST (open at 50 % failure over a 20-call window, half-open probe after 30 s).

---

## Security Assumptions

- **SA1**: External OIDC IdP; 15-min JWTs validated at the gateway; RBAC roles in claims; mTLS between services (mesh).
- **SA2**: TLS 1.3 external; AES-256 at rest; secrets in Vault/cloud secret manager with rotation; webhook HMAC secrets rotated with dual-accept windows; PII masked in logs; gateway payloads field-whitelisted before persistence (PCI).
- **SA3**: DDoS at CDN/WAF; rate limits 100 req/min/user and 10 k req/min/IP; **per-user hold caps (3 active, 1 per item)** against hold-and-abandon inventory attacks; parameterized queries only; CSRF n/a (stateless API).

---

## Operational Assumptions

- **OA1**: Rolling/blue-green deploys; schema changes are backward-compatible **expand/contract** only (both app versions must run against the same schema mid-deploy — [failure-scenarios.md §8](failure-scenarios.md)); rollback to previous app version ≤ 5 min; feature flags for risky paths.
- **OA2**: Prometheus + Grafana, ELK, OpenTelemetry/Jaeger; PagerDuty; 24/7 on-call; runbooks per failure scenario.
- **OA3**: HPA on CPU + consumer-lag; every scheduled job (expiry sweep, recovery sweep, reconciliation, purges) runs under a **named ShedLock** — no job may assume it is a singleton by deployment count.

---

## Load Profile (summary — authoritative in [capacity-and-slo.md](capacity-and-slo.md))

Normal peak ~1,000 req/s (mix per §1); flash sale 10,000 req/s front-door with per-item admission at 500 holds/s; payment work bounded by inventory, drained ≤ 90 payments/s against the gateway budget. *(The former "50,000 pending requests queued in Kafka" figure described a queue the old architecture didn't have; the real queue is `saga-commands`, and its guardrail is drain time vs. the hold window.)*

## Upstream Dependencies

| Dependency | SLA | Timeout | Failure strategy |
|---|---|---|---|
| Payment gateway | 99.5 % | 8 s | Retry ≤ 2 (transient), ambiguity resolution, circuit breaker, budget limiter |
| Email/SMS providers | 99.0 % | 10 s | Queue + retry; never on any critical path |
| Identity provider | 99.9 % | 2 s | JWT validation is local (JWKS cached); IdP outage blocks new logins, not API calls |

## Evolution

Assumption changes trigger: ADR review → stakeholder sign-off → doc updates → migration plan if live systems are affected.

**Last Updated**: 2026-08-03 · **Next Review**: quarterly or on major requirement change
