# Developer Guide

From a fresh machine to a change running in staging. The README has the reference tables (ports, variables, quality gates); this guide is the order to do things in, and how to find out what the system is doing.

## 1. Set up

You need **JDK 17**, **Docker** with Compose v2 (4 GB of memory for Docker is enough for the infrastructure and two or three services; the whole platform in containers wants 8 GB), **Git**, and a POSIX shell (Git Bash on Windows) for the scripts. Maven comes with the wrapper (`./mvnw`, `mvnw.cmd` on Windows). Optional: `kubectl`, `helm` and the `kubectl-argo-rollouts` plugin to work with clusters; Node.js for `npx newman`.

```bash
git clone https://github.com/md-nayeem-khan/high-throughput-booking-and-payment-orchestration-system.git
cd high-throughput-booking-and-payment-orchestration-system
./mvnw verify                      # first build: downloads, compiles, runs every test (10-15 minutes)
```

`verify` runs everything CI runs: formatting (Spotless), unit tests, integration tests with Testcontainers (Docker must be running), coverage gates and SpotBugs. For a quick build: `./mvnw install -DskipTests -Dspotbugs.skip=true -Djacoco.skip=true`.

**IDE**: import the root `pom.xml` as a Maven project. Enable annotation processing (Lombok, MapStruct). Install a google-java-format plugin, or run `./mvnw spotless:apply` before committing; the build fails on unformatted code.

## 2. The layout

| Path | What |
|---|---|
| `services/common` | the library every service uses: idempotency, two-level cache, resilience, outbox and events, health, tracing, logging, jobs, encryption, OpenAPI |
| `services/<name>-service`, `services/api-gateway` | the six deployables; each has `config`, `domain`, `service`, `web`, `error` packages and Flyway migrations in `src/main/resources/db/migration` |
| `docs/`, `architecture/` | the design, the contract and the runbooks; start with [architecture/system-architecture.md](../architecture/system-architecture.md) |
| `infrastructure/` | Helm chart, Keycloak realm, Vault, Kafka topics, chaos experiments, ELK setup |
| `observability/` | Prometheus configuration and alerts, Grafana dashboards |
| `load-tests/` | Gatling simulations |
| `scripts/` | image build, deploy, smoke test |

## 3. Run it

Three ways, from lightest to fullest.

**One service on the host**, the infrastructure in Docker. The quickest loop for a change in one service:

```bash
docker compose up -d --wait                         # PostgreSQL, Kafka, Schema Registry, Redis, Prometheus, Grafana, Jaeger
sh infrastructure/dev/dev-token.sh > /dev/null      # the local signing key the dev-token profile trusts
./mvnw -pl services/booking-service -am install -DskipTests -Dspotbugs.skip=true -Djacoco.skip=true
java -jar services/booking-service/target/booking-service-1.0.0-SNAPSHOT.jar \
  --spring.profiles.active=dev-token,stub-inventory
```

Or run the service's `*Application` class from the IDE with the same profiles. `dev-token` accepts tokens from `infrastructure/dev/dev-token.sh <user> [ROLE]`; `stub-inventory` stands in for the Inventory Service.

**The whole platform in Docker**:

```bash
docker compose --profile apps up -d --build --wait
TOKEN=$(sh infrastructure/dev/dev-token.sh alice)
curl -i http://localhost:8001/api/v1/bookings -H "Authorization: Bearer $TOKEN" \
  -H "Idempotency-Key: $(uuidgen)" -H "Content-Type: application/json" -d '{"itemId":"concert-1","quantity":2}'
```

Add `--profile auth --env-file infrastructure/keycloak/keycloak.env` for Keycloak and sign-in through the gateway (users `alice`, `sam`, `ada`, password `<name>-dev-password`); add `--profile elk` for Elasticsearch, Logstash and Kibana; add `--profile docs` for Swagger UI. The item `concert-1` must exist: see the README's inventory snippet, or run `sh load-tests/scripts/seed-load-test-data.sh` for `load-test-item`.

**Kubernetes** (kind, minikube or a dev cluster): the README's `helm upgrade --install … -f values-dev.yaml` line.

**Try the API**: Swagger UI at `http://localhost:8001/swagger-ui.html` (each service), or the Postman collection: [api-documentation.md](api-documentation.md).

## 4. Test

| Kind | Where | Run |
|---|---|---|
| Unit (`*Test`) | every module | `./mvnw test`, or one: `./mvnw -pl services/booking-service test -Dtest=BookingTest` |
| Integration (`*IT`) | every module; real PostgreSQL, Redis, Kafka in Testcontainers; WireMock for other services | `./mvnw verify`, or one: `./mvnw -pl services/booking-service verify -Dit.test=BookingApiIT -Dtest=none -Dsurefire.failIfNoSpecifiedTests=false` |
| Contract | producers' `ContractBase` + consumers' `*ContractTest` | as in CI: see the `contract-tests` job of [ci-cd.yml](../.github/workflows/ci-cd.yml) |
| OpenAPI drift | each `*ApplicationIT` | fails when the API changed and `docs/openapi` did not: `./mvnw verify -Dopenapi.update=true` writes them |
| Load | `load-tests/` | [load-tests/README.md](../load-tests/README.md); try `-Dscale=0.05` on a laptop |
| Chaos | `infrastructure/chaos/` | [infrastructure/chaos/README.md](../infrastructure/chaos/README.md); needs a cluster with Chaos Mesh |
| Smoke | any running platform | `sh scripts/smoke-test.sh http://localhost:8000` |

