# Data Model and Flow

## Overview

This document defines data ownership, the authoritative schemas (keys, constraints, indexes and the queries they serve), the inventory state machine, event schemas, and consistency models. Money is stored exclusively as **integer minor units** ([ADR-012](../docs/architecture-decision-records.md)); all timestamps are `TIMESTAMPTZ`. Sizing and retention live in [capacity-and-slo.md](../docs/capacity-and-slo.md) §6 and are not restated here.

---

## Data Ownership Model

The executable schema is each service's Flyway migrations (`services/*/src/main/resources/db/migration`). They also add `CHECK` constraints for the enumerated values listed in the column comments below, so a new value needs a migration.

Database-per-service; no service reads another's tables — cross-service data moves via Kafka events (through the outbox, [ADR-008](../docs/architecture-decision-records.md)) or REST queries.

| Service | Owns | Others access via |
|---|---|---|
| Booking | `bookings`, `booking_history`, `idempotency_keys`, `outbox`, `processed_events` | REST + events |
| Inventory | `inventory`, `inventory_reservations`, `outbox`, `processed_events` | REST + events |
| Payment | `payments`, `payment_transactions`, `ledger_entries`, `webhook_events`, `idempotency_keys`, `outbox`, `processed_events` | Saga commands + events |
| Orchestration | `saga_instances`, `saga_steps`, `recon_*` (reconciliation read store), `outbox`, `processed_events` | Saga replies + events |
| Notification | `notifications`, `notification_log`, `processed_events` | Events only |

---

## Booking Service Schema

```sql
CREATE TABLE bookings (
    id                  UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id             VARCHAR(100) NOT NULL,
    inventory_item_id   VARCHAR(100) NOT NULL,
    quantity            INTEGER      NOT NULL CHECK (quantity > 0),
    -- PENDING_PAYMENT, CONFIRMED, COMPLETED, CANCELLED, EXPIRED
    status              VARCHAR(30)  NOT NULL,
    status_reason       VARCHAR(50),          -- e.g. TIMEOUT, PAYMENT_ATTEMPTS_EXHAUSTED, USER_CANCELLED
    amount_minor        BIGINT       NOT NULL CHECK (amount_minor > 0),  -- integer cents (ADR-012)
    currency            CHAR(3)      NOT NULL DEFAULT 'USD',
    payment_id          UUID,                 -- set when a payment attempt is initiated
    payment_attempts    SMALLINT     NOT NULL DEFAULT 0,  -- max 3 per hold window
    payment_in_flight   BOOLEAN      NOT NULL DEFAULT false, -- true from initiation-accept until the attempt's outcome is recorded; gates cancel and re-initiation
    expires_at          TIMESTAMPTZ  NOT NULL,            -- hold deadline = payment window (10 min)
    version             BIGINT       NOT NULL DEFAULT 0,  -- CAS guard for state transitions
    created_at          TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at          TIMESTAMPTZ  NOT NULL DEFAULT now()
);

CREATE INDEX idx_bookings_user_created ON bookings (user_id, created_at DESC); -- history listing, cursor pagination
CREATE INDEX idx_bookings_expiry ON bookings (expires_at) WHERE status = 'PENDING_PAYMENT'; -- expiry sweep
CREATE INDEX idx_bookings_item ON bookings (inventory_item_id, status); -- per-item admin queries
```

```sql
CREATE TABLE booking_history (                    -- append-only, written in the same transaction as the change
    id              BIGSERIAL   PRIMARY KEY,
    booking_id      UUID        NOT NULL REFERENCES bookings (id),
    from_status     VARCHAR(30),                  -- NULL for the row written at creation
    to_status       VARCHAR(30) NOT NULL,
    reason          VARCHAR(50),
    booking_version BIGINT      NOT NULL,         -- bookings.version after the change
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (booking_id, booking_version)
);
```

Booking state machine (all transitions are CAS on `status` + `version`):

`PENDING_PAYMENT → CONFIRMED → COMPLETED`; `PENDING_PAYMENT → CANCELLED` (user cancels before paying — releases hold; gated by `payment_in_flight = false`, see the write-path guards below); `PENDING_PAYMENT → EXPIRED` (window elapsed, or 3rd failed payment attempt — reason recorded). `CONFIRMED → CANCELLED` exists only as a manual/admin operation (customer refunds are out of scope; see problem-statement.md).

### Idempotency keys (per owning service — Booking and Payment each have one; ADR-009)

