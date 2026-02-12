# Production observability

How metrics, logs, traces, dashboards, synthetic checks and the business-metrics export run in the production cluster. [observability.md](observability.md) covers what the services publish and how to use the local stack. [alerting.md](alerting.md) covers what to do when an alert fires.

Everything here lives in `infrastructure/observability/`. One script installs it: `scripts/deploy-observability.sh`.

## Components and sizing

| Namespace | Component | How it is installed | Replicas | Requests (each) | Storage |
|---|---|---|---|---|---|
| monitoring | Prometheus | kube-prometheus-stack 57.2.0 (`kube-prometheus-stack.values.yaml`) | 2, hard anti-affinity | 1 CPU, 8 Gi (limit 12 Gi) | 100 Gi SSD, 15 days or 90 GB |
| monitoring | Alertmanager | same chart, configured from `observability/alertmanager/` | 3 (a cluster) | 100m, 256 Mi | 5 Gi |
| monitoring | Grafana | same chart, Keycloak sign-in, settings stored in PostgreSQL | 2 | 200m, 512 Mi | none |
| monitoring | blackbox-exporter | prometheus-community chart 8.12.0 | 2 | 50m, 64 Mi | none |
| monitoring | Pushgateway | prometheus-community chart 2.8.0 | 1 | small | none |
| monitoring | Jaeger collector and query | Jaeger operator 1.53.0 (`jaeger.yaml`) | 3 collectors, 2 query | 500m, 512 Mi; 100m, 256 Mi | in Elasticsearch |
| logging | Elasticsearch `booking-logs` | ECK 2.12.1 (`elastic.yaml`) | 3 masters, 3 data nodes | 500m, 2 Gi; 2 CPU, 16 Gi | 10 Gi; 1 Ti each |
| logging | Kibana | ECK | 2 | 500m, 1 Gi | none |
| logging | Logstash | ECK | 3 | 1 CPU, 2 Gi | 20 Gi queue |
| logging | Filebeat | ECK, a DaemonSet | one per node | 100m, 200 Mi | none |
| booking-platform | Kafka Connect `warehouse` | Strimzi 0.40.0 (`warehouse/kafka-connect.yaml`) | 2 | see the file | Kafka topics |

The data nodes are sized for about 40 GB of logs a day at peak. Thirty days with one replica comes to about 2.4 TB, which leaves room for merges on 3 × 1 TB.

Prometheus finds the services through a `PodMonitor`. The Helm chart creates it when `monitoring.podMonitor.enabled` is set, which it is in staging and production. The alert rules reach Prometheus as the chart's `PrometheusRule`.

## Logs

- **Path.** The services run with the `json,elk` profiles and send their JSON lines straight to Logstash at `booking-logs-ls-beats.logging:5000`. Production's NetworkPolicy allows that egress. Filebeat collects the stdout of every other pod and skips the booking-platform pods, so no line is stored twice. Both paths write to the data stream `logs-booking-production`.
- **Retention: 30 days.** The ILM policy `booking-logs-30d` rolls the backing index over daily or at 50 GB, and deletes it at 30 days. The Job in `elasticsearch-setup.yaml` creates the policy, the `logs@custom` component template and Kibana's `logs-booking-*` data view. The Job is safe to run again.
- **Archive: S3.** The snapshot repository `logs-archive` writes to the bucket `booking-platform-log-archive`. The SLM policy `nightly-logs` takes a snapshot every night and keeps each one for 365 days. Snapshots run before ILM deletes an index, so every day of logs reaches S3. Give the bucket a lifecycle rule that moves objects to Glacier after 30 days.
- **Reading an archived day.** Restore that day's backing index from Kibana (Stack Management, Snapshot and Restore), or with `POST _snapshot/logs-archive/<snapshot>/_restore` and `indices: ".ds-logs-booking-production-<date>*"`.

## Traces

The services export OTLP to the OpenTelemetry Collector, which forwards spans to the Jaeger collectors. Production's egress allows port 4318 to the monitoring namespace for this.

Jaeger stores spans in the same Elasticsearch cluster, under the index prefix `traces`. The operator's index cleaner keeps 7 days. Grafana's Jaeger data source links a trace to its log lines through `trace_id`.

## Dashboards

The six dashboards in `observability/grafana/provisioning/dashboards/` are the same ones used locally. The deploy script loads them as ConfigMaps labelled `grafana_dashboard`, and Grafana's sidecar picks them up. Grafana has three data sources: Prometheus, Jaeger, and Elasticsearch (`logs-booking-*`, read through the read-only user `grafana-reader`). To change a dashboard, edit its JSON in the repository and run the script again. Changes made in the UI are lost when the pods restart.

