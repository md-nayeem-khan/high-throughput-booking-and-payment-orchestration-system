# Troubleshooting

Symptoms people run into, what causes them, and the fix. For incidents in staging and production, start with the [runbook](runbook.md); this page is mostly about building, running and calling the platform.

## Building

| Symptom | Cause | Fix |
|---|---|---|
| `Could not find a valid Docker environment` in `*IT` tests | Testcontainers cannot reach Docker | Start Docker. On Windows with Docker Desktop, it works out of the box; with another engine, set `DOCKER_HOST`. Or skip the integration tests: `-DskipITs` |
| `The following files had format violations` | Spotless: code not in google-java-format, or a POM unsorted | `./mvnw spotless:apply` |
| `Coverage checks have not been met` with `-DskipITs` or `-DskipTests` | The JaCoCo gate counts unit **and** integration tests; without the ITs some packages fall below 80 % | Run the full `./mvnw verify`, or add `-Djacoco.skip=true` for a local build |
| SpotBugs takes minutes | It analyses every module | `-Dspotbugs.skip=true` locally; CI runs it |
| `publishesTheCommittedOpenApiDocument` fails | The API changed and `docs/openapi/<service>.json` did not | `./mvnw verify -Dopenapi.update=true`, review `git diff docs/openapi`, commit it |
| Shell scripts fail with `$'\r': command not found` | Checked out with Windows line endings before `.gitattributes` applied | `git rm --cached -r . && git reset --hard` (commit your work first), or `dos2unix` the script |
| `Port is already allocated` from Compose | Another program uses a host port | Change it in `.env` (copy `.env.example`); the defaults already avoid the usual ports |

## Starting the services

| Symptom | Cause | Fix |
|---|---|---|
| The gateway does not start: `Could not resolve placeholder 'JWT_JWK_SET_URI'` | The gateway must know the identity provider; there is no default on purpose | Set `JWT_JWK_SET_URI` and `JWT_ISSUER`, or run Compose with `--profile auth --env-file infrastructure/keycloak/keycloak.env` |
| A service exits with `Connection to localhost:15432 refused` | PostgreSQL is not up, or not on that port | `docker compose up -d --wait`; check `POSTGRES_PORT` |
| `FlywayException: Validate failed: Migration checksum mismatch` | A migration that already ran was edited | Never edit an applied migration: put it back and add a new one. Locally, `docker compose down -v` throws the data away and starts clean |
| A container stays `unhealthy` | It failed at start, or it is out of memory (768 MB each) | `docker compose logs <service>`; `docker inspect <container> --format '{{.State.OOMKilled}}'` |
| Readiness is `DOWN` but liveness `UP` | A dependency in readiness (the database; Kafka for Notification and Orchestration) is down | `curl localhost:<port>/actuator/health/readiness` names it |
| Services start but log `Failed to send` / the outbox grows | Kafka or the Schema Registry is down | `docker compose ps kafka schema-registry`; the outbox drains by itself when they are back |

## Calling the API