```sql
CREATE TABLE idempotency_keys (
    user_id          VARCHAR(100) NOT NULL,
    idempotency_key  VARCHAR(100) NOT NULL,
    request_hash     CHAR(64)     NOT NULL,        -- SHA-256 of canonical request body
    state            VARCHAR(15)  NOT NULL,        -- IN_PROGRESS, COMPLETED
    resource_id      UUID         NOT NULL,        -- pre-assigned id (bookingId/paymentId) — assigned at gate time
    lease_expires_at TIMESTAMPTZ  NOT NULL,        -- now() + 60 s; stale IN_PROGRESS is taken over by a retry
    response_status  SMALLINT,
    response_body    JSONB,
    created_at       TIMESTAMPTZ  NOT NULL DEFAULT now(),
    PRIMARY KEY (user_id, idempotency_key)          -- per-user scope (resolves the old global-vs-per-user conflict)
);
-- Takeover: a retry that finds IN_PROGRESS past lease_expires_at re-executes with the SAME resource_id;
-- uniqueness on that id (booking PK, reservations.booking_id) makes the takeover exactly-once (ADR-009).
-- Purge job: rows older than 7 days. Redis caches COMPLETED responses only.
```

`INSERT … ON CONFLICT DO NOTHING` is the atomic gate; semantics (`409` on `IN_PROGRESS`, replay on `COMPLETED`, `422` on hash mismatch) are contract-level: [api-contract.md](../docs/api-contract.md).

### Outbox and consumer dedup (present in every producing/consuming service)

```sql
CREATE TABLE outbox (
    id             BIGSERIAL    PRIMARY KEY,          -- publish in id order per aggregate
    event_id       UUID         NOT NULL UNIQUE,
    aggregate_type VARCHAR(50)  NOT NULL,             -- booking | payment | inventory | saga
    aggregate_id   VARCHAR(100) NOT NULL,             -- partition key source: a UUID, or an inventory item id
    event_type     VARCHAR(100) NOT NULL,
    topic          VARCHAR(100) NOT NULL,
    payload        JSONB        NOT NULL,
    created_at     TIMESTAMPTZ  NOT NULL DEFAULT now(),
    published_at   TIMESTAMPTZ
);
CREATE INDEX idx_outbox_unpublished ON outbox (id) WHERE published_at IS NULL;
-- Relay: ShedLock singleton loop per service. Each cycle: short claim transaction (mark batch, id order)
-- → publish with acks=all OUTSIDE any DB transaction (the no-external-calls-in-tx rule holds here too)
-- → short mark-published transaction. The singleton keeps per-aggregate order in normal operation;
-- a lease takeover racing a stalled-but-ALIVE old holder can transiently reorder — which is exactly why
-- no consumer may depend on delivery order for correctness (CAS guards are the invariant; ADR-008).
-- ~2,500 msg/s capacity per service; purge published rows after 7 days.

CREATE TABLE processed_events (
    event_id     UUID         NOT NULL,
    consumer     VARCHAR(100) NOT NULL,
    processed_at TIMESTAMPTZ  NOT NULL DEFAULT now(),
    PRIMARY KEY (event_id, consumer)
);
-- Inserted inside the consumer's local transaction; conflict = duplicate delivery = skip. Purged after 7 days.
```

---

## Inventory Service Schema

```sql
CREATE TABLE inventory (
    item_id         VARCHAR(100) PRIMARY KEY,
    name            VARCHAR(255) NOT NULL,
    total_capacity  INTEGER      NOT NULL CHECK (total_capacity >= 0),
    reserved        INTEGER      NOT NULL DEFAULT 0 CHECK (reserved >= 0),
    sold            INTEGER      NOT NULL DEFAULT 0 CHECK (sold >= 0),
    price_minor     BIGINT       NOT NULL CHECK (price_minor >= 0),
    currency        CHAR(3)      NOT NULL DEFAULT 'USD',
    event_date      TIMESTAMPTZ  NOT NULL,
    version         BIGINT       NOT NULL DEFAULT 0,   -- optimistic lock for ADMIN edits only (ADR-004)
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT chk_no_oversell CHECK (reserved + sold <= total_capacity)   -- the invariant, in the database
);
```

`available` is **derived**: `total_capacity − reserved − sold`. There is no separately-maintained available column to drift (this replaces the earlier model in which reserve and confirm both decremented `available` and `reserved_quantity` was never written).

### Inventory state transitions (the authoritative table — ADR-004)

