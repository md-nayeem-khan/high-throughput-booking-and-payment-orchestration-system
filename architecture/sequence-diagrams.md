# Sequence Diagrams

## Overview

Six flows cover the critical paths and the races that make or break the design. All timings compose with the [timeout hierarchy](payment-orchestration.md#5-timeout-hierarchy-and-the-expiry-interlock); latency targets come from [capacity-and-slo.md](../docs/capacity-and-slo.md). Saga steps travel over Kafka via the outbox ([ADR-005/008](../docs/architecture-decision-records.md)); arrows labeled *cmd*/*reply* are asynchronous messages, not RPC.

---

## 1. Happy Path — Hold, Pay, Confirm, Capture

```mermaid
sequenceDiagram
    autonumber
    participant C as Client
    participant G as SC Gateway
    participant B as Booking Svc
    participant I as Inventory Svc
    participant O as Orchestrator
    participant P as Payment Svc
    participant X as Payment Gateway

    C->>G: POST /bookings (Idempotency-Key)
    G->>B: JWT ok, rate limit ok, admission ok
    B->>B: idempotency gate: INSERT ON CONFLICT (IN_PROGRESS)
    B->>I: REST reserve(bookingId, qty) [2s timeout]
    I->>I: UPDATE inventory SET reserved += q WHERE reserved+sold+q <= capacity
    I-->>B: hold created (expires_at = now + 10 min)
    B->>B: tx: booking PENDING_PAYMENT + outbox BookingCreated; idempotency COMPLETED
    B-->>C: 201 {bookingId, expiresAt, links.payment}

    C->>G: POST /bookings/{id}/payment (Idempotency-Key, payment token)
    G->>B: forward
    B->>B: tx: attempt #1 recorded + outbox StartPaymentSaga
    B-->>C: 202 Accepted {links.status, Retry-After: 2}

    Note over O: consumes StartPaymentSaga → saga STARTED
    O->>P: cmd AuthorizePayment
    P->>P: tx: payments AUTHORIZING + txn row (key pay-{id}-auth) COMMIT
    P->>X: authorize (2–3 s typical, 8 s timeout)
    X-->>P: AUTHORIZED
    P->>P: tx: AUTHORIZED + outbox reply
    P-->>O: reply AuthorizationSucceeded
    O->>I: cmd ConfirmInventory  [PIVOT]
    I->>I: tx: reservation RESERVED→CONFIRMED; reserved -= q, sold += q
    I-->>O: reply InventoryConfirmed
    O->>B: cmd ConfirmBooking
    B->>B: tx: CAS PENDING_PAYMENT→CONFIRMED + outbox BookingConfirmed
    B-->>O: reply BookingConfirmed
    O->>P: cmd CapturePayment (priority-shaped)
    P->>X: capture (key pay-{id}-cap)
    X-->>P: CAPTURED
    P->>P: tx: CAPTURED + ledger postings + outbox reply
    P-->>O: reply CaptureSucceeded → saga COMPLETED

    C->>G: GET /bookings/{id} (poll, per Retry-After)
    G->>B: (Redis status projection)
    B-->>C: 200 {status: CONFIRMED}
    Note over C: Notification Svc also emails confirmation (event-driven, never a saga step)
```

**Timing targets**: hold `201` P99 < 300 ms; payment `202` P99 < 150 ms; initiation → CONFIRMED observable P50 ≤ 3 s, P99 ≤ 30 s. The client never waits on the gateway inside an HTTP request ([ADR-002](../docs/architecture-decision-records.md)) — this is what makes the old "P50 3.2 s vs 3 s timeout" contradiction impossible by construction.

---

## 2. Payment Declined — Attempt Fails, Hold Retained, User Retries

```mermaid
sequenceDiagram
    autonumber
    participant C as Client
    participant B as Booking Svc
    participant O as Orchestrator
    participant P as Payment Svc
    participant X as Payment Gateway

    C->>B: POST /bookings/{id}/payment (attempt #1)
    B-->>C: 202
    O->>P: cmd AuthorizePayment
    P->>X: authorize (key pay-{p1}-auth)
    X-->>P: DECLINED (insufficient funds)
    P->>P: tx: DECLINED + outbox reply
    P-->>O: reply AuthorizationDeclined
    Note over O: saga #1 → AUTH_FAILED (terminal for the ATTEMPT).<br/>No compensation: nothing to void, hold is RETAINED.
    O->>B: cmd RecordPaymentOutcome(DECLINED)
    B->>B: payment_in_flight = false; status projection updated.<br/>(Attempts were already counted at acceptance — the initiation CAS<br/>is the ONLY place payment_attempts increments.)

    C->>B: GET /bookings/{id}
    B-->>C: 200 {status: PENDING_PAYMENT, paymentStatus: DECLINED, paymentAttemptsRemaining: 2, expiresAt}

    C->>B: POST /bookings/{id}/payment (attempt #2, NEW Idempotency-Key, new card)
    Note over B,P: new payments row → fresh gateway keys (pay-{p2}-*).<br/>uq_payments_active allows it: attempt #1 is terminal.
    B-->>C: 202
    O->>P: cmd AuthorizePayment (saga #2)
    P->>X: authorize (key pay-{p2}-auth)
    X-->>P: AUTHORIZED
    Note over O: saga #2 proceeds as in Diagram 1 → CONFIRMED
```

After the **third** failed attempt (the acceptance CAS caps `payment_attempts` at 3), the Booking Service emits `ExpireBookingRequested` while recording the final `DECLINED` outcome — early expiry through the normal interlock (hold released, booking → `EXPIRED`, reason `PAYMENT_ATTEMPTS_EXHAUSTED`) rather than leaving the unit locked for the rest of the window.

---

## 3. Capture Fails After the Pivot — Forward Recovery, Never Rollback

```mermaid
sequenceDiagram
    autonumber
    participant O as Orchestrator
    participant P as Payment Svc
    participant X as Payment Gateway
    participant Ops as On-call

    Note over O: booking already CONFIRMED, saga CAPTURING (past pivot)
    O->>P: cmd CapturePayment
    P->>X: capture (key pay-{id}-cap)
    X-->>P: 503 (gateway degraded)
    P-->>O: reply CaptureFailed(transient)
    Note over O: retry-forward schedule: 1m, 5m, 15m, 1h, 6h, 24h — same key every time
    O->>P: cmd CapturePayment (retry, 1 m later)
    P->>X: capture (key pay-{id}-cap)
    X-->>P: CAPTURED (or idempotent replay if the 503 attempt actually landed)
    P->>P: tx: CAPTURED + ledger + outbox reply
    P-->>O: reply CaptureSucceeded → saga COMPLETED

    alt still failing at 24 h
        O->>Ops: PAGE: confirmed-without-captured > 24 h (auth expires at 7 d)
        Note over Ops: MANUAL_REVIEW: capture via gateway console, or void+refund path with customer comms
    end
```

The booking is **never automatically un-confirmed**: the customer holds a confirmation; the failure is ours to absorb. The auth-validity horizon (7 days) bounds the retry window; escalation fires at 24 h, long before it closes.

---

## 4. Ambiguous Auth Timeout — Status Query vs. Webhook Race

```mermaid
sequenceDiagram
    autonumber
    participant O as Orchestrator
    participant P as Payment Svc
    participant X as Payment Gateway

    O->>P: cmd AuthorizePayment
    P->>P: tx: txn row (key pay-{id}-auth) COMMIT
    P->>X: authorize
    Note over P,X: 8 s pass — timeout. Did it land? Unknown.
    P->>P: CAS → AUTH_UNKNOWN; schedule status queries (10 s, 30 s, 60 s)

    par status query
        P->>X: GET status by idempotency key / intent ref (t+10 s)
        X-->>P: AUTHORIZED
    and webhook
        X->>P: POST /payment-webhooks {auth.succeeded} (HMAC verified, event-id deduped)
    end
    Note over P: both race to CAS AUTH_UNKNOWN→AUTHORIZED —<br/>first writer wins, second is a logged no-op. Outcome identical either way.
    P->>P: tx: AUTHORIZED + outbox reply
    P-->>O: reply AuthorizationSucceeded → saga continues (Diagram 1, step ConfirmInventory)

    alt gateway unreachable past 120 s resolution deadline
        P-->>O: reply AuthorizationFailed (user unblocked; attempt terminal)
        Note over P: open resolution task remains — recon keeps querying;<br/>a LATE auth discovered later is AUTO-VOIDED (capture is illegal outside saga CAPTURING).<br/>Customer sees a hold drop off; never a charge.
    end
```

---

## 5. Hold Expiry vs. In-Flight Payment — the Interlock

```mermaid
sequenceDiagram
    autonumber
    participant S as Expiry Sweep (ShedLock, 30 s)
    participant B as Booking Svc
    participant O as Orchestrator
    participant P as Payment Svc
    participant X as Payment Gateway
    participant I as Inventory Svc

    Note over P,X: authorize in flight for booking b1 (saga AUTHORIZING)
    S->>B: find PENDING_PAYMENT where expires_at < now
    B->>O: event ExpireBookingRequested(b1) [outbox]
    Note over O: active saga exists in AUTHORIZING →<br/>CAS expiry_requested = true. DO NOT touch inventory.
    X-->>P: AUTHORIZED (late — arrives after the deadline)
    P-->>O: reply AuthorizationSucceeded
    Note over O: guard: AUTHORIZED but expiry_requested → COMPENSATING.<br/>ConfirmInventory is NEVER issued with expiry_requested set.
    O->>P: cmd VoidAuthorization (key pay-{id}-void)
    P->>X: void
    X-->>P: VOIDED
    P-->>O: reply Voided
    O->>I: cmd ReleaseHold (reason EXPIRY)
    I->>I: tx: reservation RESERVED→EXPIRED; reserved -= q
    I-->>O: reply Released
    O->>B: cmd ExpireBooking
    B->>B: CAS PENDING_PAYMENT→EXPIRED (reason TIMEOUT)
    Note over O: saga COMPENSATED. Charged-without-inventory is impossible:<br/>worst case costs a VOID (customer's hold drops off), never a capture.
```

Second line of defense: even if a stale sweep already released the hold, `ConfirmInventory`'s own conditional transition (`RESERVED→CONFIRMED`) returns zero rows, and the handler classifies the row's actual state (zero-rows classification law, [data-model-and-flow.md](data-model-and-flow.md)): `RELEASED`/`EXPIRED` → the saga compensates; already `CONFIRMED` → success replay. Inventory state, not orchestrator memory, is the final arbiter.

---

## 6. Crash Mid-Authorize — Recovery Without Double Charge

```mermaid
sequenceDiagram
    autonumber
    participant O as Orchestrator
    participant P as Payment Svc (pod A → pod B)
    participant X as Payment Gateway

    O->>P: cmd AuthorizePayment (saga-commands, key sagaId)
    P->>P: tx: txn row {key: pay-{id}-auth, status PENDING} COMMIT   ← record-then-call
    P->>X: authorize
    X-->>X: processes the charge
    Note over P: 💥 pod A dies before persisting the response.<br/>Kafka offset NOT committed → command redelivered.
    P->>P: pod B: txn row for (payment, AUTHORIZE) already EXISTS with key → this is a re-drive
    P->>X: authorize with the SAME key pay-{id}-auth
    X-->>P: idempotent replay: original AUTHORIZED result (no second charge)
    P->>P: tx: AUTHORIZED + outbox reply COMMIT
    P-->>O: reply AuthorizationSucceeded

    Note over O: Orchestrator crash variant: recovery sweep re-drives sagas with no<br/>transition for 5 min by re-issuing the last unanswered command —<br/>participants' state guards + gateway key dedup make every re-drive safe.
```

The invariant that makes every crash recoverable: **the gateway idempotency key reaches disk before the request reaches the wire** ([crash-point matrix](payment-orchestration.md#3-gateway-idempotency-key-lifecycle)).

---

## Latency Summary (targets, per capacity-and-slo.md)

| Flow | P50 | P99 | Notes |
|---|---|---|---|
| Hold (`POST /bookings` → 201) | < 80 ms | < 300 ms | DB-only path |
| Payment enqueue (→ 202) | < 50 ms | < 150 ms | |
| Initiation → CONFIRMED observable | ≤ 3 s | ≤ 30 s | Gateway-bound; includes transient retries |
| Declined-attempt feedback | ≤ 3 s | ≤ 30 s | Same path as above |
| Idempotent replay (duplicate request) | < 10 ms | < 50 ms | Stored response (ADR-009) |
| Expiry (deadline → hold released) | ≤ 60 s | ≤ 4 min | Sweep 30 s + interlock wait ≤ 180 s |
| Crash recovery (saga re-driven) | ≤ 5 min | ≤ 6 min | Recovery sweep cadence |
