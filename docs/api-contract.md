# API Contract

## Conventions

- Base path `/api/v1`. **Versioning policy**: URI-versioned; a breaking change mints `/api/v2` and runs alongside `/v1` for a deprecation window (≥ 6 months) announced via `Deprecation` + `Sunset` headers. Additive changes (new optional fields) do not bump the version; clients must ignore unknown fields.
- JSON request/response, UTF-8. Money is always `{"amountMinor": <long>, "currency": "USD"}` — integer minor units ([ADR-012](architecture-decision-records.md)); no decimals on the wire.
- AuthN: `Authorization: Bearer <JWT>` (OAuth2/OIDC access token, 15 minutes), validated at the gateway and again by each service; `userId` derives from the token's `sub`, never from the body — except that a `PARTNER` names the user it books for. Tokens come from [`/api/v1/auth`](#authentication-apiv1auth).
- AuthZ: roles from the token's `roles` claim, checked per endpoint (`@PreAuthorize`). A role that does not allow the call ⇒ `403 FORBIDDEN`; a booking the caller may not see ⇒ `404 NOT_FOUND` (its existence is not disclosed).

  | Role | Bookings | Also |
  |---|---|---|
  | `USER` | creates, sees, cancels and pays its own | |
  | `PARTNER` | creates for a `userId` it names; sees and cancels those it made | its own rate limit |
  | `SUPPORT` | sees any (lists name a `userId`); refunds paid ones | |
  | `ADMIN` | everything `SUPPORT` may, and cancels any unpaid one | inventory capacity, sagas |
- All mutating endpoints except the webhook and `/api/v1/auth` **require** `Idempotency-Key` (128-bit CSPRNG value); the gateway rejects its absence with `400 IDEMPOTENCY_KEY_REQUIRED`.
- Correlation: clients may send `X-Request-Id` (up to 64 of `A-Z a-z 0-9 . _ -`; anything else is replaced); it is propagated into traces and echoed back.

## Error Model (RFC 7807)

All non-2xx responses are `application/problem+json`:

```json
{
  "type": "https://api.example.com/errors/sold-out",
  "title": "Insufficient inventory",
  "status": 409,
  "code": "SOLD_OUT",
  "detail": "Requested 2 units of item hotel-std-501; 0 available.",
  "instance": "/api/v1/bookings",
  "requestId": "r-7f3a…",
  "retryable": false
}
```

`code` is the machine-stable contract (the `title`/`detail` text is not). Core codes:

| Code | Status | Retryable | Meaning / client action |
|---|---|---|---|
| `VALIDATION_FAILED` | 400 | no | Fix the request |
| `IDEMPOTENCY_KEY_REQUIRED` | 400 | no | Add the header |
| `UNAUTHENTICATED` / `FORBIDDEN` | 401 / 403 | no | Re-auth / insufficient role |
| `NOT_FOUND` | 404 | no | Unknown resource (or not yours) |
| `SOLD_OUT` | 409 | no | Item exhausted; stop retrying this item |
| `INVALID_STATE` | 409 | no | e.g., paying an `EXPIRED` booking; re-fetch the booking |
| `REQUEST_IN_PROGRESS` | 409 | **yes, after `Retry-After`** | Same `Idempotency-Key` still executing (see below) |
| `PAYMENT_IN_PROGRESS` | 409 | no (poll status instead) | A payment attempt for this booking is live (`payment_in_flight`); wait for its outcome, then retry or cancel |
| `HOLD_LIMIT_EXCEEDED` | 409 | no | Per-user hold cap (3 active / 1 per item) reached |
| `PRECONDITION_FAILED` | 412 | no | `If-Match` names another version of the booking; re-fetch it |
| `IDEMPOTENCY_KEY_MISMATCH` | 422 | no | Key reused with a different body — client bug |
| `PAYMENT_DECLINED` | 422 | no (retry with new key/card) | Surfaced via booking status, see below |
| `RATE_LIMITED` | 429 | yes, after `Retry-After` | Includes `RateLimit-Remaining`, `RateLimit-Reset` |
| `INTERNAL_ERROR` | 500 | yes | Unexpected failure; retry per the guidance below |
| `SERVICE_UNAVAILABLE` | 503 | yes, after `Retry-After` | Degradation ladder ([failure-scenarios.md §7](failure-scenarios.md)) |