Each transition is **one atomic conditional statement** — the decision to mutate is never made from a pre-read. **Zero-rows classification law (applies to every conditional transition in the system, including booking and payment CAS guards)**: when a conditional update matches zero rows, the handler reads the row's *actual* state **in the same transaction** and classifies the outcome — **already in the target state ⇒ idempotent success replay** (reply success); any other state ⇒ the specific failure (reply that). This is what makes saga re-drives safe at and after the pivot: a re-issued `ConfirmInventory` that finds the reservation already `CONFIRMED` replies success, never "hold gone" — without the classification, a sweep re-drive after a dead-lettered reply would misread its own success as a failure and wrongly compensate a paid booking.

| Transition | Trigger | Statement effect | Precondition (in `WHERE`) |
|---|---|---|---|
| **Reserve** | `POST /bookings` | `reserved += q` | `reserved + sold + q <= total_capacity` |
| **Confirm** (pivot) | Saga `ConfirmInventory` | `reserved -= q, sold += q` + reservation `RESERVED→CONFIRMED` | reservation row is `RESERVED` |
| **Release** | Compensation / user cancel | `reserved -= q` + reservation `→RELEASED` | reservation row is `RESERVED` |
| **Expire** | Expiry interlock ([payment-orchestration.md §5](payment-orchestration.md)) | `reserved -= q` + reservation `→EXPIRED` | reservation row is `RESERVED` |
| Admin capacity edit | Admin API | `total_capacity = :new` via `@Version` | optimistic lock; must keep `chk_no_oversell` |

The counter update and the reservation-row state flip happen in one local transaction, so a replayed command (at-least-once delivery) finds the reservation already transitioned and no-ops — idempotency by state guard, not by memory.

Release and Expire travel as **one saga command, `ReleaseHold(reason)`** — `COMPENSATION`/`USER_CANCELLED` end the reservation `RELEASED`, `EXPIRY` ends it `EXPIRED` — so the drift audit can distinguish abandonment from compensation by reservation status.

```sql
CREATE TABLE inventory_reservations (
    id          UUID         PRIMARY KEY DEFAULT gen_random_uuid(),
    item_id     VARCHAR(100) NOT NULL REFERENCES inventory (item_id),
    booking_id  UUID         NOT NULL UNIQUE,      -- one hold per booking; makes Reserve idempotent
    quantity    INTEGER      NOT NULL CHECK (quantity > 0),
    status      VARCHAR(20)  NOT NULL,             -- RESERVED, CONFIRMED, RELEASED, EXPIRED
    expires_at  TIMESTAMPTZ  NOT NULL,
    created_at  TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at  TIMESTAMPTZ  NOT NULL DEFAULT now()
);
CREATE INDEX idx_reservations_sweep ON inventory_reservations (expires_at) WHERE status = 'RESERVED'; -- leak sweep
CREATE INDEX idx_reservations_item ON inventory_reservations (item_id, status);
```

---

## Payment Service Schema

