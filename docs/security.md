# Security

How the platform authenticates callers, decides what they may do, protects data in transit and at
rest, and handles its secrets. PCI-DSS, the security tests and the external audits:
[pci-dss.md](pci-dss.md).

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

## Encryption in transit

| Hop | How |
|---|---|
| Client to the edge | HTTPS with TLS 1.3 only: the Istio ingress gateway (`mesh.gateway`, `minProtocolVersion: TLSV1_3`, plain HTTP redirected, `Strict-Transport-Security` for a year). With ingress-nginx instead, set `ssl-protocols: TLSv1.3` in its ConfigMap; it sends HSTS with TLS by default |
| Service to service | Istio mutual TLS (`mesh.enabled`): `PeerAuthentication` `STRICT` for the namespace, so a sidecar refuses anything that is not mTLS, and the certificate names the caller's service account. An `AuthorizationPolicy` per service admits only the service accounts of its `allowFrom` (the ingress gateway for the API gateway, the smoke test during a release). The NetworkPolicies stay as a second, independent layer |
| Services to PostgreSQL | `sslmode=verify-full` against the managed database (`externalPostgresql.parameters` in production) |
| To Vault, the identity provider, providers | HTTPS |

The data stores in the chart (PostgreSQL, Kafka, Redis, Schema Registry) are kept out of the mesh
(`sidecar.istio.io/inject: "false"`): sidecars break their clustering, and production uses managed
PostgreSQL with TLS. Inside the namespace they are reached only by the pods the NetworkPolicies
allow. Prometheus scrapes through the sidecars (Istio's metrics merging), so STRICT needs no exception.

## Encryption at rest

**Field encryption.** What would harm a person if a database or backup leaked is encrypted by the
service before it is stored, with AES-256-GCM (`FieldCipher` in `services/common`):

| Where | What |
|---|---|
| `saga_instances.payload` (Orchestration) | the payment token, the customer's email and phone |
| `notifications.recipient` (Notification) | the email address or phone number |

A sealed value reads `enc:<key id>:<base64 of IV and ciphertext>`. The IV is random per value; the
column and field name is the authenticated data, so a value copied into another column does not
decrypt. Keys come from `platform.encryption.keys.<id>` (base64 of 32 bytes; Vault's KV store or the
secret key `field-encryption-key`), new values use `platform.encryption.active-key`. To rotate: add the
new key under a new id, make it active, and keep the old one for as long as data sealed with it
exists (saga payloads and notifications are kept for their retention period only). Values without the
`enc:` prefix, written before encryption was on, are still read. Without any key the services start
with a warning and store values in the clear: development only.

Card numbers are never stored: the payment provider tokenizes them, and the platform keeps the token
(encrypted, as above).

**Disks.** Kafka's and Redis's volumes use the `encrypted` StorageClass in production
(`encryptedStorageClass`: EBS with a KMS key in the example; any provider's encrypted class works). The
managed PostgreSQL encrypts its storage and backups with its own KMS key. Kafka events still carry the
email and phone of booking notifications in the clear, so the encrypted volumes and topic ACLs are
what protects them there.

## Masking in logs

Every log line goes through `SensitiveData` before it is written, in both formats (console and
JSON, every value of the JSON): email addresses keep only their domain (`***@example.com`), card
numbers that pass the Luhn check only their last four digits (`****1111`), international phone numbers
only their last two (`+***67`). Fields named `email`, `phone`, `recipient`, `paymentToken`,
`cardNumber`, `pan`, `cvv` or `password` are replaced entirely. Masking is a safety net; code still
must not log these.

## Secrets: HashiCorp Vault

With Vault (`vault.enabled` in the chart, `docker-compose.vault.yml` locally) the services keep no
database password at all:

- **Login**: each service logs in with its own identity, its Kubernetes service account (a token per
  service in Compose). Its policy lets it read only its own database credentials and secrets
  (`secret/<service>`) and the shared `secret/application`.
- **Dynamic database users**: Vault's database engine creates a PostgreSQL user per instance on
  start, valid for an hour, renewed up to 24 hours. The user is a member of the database's owner and
  acts as it from login (`SET role`), so tables made by migrations belong to the owner, not to a user
  that will disappear. Before the lease runs out Spring Cloud Vault asks for a new user and the
  connection pool moves to it (`DatabaseCredentialRotation`); when the lease ends Vault ends its
  sessions and drops the user. A leaked password is useless within the hour.
- **Secrets**: the field-encryption key, the payment-gateway key and webhook secret, the provider
  keys are read from the KV store at start instead of the Kubernetes Secret.
- **Audit**: Vault's file audit device records every request and response (secrets HMAC-hashed): who
  read which credentials when. Ship it to the log store and alert on reads by unexpected identities.

[infrastructure/vault/configure.sh](../infrastructure/vault/configure.sh) sets all of this up and can
be run again after any change:

```bash
# Local: Vault in development mode, configured by the vault-setup container
docker compose -f docker-compose.yml -f docker-compose.vault.yml --profile apps up -d --build
docker compose -f docker-compose.yml -f docker-compose.vault.yml exec vault cat /vault/logs/audit.log

# A cluster: Vault run by the platform team (HA, auto-unseal), then
VAULT_ADDR=https://vault.example.com VAULT_TOKEN=... \
POSTGRES_URL=postgres-primary.db.internal:5432/postgres POSTGRES_SSLMODE=verify-full \
POSTGRES_ADMIN=vault POSTGRES_ADMIN_PASSWORD=... \
FIELD_ENCRYPTION_KEY=<the key the services used so far> \
KUBERNETES_HOST=https://kubernetes.default.svc KUBERNETES_NAMESPACE=booking-platform \
  infrastructure/vault/configure.sh
```

Without Vault the services read `DB_USERNAME` and `DB_PASSWORD` (the owner's, from the chart's
secret) and the other secrets from the environment, as before.
