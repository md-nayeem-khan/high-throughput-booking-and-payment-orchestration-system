
### Authentication

Public endpoints take `Authorization: Bearer <access token>` (OAuth2/OIDC, 15 minutes). Get one from the gateway at `POST /api/v1/auth/token`, renew it at `POST /api/v1/auth/refresh`. Roles come from the token's `roles` claim (`USER`, `PARTNER`, `SUPPORT`, `ADMIN`). A role that does not allow the call gives `403 FORBIDDEN`; a resource you may not see gives `404 NOT_FOUND`.

Endpoints marked *Internal* are not routed by the gateway and take no token: only other services inside the mesh can reach them.

### Idempotency

Every mutating call except sign-in and the webhook needs an `Idempotency-Key` header: a fresh random value (a UUID) per logical operation, at most 100 characters.

| You send | You get |
|---|---|
| a new key | the operation runs; the response is stored for 7 days |
| the same key and body again, after it finished | the stored response, with `Idempotent-Replay: true` |
| the same key while the first call still runs | `409 REQUEST_IN_PROGRESS` with `Retry-After`: retry with the same key |
| the same key with another body | `422 IDEMPOTENCY_KEY_MISMATCH` |
| no key | `400 IDEMPOTENCY_KEY_REQUIRED` |

After a timeout, a `5xx` or a `429`, retry with the **same** key (exponential backoff with jitter: 1 s, 2 s, 4 s … at most 30 s, 5 attempts). Never reuse a key for another operation.

### Errors

Every error is `application/problem+json` (RFC 7807, schema `Problem`). Program against `code`, not `title` or `detail`. `retryable` says whether the same request may succeed later; when it may, `Retry-After` says when.

### Rate limits

Per user 100 requests a minute (a partner 6 000), per IP 10 000, sign-in 20 per IP. Beyond them: `429 RATE_LIMITED` with `Retry-After` and `RateLimit-*` headers.

Money is always integer minor units: `{"amountMinor": 25800, "currency": "USD"}` is 258.00 USD.
