# High-Throughput Booking and Payment Orchestration System

> A production-grade design for a distributed booking and payment platform: atomic inventory holds under flash-sale contention, saga-orchestrated payments with a defined pivot and crash-safe gateway idempotency, transactional outbox messaging, and provider-reconciled money handling. Documented decision-first — every load-bearing choice is an ADR with rejected alternatives.

[![Java](https://img.shields.io/badge/Java-17-orange.svg)](https://openjdk.java.net/)
[![Spring Boot](https://img.shields.io/badge/Spring%20Boot-3.2-brightgreen.svg)](https://spring.io/projects/spring-boot)
[![PostgreSQL](https://img.shields.io/badge/PostgreSQL-15-blue.svg)](https://www.postgresql.org/)
[![Kafka](https://img.shields.io/badge/Apache%20Kafka-3.6%20(KRaft)-black.svg)](https://kafka.apache.org/)
[![Redis](https://img.shields.io/badge/Redis-7.2-red.svg)](https://redis.io/)

---

## Project Overview

This system addresses the hard problems of high-scale booking platforms (travel, ticketing, ride-hailing): **inventory that must never oversell**, **payments that must never duplicate or orphan**, and **flash-sale concurrency** that concentrates thousands of requests per second on a single item. The design demonstrates:

- **Two-step booking flow** — an instant, database-only inventory hold (`201`, P99 < 300 ms), then asynchronous payment orchestration (`202` + poll). No user request ever blocks on the payment gateway ([ADR-002](docs/architecture-decision-records.md)).
- **Overselling prevented in the database** — single-statement conditional UPDATEs with a CHECK-constraint backstop; the application never arbitrates inventory from memory ([ADR-004](docs/architecture-decision-records.md)).
- **Saga orchestration with a pivot** — backward compensation (void, release) before inventory confirmation; forward-only recovery (capture retries) after it ([payment-orchestration.md](architecture/payment-orchestration.md)).
- **Crash-safe payments** — deterministic gateway idempotency keys persisted *before* every gateway call, with a documented crash-point matrix; ambiguous timeouts resolve via status-query/webhook race with auto-void of late authorizations.
- **Effectively-once processing** — at-least-once delivery everywhere, made safe by transactional outbox, consumer dedup, and CAS state guards ([ADR-008/009](docs/architecture-decision-records.md)). (No false "exactly-once" claims.)
- **Money as money** — integer minor units end-to-end, append-only double-entry ledger, daily three-way reconciliation against the provider's settlement records ([ADR-012/013](docs/architecture-decision-records.md)).

**The funnel insight that makes the numbers work**: payment volume is bounded by *inventory*, not request rate — 10,000 req/s at the front door compresses to double-digit payments/s against a 100 req/s gateway budget. The math: [capacity-and-slo.md](docs/capacity-and-slo.md).

---

## Design Highlights

### Correctness
- Atomic conditional-UPDATE inventory holds; invariant `reserved + sold ≤ total_capacity` enforced in Postgres
- DB-first idempotency with in-flight state (`INSERT … ON CONFLICT` gate): concurrent duplicates get `409 + Retry-After`, completed duplicates replay the stored response — Redis is a cache, never the correctness layer
- One timeout hierarchy (gateway 8 s ⊂ step budgets ⊂ 10-minute hold window) and an expiry/saga **interlock** that makes charged-without-inventory impossible (worst case: an auto-void)
- Transactional outbox in every service — state change and event commit atomically; the outbox protects against **broker** outages and dual-write loss (it requires the DB to be up, as it should)

### Resilience
- Circuit breakers, bulkheads, and a client-side **gateway budget limiter** (90 req/s, priority: auth > void > capture > refund)
- Per-consumer dead-letter topics with a redrive runbook; compensation dead-letters page immediately
- Explicit degradation ladder — what sheds first, per level, with triggers ([failure-scenarios.md §7](docs/failure-scenarios.md))
- RPO 0 on booking/payment databases (synchronous standby); failover ≤ 60 s

### Scale
- Stateless services; saga execution spread across **all** orchestrator pods via Kafka partitioning (no leader bottleneck)
- PgBouncer in front of every database with documented pool arithmetic (no 1,000-connection surprises)
- Flash-sale admission control per item; sold-out rejection is one failed UPDATE or a cached marker
- Hot-item ceiling stated honestly (single-row TPS) with the sub-pooling escape hatch on the roadmap

---

## Tech Stack

**Services**: Java 17, Spring Boot 3.2 (MVC — thread model justified in [ADR-003](docs/architecture-decision-records.md)), Spring Cloud Gateway ([ADR-011](docs/architecture-decision-records.md)), Resilience4j, ShedLock (all scheduled jobs), Flyway (expand/contract migrations)
**Data**: PostgreSQL 15 (Patroni; sync standby on money paths) + PgBouncer, Redis 7.2 (caches/rate limits — never source of truth)
**Messaging**: Kafka 3.6 in KRaft mode, Avro + Schema Registry (BACKWARD compatibility), transactional outbox with `SKIP LOCKED` relay
**Observability**: Prometheus + Grafana, OpenTelemetry/Jaeger (trace context through Kafka headers), ELK
**Platform**: Docker Compose (local), Kubernetes with a Helm chart per environment (probes, resource limits, HPA, PodDisruptionBudgets, NetworkPolicies)

---

## Getting Started

Requires JDK 17 and Docker with Compose v2. Maven comes from the wrapper (`mvnw.cmd` on Windows).

```bash
docker compose up -d --wait                                 # local infrastructure
./mvnw verify                                               # build, tests, and all quality gates
sh infrastructure/dev/dev-token.sh > /dev/null             # creates the local signing key
java -jar services/booking-service/target/booking-service-1.0.0-SNAPSHOT.jar \
  --spring.profiles.active=dev-token,stub-inventory
curl http://localhost:8001/actuator/health
```

The two profiles are for local development only. `dev-token` accepts tokens signed by a local key, and `stub-inventory` stands in for the Inventory Service (every item costs 100.00 USD; the item `sold-out` is sold out). Without `dev-token`, the service needs `JWT_JWK_SET_URI` and `JWT_ISSUER`, like the gateway.

Run these from the repository root, in a POSIX shell (Git Bash on Windows). With the service running, call it as a user of your choice:

```bash
TOKEN=$(sh infrastructure/dev/dev-token.sh alice)
curl -i http://localhost:8001/api/v1/bookings \
  -H "Authorization: Bearer $TOKEN" -H "Idempotency-Key: $(date +%s)" \
  -H "Content-Type: application/json" -d '{"itemId":"concert-1","quantity":2}'
```

The API is described at http://localhost:8001/swagger-ui.html.

To use the real Inventory Service, start it as well, and start the booking service without `stub-inventory`. There is no API for creating items yet, so add one in the database:

```bash
java -jar services/inventory-service/target/inventory-service-1.0.0-SNAPSHOT.jar \
  --spring.profiles.active=dev-token
docker compose exec postgres psql -U inventory_user -d inventory_db -c \
  "INSERT INTO inventory (item_id, name, total_capacity, price_minor, event_date)
   VALUES ('concert-1', 'Concert', 100, 12900, now() + interval '30 days')"
curl http://localhost:8002/api/v1/inventory/concert-1 -H "Authorization: Bearer $TOKEN"
curl -X PUT http://localhost:8002/api/v1/admin/inventory/concert-1/capacity \
  -H "Authorization: Bearer $(sh infrastructure/dev/dev-token.sh admin ADMIN)" \
  -H "Content-Type: application/json" -d '{"totalCapacity":200}'
```

| Module | Port | Database |
|---|---|---|
| `api-gateway` | 8000 | — |
| `booking-service` | 8001 | `booking_db` |
| `inventory-service` | 8002 | `inventory_db` |
| `payment-service` | 8003 | `payment_db` |
| `orchestration-service` | 8004 | `saga_db` |
| `notification-service` | 8005 | `notification_db` |
| `common` | library | — |

**Everything in Docker** (profile `apps`). Each service has a multi-stage [Dockerfile](services/booking-service/Dockerfile) (Maven build, then a distroless Java 17 runtime that runs as a non-root user with a health check and a memory-sized JVM). The images are tagged with the Git commit they were built from.

```bash
sh infrastructure/dev/dev-token.sh > /dev/null             # the local signing key the services trust
sh scripts/docker-build.sh                                  # booking-platform/<service>:<short sha>
GIT_SHA=$(git rev-parse --short HEAD) docker compose --profile apps up -d --wait
# or build and start in one step: docker compose --profile apps up -d --build --wait
TOKEN=$(sh infrastructure/dev/dev-token.sh alice)
curl -i http://localhost:8001/actuator/health
curl -i http://localhost:8001/api/v1/bookings -H "Authorization: Bearer $TOKEN" \
  -H "Idempotency-Key: $(date +%s)" -H "Content-Type: application/json" \
  -d '{"itemId":"concert-1","quantity":2}'
docker compose --profile apps down                          # add -v to delete the data
```

Compose starts them in dependency order: the databases, Kafka, the Schema Registry and Redis must be healthy first, the gateway waits for the four services behind it. Every service is limited to 1 CPU and 768 MB, and takes its settings from environment variables (see the `x-service` block in [docker-compose.yml](docker-compose.yml)). To have Prometheus scrape the containers instead of the host, set `PROMETHEUS_CONFIG=./observability/prometheus/prometheus-compose.yml` in `.env`. The services accept the local dev tokens (`APP_PROFILES=dev-token`); the gateway checks tokens against a real identity provider, so call the services directly (ports 8001-8005), or run Keycloak with them: `--profile auth` and `--env-file infrastructure/keycloak/keycloak.env` ([docs/security.md](docs/security.md#local-development)). The image health check is a Java class ([HealthProbe](services/common/src/main/java/com/booking/orchestration/common/health/HealthProbe.java)), because the image has no shell or curl.

**Infrastructure** is single-node, and its host ports avoid the usual defaults so it can run beside other projects: PostgreSQL 15432, Kafka 19092, Redis 16379, Schema Registry 18081, [Prometheus](http://localhost:19090) 19090, [Grafana](http://localhost:13000) 13000 (`admin`/`admin`), [Jaeger](http://localhost:26686) 26686, OTLP 14317/14318, and with `--profile elk` Elasticsearch 19200, Logstash 15000 and [Kibana](http://localhost:15601) 15601. To change them, see [.env.example](.env.example). All credentials are for local development only. `docker compose down -v` also deletes the data.

**Vault** (opt-in). `docker compose -f docker-compose.yml -f docker-compose.vault.yml --profile apps up -d --build` adds HashiCorp Vault (UI on `localhost:18200`, token `dev-root`): each service then gets a database user from Vault that lives an hour and reads its secrets from it, and every access lands in Vault's audit log ([docs/security.md](docs/security.md#secrets-hashicorp-vault)).

**Kafka and Redis clusters** (opt-in). [docker-compose.cluster.yml](docker-compose.cluster.yml) is for behaviour a single node cannot show, such as broker loss and failover. It needs about 2 GB of memory for Docker on top of anything else running, and can run beside the single-node stack.

```bash
docker compose up -d --wait postgres                        # the cluster file has no database
docker compose -f docker-compose.cluster.yml up -d --wait   # several minutes on a small machine
SPRING_PROFILES_ACTIVE=cluster,dev-token,stub-inventory java -jar services/booking-service/target/booking-service-1.0.0-SNAPSHOT.jar
```

| Component | Setup | Host ports |
|---|---|---|
| Kafka | 3 brokers, each also a KRaft controller (no ZooKeeper, [ADR-006](docs/architecture-decision-records.md)) | 29092–29094 |
| Schema Registry | `BACKWARD` compatibility | 28081 |
| Redis 7.2 | 3 masters with 1 replica each; AOF every second plus RDB snapshots; 128 MB per node with `allkeys-lru` | 17001–17006 |

The [topics](architecture/data-model-and-flow.md#kafka-topics-and-event-schemas) and their `.DLT` topics are created with 12 partitions, replication factor 3, `min.insync.replicas` 2 and 7-day retention. Automatic topic creation is off. All brokers and Redis nodes share one machine, so this shows failover behaviour, not capacity or real fault isolation.

**Kubernetes.** The Helm chart [infrastructure/helm/booking-platform](infrastructure/helm/booking-platform) deploys the gateway, the five services and (unless managed ones are used) PostgreSQL, Kafka, the Schema Registry and Redis, with value files for dev, staging and prod. It sets probes, resource requests and limits, zero-downtime rolling updates, HPAs, PodDisruptionBudgets, default-deny NetworkPolicies and an Ingress. Its [README](infrastructure/helm/booking-platform/README.md) has the install commands. Staging and production are released blue-green by the pipeline ([docs/deployment.md](docs/deployment.md)).

```bash
helm upgrade --install booking-platform infrastructure/helm/booking-platform -n booking-platform --create-namespace \
  -f infrastructure/helm/booking-platform/values-dev.yaml --set-file auth.devToken.publicKey=target/dev-idp/public.pem \
  --set global.image.tag=$(git rev-parse --short HEAD) --wait --timeout 15m
```

**API gateway.** It serves the API on port 8000, and health and metrics on management port 8010. It validates tokens against an external identity provider, so it needs to know one to start; the repo does not include one yet ([#24](https://github.com/md-nayeem-khan/high-throughput-booking-and-payment-orchestration-system/issues/24)).

| Variable | Default | Purpose |
|---|---|---|
| `JWT_JWK_SET_URI` | required | Where to fetch the provider's signing keys |
| `JWT_ISSUER` | required | Expected `iss` claim |
| `JWT_AUDIENCE` | not checked | Expected `aud` claim; set it if the provider also serves other applications |
| `CORS_ALLOWED_ORIGINS` | none | Comma-separated browser origins |
| `TRUSTED_PROXIES` | 0 | Number of proxies in front that append to `X-Forwarded-For`. If it is wrong, per-IP limits apply to a proxy or to a forged address |
| `BOOKING_SERVICE_URI` etc. | `localhost` | Service addresses. For several instances, extend the lists in [application.yml](services/api-gateway/src/main/resources/application.yml); unhealthy instances are skipped |
| `REDIS_HOST`, `REDIS_PORT` | `localhost`, 16379 | Rate-limit buckets |
| `REDIS_CLUSTER_NODES` | `localhost:17001` … `17006` | Replaces the two above under the `cluster` profile |

Use `/actuator/health/readiness` for probes. `/actuator/health` also reports Redis, and the gateway keeps serving without it.

**Quality gates**, all enforced by `./mvnw verify`:

| Gate | Fails when | Fix or inspect |
|---|---|---|
| Spotless | Code is not in google-java-format, or a POM is unsorted | `./mvnw spotless:apply` |
| SpotBugs + FindSecBugs | Any finding outside [config/spotbugs/exclude.xml](config/spotbugs/exclude.xml) | `target/spotbugsXml.xml` |
| JaCoCo | A package is below 80 % line or 75 % branch coverage, unit and integration tests combined | `target/site/jacoco/index.html` |

`*Test` classes are unit tests. `*IT` classes are integration tests that start their own PostgreSQL or Redis through Testcontainers, so they need Docker but not the Compose stack.

---

## Architecture Summary

Six components: **Gateway** (auth, rate limits, flash-sale admission), **Booking** (holds, lifecycle, expiry sweep), **Inventory** (conditional-UPDATE state machine), **Payment** (record-then-call gateway adapter, HMAC webhooks, ledger), **Orchestration** (saga executor on all pods, reconciliation), **Notification** (event-driven, never a saga step).

Synchronous REST is reserved for queries and the hold path; all saga traffic rides Kafka commands/replies through the outbox. Consistency: strong inside each service, saga-bounded eventual across them, read-your-writes by primary routing for a user's own bookings.

Deep dives: [architecture/](architecture/) — [system-architecture.md](architecture/system-architecture.md) · [payment-orchestration.md](architecture/payment-orchestration.md) · [sequence-diagrams.md](architecture/sequence-diagrams.md) · [data-model-and-flow.md](architecture/data-model-and-flow.md)

---

## Design Targets

*(Targets, not measured benchmarks — the orchestration and notification services are still skeletons; CI load-test gates that enforce these numbers are specified in [future-improvements.md §4.2](docs/future-improvements.md).)*

| Metric | Target | Defined in |
|---|---|---|
| Peak front-door throughput | 10,000 req/s | [capacity-and-slo.md](docs/capacity-and-slo.md) |
| Hold API (`POST /bookings`) P99 | < 300 ms | capacity-and-slo.md §3 |
| Payment confirmation P50 / P99 | ≤ 3 s / ≤ 30 s | capacity-and-slo.md §3 |
| Browse+hold availability | 99.9 % | composed budget, §3 |
| Payment journey availability | 99.4 % (gateway SLA dominates — stated, not hidden) | §3 |
| Overselling / duplicate charges | 0 — invariants, any occurrence is Sev-1 | §3 |
| RPO (booking/payment DBs) / RTO | 0 / ≤ 60 s | §4 |

---

## Documentation Index

| Document | Contents |
|---|---|
| [Problem Statement](docs/problem-statement.md) | Requirements (FR/NFR), scope boundaries with reasons, success metrics |
| [System Architecture](architecture/system-architecture.md) | Topology, responsibilities, communication patterns |
| [Data Model & Flow](architecture/data-model-and-flow.md) | Full DDL, inventory state machine, event schemas, consistency models |
| [Payment Orchestration](architecture/payment-orchestration.md) | Saga pivot, key lifecycle + crash matrix, webhooks, reconciliation, ledger |
| [Sequence Diagrams](architecture/sequence-diagrams.md) | Six Mermaid flows incl. expiry interlock and crash recovery |
| [API Contract](docs/api-contract.md) | RFC 7807 errors, idempotency semantics, pagination, retry guidance |
| [API Documentation](docs/api-documentation.md) | The OpenAPI documents (`docs/openapi`, checked against the code), Swagger UI, the Postman collection, client idempotency guidelines, the ADRs behind the API |
| [Capacity & SLOs](docs/capacity-and-slo.md) | **Single source of numbers**: traffic funnel, flash-sale math, SLO composition, storage, pool arithmetic |
| [Performance & DB Tuning](docs/performance.md) | Query plans at production volumes (before and after), the indexes, keyset pages and batched cleanups, JVM and pool settings, a load test with its profile, and how to repeat both |
| [Read Replicas & Cache Warming](docs/read-replicas.md) | Two replicas per database (Compose, Helm, Patroni with HAProxy), which reads use them, read-your-writes and the lag bound, monitoring, and the predictive warming of the inventory cache |
| [Observability](docs/observability.md) | The metrics every service publishes, the business metrics and what they mean, the six Grafana dashboards, the alerts, tracing, structured logs and the ELK stack |
| [Production Observability](docs/observability-production.md) | The production stack and its sizing (Prometheus, Grafana, Jaeger, ELK), 30-day log retention with S3 archival, synthetic monitoring, the business-metrics export to S3/Parquet and Athena, and the deploy script |
| [PCI-DSS and security audit](docs/pci-dss.md) | No card data (tokenization, brand and last 4 only), webhook signatures, measures per PCI-DSS requirement, the CI security scans, the penetration-test scope and runbook, SOC 2 and ISO 27001 to-dos |
| [Security](docs/security.md) | OAuth2/OIDC with Keycloak, the roles and where they are checked; TLS 1.3 and Istio mTLS; field encryption and encrypted volumes; masking in logs; Vault with short-lived database users and an audit log |
| [Deployment](docs/deployment.md) | The CI/CD pipeline, blue-green releases with Argo Rollouts, rollback, and what the environments need |
| [Failure Scenarios](docs/failure-scenarios.md) | Per-scenario detection/recovery/alerts, degradation ladder, runbooks |
| [Operations Runbook](docs/runbook.md) | Incident response (severity, roles, the first ten minutes, a decision tree), restarting services, PostgreSQL failover and backups, Kafka lag and dead letters, Redis, deployment rollback, sagas and payments, scheduled jobs: with the commands |
| [Developer Guide](docs/developer-guide.md) | Onboarding: set up, run the platform locally, test, debug with traces and logs, deploy to staging |
| [Troubleshooting](docs/troubleshooting.md) | Symptoms and fixes, local and in the cluster, and the FAQ |
| [Architecture Decision Records (ADRs)](docs/architecture-decision-records.md) | 14 decisions with rejected alternatives and CAP/PACELC positions |
| [Assumptions](docs/assumptions.md) | Business/technical/security assumptions the design depends on |
| [Future Improvements](docs/future-improvements.md) | Roadmap: sub-pooling, sharding, multi-region, Temporal evaluation |

---

## How to Read This Design

The design came first: the services under [services/](services/) are runnable skeletons apart from the API gateway, booking, inventory and payment, and the remaining business logic is tracked in the GitHub issues. Suggested reading order:

1. [Problem Statement](docs/problem-statement.md) — requirements, scope, success metrics
2. [System Architecture](architecture/system-architecture.md) — topology and service responsibilities
3. [Data Model & Flow](architecture/data-model-and-flow.md) — schemas, state machines, consistency
4. [Payment Orchestration](architecture/payment-orchestration.md) — saga, pivot, idempotency, crash matrix
5. [Sequence Diagrams](architecture/sequence-diagrams.md) — the six critical flows, visualized
6. [API Contract](docs/api-contract.md) — the external REST surface
7. [Capacity & SLOs](docs/capacity-and-slo.md) — every load-bearing number
8. [Failure Scenarios](docs/failure-scenarios.md) — what breaks, detection, recovery, runbooks
9. [Architecture Decision Records](docs/architecture-decision-records.md) — why, with rejected alternatives
10. [Assumptions](docs/assumptions.md) — what the design takes as given
11. [Future Improvements](docs/future-improvements.md) — the roadmap

**Short on time?** Read 1, 2, and 4 — then skim the ADRs.

---

## Testing Strategy

- **Unit**: JUnit 5 + Mockito; coverage target > 80 % (NFR7.4)
- **Integration**: Testcontainers (PostgreSQL, Kafka, Redis) — outbox relay, idempotency gate, and state-guard behavior are integration-tested, not mocked
- **Contract**: Spring Cloud Contract. Inventory, Booking and Payment own YAML contracts (`src/test/resources/contracts`); each build generates MockMvc tests that check the service keeps its promise, and a `stubs` jar that Booking and Orchestration serve with WireMock to check their clients (`ContractClientsTest`, `InventoryContractTest`)
- **Failure**: `OutboxKafkaOutageIT` pauses the Kafka broker and shows events wait in the outbox and drain, in order, once it is back; `DatabaseOutageIT` locks the bookings table and shows a 503 with `Retry-After`, nothing stored, and a clean retry
- **Load**: Gatling simulations in [load-tests/](load-tests/README.md): normal (1 000 users / 10 min), peak (10 000 / 5 min), spike (0 to 10 000 in 1 min), soak (5 000 / 1 h); create-booking P99 must stay under 300 ms
- **Chaos**: Chaos Mesh experiments in [infrastructure/chaos/](infrastructure/chaos/README.md): pod kill weekly, network latency daily, Kafka and database failures monthly, each followed by `verify-recovery.sh`

**Events and jobs.** Every service writes its events to its own `outbox` table in the transaction that changes its data; a relay publishes them to Kafka as Avro (Confluent Schema Registry) with an idempotent producer. Notification, Audit and Analytics consume them with retries and a `<topic>.DLT` dead-letter topic. Scheduled jobs, all idempotent and reporting `job.*` metrics: booking expiration (every minute, PENDING over 5 minutes), orphaned-payment reconciliation (every 5 minutes) and saga recovery (at startup and every sweep, for sagas stale over 30 s).

---

## Contributing

Portfolio project — feedback and design discussion welcome via issues.

## License

MIT — see [LICENSE](LICENSE).

## Author

**Md. Nayeem Khan** — Senior Software Engineer
[linkedin.com/in/mdnayeemkhan](https://linkedin.com/in/mdnayeemkhan/) · [nayeemkhan.dev](https://www.nayeemkhan.dev/) · nayeem1505@gmail.com
