# Observability

Every service publishes Prometheus metrics at `/actuator/prometheus` (the gateway on its management port 8010). Prometheus scrapes them every 15 s; Grafana shows them on six provisioned dashboards (`observability/grafana/provisioning/dashboards`, folder "Booking Platform"). Local ports are in the README.

## What every service publishes For how it all runs in production (sizing, log retention and archival, synthetic checks, the warehouse export), see [observability-production.md](observability-production.md).

The defaults come from the common module (`platform-defaults.properties`) and a service may override any of them.

| Metric | Meaning |
|---|---|
| `http_server_requests_seconds_{count,sum,bucket}` | RED: **R**ate, **E**rrors (`status`), **D**uration. Buckets sit around the SLOs (50 ms … 5 s, so 300 ms is exact) and allow `histogram_quantile` across pods. |
| `http_client_requests_seconds_*` | the same for outbound calls |
| `jvm_*`, `process_*`, `hikaricp_*`, `kafka_*`, `tomcat_*` | runtime, pools, Kafka clients |
| `resilience4j_circuitbreaker_*`, `_retry_*`, `_bulkhead_*` | the resilience of each dependency (see [api-contract.md](api-contract.md#resilience-of-internal-calls)) |
| `platform_cache_requests_total{cache,result}`, `platform_cache_errors_total` | the two-level cache (`result` = `l1`, `l2`, `miss`, `stale`): hit rate = (`l1` + `l2`) ÷ (`l1` + `l2` + `miss`) |
| `platform_idempotency_requests_total{state}` | replays and conflicts of idempotent calls |

Every series carries `application="<service>"`, and the scraper adds `job` and `instance`.

## Business metrics

| Metric | Labels | Service | Meaning |
|---|---|---|---|
| `booking_requests_total` | `outcome`: `created`, `queued`, or the refusal (`sold_out`, `hold_limit_exceeded`, `service_unavailable`, …) | booking | what became of each create request; **success rate** = (`created` + `queued`) ÷ all |
| `booking_status_changes_total` | `to`: the status | booking | the funnel: `PENDING_PAYMENT` → `CONFIRMED` / `EXPIRED` / `CANCELLED`; counted after commit |
| `booking_queue_depth` | | booking | bookings waiting for Inventory |
| `booking_queue_promoted_total` | `result`: `promoted`, `sold_out`, `timeout`, `unavailable` | booking | how queued bookings settle |
| `payment_operations_total` | `operation`: `authorize`, `capture`, `void`, `refund`; `outcome`: `approved`, `declined`, `unknown` | payment | **payment conversion** = approved ÷ all authorizations |
| `inventory_reservations_total`, `inventory_reserve_seconds` | `outcome`: `reserved`, `sold_out`, `rejected` | inventory | reserve calls and their latency |
| `inventory_contention_total` | `kind`: `sold_out`, `duplicate_request` | inventory | demand beyond supply, and simultaneous repeats |
| `saga_finished_total`, `saga_duration_seconds` | `outcome`: `completed`, `compensated`, `auth_failed`, `manual_review` | orchestration | **saga completion** and how long a saga took |
| `saga_in_progress`, `saga_manual_review` | | orchestration | read from the database, so every pod agrees |

## Dashboards

| Dashboard | For |
|---|---|
| System Overview | request rate, error rate and P99 per service, circuit breakers, instances up |
| Booking Funnel | success rate, hold-to-payment conversion, queue, expiries |
| Payment Pipeline | authorization success, declines, unknown outcomes, gateway circuit |
| Inventory Health | reservations by outcome, contention, reserve latency, cache hit rate |
| Saga Monitoring | completion rate, in progress, compensations, people needed, duration |
| Infrastructure | PostgreSQL, Redis, Kafka (through the exporters), JVM and pools |

## Alerts

`observability/prometheus/alerts.yml` holds 31 rules in seven groups: the SLOs (error rate over 1 % and 5 %, P99 over 500 ms, booking success under 95 % and 80 %, booking P99 over the 300 ms SLO, bookings queued), availability (a service or an instance down, the `Watchdog`), dependencies (an open circuit, an exhausted connection pool, Kafka consumer lag over 60 s, PostgreSQL, Kafka brokers and Redis down, read replicas behind or unreachable, payment declines and unknown outcomes), capacity (disk under 20 % and 10 % free), sagas waiting for a person, the scheduled jobs and the outbox, and the synthetic probes and journey. Each has a `priority` label (P0 pages at once, P1 pages within 15 minutes, P2 goes to Slack, P3 nowhere) that Alertmanager (`observability/alertmanager/alertmanager.yml`, port 19093 locally) routes to PagerDuty and Slack. The rules are unit-tested with `promtool` in CI and deployed to Kubernetes as a `PrometheusRule` by the Helm chart. **[alerting.md](alerting.md)** has what to do for each alert, the paging policy, the on-call rotation and the PagerDuty setup (Terraform in `infrastructure/pagerduty`).

## Checking it locally

```
docker compose up -d prometheus grafana postgres-exporter redis-exporter kafka-exporter
curl localhost:8001/actuator/prometheus | grep booking_requests_total
```

## Tracing

Every request, outbound HTTP call and Kafka message is a span (Micrometer Tracing on the OpenTelemetry bridge), exported over OTLP/HTTP to Jaeger. The context travels in the W3C `traceparent` header, and on Kafka records as a header too, so one trace follows a booking from the gateway through Booking, Inventory, Payment and the saga to the Notification consumer.

| Setting | Default | Meaning |
|---|---|---|
| `management.tracing.sampling.probability` (`TRACING_SAMPLE_RATE`) | `1.0` | share of requests traced; lower it in production |
| `management.otlp.tracing.endpoint` (`OTLP_TRACING_ENDPOINT`) | `http://localhost:14318/v1/traces` | the collector (Jaeger's OTLP port, see the README) |
| `management.tracing.enabled` | `true` | the tests turn it off |
| `spring.kafka.{template,listener}.observation-enabled` | `true` | spans and context propagation on Kafka |

Calls that `PlatformResilience.onBulkhead` moves to a pool thread carry the caller's trace and logging context, so the inventory and payment calls stay inside the request's trace. Open Jaeger (README for the port), pick a service and look up a trace id from a log line or an error response.

## Logging

Logback writes `[service,traceId,spanId,correlationId]` on every line. The **correlation id** is the caller's `X-Correlation-Id`, or else the gateway's `X-Request-Id`, or else a new one; it is returned in `X-Correlation-Id`, passed on to the services a service calls, and put in the MDC. The trace id says which call tree a line belongs to; the correlation id is what a client can quote.

| Profile | Output |
|---|---|
| (none) | the Spring Boot console format, for local work |
| `json` | one JSON object per line on stdout (`@timestamp`, `level`, `logger_name`, `message`, `service`, `traceId`, `spanId`, `correlationId`, `stack_trace`) |
| `elk` | the same JSON also sent to Logstash (`platform.logging.logstash.host/port`, default `localhost:15000`) |

## ELK

```
docker compose --profile elk up -d     # elasticsearch, logstash, kibana, and elk-setup (once)
SPRING_PROFILES_ACTIVE=json,elk ./mvnw -pl services/booking-service spring-boot:run
```

Logstash (`infrastructure/elk/logstash/pipeline/logstash.conf`) writes the lines to the daily index `booking-logs-YYYY.MM.dd`. `infrastructure/elk/setup.sh`, run by `elk-setup`, installs the index template and the ILM policy `booking-logs-retention`, which **deletes indices after 30 days**, and imports the Kibana data view with nine saved searches (errors, warnings and errors, one request by correlation id, one trace by id, and one per service). Kibana is on the port in the README.
