# Payment Orchestration Design

## Purpose

This is the deep-dive for the money path: the booking-payment saga (states, pivot, compensation), the gateway idempotency-key lifecycle with its crash-point matrix, ambiguous-outcome resolution, webhook ingestion, the authoritative **timeout hierarchy**, the expiry/saga interlock, and reconciliation + ledger. Decisions referenced: [ADR-001, 005, 007, 008, 009, 012, 013](../docs/architecture-decision-records.md). Numbers referenced: [capacity-and-slo.md](../docs/capacity-and-slo.md).

---

## 1. Saga Definition

One saga instance per **payment attempt**. At most one *active* saga per booking, enforced in the database:

```sql
CREATE UNIQUE INDEX uq_saga_active_booking ON saga_instances (booking_id)
WHERE status NOT IN ('COMPLETED', 'COMPENSATED', 'AUTH_FAILED');
```

A retried `POST /bookings/{id}/payment` while a saga is active is answered from the idempotency layer (ADR-009) or rejected `409`; a new attempt after a declined one creates a new saga (and a new `payments` row → new gateway keys, §3). **Initiation acceptance itself is a CAS on the booking row** (`status = 'PENDING_PAYMENT' AND expires_at > now() AND payment_attempts < 3`) committed atomically with the `StartPaymentSaga` outbox row — since `ConfirmBooking` and expiry CAS the same row, an initiation can never race a concurrent confirmation or expiry into a second live charge ([data-model-and-flow.md](data-model-and-flow.md#write-path-create-booking--confirmed)).

### Saga state machine

```mermaid
stateDiagram-v2
    [*] --> STARTED
    STARTED --> AUTHORIZING : AuthorizePayment issued
    AUTHORIZING --> CONFIRMING_INVENTORY : AUTHORIZED (guard - not expired)
    AUTHORIZING --> AUTH_FAILED : DECLINED / resolution says no-auth
    AUTHORIZING --> COMPENSATING : AUTHORIZED but expiry requested
    CONFIRMING_INVENTORY --> CONFIRMING_BOOKING : hold RESERVED to CONFIRMED
    CONFIRMING_INVENTORY --> COMPENSATING : hold gone (expired/released)
    CONFIRMING_BOOKING --> CAPTURING : booking CONFIRMED
    CAPTURING --> COMPLETED : CAPTURED
    CAPTURING --> MANUAL_REVIEW : retry horizon exhausted
    COMPENSATING --> COMPENSATED : void + release + booking terminal
    AUTH_FAILED --> [*]
    COMPENSATED --> [*]
    COMPLETED --> [*]
```

**The pivot is `CONFIRMING_INVENTORY` succeeding** (the hold flips `RESERVED → CONFIRMED`, inventory moves `reserved → sold`). Before the pivot, failures compensate **backward** (§2). From the pivot on, the saga only moves **forward** — `CONFIRMING_BOOKING` is a local CAS that can only fail by crash (and is re-driven), and `CAPTURING` retries against a valid authorization until it succeeds or a human intervenes. There is no automatic un-confirmation of a confirmed booking.

`AUTH_FAILED` is terminal *for the attempt*, not the booking: the hold is **retained**, the booking stays `PENDING_PAYMENT`, and the user may retry (≤ 3 attempts within the hold window; then expiry, §5).

### Execution model

Saga steps travel as Kafka commands (`saga-commands.<service>`, key = `sagaId`) and replies (`saga-replies`, same key), all via the outbox (ADR-008). All orchestrator pods execute sagas as one consumer group; per-key ordering makes each saga single-threaded without locks (ADR-005). Every state transition is a guarded CAS on `saga_instances.status` — a duplicate or stale reply is a no-op.

**Zero-rows classification law** (binding on every saga participant, defined in [data-model-and-flow.md](data-model-and-flow.md#inventory-service-schema)): when a step's conditional transition matches zero rows, the handler reads the row's actual state in the same transaction and classifies — **already in the target state ⇒ reply success** (idempotent replay of its own earlier commit); any other state ⇒ reply the specific failure. Sweep re-drives (which carry fresh event ids and therefore bypass `processed_events`) are safe *only because of this law*: a re-issued `ConfirmInventory` or `ConfirmBooking` whose work already committed replies success instead of misreading its own success as "hold gone" and wrongly compensating a paid booking.

---

## 2. Step and Compensation Matrix

| # | Step (command → participant) | Effect | On failure | Compensator (idempotent) |
|---|---|---|---|---|
| 1 | `AuthorizePayment` → Payment | Gateway auth; `payments` → `AUTHORIZED` | DECLINED → saga `AUTH_FAILED` (hold retained). UNKNOWN → resolution §4 | `VoidAuthorization` (only if an auth exists) |
| 2 | `ConfirmInventory` → Inventory **(pivot)** | Reservation `RESERVED→CONFIRMED`; `reserved→sold` | Hold `RELEASED`/`EXPIRED` → `COMPENSATING`. Hold already `CONFIRMED` → success replay (classification law, §1) | — (post-pivot states never roll this back) |
| 3 | `ConfirmBooking` → Booking | Booking `PENDING_PAYMENT→CONFIRMED` (CAS) | Only by crash → re-driven by recovery sweep | — (forward-only) |
| 4 | `CapturePayment` → Payment | Gateway capture; `payments` → `CAPTURED` | Retry-forward schedule §6; horizon → `MANUAL_REVIEW` | Refund (only in the manual/terminal path, ADR-013 ledger records it) |

**Compensation sequence** (entered only pre-pivot, or from `MANUAL_REVIEW` by operator action): `VoidAuthorization` (if auth exists) → `ReleaseHold` (`reserved -= qty`; the command carries a reason — `COMPENSATION`/`USER_CANCELLED` end the reservation `RELEASED`, `EXPIRY` ends it `EXPIRED`, per the transition table in [data-model-and-flow.md](data-model-and-flow.md)) → booking → `EXPIRED` (reason recorded) or `CANCELLED` (user-initiated). Each compensator: idempotent (state-guarded no-op on replay), retried 3× with backoff (1 s / 5 s / 25 s — the universal consumer policy, [failure-scenarios.md §3.3](../docs/failure-scenarios.md)), then parked on the DLT with a page.

**Void vs. refund rule** (fixes the earlier conflation): `AUTHORIZED → VOID` (no money moved; releases the customer's hold), `CAPTURED → REFUND` (money moved; ledger posts a reversal). Compensation refunds/voids are **in scope**; customer-initiated refunds are not (problem-statement.md scope).

### Payment state machine (CAS-guarded; illegal transitions are logged no-ops)

`CREATED → AUTHORIZING → {AUTHORIZED | DECLINED | AUTH_UNKNOWN}`; `AUTH_UNKNOWN → {AUTHORIZED | FAILED}` (resolution §4); `AUTHORIZED → {CAPTURING → CAPTURED | VOIDED}`; `CAPTURED → REFUNDED`. This guard set is what makes webhook races and out-of-order delivery harmless (§7).

---

## 3. Gateway Idempotency-Key Lifecycle

Client-facing `Idempotency-Key` headers (ADR-009) and gateway-facing keys are **different keys with different lifetimes**. Gateway keys are deterministic per money operation:

| Operation | Key | New key when |
|---|---|---|
| Authorize | `pay-{paymentId}-auth` | New payment attempt (new `payments` row) |
| Capture | `pay-{paymentId}-cap` | Never — capture retries always reuse it |
| Void | `pay-{paymentId}-void` | Never |
| Refund (compensation) | `pay-{paymentId}-ref` | Never |

`paymentId` is the per-attempt UUID, so a user's second attempt after a decline gets fresh keys (correct — it *is* a new charge attempt), while infrastructure retries of the same attempt always replay the same key (correct — the gateway deduplicates).

**Record-then-call is mandatory**: insert the `payment_transactions` row (type, key, request payload, status `PENDING`) and **commit** *before* the gateway call; persist the response and the outbox reply event *in one transaction* after it.

### Crash-point matrix (per gateway call)

| Crash point | Recovered state | Recovery action | Why safe |
|---|---|---|---|
| Before txn row commit | No row | Command redelivered (at-least-once); handler starts fresh | Nothing was sent |
| After row commit, before gateway call | Row `PENDING`, gateway has nothing | Re-drive: call gateway with the recorded key | First delivery of the key — executes once |
| After call, before response commit | Row `PENDING`, gateway **may** have processed | Re-drive: same key → gateway replays its original result; or status query | Key dedup at gateway makes the re-call a read |
| After response + reply-event commit | Row terminal | Outbox relay (re)publishes the reply | Consumer dedup (`processed_events`) absorbs duplicates |

This matrix is the answer to "you crashed mid-authorize — how do you not double-charge?": the key existed on disk before the wire ever saw the request.

---

## 4. Ambiguous-Outcome Resolution (timeout / unknown 5xx)

When an authorize/capture call times out (8 s) or returns an indeterminate error, the payment enters `AUTH_UNKNOWN` (or capture equivalent). Resolution, whichever wins first:

1. **Status query** against the gateway (lookup by our idempotency key / intent reference) at 10 s, 30 s, 60 s backoff.
2. **Webhook** for the operation arrives and resolves it (§7).
3. **Resolution deadline (120 s)** passes with the gateway still unreachable/indeterminate → reply `AUTH_FAILED` to the saga so the user isn't stuck, **and** leave a resolution task open: the reconciliation sweep (§8) keeps querying; if a late authorization surfaces, it is **auto-voided** (never captured — capture is only legal in saga `CAPTURING`, and this saga has left the happy path). The customer may see a temporary auth hold that drops off; they are never charged.

This is the designed answer to the gateway-timeout scenario: bounded user latency, no orphaned charge, no trust in luck.

---

## 5. Timeout Hierarchy and the Expiry Interlock

### Timeout hierarchy (authoritative — all other docs reference this table)

| Level | Value | Contained by |
|---|---|---|
| Gateway HTTP (connect / read) | 2 s / 8 s | attempt budget |
| Auth attempt budget (1 call + ≤ 2 transient retries, backoff 1 s → 4 s, jittered) | ≤ 30 s | authorize step |
| Ambiguous-outcome resolution deadline | 120 s | authorize step timeout |
| Saga step timeout — authorize | 180 s | payment window |
| Saga step timeout — confirm steps | 60 s | payment window |
| Capture retry-forward schedule | 1 m, 5 m, 15 m, 1 h, 6 h, 24 h (→ alert), … cap 7 d (auth validity) → `MANUAL_REVIEW` | — (post-pivot) |
| **Payment window = hold TTL** | **10 minutes** | — |
| User payment attempts per booking | ≤ 3 within the window | payment window |
| Expiry sweep cadence (ShedLock, Booking Service) | 30 s | — |
| Saga recovery sweep (overdue `next_action_at`) | +5 min re-drive; +15 min page. Capture backoff **advances `next_action_at` to its scheduled retry**, so backoff states are never hammered by the sweep; `MANUAL_REVIEW` is excluded (its own queue alert) | — |

The old scattered values (30 s compensation, 2 min stuck-step, 5 min hold, 10 min confirmation) are superseded: **one deadline — 10 minutes — governs the hold, the payment window, and booking expiry.** Each level nests inside the next; a violated inner timeout can never outlive its container.

### Expiry ↔ in-flight-payment interlock (the charged-without-inventory race, closed)

The expiry sweep **never releases inventory directly.** It emits `ExpireBookingRequested` (outbox) for bookings `PENDING_PAYMENT` past `expires_at`. The orchestrator, as the single writer for saga state, applies it:

- **No active saga** → **booking first, inventory second**: issue `ExpireBooking` (CAS `PENDING_PAYMENT → EXPIRED`); only on success issue `ReleaseHold(reason EXPIRY)`. If the booking CAS classifies as **already `CONFIRMED`**, do *not* release — that signature (booking confirmed, hold still `RESERVED`) means an inventory commit was lost (e.g., async-replica failover, capacity-and-slo.md §4): re-issue `ConfirmInventory`, which re-applies the pivot idempotently. This ordering is what makes a lost inventory commit heal into a re-confirm instead of silently freeing a sold unit into a double-booking.
- **Active saga in `STARTED`/`AUTHORIZING`** → CAS `expiry_requested = true`. The saga runs to its auth outcome (bounded by the 180 s step timeout — this is the *bounded wait*). Then: outcome `AUTHORIZED` + `expiry_requested` → **void, release, `EXPIRED`** (never confirm); outcome failed → release, `EXPIRED`.
- **Saga at/after the pivot** (`CONFIRMING_INVENTORY`+) → expiry request is ignored; the booking is confirming and `expires_at` is moot.

**User cancel never touches this interlock — it doesn't need one**: cancel is a CAS on the booking row gated by `payment_in_flight = false` ([data-model-and-flow.md](data-model-and-flow.md#write-path-create-booking--confirmed)), and the flag is `true` for the entire span from initiation-accept to outcome recording — including the pivot-to-`ConfirmBooking` window. A cancel therefore can never strand a post-pivot saga against a `CANCELLED` booking; the user gets `409 PAYMENT_IN_PROGRESS` and cancels after the outcome.

Defense in depth: `ConfirmInventory` is only issued when `expiry_requested = false`, **and** the reservation row's own conditional transition (`RESERVED → CONFIRMED`) is the final arbiter — if anything already released the hold, confirm returns zero rows and the saga compensates (void). A late gateway success can therefore cost a void, never a charge without inventory.

---

## 6. Capture Policy

Capture runs **after** confirmation, asynchronously, shaped by the gateway budget's priority classes (capacity doc §1: authorize > void > capture > refund). Consequences, stated: revenue capture may lag confirmation by minutes under load (backstop alert: any `CONFIRMED` booking without `CAPTURED` after 24 h pages, and `MANUAL_REVIEW` engages before the 7-day auth expiry). The alternative — capturing synchronously pre-confirmation — was rejected in [ADR-002/ADR-013 discussion](../docs/architecture-decision-records.md): it doubles user-visible latency and couples confirmation to a second gateway round-trip for zero correctness gain.

---

## 7. Webhook Ingestion

`POST /api/v1/payment-webhooks` on the Payment Service — a dedicated ingress route, exempt from JWT (gateways don't log in), protected instead by:

1. **HMAC-SHA256 signature** over `timestamp.payload` with the webhook secret; constant-time comparison; timestamp tolerance ±5 min (replay window bound). Invalid → `400`.
2. **Dedup**: `webhook_events` table, `UNIQUE (gateway_event_id)`; duplicate delivery → `200`, no-op.
3. **Rate limiting** separate from user traffic (webhook storms must not evict user capacity, and vice versa).

Processing: persist the raw (field-whitelisted, PCI-sanitized) event + map to the payment via gateway reference → apply the payment CAS (§2). Then:

- **Stale/out-of-order** (e.g., `auth.succeeded` arriving after `CAPTURED`): CAS rejects → logged no-op → `200`. Webhook order is *never* trusted; on a transition that seems ahead of our state (capture-succeeded while we think `AUTHORIZING`), we enqueue a **status re-query** and converge on the gateway's authoritative answer.
- **Resolves an `AUTH_UNKNOWN`**: outcome persisted + saga reply emitted via outbox — the webhook race with the in-flight status query is settled by the same CAS; whoever lands second is a no-op.
- Handler returns `2xx` fast (< 250 ms); persistence failure → `5xx` → the gateway redelivers (covered by dedup).

---

## 8. Reconciliation and Ledger

### Internal reconciliation (no cross-database SQL — ever)

A reconciliation module in the Orchestration Service consumes all lifecycle topics into its **own** read store (outliving Kafka's 7-day retention). ShedLock-scheduled sweeps:

| Cadence | Check | Auto-heal |
|---|---|---|
| Hourly | Payments `AUTHORIZED` > 30 min with no saga progress | Re-drive saga; else void + alert |
| Hourly | `CAPTURED` payment without `CONFIRMED` booking | Re-drive `ConfirmBooking` (forward recovery) |
| Hourly | Reservations `RESERVED` past expiry + 5 min | Emit `ExpireBookingRequested` (same interlock as §5) |
| Hourly | Booking `CONFIRMED` but reservation still `RESERVED` (lost inventory commit signature) | Re-issue `ConfirmInventory` — idempotent re-apply of the pivot |
| Daily | `CONFIRMED` without `CAPTURED` > 24 h | Escalate `MANUAL_REVIEW` list |
| Daily | Full count/sum consistency across stages | Break report |

**Inventory failover reconstruction** (the mechanism behind Inventory's "RPO ≤ 5 s, holds reconstructible" claim in [capacity-and-slo.md §4](../docs/capacity-and-slo.md)): after any Inventory DB failover, the reconciliation module replays the last 10 minutes of booking and saga events against inventory state. Every replayed operation is a state-guarded conditional transition keyed by `booking_id`, so re-applying an already-surviving commit no-ops and re-applying a lost one restores it. Together with the interlock's booking-first ordering (§5), a lost inventory commit becomes a healed re-confirm — never a silently freed unit sold twice.

### Provider reconciliation (the money's source of truth)

Daily settlement pull from the gateway (balance-transaction export) → **three-way match**: `payments` ↔ `payment_transactions` ↔ gateway records, on amount (integer minor units, ADR-012), currency, key, and state. Known break patterns auto-heal (missed capture webhook → status re-query; gateway-only auth → void); the remainder goes to a finance-eng ops queue; breaks unresolved > 24 h page.

### Ledger

Append-only double-entry `ledger_entries` in the Payment Service (DDL: [data-model-and-flow.md](data-model-and-flow.md)). Postings: on `CAPTURED` — DR `gateway_clearing` / CR `platform_revenue`; on `REFUNDED` — the reverse. Authorizations post nothing (no money has moved). Entries are immutable and balanced per transaction group (`SUM(debits) = SUM(credits)` verified daily); balances are derived, never mutated in place. This gives the audit trail and makes provider reconciliation a set-difference rather than archaeology.

---

## 9. What Pages a Human (payment-specific)

| Alert | Threshold | Severity |
|---|---|---|
| Compensation exhausted → DLT | any | Page |
| Saga stuck (non-terminal, no transition) | > 15 min | Page |
| `CONFIRMED` without `CAPTURED` | > 24 h | Page |
| Gateway budget utilization | > 80 % sustained 10 min | Ticket; > 95 % Page |
| Webhook signature failures | > 10/min | Page (attack or key rotation drift) |
| Reconciliation breaks unresolved | > 24 h | Page finance-eng |
| `MANUAL_REVIEW` queue depth | > 0 for 1 h | Ticket |

Full alerting catalog: [failure-scenarios.md](../docs/failure-scenarios.md).