```sql
CREATE TABLE payments (
    id               UUID        PRIMARY KEY DEFAULT gen_random_uuid(),  -- per ATTEMPT (drives gateway keys)
    booking_id       UUID        NOT NULL,
    user_id          VARCHAR(100) NOT NULL,
    amount_minor     BIGINT      NOT NULL CHECK (amount_minor > 0),
    currency         CHAR(3)     NOT NULL DEFAULT 'USD',
    -- CREATED, AUTHORIZING, AUTHORIZED, AUTH_UNKNOWN, DECLINED, FAILED,
    -- CAPTURING, CAPTURED, VOIDED, REFUNDED
    status           VARCHAR(20) NOT NULL,
    gateway_ref      VARCHAR(255),         -- gateway's transaction/intent id
    version          BIGINT      NOT NULL DEFAULT 0,   -- CAS guard (webhook races, ADR/payment-orchestration §7)
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_payments_booking ON payments (booking_id, created_at DESC);
CREATE UNIQUE INDEX uq_payments_active ON payments (booking_id)
    WHERE status NOT IN ('DECLINED', 'FAILED', 'VOIDED', 'REFUNDED', 'CAPTURED'); -- one live attempt per booking

CREATE TABLE payment_transactions (
    id               UUID        PRIMARY KEY DEFAULT gen_random_uuid(),
    payment_id       UUID        NOT NULL REFERENCES payments (id),
    type             VARCHAR(20) NOT NULL,  -- AUTHORIZE, CAPTURE, VOID, REFUND
    status           VARCHAR(20) NOT NULL,  -- PENDING, SUCCESS, FAILED
    amount_minor     BIGINT      NOT NULL,
    currency         CHAR(3)     NOT NULL,
    gateway_idem_key VARCHAR(100) NOT NULL, -- persisted BEFORE the gateway call (record-then-call)
    request_payload  JSONB,                 -- field-whitelisted; never raw PAN/CVV (PCI)
    response_payload JSONB,                 -- field-whitelisted before persist
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    completed_at     TIMESTAMPTZ,
    UNIQUE (payment_id, type)               -- one auth / one capture / one void / one refund per attempt
);
CREATE UNIQUE INDEX uq_txn_idem_key ON payment_transactions (gateway_idem_key);

CREATE TABLE webhook_events (
    gateway_event_id VARCHAR(255) PRIMARY KEY,   -- delivery dedup
    event_type       VARCHAR(100) NOT NULL,
    payload          JSONB        NOT NULL,      -- sanitized
    received_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),
    processed_at     TIMESTAMPTZ
);

CREATE TABLE ledger_entries (                    -- append-only double-entry (ADR-013); no UPDATE/DELETE granted
    id           BIGSERIAL   PRIMARY KEY,
    txn_group    UUID        NOT NULL,           -- balanced group: SUM(debit) = SUM(credit)
    account      VARCHAR(50) NOT NULL,           -- gateway_clearing, platform_revenue, refunds_payable
    direction    CHAR(1)     NOT NULL CHECK (direction IN ('D', 'C')),
    amount_minor BIGINT      NOT NULL CHECK (amount_minor > 0),
    currency     CHAR(3)     NOT NULL,
    payment_id   UUID        NOT NULL,
    booking_id   UUID        NOT NULL,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_ledger_group ON ledger_entries (txn_group);
CREATE INDEX idx_ledger_payment ON ledger_entries (payment_id);
```

---

## Orchestration Service Schema

```sql
CREATE TABLE saga_instances (
    id               UUID        PRIMARY KEY DEFAULT gen_random_uuid(),
    saga_type        VARCHAR(50) NOT NULL DEFAULT 'booking_payment',
    booking_id       UUID        NOT NULL,
    payment_id       UUID        NOT NULL,
    -- STARTED, AUTHORIZING, CONFIRMING_INVENTORY, CONFIRMING_BOOKING, CAPTURING,
    -- COMPLETED, AUTH_FAILED, COMPENSATING, COMPENSATED, MANUAL_REVIEW
    status           VARCHAR(30) NOT NULL,
    expiry_requested BOOLEAN     NOT NULL DEFAULT false,  -- expiry interlock flag
    payload          JSONB       NOT NULL,
    version          BIGINT      NOT NULL DEFAULT 0,      -- CAS guard: duplicate/stale replies no-op
    next_action_at   TIMESTAMPTZ NOT NULL DEFAULT now(),  -- when the saga next expects progress; capture backoff sets this to the scheduled retry
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    completed_at     TIMESTAMPTZ
);
CREATE UNIQUE INDEX uq_saga_active_booking ON saga_instances (booking_id)
    WHERE status NOT IN ('COMPLETED', 'COMPENSATED', 'AUTH_FAILED'); -- max one active saga per booking (MANUAL_REVIEW stays active: it must block new attempts)
CREATE INDEX idx_saga_stuck ON saga_instances (next_action_at)
    WHERE status NOT IN ('COMPLETED', 'COMPENSATED', 'AUTH_FAILED', 'MANUAL_REVIEW');
    -- recovery sweep: overdue = next_action_at + 5 min. Scheduled capture backoff advances
    -- next_action_at, so backoff states are never hammered by the sweep; MANUAL_REVIEW is
    -- excluded here — it alerts via its own queue-depth ticket, not the stuck-saga pager.

CREATE TABLE saga_steps (
    id            UUID        PRIMARY KEY DEFAULT gen_random_uuid(),
    saga_id       UUID        NOT NULL REFERENCES saga_instances (id),
    step_name     VARCHAR(50) NOT NULL,   -- authorize_payment, confirm_inventory, ...
    status        VARCHAR(20) NOT NULL,   -- ISSUED, COMPLETED, FAILED, COMPENSATED
    command_id    UUID        NOT NULL,   -- outbox event_id of the issued command
    reply_payload JSONB,
    retry_count   INTEGER     NOT NULL DEFAULT 0,
    issued_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    completed_at  TIMESTAMPTZ,
    UNIQUE (saga_id, step_name, retry_count)
);
```

