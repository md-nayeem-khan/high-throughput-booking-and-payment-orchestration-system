# API Documentation

Where to read the API, try it and test it. The rules themselves (errors, idempotency, retries, roles) are in [api-contract.md](api-contract.md); this page is about the tools.

| What | Where |
|---|---|
| OpenAPI 3.0 documents, one per service | [docs/openapi](openapi) |
| Swagger UI over all of them | `docker compose --profile docs up -d swagger-ui`, then <http://localhost:18090> |
| Each running service's own document and Swagger UI | `http://localhost:<port>/v3/api-docs` and `/swagger-ui.html` (ports in the README) |
| Postman collection and local environment | [docs/postman](postman) |
| Why the API is built the way it is | [architecture-decision-records.md](architecture-decision-records.md) |

## 1. The OpenAPI documents

Springdoc builds each service's document from its controllers at run time (`/v3/api-docs`). The common module adds what all of them share (`PlatformOpenApiCustomizer`):

- **Guidelines** at the top of every document: authentication, the idempotency table, the error model, rate limits, money in minor units (`services/common/src/main/resources/openapi/api-guidelines.md`).
- **The `Problem` schema** (RFC 7807 with `code`, `requestId`, `retryable`) on every error response, with **an example for each error code** the response can carry. A response lists its codes in its description (`"SOLD_OUT, HOLD_LIMIT_EXCEEDED, REQUEST_IN_PROGRESS"`), and the customizer turns each into a named example; a retryable code also adds the `Retry-After` header.
- **Idempotency**: the `Idempotency-Key` header is explained on every operation that takes it (at most 100 characters), and its success responses carry `Idempotent-Replay`.
- **Servers**: the service itself first (the ZAP API scan and "Try it out" use the first), then the gateway for services with public endpoints (`platform.openapi.servers`, overridable with `OPENAPI_SERVER_URL` and `OPENAPI_GATEWAY_URL`).
- **Authentication**: the services with public endpoints require a bearer token; the endpoints the gateway does not route are marked as needing none (`@SecurityRequirements` with no entry) and their tags say *Internal*.

Request and response fields carry examples (`@Schema(example = …)`), so Swagger UI and generated clients start from a valid body.

### Keeping them in step with the code

`docs/openapi/<service>.json` is a copy of what the service publishes. Each service's application test (`*ApplicationIT`, and `ApiGatewayIT` for the gateway) fetches `/v3/api-docs` and compares it with the copy, so `./mvnw verify` fails when an API change was not written down. After changing an API:

```bash
./mvnw verify -Dopenapi.update=true      # rewrites docs/openapi/*.json from the running services
git diff docs/openapi                    # review the change to the contract like code
```

The documents are written with sorted keys, so the diff shows only what changed.

### Production

The services serve neither `/v3/api-docs` nor Swagger UI in production (`config.apiDocs: false` in `values-prod.yaml` sets `SPRINGDOC_API_DOCS_ENABLED` and `SPRINGDOC_SWAGGER_UI_ENABLED` to `false`). The documents are public in the repository; a live map of the internal endpoints is not needed by anyone outside.

## 2. Swagger UI

```bash
docker compose --profile docs up -d swagger-ui    # reads docs/openapi; needs nothing else running
```

Pick a document at the top right. To try calls:

- **Public endpoints** (bookings, availability, admin, sign-in): choose the server *Through the API gateway*. Run the platform with sign-in (`docker compose --profile auth --profile apps --env-file infrastructure/keycloak/keycloak.env up -d`), get a token from *Sign-in (API gateway)* → `POST /api/v1/auth/token` with `{"username": "alice", "password": "alice-dev-password"}`, and paste `access_token` into **Authorize**. The gateway allows calls from Swagger UI's origin (`CORS_ALLOWED_ORIGINS` in Compose).
- **Internal endpoints** are not routed by the gateway, and the services do not allow other origins. Use the service's own Swagger UI (`http://localhost:8003/swagger-ui.html` for payments) or the Postman collection.
- Every mutating call needs an `Idempotency-Key`: put a new UUID in the field each time, or the same one to see a replay.

## 3. Postman

Import both files of [docs/postman](postman):