| Symptom | Cause | Fix |
|---|---|---|
| `401` from a service with a dev token | The service runs without the `dev-token` profile, or the key pair in `target/dev-idp` was recreated after the service started | Start with `--spring.profiles.active=dev-token`; restart the service after recreating the key |
| `401` from the **gateway** with a dev token | The gateway always validates against the identity provider, never the dev key | Call the services directly (8001-8005), or sign in through Keycloak ([api-documentation.md](api-documentation.md#2-swagger-ui)) |
| `401` with a Keycloak token on a service | `JWT_ISSUER` differs from the token's `iss` (for example `localhost` vs. the container name) | Use the values of `infrastructure/keycloak/keycloak.env` for every service |
| `403 FORBIDDEN` | The token's role does not allow it: refunds need `SUPPORT` or `ADMIN`, capacity and sagas `ADMIN`, `userId` in a booking only `PARTNER` | `dev-token.sh <user> ADMIN`, or sign in as `sam`/`ada` |
| `400 IDEMPOTENCY_KEY_REQUIRED` | No `Idempotency-Key` on a mutating call | Send a new UUID per operation |
| `422 IDEMPOTENCY_KEY_MISMATCH` | The same key with a different body | A new key for a new operation |
| `409 REQUEST_IN_PROGRESS` | A request with this key is still running | Wait `Retry-After`, repeat with the same key |
| `404 NOT_FOUND` creating a booking | The item does not exist | Insert it (README) or run `sh load-tests/scripts/seed-load-test-data.sh` |
| `202` with `status: QUEUED` instead of `201` | The Booking Service could not reach Inventory (not running, circuit open) and queued the hold | Start the Inventory Service, or use `stub-inventory`; the queued booking is retried every 15 s |
| `503 SERVICE_UNAVAILABLE` with `Retry-After` | A database is down or overloaded, or a circuit is open | `/actuator/health/dependencies`; *System Overview* shows open circuits |
| `429 RATE_LIMITED` through the gateway in a load test | 100 requests a minute per user | Raise `gateway.rate-limits.user.capacity` for the run, or test the services directly |
| The booking is `EXPIRED` a few minutes after creating it | An unpaid booking lives 5 minutes (`booking.expiry.pending-max-age`) or until its hold ends | Pay within that time; in tests, set the property longer |
| Swagger UI says *Failed to fetch* | It called a server that does not allow its origin | Pick *Through the API gateway*, or use the service's own `/swagger-ui.html` |

## Observability

| Symptom | Cause | Fix |
|---|---|---|
| Prometheus targets `DOWN` for containers | Its default configuration scrapes the host (services run there) | `PROMETHEUS_CONFIG=./observability/prometheus/prometheus-compose.yml` in `.env`, then `docker compose up -d prometheus` |
| Nothing in Jaeger | No collector configured, or sampling 0 | Locally the default sends everything to `localhost:14318`; in Helm, an empty `config.tracing.otlpEndpoint` samples nothing on purpose |
| Grafana panels *No data* | Prometheus has not scraped yet, or the service did that thing not yet (business counters start at the first event) | Wait 30 s; make a booking |
| No logs in Kibana | The service does not run with the `elk` profile, or `elk-setup` has not finished | `SPRING_PROFILES_ACTIVE=json,elk`; `docker compose --profile elk logs elk-setup` |

## Kubernetes

| Symptom | Cause | Fix |
|---|---|---|
| Pods `Pending` | Not enough CPU or memory in the cluster for the requests | `kubectl describe pod`; smaller requests in `values-dev.yaml`, or a bigger cluster |
| `ImagePullBackOff` | The tag does not exist in the registry | Tags are commit hashes the pipeline built; check `global.image.tag` |
| `CreateContainerConfigError` | The secret `booking-platform` is missing a key | `kubectl describe pod` names it; [values.yaml](../infrastructure/helm/booking-platform/values.yaml) `secrets` lists them |
| Rollout `Degraded`, analysis failed | The new version's smoke test or error rate failed; traffic stayed on the old version | `kubectl argo rollouts get rollout <service> -n booking-platform`; `kubectl logs job/smoke-test-<service>…` |
| Requests between services time out | A NetworkPolicy or Istio AuthorizationPolicy refuses them | `kubectl get networkpolicy,authorizationpolicy -n booking-platform`; a new caller needs a rule |

## FAQ

**Why does creating a booking not take the payment?**
Holding and paying are two steps on purpose ([ADR-002](architecture-decision-records.md#adr-002-asynchronous-two-step-booking-api-hold-then-pay)): the hold is fast and certain, the payment slow and uncertain. The client polls the booking for the outcome.

**The availability said 3 left, and the hold failed with `SOLD_OUT`. Is that a bug?**
No. Availability is advisory and may be a moment old (cached); only a hold is a guarantee. The hold is an atomic update, so the last unit can never be sold twice.

**Is it safe to retry a payment or booking call?**
Yes, with the **same** `Idempotency-Key`: it runs at most once. With a new key it is a new operation.

**Why can a booking end `CANCELLED` with reason `REFUNDED` but the units stay sold?**
A refund gives the money back; whether the seat goes on sale again is an inventory decision, made separately.

**How do I reset my local data?**
`docker compose --profile apps down -v` deletes every volume; `docker compose up -d --wait` starts clean, and Flyway recreates the schemas.

**Where is `POST /api/v1/bookings/{id}/payment`?**
In the contract, not yet in the code: [api-documentation.md §7](api-documentation.md#7-known-gap).

**Can I run without Kafka or Redis?**
Redis: yes, everything works, slower (`platform.redis.enabled=false`, which the tests use). Kafka: the services start and serve, the outbox keeps the events until Kafka is back; the Notification Service needs it to do anything.

**Which user am I in the dev token?**
The first argument of `dev-token.sh` is the subject (`sub`), the second the role. The services take the user id from `sub`, never from the body (except a partner's `userId`).

**How do I see what a saga did?**
`GET /api/v1/sagas/{id}` on the Orchestration Service (8004) lists its steps; through the gateway, `GET /api/v1/admin/sagas/{id}` as `ADMIN`. Or [runbook §7](runbook.md#7-sagas-and-payments).