Coverage must stay at 80 % lines and 75 % branches per package, unit and integration tests together (`target/site/jacoco/index.html`).

## 5. Debug

### Follow one request

Every log line carries `[service,traceId,spanId,correlationId]`, and every error response a `requestId`. With a trace id:

1. **Jaeger** (<http://localhost:26686>): *Search* → paste the trace id. You see the request through the gateway, the service, its database calls, the calls to other services and the Kafka messages it caused, each with its time. A gap between spans is time spent waiting (a pool, a lock).
2. **Logs**: `docker compose logs <service> | grep <traceId>`; with ELK, Kibana (<http://localhost:15601>) has the saved searches *One trace by trace id* and *One request by correlation id*.
3. **Metrics**: Grafana (<http://localhost:13000>, `admin`/`admin`), *System Overview* for the service's error rate and latency at that time.

From a client, send your own `X-Correlation-Id: my-test-1` and grep for it: it is in every line of every service the request touched.

### Attach a debugger

From the IDE, run the service's `*Application` class in debug. For a container, start it with the JDWP agent:

```bash
docker compose --profile apps run -d --service-ports -p 5005:5005 \
  -e JAVA_TOOL_OPTIONS="-agentlib:jdwp=transport=dt_socket,server=y,suspend=n,address=*:5005" booking-service
```

and attach the IDE's *Remote JVM Debug* to `localhost:5005`. Breakpoints in a request path make its caller time out (the gateway waits 10 s, the Booking Service 2 s for Inventory): expect retries and open circuits while you are paused.

### Look inside

```bash
curl localhost:8001/actuator/health/dependencies     # which dependency is down, by name
curl -s localhost:8001/actuator/prometheus | grep -E 'hikaricp_connections_(active|pending)|resilience4j_circuitbreaker_state'
docker compose exec postgres psql -U booking_user -d booking_db      # booking_pass
docker compose exec redis redis-cli
docker compose exec kafka kafka-console-consumer --bootstrap-server localhost:9092 --topic booking-events --from-beginning
```

Debug logging for one package without a restart:

```bash
curl -X POST localhost:8001/actuator/loggers/com.booking.orchestration.booking \
  -H 'Content-Type: application/json' -d '{"configuredLevel":"DEBUG"}'
```

(add `loggers` to `management.endpoints.web.exposure.include` locally first; it is not exposed by default.)

## 6. Make a change

1. Branch from `main`: `git switch -c <issue>-<short-name>`.
2. Write the test first where you can; an integration test for anything touching the database, Kafka or another service.
3. **Database**: a new Flyway migration `V<n>__<what>.sql`; never edit one that has run anywhere. Only add (columns nullable or with defaults, indexes `CONCURRENTLY` on big tables); remove a release later ([deployment.md §2](deployment.md#what-makes-it-safe-here)).
4. **API**: annotate with `@Operation` and `@ApiResponse`, naming the error codes in the description; update [api-contract.md](api-contract.md); regenerate `docs/openapi` (`-Dopenapi.update=true`) and review its diff; add the request to the Postman collection.
5. **Events**: change the Avro schema in `services/common/src/main/avro` only compatibly (new fields with defaults); the Schema Registry refuses anything else.
6. **Metrics and alerts**: a new failure mode gets a metric, and an alert in `observability/prometheus/alerts.yml` if someone must act.
7. `./mvnw spotless:apply verify`, then open a pull request. CI runs the build, static analysis, contract tests and the chart check.

## 7. Deploy to staging

Staging gets every commit merged to `main`, automatically: images are built and tagged with the commit (first 7 characters), [scripts/deploy.sh](../scripts/deploy.sh) installs them blue-green, the smoke test runs through the public address, then a load test at 10 % ([deployment.md](deployment.md)). Watch it in *Actions* → *CI/CD*; a failed smoke test rolls staging back by itself.

To deploy a commit by hand (its images must have been built by the pipeline):

```bash
kubectl config use-context staging
sh scripts/deploy.sh staging 1a2b3c4
kubectl argo rollouts get rollout booking-service -n booking-platform --watch
sh scripts/smoke-test.sh https://api.staging.booking.example.com
```

Production is the same, after the load test and a reviewer's approval in GitHub.

## 8. Where to look next

[runbook.md](runbook.md) (operating it), [troubleshooting.md](troubleshooting.md) (when something does not work), [api-documentation.md](api-documentation.md), [observability.md](observability.md), [architecture-decision-records.md](architecture-decision-records.md).