---

## Notification Service Schema

```sql
CREATE TABLE notifications (                     -- one row per message to deliver
    id         UUID         PRIMARY KEY DEFAULT gen_random_uuid(),
    event_id   UUID         NOT NULL,            -- source event
    user_id    VARCHAR(100) NOT NULL,
    booking_id UUID         NOT NULL,
    type       VARCHAR(30)  NOT NULL,            -- BOOKING_CONFIRMED, BOOKING_CANCELLED, PAYMENT_FAILED
    channel    VARCHAR(10)  NOT NULL,            -- EMAIL, SMS
    recipient  VARCHAR(320) NOT NULL,            -- email address or phone number
    payload    JSONB        NOT NULL,            -- template variables
    status     VARCHAR(20)  NOT NULL DEFAULT 'PENDING',  -- PENDING, SENT, FAILED
    version    BIGINT       NOT NULL DEFAULT 0,
    created_at TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ  NOT NULL DEFAULT now(),
    sent_at    TIMESTAMPTZ,
    UNIQUE (event_id, channel)                   -- one message per event and channel
);
CREATE INDEX idx_notifications_user_created ON notifications (user_id, created_at DESC);
CREATE INDEX idx_notifications_booking ON notifications (booking_id);
CREATE INDEX idx_notifications_pending ON notifications (created_at) WHERE status = 'PENDING';

CREATE TABLE notification_log (                  -- one row per delivery attempt
    id                  BIGSERIAL    PRIMARY KEY,
    notification_id     UUID         NOT NULL REFERENCES notifications (id),
    attempt             SMALLINT     NOT NULL CHECK (attempt > 0),
    outcome             VARCHAR(20)  NOT NULL,   -- SUCCESS, FAILED
    provider            VARCHAR(50)  NOT NULL,
    provider_message_id VARCHAR(255),
    error_message       VARCHAR(1000),
    created_at          TIMESTAMPTZ  NOT NULL DEFAULT now(),
    UNIQUE (notification_id, attempt)
);
```

---

## Kafka Topics and Event Schemas

| Topic | Key | Producers → Consumers | Purpose |
|---|---|---|---|
| `booking-events` | `bookingId` | Booking → Notification, Recon, (future: Analytics/Audit) | Lifecycle facts |
| `payment-events` | `bookingId` | Payment → Recon, Notification | Lifecycle facts |
| `inventory-events` | `itemId` | Inventory → Recon | Lifecycle facts |
| `saga-commands.<service>` | `sagaId` | Orchestrator → participant | Saga steps ([ADR-005](../docs/architecture-decision-records.md)) |
| `saga-replies` | `sagaId` | Participants → Orchestrator | Step outcomes |
| `notification-requests` | `userId` | Booking/Payment via events | Delivery queue |
| `<topic>.DLT` | — | framework | Dead letters (failure-scenarios.md §3.3) |

12 partitions each, RF 3, `min.insync.replicas=2`, 7-day retention. **Ordering guarantee is per partition key only**; consumers must never assume cross-topic ordering — correctness comes from CAS state guards, not delivery order.

Event schema example (Avro, Schema Registry compatibility mode **BACKWARD**; money as integer minor units — ADR-012):

```json
{
  "namespace": "com.booking.events",
  "type": "record",
  "name": "BookingConfirmed",
  "fields": [
    {"name": "eventId",     "type": {"type": "string", "logicalType": "uuid"}},
    {"name": "bookingId",   "type": {"type": "string", "logicalType": "uuid"}},
    {"name": "userId",      "type": "string"},
    {"name": "itemId",      "type": "string"},
    {"name": "quantity",    "type": "int"},
    {"name": "amountMinor", "type": "long"},
    {"name": "currency",    "type": "string"},
    {"name": "occurredAt",  "type": {"type": "long", "logicalType": "timestamp-millis"}}
  ]
}
```

---

## Write Path (Create Booking → Confirmed)