- `booking-platform.postman_collection.json`: every endpoint, in folders *Sign-in*, *Bookings*, *Errors and idempotency rules*, *Inventory*, *Saga administration* and *Internal*, each request with tests of the documented answers.
- `local.postman_environment.json`: the gateway address and the development users of `infrastructure/keycloak`.

The requests share collection variables: the sign-in requests store `accessToken`, *Create a booking* stores `bookingId` and the `idempotencyKey` it drew, *Get the booking* stores `bookingEtag`, and so on, so running a folder in order walks a whole journey. The collection authenticates with `{{accessToken}}`; the internal folders send no token.

Without Keycloak, sign in with a development token instead: `sh infrastructure/dev/dev-token.sh alice` prints one that the services (not the gateway) accept. Put it in `accessToken` and set `bookingApi` to `http://localhost:8001` and `inventoryApi` to `http://localhost:8002`.

From the command line, with Newman:

```bash
npx newman run docs/postman/booking-platform.postman_collection.json \
  -e docs/postman/local.postman_environment.json --folder "2. Bookings"
```

## 4. Idempotency guidelines for clients

The normative rules are in [api-contract.md](api-contract.md#idempotency-semantics-adr-009); in short:

1. Draw a new random key (a UUID) for each **logical** operation, before the first attempt, and keep it with the operation.
2. On a timeout, a network error, a `5xx` or a `429`, send the **same** request with the **same** key again: exponential backoff with jitter (1 s, 2 s, 4 s … at most 30 s), at most 5 attempts. The operation runs at most once; the answer is the stored one (`Idempotent-Replay: true`).
3. `409 REQUEST_IN_PROGRESS`: the first attempt is still running. Wait `Retry-After`, then repeat with the same key.
4. Never reuse a key for something else: another body under the same key is `422 IDEMPOTENCY_KEY_MISMATCH`. A new payment attempt after a decline is a new operation, so a new key.
5. Keys are remembered for 7 days.

## 5. Error codes

Each error response's `code` is one of these (details and client actions in [api-contract.md](api-contract.md#error-model-rfc-7807)): `VALIDATION_FAILED`, `IDEMPOTENCY_KEY_REQUIRED`, `UNAUTHENTICATED`, `FORBIDDEN`, `NOT_FOUND`, `SOLD_OUT`, `INVALID_STATE`, `REQUEST_IN_PROGRESS`, `PAYMENT_IN_PROGRESS`, `HOLD_LIMIT_EXCEEDED`, `PRECONDITION_FAILED`, `IDEMPOTENCY_KEY_MISMATCH`, `RATE_LIMITED`, `INTERNAL_ERROR`, `SERVICE_UNAVAILABLE`. The OpenAPI documents list, per operation and status, which of them can occur.

## 6. Architecture decisions behind the API

| Decision | ADR |
|---|---|
| Saga instead of two-phase commit (2PC/XA) across Booking, Inventory and Payment | [ADR-001](architecture-decision-records.md#adr-001-orchestration-based-saga-for-distributed-transactions) |
| The two-step API (hold, then pay) and its `202` polling | [ADR-002](architecture-decision-records.md#adr-002-asynchronous-two-step-booking-api-hold-then-pay) |
| Atomic conditional updates for inventory; optimistic locking (`version`, `ETag`/`If-Match`) only where people edit | [ADR-004](architecture-decision-records.md#adr-004-atomic-conditional-update-for-inventory-optimistic-locking-only-for-admin-edits) |
| Kafka for events and saga messages | [ADR-005](architecture-decision-records.md#adr-005-saga-commands-and-replies-over-kafka-not-rest-between-saga-participants), [ADR-006](architecture-decision-records.md#adr-006-apache-kafka-for-event-streaming) |
| PostgreSQL, one database per service | [ADR-007](architecture-decision-records.md#adr-007-postgresql-per-service) |
| Idempotency stored in the database, Redis as a cache in front | [ADR-009](architecture-decision-records.md#adr-009-database-first-idempotency-with-in-flight-state-redis-as-cache-only) |
| Money as integer minor units | [ADR-012](architecture-decision-records.md#adr-012-money-as-integer-minor-units) |

## 7. Known gap

The contract describes `POST /api/v1/bookings/{id}/payment` (start a payment attempt), and a pending booking's `links.payment` points at it, but no service implements it yet, so it is in neither the OpenAPI documents nor the Postman collection. Payments start through the orchestrator's internal `POST /api/v1/sagas` today.