## Idempotency Semantics ([ADR-009](architecture-decision-records.md))

- Scope: per user, per service. Validity: 7 days (afterwards the key is forgotten and the request would execute anew — clients must not reuse keys across logical operations, ever).
- First request: executes; response stored verbatim.
- Duplicate while original executes: `409 REQUEST_IN_PROGRESS` + `Retry-After: 2` — the client keeps the *same* key and retries; it will receive the stored response.
- **Crashed original**: if the in-progress request died, its 60 s lease expires and the next retry with the same key **takes over and completes the operation** (same pre-assigned resource id — still exactly one booking/payment; [ADR-009](architecture-decision-records.md)). Clients therefore just keep retrying per the guidance below; they never get stuck on a dead request.
- Duplicate after completion: identical stored response (status + body; same JSON, field order may differ), flagged `Idempotent-Replay: true`.
- Stored outcomes are successes and failures a repeat cannot change (`VALIDATION_FAILED`, `NOT_FOUND`, `SOLD_OUT`, `INVALID_STATE`, `HOLD_LIMIT_EXCEEDED`). After any other failure the same key runs the request again.
- Same key, different request hash: `422 IDEMPOTENCY_KEY_MISMATCH`.
- **Redis layer in front** (`@Idempotent`, booking and payment endpoints): a finished successful response is also kept in Redis for 24 hours, so a repeat is answered without touching Postgres, with the same `Idempotent-Replay: true`. Redis is only a fast path: for a repeat it cannot judge (still running, a different request under the key, no key, `202 Accepted`, Redis down) the request goes on to the Postgres record above, which stays the source of truth. Only the first 24 hours are served from Redis; the 7 days are Postgres'.

## Endpoints

### Authentication (`/api/v1/auth`)

The gateway signs clients in at the identity provider (Keycloak, realm `booking`; `infrastructure/keycloak`), so clients need to know only the gateway. No token and no `Idempotency-Key`; a rate limit of its own per IP (20/min) against guessing. Responses are `Cache-Control: no-store` and carry only `access_token`, `token_type`, `expires_in` (900), `refresh_token`, `refresh_expires_in` and `scope`.