```mermaid
flowchart TD
    C[Client] -->|"1. POST /bookings (Idempotency-Key)"| G[Spring Cloud Gateway]
    G -->|2. JWT, rate limit, admission control| B[Booking Service]
    B -->|"3. idempotency gate: INSERT ... ON CONFLICT"| BD[(booking_db)]
    B -->|"4. REST: reserve (conditional UPDATE)"| I[Inventory Service]
    I --> ID[(inventory_db)]
    B -->|"5. tx: booking PENDING_PAYMENT + outbox BookingCreated"| BD
    B -->|"6. 201 + expires_at"| C
    C -->|"7. POST /bookings/id/payment"| B
    B -->|"8. tx: attempt record + outbox StartPaymentSaga → 202"| BD
    BD -.->|outbox relay| K[[Kafka saga-commands / events]]
    K --> O[Orchestration Service]
    O <-->|commands / replies via outbox| K
    K --> P[Payment Service] --> GW[Payment Gateway]
    K --> I
    K --> N[Notification Service]
    C -->|"9. GET /bookings/id (poll, Retry-After)"| B
```

Transaction boundaries, stated (the `@Transactional`-with-RPC pitfall, addressed): step 4 is a synchronous REST call made **outside** any booking-DB transaction (2 s timeout); steps 3, 5, 8 are separate local ACID transactions, each committing its outbox rows atomically with state.

Two guards close the residual races on this path:

- **Crash mid-hold (between 4 and 5)**: the client's retry finds the idempotency row `IN_PROGRESS` past its 60 s lease and **takes over with the same pre-assigned `bookingId`** — the reserve replays as a no-op (`UNIQUE(booking_id)` on reservations) and the booking insert completes; exactly one booking exists. If no retry ever comes, the reservation sweep heals the orphaned hold at `expires_at` (bounded 10 min, costs an unsold unit temporarily, never an oversell).
- **Payment-initiation acceptance is a CAS on the booking row** (step 8): `UPDATE bookings SET payment_attempts = payment_attempts + 1, payment_id = :new, payment_in_flight = true WHERE id = :id AND status = 'PENDING_PAYMENT' AND expires_at > now() AND payment_attempts < 3 AND payment_in_flight = false AND payment_id IS DISTINCT FROM :new`, in the **same transaction** as the attempt record and the `StartPaymentSaga` outbox row. Zero rows ⇒ classify (law above): `payment_id = :new` already ⇒ this acceptance already committed (a lease-takeover or slow-original replay) — return the stored `202`, no second outbox row; `payment_in_flight` ⇒ `409 PAYMENT_IN_PROGRESS` (a live attempt exists — also blocks burning attempts with fresh keys while one resolves); otherwise `409 INVALID_STATE`. Because `ConfirmBooking`, outcome recording, cancel, and expiry all CAS the same row, no interleaving of initiation with a concurrent confirm, cancel, or expiry can produce a second live charge — the row lock serializes them, and the `IS DISTINCT FROM` clause is the fencing that makes lease takeover exactly-once for this endpoint too.
- **User cancel is gated by the same flag**: `UPDATE bookings SET status = 'CANCELLED' WHERE id = :id AND status = 'PENDING_PAYMENT' AND payment_in_flight = false` — a cancel can never land between the saga's pivot and `ConfirmBooking` (that whole window has `payment_in_flight = true`), which is what keeps post-pivot sagas un-strandable. In-flight ⇒ `409 PAYMENT_IN_PROGRESS`: wait for the outcome, then cancel. The flag clears when the attempt's outcome is recorded (`RecordPaymentOutcome`) or the booking reaches a terminal state.

## Read Paths

Defined once in [capacity-and-slo.md §5](../docs/capacity-and-slo.md): cache-advisory inventory reads (reserve decisions are always the database's), Redis status projection for polling, **read-your-writes = a user's own bookings read from the primary** (routing rule — the sole RYW mechanism), replicas for history/admin.

---

## Consistency Models

| Scope | Model | Mechanism |
|---|---|---|
| Within any service | Strong (ACID) | Single Postgres transaction |
| Booking ↔ Inventory ↔ Payment | Saga-bounded eventual (target ≤ 5 s after payment outcome) | Orchestrated saga, outbox, CAS guards |
| User reading own writes | Read-your-writes | Primary routing (above) |
| Cross-topic event observation | No ordering guarantee | Consumers converge via state guards + gateway status re-query |
| Notification, analytics | Eventual (seconds) | At-least-once + `processed_events` dedup |

"Exactly-once" in these documents always means **effectively-once**: at-least-once delivery with idempotent, deduplicated application — stated here once so no other document overclaims.

## Reconciliation

Designed in [payment-orchestration.md §8](payment-orchestration.md): event-fed reconciliation store (no cross-database SQL — the former `bookings ⋈ payments` query was physically impossible under database-per-service and has been removed), hourly orphan sweeps, daily provider settlement three-way match, append-only ledger.
