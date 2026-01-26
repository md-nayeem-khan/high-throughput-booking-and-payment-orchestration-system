# Observability

Every service publishes Prometheus metrics at `/actuator/prometheus` (the gateway on its management port 8010). Prometheus scrapes them every 15 s; Grafana shows them on six provisioned dashboards (`observability/grafana/provisioning/dashboards`, folder "Booking Platform"). Local ports are in the README.

## What every service publishes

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

`observability/prometheus/alerts.yml` (checked with `promtool check config`): booking P99 over the 300 ms SLO, 5xx rate over 2%, bookings queued for 10 minutes, an open circuit, a spike of declines, unknown payment outcomes, a service that cannot be scraped, a saga waiting for a person, and a low saga completion rate.

## Checking it locally

```
docker compose up -d prometheus grafana postgres-exporter redis-exporter kafka-exporter
curl localhost:8001/actuator/prometheus | grep booking_requests_total
```