- `POST /api/v1/auth/token` with one of: `{ "code", "codeVerifier", "redirectUri" }` (authorization code with PKCE S256, for apps: the user signs in at the provider's page), `{ "clientId", "clientSecret" }` (a partner's client credentials) or `{ "username", "password" }` (development only, `gateway.auth.password-grant-enabled`). `401 UNAUTHENTICATED` if the provider refuses, `503` if it cannot be reached, `404` if sign-in is not configured.
- `POST /api/v1/auth/refresh` with `{ "refreshToken" }`: a new access token **and a new refresh token**; the old refresh token stops working (rotation: a stolen one that is replayed fails, and so does the session's next legitimate refresh, which exposes the theft). Refresh tokens expire after 30 minutes unused, sessions after 10 hours.
- `POST /api/v1/auth/logout` with `{ "refreshToken" }`: `204`; the refresh token is revoked (RFC 7009). Access tokens stay valid until they expire, at most 15 minutes.

### `POST /api/v1/bookings` — create hold

Request: `{ "itemId": "...", "quantity": 2 }`; a `PARTNER` adds `"userId": "…"`, the user it books for (the booking is that user's: it counts against their hold limits and they see it; the partner is recorded as `bookedBy`). `userId` from anyone else ⇒ `403 FORBIDDEN`; a partner without it ⇒ `400`. Roles `USER`, `PARTNER`. Success `201`:

```json
{
  "bookingId": "b-…", "userId": "u-…", "status": "PENDING_PAYMENT",
  "itemId": "…", "quantity": 2,
  "amount": {"amountMinor": 25800, "currency": "USD"},
  "expiresAt": "2026-08-03T12:10:00Z",
  "paymentAttemptsRemaining": 3,
  "links": { "payment": "/api/v1/bookings/b-…/payment", "self": "/api/v1/bookings/b-…" }
}
```

**Queued (`202`).** If Inventory cannot be reached (circuit open, pool full, timeout) the booking is still accepted: the response is `202` with `status: QUEUED`, no `amount` and no `expiresAt`, plus `Location`. A queued booking counts against the hold limits. The service retries the hold in the background (`booking.queue.interval`, 15 s); on success the booking becomes `PENDING_PAYMENT` with its price and deadline, and the client sees it by polling `GET`. If the item sold out meanwhile, or `booking.queue.max-wait` (15 min) passes, it becomes `EXPIRED` with `statusReason` `SOLD_OUT` or `QUEUE_TIMEOUT`. It may be cancelled while queued. A repeat with the same `Idempotency-Key` replays the `202`.

Errors: `SOLD_OUT` 409, `HOLD_LIMIT_EXCEEDED` 409, `VALIDATION_FAILED` 400, `RATE_LIMITED` 429 (flash-sale admission also returns 429 with jittered `Retry-After` 1–3 s). SLO: P99 < 300 ms.

### `POST /api/v1/bookings/{id}/payment` — initiate payment attempt

Request: `{ "paymentToken": "tok_…" }` (one-time gateway token; client-side tokenization — no card data). Success `202`:

```json
{ "bookingId": "b-…", "paymentStatus": "PROCESSING",
  "links": { "status": "/api/v1/bookings/b-…" }, "pollAfterSeconds": 2 }
```

Errors: `INVALID_STATE` 409 (expired/cancelled/already confirmed/attempts exhausted), `PAYMENT_IN_PROGRESS` 409 (an attempt is already live — a second submission with a *fresh* key while attempt #1 resolves is rejected here, so double-submits can never burn phantom attempts or trigger early expiry), `VALIDATION_FAILED` 400, `REQUEST_IN_PROGRESS` 409. Acceptance is atomic: a CAS on the booking row (`status = PENDING_PAYMENT`, not expired, attempts < 3, **no attempt in flight**) in the same transaction that enqueues the saga — a concurrent confirm, cancel, or expiry always yields a clean `409`, never a second live charge ([data-model-and-flow.md](../architecture/data-model-and-flow.md#write-path-create-booking--confirmed)). A new attempt after a decline requires a **new** `Idempotency-Key` (it is a new logical operation). SLO: P99 < 150 ms.

### `GET /api/v1/bookings/{id}` — status (the polling target)

`200` with the booking (also `userId`, and `bookedBy` when a partner made it), current `paymentStatus` (`NONE | PROCESSING | DECLINED | CONFIRMED | REFUNDED`), `paymentAttemptsRemaining`, `expiresAt`, and `ETag` (the booking `version`). Responses during `PROCESSING` include `Retry-After` (2 s normally; may rise to 5 s under load — clients must honor it). Declines surface here as data (`paymentStatus: DECLINED`, `declineReason`), not as HTTP errors — the `202` was already accepted. Reads are served from the status projection / primary per [capacity-and-slo.md §5](capacity-and-slo.md).

`?include=item` adds `item: {available, stale}`, the live availability of the booked item from Inventory. If Inventory cannot answer, the booking is returned with `206 Partial Content`, no `item`, and `missing: ["item"]`; everything else in the body is complete. A `QUEUED` booking carries `Retry-After`.

### `GET /api/v1/bookings?cursor=…&limit=50` — history (cursor pagination)

Cursor-based (opaque cursor = encoded `(created_at, id)`; stable under inserts, backed by `idx_bookings_user_created`). Response: `{ "items": […], "nextCursor": "…" }`; `limit` ≤ 100. Offset pagination is deliberately not offered.

Whose bookings: a `USER`'s own; a `PARTNER`'s, the ones it made (`idx_bookings_created_by`); `SUPPORT` and `ADMIN` name the user with `?userId=` (`400` without it). `?userId=` naming someone else, from a user ⇒ `403`.

### `POST /api/v1/bookings/{id}/refund` — refund a paid booking (`SUPPORT`, `ADMIN`)

Gives back the captured payment of a `CONFIRMED` or `COMPLETED` booking through the Payment Service (gateway key `booking-refund-{id}`, so the money goes back once however often it is asked), then ends the booking: `CANCELLED` with `statusReason` `REFUNDED` and `paymentStatus` `REFUNDED`. `200` with the booking; `202` with `Retry-After: 5` while the payment gateway has not confirmed the refund (repeat the call); `200` again for a booking already refunded. `409 INVALID_STATE` if the booking was not paid for, `503` if the Payment Service cannot be reached. The refunded units stay sold; offering them again is an inventory decision. Each refund is logged with the staff member's subject.

### `POST /api/v1/bookings/{id}/cancel` — cancel a pending booking

Valid only in `PENDING_PAYMENT` **with no payment attempt in flight** (releases the hold; `200` with the cancelled booking). A live attempt ⇒ `409 PAYMENT_IN_PROGRESS` — wait for the outcome, then cancel; this gate is what makes it impossible for a cancel to land inside the saga's pivot-to-confirm window ([data-model-and-flow.md](../architecture/data-model-and-flow.md#write-path-create-booking--confirmed)). Other concurrency: the server CAS-guards on state — if payment already confirmed the booking, returns `409 INVALID_STATE` with the current representation; clients wanting stricter control may send `If-Match: <ETag>` and receive `412` on version mismatch. Cancelling a `CONFIRMED` booking: `409`; support refunds it instead ([refund](#post-apiv1bookingsidrefund--refund-a-paid-booking-support-admin)). Roles: the user, the partner that made it, or `ADMIN`; `SUPPORT` cannot cancel (`403`).

### `GET /api/v1/inventory/{itemId}` — availability (advisory)

`200 { "itemId": …, "available": 412, "price": {…}, "eventDate": … }`. Served from a two-level cache (Caffeine 1 min in each instance, Redis 5 min shared). Every reserve, confirm, release and capacity change writes the new state through, and tells the other instances to drop their memory copy, so a change shows at once; the TTLs only bound how long a change made outside the service can stay unseen. The top 1000 items (most reservations) are loaded at start. If the database is down the last known state is served (up to 1 hour old) with `X-Cache: stale` and `Warning: 110 - "Response is Stale"`; an item never read before gets `5xx`. Documented contract: **advisory only** — availability shown ≠ availability guaranteed; the hold is the only guarantee. SLO: P99 < 50 ms.

### `POST /api/v1/payment-webhooks` — gateway webhooks (not a user API)

The address given to the payment provider. The gateway forwards it to the Payment Service's `POST /api/v1/payments/webhooks/gateway` (below). HMAC-authenticated ([payment-orchestration.md §7](../architecture/payment-orchestration.md), [pci-dss.md](pci-dss.md#2-webhooks-from-the-provider)); JWT-exempt; separate rate-limit class (`429` beyond it); `200` when the signature holds, `401` when it is missing, wrong or more than 5 minutes old.

### Internal: inventory holds

`reserve` and `release` are called by the Booking Service with a 2 s timeout. `confirm` has no caller yet: the saga will confirm through the `ConfirmInventory` command ([ADR-005](architecture-decision-records.md)), with the same semantics. All are idempotent per `bookingId`. **They are not a user API**: the gateway does not route them (`404`), and the Inventory Service accepts them without a token, so only other services may be able to reach it (SA1: mTLS in the mesh).

- `POST /api/v1/inventory/{itemId}/reserve` with `{ "bookingId": "…", "quantity": 2 }` · `200 { "unitPrice": {"amountMinor": 12900, "currency": "USD"}, "expiresAt": "…" }` (`unitPrice.amountMinor` > 0) · `409 SOLD_OUT` · `404` unknown item. Repeating it returns the existing hold; `409 INVALID_STATE` if that hold was released or has another item or quantity.
- `POST /api/v1/inventory/{itemId}/confirm` with `{ "bookingId": "…" }` · `204`, also when already confirmed · `409 INVALID_STATE` if the hold was released or expired · `404` if there is no hold.
- `POST /api/v1/inventory/{itemId}/release` with `{ "bookingId": "…", "reason": "USER_CANCELLED|COMPENSATION|EXPIRY" }` · `204`, also when there is nothing left to release · `409 INVALID_STATE` if the units are already sold.

### Internal: payments (Orchestrator → Payment)

Two-phase payment, idempotent per `Idempotency-Key` (stored in Postgres, [ADR-009](architecture-decision-records.md)). **Not a user API**: the gateway does not route `/api/v1/payments/**` (`404`), and the Payment Service accepts the calls without a token, so only other services may be able to reach it (SA1: mTLS in the mesh). The gateway key of each call is derived from the payment id and the operation, never from the client key.

- `POST /api/v1/payments` with `{ "bookingId", "userId", "amountMinor", "currency", "paymentToken" }` · `201` with the payment, `status` `AUTHORIZED` or `DECLINED` (a decline is data) · `202` `AUTH_UNKNOWN` when the gateway gave no usable answer: repeat with the **same** key to ask again · `409 PAYMENT_IN_PROGRESS` if another attempt for the booking is live · `409 INVALID_STATE` if the booking is already paid.
- `POST /api/v1/payments/{id}/capture` · `200` `CAPTURED` (or `FAILED` if the gateway refused), also when already captured · `202` `CAPTURING` when undecided: repeat with the same key · `409 INVALID_STATE` unless the payment is `AUTHORIZED`.
- `POST /api/v1/payments/{id}/void` · `200` `VOIDED`, also when already voided · `202` when the gateway has not confirmed: repeat · `409 INVALID_STATE` unless `AUTHORIZED`.
- `GET /api/v1/payments/{id}` and `GET /api/v1/payments?bookingId=…` · the payment(s) with the history of their gateway calls (`transactions`, with the whitelisted gateway response) and, once authorized, `card: { "brand": "visa", "last4": "4242" }` for display (`null` when the provider did not say). Nothing more of the card is ever received or stored ([pci-dss.md](pci-dss.md)).

- `POST /api/v1/payments/{id}/refund` · `200` `REFUNDED`, also when already refunded · `202` when the gateway has not confirmed: repeat · `409 INVALID_STATE` unless `CAPTURED`. Only the saga's compensation uses it.
- `POST /api/v1/payments/webhooks/gateway` · the gateway's events; `200` when the `Gateway-Signature` header (`t=<unix seconds>,v1=<hex HMAC-SHA256 of "<t>.<raw body>">`, at most 5 minutes old) is valid, `401` otherwise.

**Gateway client.** Every gateway call runs on a bulkhead of 10 threads, with a 5 s timeout per attempt, a circuit breaker (50 % failures over 10 calls, open for 30 s) and up to 3 attempts with exponential backoff (200 ms, 400 ms) for a call that threw. An answer, even an unclear one, is not retried by the client: the payment goes to `AUTH_UNKNOWN`/`CAPTURING` and repeating the API request asks again under the same gateway key. `payment.gateway.mode` chooses the provider: `simulated` (the default; the token `tok_decline` is refused, `tok_unknown` gets no answer on the first call, anything else is approved) or `http` (a JSON provider API at `payment.gateway.base-url`, with `api-key` and `webhook-secret`; an adapter for Stripe or Braintree replaces only `HttpPaymentGateway`).

### Internal: bookings (Orchestrator -> Booking)

Not routed by the gateway, no token. `GET /api/v1/internal/bookings/{id}` (`200` with `bookingId`, `status`, `itemId`; `404` if unknown; the saga's recovery uses it). `POST /api/v1/internal/bookings/{id}/confirm` (`200` with the booking, also when already confirmed; `409 INVALID_STATE` if it is not awaiting payment) and `POST /api/v1/internal/bookings/{id}/expire` (`204`; ends an unpaid booking as `EXPIRED` with reason `PAYMENT_ATTEMPTS_EXHAUSTED` and releases its hold).

A booking still `PENDING_PAYMENT` five minutes after it was created (`booking.expiry.pending-max-age`) is expired by the scheduled sweep with reason `STALE_PENDING`, even if its hold has not run out; one whose hold ran out is expired with `TIMEOUT`. A database that cannot answer (down, overloaded, locked past its timeout) gives `503 SERVICE_UNAVAILABLE` with `Retry-After`, and nothing is stored.

### Internal: sagas (Booking -> Orchestrator)

Not routed by the gateway. `POST /api/v1/sagas` with `{ "bookingId", "userId", "itemId", "quantity", "amountMinor", "currency", "paymentToken", "email"?, "phone"? }` · `202` with the saga; one active saga per booking, so a repeat returns the live one. `GET /api/v1/sagas/{id}` · the saga with its steps. `POST /api/v1/sagas/{id}/compensate` · operator: undoes a saga waiting in `MANUAL_REVIEW` (`409` otherwise).

Steps (statuses `STARTED, AUTHORIZING, CONFIRMING_INVENTORY, CONFIRMING_BOOKING, CAPTURING, COMPLETED`), each call limited to 30 s: authorize payment, confirm inventory (**the pivot**), confirm booking, capture payment, then the notification event. A declined card ends the saga as `AUTH_FAILED` (hold kept). Before the pivot a "no" (or 3 failed attempts) compensates backwards: void (or refund if captured), release inventory, expire booking, ending as `COMPENSATED`. After the pivot a step is retried with backoff (1 s, x5 each time, capped at 5 min) and after 8 attempts the saga waits in `MANUAL_REVIEW`. Compensation calls go through a circuit breaker per service. State lives in `saga_instances`/`saga_steps`; a sweep (every 15 s and at start) re-drives sagas whose `next_action_at` has passed, so a saga resumes where it stopped and every call repeats under a key derived from the saga id.

### Events (Orchestrator -> Notification)

Written to the outbox in the transaction that finishes a saga and relayed to Kafka, keyed by `bookingId`: `BookingConfirmed` and `BookingCancelled` on `booking-events`, `PaymentFailed` on `payment-events`. A message carries `eventId`, `eventType`, `sagaId`, `bookingId`, `userId`, `itemId`, `quantity`, `amountMinor`, `currency`, `occurredAt`, optionally `reason`, and the recipient's `email`/`phone` when the saga was started with them. Consumers deduplicate by `eventId`.

### Internal: notifications

`GET /api/v1/notifications?userId=...` or `?bookingId=...` · the notifications sent (recipients masked) with every delivery attempt. The service creates one notification per event and channel (e-mail when the event has an address, SMS when it has a phone number), sends through SendGrid and Twilio (`notification.email.provider=sendgrid`, `notification.sms.provider=twilio`; the default `log` provider only logs), retries a delivery 3 times (1 s, 5 s, 25 s), then marks it `FAILED` and publishes it to `notifications.DLT`. An event that cannot be read goes to `<topic>.DLT` after the consumer's retries.

### Admin (`ADMIN`)

The gateway lets only `ADMIN` tokens through to `/api/v1/admin/**` (`403` otherwise), and the services check again. `PUT /api/v1/admin/inventory/{itemId}/capacity` with `{ "totalCapacity": 500 }` (optimistic-locked, retried with backoff, then `503`; `409 INVALID_STATE` below the units already held or sold). `GET /api/v1/admin/sagas/{id}` and `POST /api/v1/admin/sagas/{id}/compensate` (stuck-saga tooling, [failure-scenarios.md §5.3](failure-scenarios.md)): the gateway rewrites them to the Orchestrator's `/api/v1/sagas/…`; starting a saga is not routed.

## Rate Limiting

Per user 100 req/min (a `PARTNER`: 6 000/min, since it books for many users); per IP 10 k/min (sign-in: 20/min); per-item flash-sale admission (capacity doc §2). `429` responses carry `Retry-After`, `RateLimit-Limit`, `RateLimit-Remaining`, `RateLimit-Reset`. Enforcement at the gateway ([ADR-011](architecture-decision-records.md)); fail-open semantics per [failure-scenarios.md §4.3](failure-scenarios.md).

## Resilience of Internal Calls

Every call a service makes to a dependency is protected the same way, and every part of it is exported to Prometheus (`resilience4j_*`):

| Dependency | Circuit breaker | Retry (exponential backoff + jitter) | Isolation |
|---|---|---|---|
| Payment gateway | opens at 50% failures (10 calls, min 5), 30 s open | 3 attempts, only calls that threw | pool of 10 threads, 5 s per attempt |
| Inventory (from Booking) | opens at 50% failures; refusals (`SOLD_OUT`, `NOT_FOUND`) are answers and do not count | none: a repeat of a reserve is the caller's idempotent retry | pool of 20 threads |
| Database (`@DatabaseRetry`) | n/a | 3 attempts for deadlocks, lock/query timeouts, lost connections; never inside a transaction | n/a |
| Kafka (outbox relay, dead letters) | n/a | 5 attempts | n/a |

When the inventory circuit is open or its pool is full, `POST /api/v1/bookings` answers `503 SERVICE_UNAVAILABLE` at once; the same `Idempotency-Key` may be retried (see below).

## Health, Shutdown and Degraded Modes

| Endpoint | Meaning | Contents |
|---|---|---|
| `/actuator/health/liveness` | the process works; never depends on a dependency, so an outage restarts no pod | `livenessState` |
| `/actuator/health/readiness` | can serve: out of rotation while starting or shutting down | `readinessState`, `db`; Notification and Orchestration also `kafka` |
| `/actuator/health/dependencies` | every dependency by name, for dashboards and alerts | `db`, `redis`, `kafka`, `paymentGateway` (Payment only: DOWN when its circuit is open or the provider does not answer) |

Redis and the payment gateway are not in readiness on purpose: the services run without them (cache misses; fast `503`s), so their outage must not remove every pod. Shutdown is graceful: readiness turns `REFUSING_TRAFFIC`, requests in flight finish (up to 30 s), then the pod stops (`preStop` sleep 10 s, `terminationGracePeriodSeconds` 60). Manifests: the Helm chart [infrastructure/helm/booking-platform](../infrastructure/helm/booking-platform).

Fallbacks: stale availability when the database is down (`X-Cache: stale`, `Warning: 110`); `202 QUEUED` bookings when Inventory is down; `206` for a booking whose item cannot be shown.

## Client Retry Guidance (normative)

- `5xx`/`429`/network error on a mutating call → retry with the **same** `Idempotency-Key`, exponential backoff + jitter (1 s, 2 s, 4 s… cap 30 s), max 5 attempts.
- `409 REQUEST_IN_PROGRESS` → same key, after `Retry-After`.
- `4xx` (other) → do not retry unchanged.
- Polling → honor `Retry-After`; stop on terminal states (`CONFIRMED`, `EXPIRED`, `CANCELLED`) or `expiresAt` passing.
