# Future Improvements and Roadmap

## Purpose

Enhancements beyond the current scope. Items formerly listed here that the core design now includes (RFC 7807 error model, API versioning policy, automated *compensation* voids/refunds, webhook handling, reconciliation, standardized health checks) have been removed — this document only contains genuinely future work. Effort figures are engineering-months; roadmap slots mark **start** quarters (multi-quarter items span).

---

## Category 1: Scalability

### 1.1 Inventory sub-pooling for extreme hot items

**Current limit (stated in [capacity-and-slo.md §2](capacity-and-slo.md))**: one item = one row; hold throughput is bounded by the single-row conditional-UPDATE ceiling, admission-controlled at 500 holds/s.

**Proposal**: split a flash-sale item into N sub-pools (`item_id, pool_id` rows, capacity ÷ N), route reserves by hash, rebalance remainders as pools exhaust. Raises the per-item ceiling ~N× at the cost of slightly-early `SOLD_OUT` edges near exhaustion (a pool can be empty while a sibling has stock — mitigated by a two-attempt spillover). Only activated per-item for declared mega-sales.

**Effort**: 3 em. **Trigger**: any sale needing > ~2,000 holds/s on a single item.

### 1.2 Database sharding by `user_id`

Vertical + partitioning carries Year 1–2 (capacity doc §6). Beyond that: shard Booking/Payment by `user_id` hash (8 → 64 shards), application-routed. **Explicitly noted**: user-hash sharding does *not* address hot items — that is 1.1; the two scale different dimensions. Phases: dual-write → shadow-read verify → cutover → decommission. **Effort**: 12 em across 3 quarters.

### 1.3 Multi-region active-active

Regional cells with home-region routing; inventory remains single-home per item (a hard-capacity item cannot be CRDT-merged without overselling — conflict-free counters can't enforce a global invariant); cross-region failover promotes a standby cell. GDPR data-residency as a side benefit. **Effort**: 18 em. *(The earlier idea of "CRDT-based inventory" is retired as unsound for hard capacity; kept here as a record of the rejection.)*

### 1.4 CQRS read models

CDC (Debezium) → Elasticsearch for search/analytics ("hotels in Paris with availability"), replacing replica-served admin queries. Read-model lag 1–3 s, acceptable for its consumers. **Effort**: 6 em. Also the natural moment to swap the outbox poller for Debezium ([ADR-008](architecture-decision-records.md) revisit condition).

---

## Category 2: Payments & Compliance

### 2.1 Formal PCI-DSS attestation

**Current state (per the core design — NFR6.1)**: card data never enters the system (client-side tokenization, SAQ-A-style posture); payloads field-whitelisted; payment audit logs 13 months. **Future work**: formal attestation — QSA engagement, network segmentation evidence, quarterly ASV scans, documented key-rotation ceremonies. *(This corrects the earlier text that claimed tokens both were and weren't stored, and misused merchant "levels" as compliance grades — level is set by card volume; at our volume this is a Level 1 merchant needing an on-site assessment.)* **Effort**: 4 em + audit calendar.

### 2.2 Customer-initiated refunds

Compensation voids/refunds are in scope today; **customer-initiated** refunds remain manual. Future: policy engine per item (free > 24 h, tiered thereafter), automated gateway refunds + ledger postings + `CONFIRMED → CANCELLED` self-service, partial refunds. Builds directly on the existing refund machinery and ledger. **Effort**: 4 em.

### 2.3 ML fraud scoring

Beyond today's rate limits + hold caps: velocity features, device fingerprint, decline-pattern signals; risk-tiered actions (allow / step-up / block). Pre-auth inference < 50 ms. **Effort**: 10 em including data pipeline.

---

## Category 3: Product

### 3.1 Real-time status push (SSE → WebSocket)

Replace polling for payment status: SSE from the status projection (server push on state-change events), WebSocket later for admin dashboards. Removes the flash-sale poll load (10 k polls/s → connection fan-out). **Effort**: 2 em.

### 3.2 Dynamic pricing

Demand-multiplier pricing (utilization + time-to-event). Requires: price quotes with short-TTL quote ids so the held price is honored at payment (quote-at-hold, charge-at-quote), A/B infrastructure, communication care. **Effort**: 6 em.

### 3.3 Loyalty program

Points accrual from `BookingConfirmed` events (a clean new consumer — zero core changes), redemption as a discount at payment initiation. **Effort**: 5 em.

### 3.4 Multi-item carts

Multi-item holds = multi-row conditional reserve with all-or-nothing semantics → saga gains a multi-reserve step with per-item compensation. Deliberately deferred: it multiplies compensation paths and the current single-item scope is what keeps the pivot analysis crisp. **Effort**: 5 em.

---

## Category 4: Operational Excellence

### 4.1 Chaos engineering program

Automate what the [failure catalog](failure-scenarios.md) specifies manually: scheduled experiments (pod kill, broker loss, injected gateway latency, Redis loss, replica lag) asserting the documented recovery behavior and the degradation ladder transitions. Tool: Chaos Mesh. Success = every §9 matrix row exercised quarterly with SLOs held. **Effort**: 3 em.

### 4.2 CI performance regression gates

k6/Gatling scenarios (baseline 1 k req/s, spike 0→10 k, flash-sale funnel) on a prod-shaped environment per release; fail on P99 or funnel-SLO regression. Turns the capacity doc's targets into enforced contracts. **Effort**: 2 em.

### 4.3 Virtual threads (Loom) adoption

Revisit [ADR-003](architecture-decision-records.md) on Java 21 LTS maturity: virtual threads would let the payment workers' blocking gateway calls scale without bulkhead sizing. Low risk, contained change. **Effort**: 1 em.

### 4.4 Temporal migration evaluation

Per [ADR-010](architecture-decision-records.md)'s honest caveat: when the custom orchestrator's showcase purpose is served, evaluate migrating saga execution to Temporal (durable timers, replay testing, versioned workflows for free). **Effort**: spike 1 em, migration 6 em if adopted.

---

## Category 5: Developer Experience

**GraphQL federation** for frontend aggregation (booking + inventory + payment views in one query) — 4 em. **Official SDKs** (TS/Java/Python) embedding the [client retry guidance](api-contract.md#client-retry-guidance-normative): idempotency-key management, backoff, poll-until-terminal — 3 em each.

---

## Roadmap (start quarters; multi-quarter items span)

| Quarter | Item | Effort |
|---|---|---|
| Y1-Q1 | SSE status push (3.1) · CI perf gates (4.2) | 2 + 2 em |
| Y1-Q2 | Chaos program (4.1) · Customer refunds (2.2) | 3 + 4 em |
| Y1-Q3 | CQRS read models (1.4) — spans Q3–Q4 | 6 em |
| Y1-Q4 | PCI attestation (2.1) · Loom (4.3) | 4 + 1 em |
| Y2-Q1 | Sharding (1.2) — spans Q1–Q3 | 12 em |
| Y2-Q2 | Fraud ML (2.3) — spans Q2–Q4 | 10 em |
| Y2-Q4 | Sub-pooling (1.1) · Dynamic pricing spike (3.2) | 3 + 2 em |
| Y3 | Multi-region (1.3, spans year) · Loyalty (3.3) · Carts (3.4) · GraphQL/SDKs | 18 + 5 + 5 + 10 em |

## Related Documents

[problem-statement.md](problem-statement.md) · [capacity-and-slo.md](capacity-and-slo.md) · [architecture-decision-records.md](architecture-decision-records.md) · [failure-scenarios.md](failure-scenarios.md)
