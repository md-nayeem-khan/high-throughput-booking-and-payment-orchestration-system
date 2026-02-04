# Security

How the platform authenticates callers and decides what they may do. Encryption, secrets and PCI-DSS
are in the sections that follow as they are added.

## Identity: OAuth2 / OpenID Connect

Keycloak is the identity provider: realm `booking`, defined as code in
[infrastructure/keycloak/booking-realm.json](../infrastructure/keycloak/booking-realm.json). Any OIDC
provider that puts the roles in a top-level `roles` claim works the same way; the services only need
its issuer and key set (`JWT_ISSUER`, `JWT_JWK_SET_URI`, and `JWT_AUDIENCE`, `booking-api`).

| Setting | Value | Why |
|---|---|---|
| Access token lifetime | 15 minutes | A stolen token is useful briefly; there is no revocation list to check per request |
| Refresh token | rotated on every use, at most 30 minutes idle, sessions at most 10 hours | A replayed refresh token fails, and so does the session's next refresh, which exposes the theft |
| Audience | `booking-api` (audience mapper) | Tokens issued for other applications of the realm are refused |
| Brute force | locked for up to 15 minutes after 5 failures | Besides the gateway's sign-in limit of 20/min per IP |
| Password policy | 12 characters, not the username, not one of the last 3 | |
| Flows | authorization code with PKCE (S256) for apps, client credentials for partners; password only in development | The password never needs to pass through the platform |

Clients reach the provider through the gateway: `POST /api/v1/auth/token`, `/refresh` and `/logout`
([API contract](api-contract.md#authentication-apiv1auth)). The gateway holds the confidential client
`booking-gateway`; its secret is the key `gateway-auth-client-secret` (Helm) or `AUTH_CLIENT_SECRET`.
Responses carry only the tokens, never the ID token or session state, with `Cache-Control: no-store`.

## Roles (RBAC)

| Role | May |
|---|---|
| `USER` | book, pay, see and cancel their own bookings (every new account gets it) |
| `PARTNER` | book for a user it names; see and cancel the bookings it made. A partner is a client (client credentials), not a person |
| `SUPPORT` | see every booking (listing names a user), refund paid ones; cannot book or cancel |
| `ADMIN` | what `SUPPORT` may, cancel any unpaid booking, manage inventory capacity and sagas |

Checked twice:

- **Gateway**: every request but sign-in, the payment webhook and health needs a valid token.
  `/api/v1/admin/**` needs `ADMIN`; `POST /api/v1/bookings/*/refund` needs `SUPPORT` or `ADMIN`.
- **Each service**, which does not rely on the gateway: it validates the token again (signature,
  issuer, expiry, audience, a usable `sub`) and checks the role on every endpoint with
  `@PreAuthorize`. Which booking a caller may see or cancel is decided in the Booking Service
  (`Caller`): a booking the caller may not see is answered `404`, not `403`, so ids cannot be probed.

A token without a role may do nothing (`403`). Internal APIs (`/api/v1/internal/**`, inventory holds,
payments, sagas) take no token: the gateway does not route them, and NetworkPolicies admit only the
services that call them.

## Local development

- `infrastructure/dev/dev-token.sh [user] [role]` signs a one-hour token with a local key, accepted by
  the services under the `dev-token` profile. Development only: never enable that profile elsewhere.
- `docker compose --profile auth up -d keycloak` runs Keycloak on `localhost:18080` (admin console
  user `admin`, password `KEYCLOAK_ADMIN_PASSWORD`, default `admin`) with the users `alice` (`USER`),
  `sam` (`SUPPORT`) and `ada` (`ADMIN`, `SUPPORT`), passwords `<name>-dev-password`, and the partner
  client `partner-demo` (secret `partner-dev-secret-change-me`). To run the platform against it:

  ```bash
  docker compose --env-file .env.example --env-file infrastructure/keycloak/keycloak.env \
    --profile auth --profile apps up -d --build
  curl -s -X POST localhost:8000/api/v1/auth/token -H 'Content-Type: application/json' \
    -d '{"username":"alice","password":"alice-dev-password"}'
  curl -s -X POST localhost:8000/api/v1/auth/token -H 'Content-Type: application/json' \
    -d '{"clientId":"partner-demo","clientSecret":"partner-dev-secret-change-me"}'
  ```

  The realm's secrets and passwords are for development. In other environments the realm is
  imported without them and the secrets are set at the provider.