## Synthetic monitoring

There are two kinds of checks, both in `synthetic.yaml`. Their results reach Prometheus under the job `synthetic`.

- **Probes.** Prometheus Operator `Probe` resources run blackbox-exporter against the public endpoints every 30 seconds:
  - Keycloak's OpenID discovery and Grafana's health must return 2xx.
  - The API without a token must return 401. That shows the gateway is up and still enforces authentication.
- **The journey.** A CronJob runs `journey.sh` every 5 minutes, one booking from start to finish:
  1. Sign in as the partner client `synthetic-monitor` with client credentials.
  2. Book one unit of `synthetic-monitor-item` for `synthetic-user`.
  3. Read the booking back.
  4. Cancel it.

  Each step's result and duration go to the Pushgateway, as `synthetic_journey_step_success` and `synthetic_journey_step_duration_seconds`. So do `synthetic_journey_success` and `synthetic_journey_last_run_timestamp_seconds`.

The alerts are:

| Alert | Fires when | Priority |
|---|---|---|
| `SyntheticProbeFailing` | a probe has failed for 3 minutes | P1 |
| `SyntheticJourneyFailing` | the journey has failed twice in a row; the alert names the steps that failed | P1 |
| `SyntheticJourneyNotRunning` | no run has been recorded for 20 minutes | P2 |

**Setup, once per environment:**

- Create the item `synthetic-monitor-item` with a very large capacity, and keep it off sale.
- Create the Keycloak client `synthetic-monitor` with the role `PARTNER`.
- Store its secret as `monitoring/synthetic-monitor`.

Synthetic bookings are made for `synthetic-user` on `synthetic-monitor-item`. Leave that item out when reading business numbers.

## Business metrics in the warehouse

The warehouse is S3 plus Parquet, queried with Athena. It reads the business events from the audit log, which already holds every booking, payment and inventory event, in one shape.

1. **Source.** A Confluent JDBC source connector reads `audit_log` from the read replica (`postgres-replicas.db.internal:5001/notification_db`) as the user `warehouse_reader`:
   - It tracks progress by `recorded_at` plus `id`, and waits 60 seconds so that late commits are not skipped.
   - It sends the booking, payment and inventory rows to the topic `warehouse.business-events`.
   - It reads from the replica, so it never loads the primary.
2. **Sink.** The S3 sink connector writes Snappy-compressed Parquet to `s3://booking-platform-warehouse/events/warehouse.business-events/dt=YYYY-MM-dd/`. It partitions by the event's own time, and closes a file every 50,000 rows or every 10 minutes.
3. **Query.** `warehouse/athena.sql` creates the `business_events` table with partition projection, so new days need no `MSCK REPAIR`. It also creates three views:
   - `events` drops the duplicates that at-least-once delivery can cause.
   - `daily_metrics` gives bookings created, confirmed and cancelled, the conversion, the money captured and refunded, and the users who booked, per day.
   - `daily_items` gives the confirmed bookings and units per item, per day.

The same topic is a single schema, so every Parquet file shares one schema and Athena reads them all. Kafka Connect publishes its metrics through a `PodMonitor`. If the connector lags or fails, the warehouse falls behind, but nothing in the booking path is affected.

## Deploying

```sh
kubectl config use-context production
sh scripts/deploy-observability.sh
```

The script is safe to run again. It needs `kubectl` and `helm`, and installs the pinned operators itself. Create these secrets first, from the secret manager:

| Secret | What it holds |
|---|---|
| `monitoring/alertmanager-receivers` | the PagerDuty and Slack keys ([alerting.md](alerting.md#setup)) |
| `monitoring/grafana-database` | `GF_DATABASE_HOST`, `_NAME`, `_USER`, `_PASSWORD` |
| `monitoring/grafana-reader` | the password of Elasticsearch's read-only user `grafana-reader` |
| `monitoring/jaeger-elasticsearch` | `ES_USERNAME`, `ES_PASSWORD` of the user `jaeger` |
| `monitoring/synthetic-monitor` | `client-secret` of the Keycloak client |
| `logging/elasticsearch-s3-credentials` | `s3.client.default.access_key`, `s3.client.default.secret_key` |
| `booking-platform/warehouse-db` | `username`, `password` of `warehouse_reader` |
| `booking-platform/ghcr-push` | registry credentials for the Kafka Connect image build |

Then install the application chart with `monitoring.podMonitor.enabled` and `monitoring.prometheusRule.enabled` set; the staging and production values already set both.
