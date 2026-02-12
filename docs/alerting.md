# Alerting and On-Call

How the platform tells a person that something is wrong, who that person is, and what they do. The rules live in [`observability/prometheus/alerts.yml`](../observability/prometheus/alerts.yml), the routing in [`observability/alertmanager/alertmanager.yml`](../observability/alertmanager/alertmanager.yml), and the PagerDuty side (schedules, escalation, services) in [`infrastructure/pagerduty`](../infrastructure/pagerduty). Every alert links here through its `runbook_url`: one section per alert, below.

```
Prometheus ──(alert rules)──▶ Alertmanager ──P0──▶ PagerDuty "Booking Platform - P0" ──▶ on call, now
                                   │      └──P1──▶ PagerDuty "Booking Platform - P1" ──▶ on call, 15 min
                                   ├──P0, P1─▶ Slack #booking-incidents (for everyone else)
                                   ├──P2────▶ Slack #booking-alerts (a ticket for working hours)
                                   └──Watchdog▶ heartbeat monitor (pages if the pipeline itself dies)
```

## Priorities

Every alert carries a `priority` label; Alertmanager routes on it alone.

| Priority | Means | Goes to | Acknowledge within | Escalates | Incident severity ([runbook](runbook.md#severity)) |
|---|---|---|---|---|---|
| **P0** | Customers cannot book or pay, or money is at risk, now | PagerDuty P0 (high urgency) + Slack | **5 minutes** (immediate) | primary → 5 min → secondary → 10 min → manager → 15 min → repeat once | SEV-1 |
| **P1** | Degraded for customers, or about to be | PagerDuty P1 (high urgency) + Slack | **15 minutes** | primary → 15 min → secondary → 15 min → manager → 30 min → repeat once | SEV-2 |
| **P2** | Needs a person in working hours | Slack `#booking-alerts` | next working day | none | SEV-3 |
| **P3** | Information | nowhere (Alertmanager and Grafana show it) | n/a | none | n/a |

`severity` (critical for P0 and P1, warning for P2, info for P3) is there for tools that only understand severity. The thresholds the issue asked for are all P1 at least: error rate over 1 %, P99 over 500 ms, booking success under 95 %, an open circuit, an exhausted connection pool, consumer lag over 60 s, disk under 20 % free. Each has a P0 twin where a worse value means customers are failing now (error rate over 5 %, success under 80 %, disk under 10 %); the P0 inhibits its P1 so one problem pages once.

Grouping: one notification per alert name and service (`group_by: [alertname, service]`), not one per pod. A P0 repeats every 30 minutes while it fires and is not resolved, a P1 every hour, a P2 every 12 hours.

**Inhibitions** (a cause silences its symptoms): `ServiceUnavailable` silences that service's error-rate, latency, success-rate and instance alerts; `PostgresDown` silences pool and job alerts; every P0 silences its P1 twin.

## On-call

- **Rotation**: weekly, hand-over Monday 10:00 (UTC by default), two schedules: *primary* and *secondary*, the secondary one week behind the primary, so last week's primary backs up this week's. At least two people; four makes it one week in four.
- **Primary** acknowledges P0 and P1 pages, leads the incident or hands it to someone who can ([runbook §1](runbook.md#1-incident-response)), and triages the P2 channel once a working day.
- **Secondary** is paged when the primary does not acknowledge, and is the second pair of hands in a SEV-1.
- **Manager** (escalation managers) is paged when neither does; also the one who decides on customer communication in a SEV-1.
- **Hand-over**: the outgoing primary writes, in the team channel, what fired that week, what is still open and which alerts were noise. A noisy alert gets an issue: fix the threshold or the cause, never just silence it for good.
- **Overrides** for holidays and swaps are made in PagerDuty (*Schedules → Override*), not in Terraform.
- Have on you: a laptop, access to the cluster (`kubectl`, the Argo Rollouts plugin), Grafana, Jaeger and Kibana, and the PagerDuty app with notifications allowed through *Do Not Disturb*.

### When paged

1. **Acknowledge** in PagerDuty (it stops the escalation, not the incident).
2. Open the alert's section below from the `runbook_url` in the page, and its `dashboard`.
3. Follow [runbook §1, the first ten minutes](runbook.md#the-first-ten-minutes): assess impact, set the severity, look for a recent release, mitigate before you diagnose, communicate.
4. If it is not yours to fix (a cloud provider outage, the payment gateway), mitigate what you can, open a ticket with them, and keep the incident open.
5. **Resolve** in PagerDuty when the alert has resolved *and* customers are fine; then the postmortem ([runbook](runbook.md#after-the-incident)) for every P0 and P1 that was real.
6. A page that needed no action is a defect of the alert: open an issue.

Silencing: in Alertmanager (*Silences → New*), with a matcher as narrow as possible (alert name **and** service), an end time, and a comment saying why and who. Silence a known problem while it is being fixed; never silence `Watchdog`.

## Setup

### PagerDuty (Terraform)

```bash
cd infrastructure/pagerduty
cp team.tfvars.example team.tfvars          # the real addresses: each must be a PagerDuty user already
cp backend.tf.example backend.tf            # remote state (optional but recommended): S3 bucket and lock table
export PAGERDUTY_TOKEN=...                  # a REST API key with write access (User or Account key)
terraform init
terraform plan -var-file=team.tfvars
terraform apply -var-file=team.tfvars
```

It creates the team, the two weekly schedules, the P0 and P1 escalation policies, the two services (both high urgency; P1 differs in its slower escalation) and an *Events API v2* integration on each. The integration keys are outputs, marked sensitive:

```bash
terraform output -raw p0_routing_key
terraform output -raw p1_routing_key
```

`pagerduty_schedule` is the v1 resource: the provider deprecates it in favour of `pagerduty_schedule_v2`, but v2 only takes rotations that start in the future, which makes the first `apply` depend on the day it runs. The warning from `terraform validate` is expected.

### Alertmanager receivers

The keys and the Slack webhook are never in the repository: Alertmanager reads them from files.

| File (under `/etc/alertmanager/secrets/`) | What |
|---|---|
| `pagerduty-p0-routing-key` | `terraform output -raw p0_routing_key` |
| `pagerduty-p1-routing-key` | `terraform output -raw p1_routing_key` |
| `slack-webhook-url` | Slack incoming webhook (channels `#booking-incidents` and `#booking-alerts`) |
| `heartbeat-url` | the URL of the dead man's switch (PagerDuty, Healthchecks.io, Dead Man's Snitch, ...) |

In Kubernetes they are the secret `alertmanager-receivers`, mounted into Alertmanager:

```bash
kubectl -n monitoring create secret generic alertmanager-receivers \
  --from-literal=pagerduty-p0-routing-key="$(terraform -chdir=infrastructure/pagerduty output -raw p0_routing_key)" \
  --from-literal=pagerduty-p1-routing-key="$(terraform -chdir=infrastructure/pagerduty output -raw p1_routing_key)" \
  --from-literal=slack-webhook-url='https://hooks.slack.com/services/...' \
  --from-literal=heartbeat-url='https://...'
```

Locally (`docker compose up -d prometheus alertmanager`, Alertmanager at `localhost:19093`) put the same files in `observability/alertmanager/secrets/` (ignored by Git). A missing file only makes that receiver's notifications fail, which Alertmanager logs.

The heartbeat monitor must be set to alert (in PagerDuty, as P0) when no `Watchdog` notification arrives for 5 minutes: that is the only thing that notices Prometheus or Alertmanager being down.

### The rules in Kubernetes

The Helm chart turns `alerts.yml` into a `PrometheusRule` (`monitoring.prometheusRule.enabled`, on in staging and prod) for the Prometheus Operator, labelled `release: kube-prometheus-stack` so the operator picks it up. `scripts/deploy.sh` and the CI chart job pass the file with `--set-file monitoring.prometheusRule.rules=observability/prometheus/alerts.yml`; one file, so local and cluster rules cannot drift.

### Checks

The CI job *Alert rules and routing* runs them on every push; locally:

```bash
# Syntax, and the unit tests in observability/prometheus/tests (synthetic series, expected alerts)
docker run --rm -v "$PWD/observability/prometheus:/p" --entrypoint promtool prom/prometheus:v2.49.1 check rules /p/alerts.yml
docker run --rm -v "$PWD/observability/prometheus:/p" -w /p --entrypoint promtool prom/prometheus:v2.49.1 test rules tests/alerts.test.yml

# Routing: which receivers would a P0 reach?
docker run --rm -v "$PWD/observability/alertmanager:/a" --entrypoint amtool prom/alertmanager:v0.27.0 check-config /a/alertmanager.yml
docker run --rm -v "$PWD/observability/alertmanager:/a" --entrypoint amtool prom/alertmanager:v0.27.0 \
  config routes test --config.file=/a/alertmanager.yml priority=P0 alertname=ErrorRateCritical
```

A new alert needs: a `priority`, a `runbook_url` to a section here, a test in `alerts.test.yml` if its expression has any logic, and a section below.

---

## Alert catalog

| Alert | Priority | Fires when | For |
|---|---|---|---|
| [ErrorRateCritical](#errorratecritical) | P0 | 5xx over 5 % of a service's requests | 2 min |
| [ErrorRateHigh](#errorratehigh) | P1 | 5xx over 1 % | 5 min |
| [LatencyHigh](#latencyhigh) | P1 | P99 over 500 ms | 10 min |
| [BookingCreateSlow](#bookingcreateslow) | P2 | P99 of `POST /api/v1/bookings` over 300 ms (SLO) | 10 min |
| [BookingSuccessCritical](#bookingsuccesslow) | P0 | booking success under 80 % | 5 min |
| [BookingSuccessLow](#bookingsuccesslow) | P1 | booking success under 95 % | 10 min |
| [BookingsQueuedForLong](#bookingsqueuedforlong) | P2 | bookings queued (Inventory unreachable) | 10 min |
| [ServiceUnavailable](#serviceunavailable) | P0 | no instance of a service can be scraped | 1 min |
| [ServiceInstanceDown](#serviceinstancedown) | P2 | one instance cannot be scraped | 5 min |
| [Watchdog](#watchdog) | P3 | always | n/a |
| [CircuitBreakerOpen](#circuitbreakeropen) | P1 | a Resilience4j circuit is open | 1 min |
| [DatabasePoolExhausted](#databasepoolexhausted) | P1 | threads wait for a connection, or ≥ 95 % in use | 2 min |
| [KafkaConsumerLagHigh](#kafkaconsumerlaghigh) | P1 | a consumer group is over 60 s behind | 5 min |
| [PostgresDown](#postgresdown) | P0 | the PostgreSQL exporter cannot reach the database | 1 min |
| [ReplicaLagHigh](#replicalaghigh) | P2 | a read replica over 1 s behind the primary | 2 min |
| [ReplicaUnreachable](#replicaunreachable) | P2 | a service cannot reach one of its read replicas | 2 min |
| [KafkaBrokerMissing](#kafkabrokermissing) | P1 | fewer brokers than in the last day | 5 min |
| [RedisDown](#redisdown) | P1 | Redis does not answer | 2 min |
| [PaymentGatewayDeclinesSpike](#paymentgatewaydeclinesspike) | P2 | over half the authorizations declined | 10 min |
| [PaymentOutcomeUnknown](#paymentoutcomeunknown) | P2 | over 5 unknown payment outcomes in 15 min | at once |
| [DiskSpaceCritical](#diskspacelow) | P0 | a node filesystem or volume under 10 % free | 5 min |
| [DiskSpaceLow](#diskspacelow) | P1 | under 20 % free | 15 min |
| [SagaNeedsAPerson](#saganeedsaperson) | P1 | a saga waits for manual review | 5 min |
| [SagaCompletionLow](#sagacompletionlow) | P2 | under 80 % of the last 30 minutes' sagas completed | 10 min |
| [ScheduledJobNotRunning](#scheduledjobnotrunning) | P1 | a correctness job has not succeeded for 5× its interval | 5 min |
| [ScheduledJobFailing](#scheduledjobfailing) | P2 | over 3 failed or partial runs in 15 min | at once |
| [OrphanedPaymentsFound](#orphanedpaymentsfound) | P2 | the reconciliation settled a payment in the last hour | at once |
| [OutboxBacklog](#outboxbacklog) | P2 | over 1000 events waiting to be sent to Kafka | 5 min |
| [SyntheticProbeFailing](#syntheticprobefailing) | P1 | a public address fails its probe (every 30 s) | 3 min |
| [SyntheticJourneyFailing](#syntheticjourneyfailing) | P1 | two synthetic bookings in a row failed | 6 min |
| [SyntheticJourneyNotRunning](#syntheticjourneynotrunning) | P2 | no synthetic booking for 15 minutes | 5 min |

Requests to `/actuator/*` are left out of the HTTP alerts. The examples below use `k` and `$NS` from the [runbook](runbook.md).

### ErrorRateCritical

**P0.** More than 5 % of a service's requests answered 5xx for 2 minutes: customers are failing now.

1. *System Overview*: which service, since when, which endpoints (`uri` label). If several services at once, look at the shared dependencies first ([runbook decision tree](runbook.md#the-first-ten-minutes)).
2. A release in the last hour? Roll it back ([runbook §6](runbook.md#6-deployment-rollback)): `k argo rollouts undo <service>`.
3. Otherwise `/actuator/health/dependencies` of the service tells which dependency fails; follow the runbook section for it (PostgreSQL §3, Kafka §4, Redis §5).
4. Kibana, `service:<name> AND level:ERROR`, for the exception; Jaeger for a failing trace.

Note that 503s from an open circuit or a full queue count: they are deliberate, but customers still get them.

### ErrorRateHigh

**P1.** More than 1 % 5xx for 5 minutes. Same steps as [ErrorRateCritical](#errorratecritical), with less hurry. Silenced while `ErrorRateCritical` fires for the same service. A slow rise often comes from one dependency timing out: compare with `LatencyHigh` and the circuit-breaker panel.

### LatencyHigh

**P1.** The P99 of a service has been over 500 ms for 10 minutes.

1. *System Overview* → latency by service; Jaeger → search the service with *Min Duration* 500ms: the slow span says whether it is the database, another service, Kafka or the payment gateway.
2. Database: *Infrastructure* → Hikari pending and active; slow queries in `pg_stat_statements` ([runbook §3](runbook.md#health)).
3. JVM: GC pause time and heap on *Infrastructure*; CPU throttling (`kubectl top pods`); if pods are at their CPU limit and the HPA is at its maximum, raise `maxReplicas` or the limit.
4. A traffic spike (flash sale) with saturation: scale out (`k scale rollout/<service> --replicas=N`; the HPA follows its own targets afterwards).

### BookingCreateSlow

**P2.** The P99 of booking creation is over its 300 ms SLO ([capacity-and-slo.md](capacity-and-slo.md)); the error budget is burning. Same diagnosis as [LatencyHigh](#latencyhigh) on Booking and Inventory (the reservation call is in the path). Fix in working hours; if it is also over 500 ms, `LatencyHigh` pages.

### BookingSuccessLow

**BookingSuccessLow (P1)**: fewer than 95 % of the booking requests that could succeed did, for 10 minutes. **BookingSuccessCritical (P0)**: under 80 % for 5 minutes.

Success is *created* or *queued* out of every request except *sold out* and *hold limit exceeded*: those are the business saying no, so a flash sale that sells out does not page. Both alerts need at least 0.2 requests a second, so one failure at night is not a 0 % success rate.

1. *Booking Funnel* → `booking_requests_total` by `outcome` (*created*, *queued*, or the error code in lower case): which one grows? `service_unavailable` → Inventory or its circuit ([CircuitBreakerOpen](#circuitbreakeropen)); `validation_failed`, `forbidden` → a client sending bad requests; anything else → Booking itself (logs).
2. A release? Roll back.
3. If the failures are `validation_failed` from one client (a bad partner release), they are not ours: contact the partner, and consider throttling it at the gateway.

### BookingsQueuedForLong

**P2.** Bookings have been queued for 10 minutes. Booking queues a request only when it cannot reach Inventory, and the sweep retries it; queued bookings that wait long expire. Look at the Inventory circuit and Inventory's health ([runbook §2](runbook.md#2-restarting-a-service)). It is P2 because the customer got an answer (202, queued); it turns into `BookingSuccessLow` if Inventory stays down.

### ServiceUnavailable

**P0.** No instance of a service could be scraped for a minute: the service is down (or the network policy, or Prometheus, broke).

1. `k get pods -l app.kubernetes.io/name=<service>`: CrashLoopBackOff? `k describe pod` (OOMKilled, failed probes, image pull) and `k logs --previous`.
2. Failing at start: a Flyway migration ([runbook §3](runbook.md#a-migration-failed-at-start)), a missing secret from Vault, a dependency not reachable.
3. A release that will not start: `k argo rollouts abort <service>` (blue-green keeps the old version serving until the new one is healthy, so check the *active* service first).
4. Pods running but not scraped: check the `ServiceMonitor`/`PodMonitor` and network policies; in that case customers may be fine (check the gateway's error rate).

Silences that service's error-rate, latency, success-rate and instance alerts.

### ServiceInstanceDown

**P2.** One instance has not been scrapable for 5 minutes; the others serve. Usually a pod stuck after a node problem: delete it (`k delete pod <pod>`), and if it repeats, find out why (`k describe pod`, events of the node).

### Watchdog

**P3, always firing.** It proves the whole chain (Prometheus evaluates rules, Alertmanager routes them, the network reaches out). Alertmanager sends it every minute to the heartbeat monitor, which pages when it stops arriving. If that page comes: Prometheus or Alertmanager is down or cannot send; there is no alerting until fixed, so treat it as P0. Never silence it.

### CircuitBreakerOpen

**P1.** A Resilience4j circuit (`name`: the dependency) has been open for a minute: the service fails fast instead of calling the dependency.

| Circuit in | Name | Effect while open |
|---|---|---|
| booking-service | `inventory` | new bookings are queued (202) instead of held |
| orchestration-service | `payment`, `inventory`, `booking` | compensations (refund, release, expire) wait and retry; sagas being undone stay open longer |
| payment-service | `paymentGateway` | authorizations fail; the saga retries or compensates |
| api-gateway | `rate-limiter` | Redis is failing: requests pass without rate limits (see [RedisDown](#redisdown)) |

Find out why the dependency fails (its own alerts, its health, Jaeger for the failing calls). The circuit half-opens by itself and closes when calls succeed; do not restart the caller to "reset" it. See [failure-scenarios.md](failure-scenarios.md) for the behaviour of each.

### DatabasePoolExhausted

**P1.** Threads have been waiting for a database connection, or 95 % of the pool has been in use, for 2 minutes. Requests that wait more than 3 seconds fail.

Follow [runbook §3, connection pool exhausted](runbook.md#connection-pool-exhausted): long transactions or locks (`pg_stat_activity`), slow queries, too many pods for `max_connections`, or more traffic than the pool was sized for. Raising the pool size is the last step, not the first: it moves the queue into PostgreSQL. Silenced while `PostgresDown` fires.

### KafkaConsumerLagHigh

**P1.** A consumer group is more than 60 seconds behind: its lag divided by how fast it consumes. A group that stopped consuming with messages waiting fires at once.

Follow [runbook §4, consumer lag growing](runbook.md#consumer-lag-growing). Consumers are idempotent, so scaling out (up to the number of partitions) and restarting are safe. If one poison message is retried forever, it ends up in the dead-letter topic after the retries ([runbook §4, dead letters](runbook.md#dead-letters)). Lag in notifications delays e-mails; it does not affect bookings or payments.

### PostgresDown

**P0.** The PostgreSQL exporter has not reached the database for a minute: every service that writes is failing.

[Runbook §3](runbook.md#3-postgresql): check the pod or the cluster, its disk ([DiskSpaceLow](#diskspacelow) often comes first), and fail over if the primary is gone ([failover](runbook.md#failover)). If only the exporter is down, the services' own health says the database is fine: fix the exporter and downgrade. Silences pool and job alerts.

### ReplicaLagHigh

**P2.** A read replica has been more than 1 s behind the primary for 2 minutes, as a service measures it. Nothing is wrong for users: past 1 s the replica gets no reads and the primary serves them ([read-replicas.md](read-replicas.md#3-consistency)), but the primary carries their load. [Runbook §3, read replicas](runbook.md#read-replicas): a long query on the replica holding back replay, a write burst, or the replica's disk. Watch `DatabasePoolExhausted` while it lasts.

### ReplicaUnreachable

**P2.** A service has not reached one of its read replicas for 2 minutes; its reads go to the other replica or the primary. Check the replica (`postgresql-replica-N` in the chart, the Patroni member or HAProxy's port in production) and the network policy. If Patroni has just failed over, HAProxy moves the ports within seconds; a longer outage means no replica is within 1 MB of the leader.

### KafkaBrokerMissing

**P1.** Fewer brokers than the most in the last day, for 5 minutes. With replication factor 3 and `min.insync.replicas` 2, one missing broker still serves; two missing stops producing (the outbox keeps the events, see [OutboxBacklog](#outboxbacklog)). [Runbook §4, a broker is down](runbook.md#a-broker-is-down). After a deliberate scale-down the alert stops after a day; silence it until then.

### RedisDown

**P1.** Redis has not answered for 2 minutes. Correctness is unaffected (it is a cache and the rate-limit store; both fail open), but the databases take every read, latency rises, and rate limits are off. [Runbook §5](runbook.md#5-redis). Watch `DatabasePoolExhausted` and `LatencyHigh` while it is down.

### PaymentGatewayDeclinesSpike

**P2.** More than half of the authorizations have been declined for 10 minutes. Declines are a normal answer, but this many usually means the gateway rejects us (credentials, configuration, a fraud rule) or a card-testing attack. Look at the decline reasons in the Payment logs (no card data is logged) and the gateway's status page; contact the provider. If it is an attack, rate-limit the source at the gateway.

### PaymentOutcomeUnknown

**P2.** More than 5 payment calls in 15 minutes ended without a clear answer (timeout, connection reset). The saga does not guess: it asks the gateway again later, and the reconciliation settles what is left ([runbook §7](runbook.md#7-sagas-and-payments)). A gateway that times out a lot also opens the `paymentGateway` circuit. Check the gateway's status and latency in Jaeger.

### DiskSpaceLow

**DiskSpaceLow (P1)**: a node filesystem or persistent volume has had under 20 % free for 15 minutes. **DiskSpaceCritical (P0)**: under 10 % for 5 minutes. PostgreSQL, Kafka and Elasticsearch stop writing when their disk is full, and that takes the platform down.

1. Which volume (`persistentvolumeclaim`) or node (`instance`, `mountpoint`)?
2. PostgreSQL: WAL kept by a stuck replication slot (`SELECT slot_name, active, pg_size_pretty(pg_wal_lsn_diff(pg_current_wal_lsn(), restart_lsn)) FROM pg_replication_slots`), table bloat, old backups on the volume.
3. Kafka: retention too long for the traffic; lower `retention.ms` of the biggest topics for now.
4. Elasticsearch: delete the oldest indices beyond the retention (they are archived to S3).
5. Then expand the volume (`kubectl edit pvc`, if the storage class allows expansion) so it does not come back.

### SagaNeedsAPerson

**P1.** A saga has waited for manual review for 5 minutes: its compensation failed after every retry, which means a customer may have been charged for a booking that is not confirmed, or the other way round. One customer is enough for a SEV-1 if money is wrong ([runbook severity](runbook.md#severity)). [Runbook §7](runbook.md#7-sagas-and-payments): find the saga, read its steps, settle it by hand (refund or confirm), and record what was done.

### SagaCompletionLow

**P2.** Under 80 % of the sagas that finished in the last 30 minutes completed (at least 10 of them); the others were compensated. Compensation is correct behaviour, but this much means payments are declined or inventory is gone after the hold. Look at *Saga Monitoring* → compensations by step, and at [PaymentGatewayDeclinesSpike](#paymentgatewaydeclinesspike).

### ScheduledJobNotRunning

**P1.** A job that keeps the data correct has not finished a run without failures for 5 times its interval: `booking-expiration` (every minute; expired holds keep their inventory), `saga-recovery` (every 15 s; stuck sagas stay stuck) or `payment-reconciliation` (every 5 minutes; orphaned payments are not refunded). Every pod of the service runs the job, so *no* success means no pod is running or every run fails. [Runbook §8](runbook.md#8-scheduled-jobs): the logs say `Job <name> failed; the next run tries again` with the exception. Silenced while `PostgresDown` fires.

### ScheduledJobFailing

**P2.** More than 3 failed or partial runs of a job in 15 minutes (partial: some items failed). Runs are idempotent and retry on the next tick, so it is not urgent unless `ScheduledJobNotRunning` follows. The log line and `job_items_total{result="failed"}` say which items.

### OrphanedPaymentsFound

**P2.** The reconciliation found a captured payment whose saga did not confirm the booking, and refunded it, in the last hour. The customer's money is safe, but a saga missed something: find the payment and its saga ([runbook §7](runbook.md#7-sagas-and-payments)) and look for the bug or the outage that caused it. Each one is worth a look; many at once are worth an incident.

### OutboxBacklog

**P2.** A service has more than 1000 events waiting in its outbox for 5 minutes: Kafka is unreachable or slow, or the relay is stuck. Nothing is lost (the events are in the database, in the same transaction as the change), but notifications and downstream consumers are late, and the outbox table grows. [Runbook §4, outbox backlog](runbook.md#outbox-backlog).

### SyntheticProbeFailing

**P1.** A public address has not answered as expected for 3 minutes, probed from inside the cluster through the ingress ([observability-production.md](observability-production.md#synthetic-monitoring)): the API (which must answer `401` to a call without a token), the identity provider's discovery document, Grafana. The probe sees what customers see: DNS, the certificate, the ingress, the gateway. If the services' own alerts are quiet, look at the edge: the ingress controller, the certificate (`probe_ssl_earliest_cert_expiry`), DNS.

### SyntheticJourneyFailing

**P1.** The synthetic journey (every 5 minutes: sign in as the partner client `synthetic-monitor`, book `synthetic-monitor-item`, read the booking, cancel it) failed twice in a row; the alert names the failed steps. `sign_in`: Keycloak or the client's secret. `book`: the booking path end to end, look at `BookingSuccessLow`, the circuits and the traces of the CronJob's requests (Jaeger, service `api-gateway`, user `synthetic-user`). `read` or `cancel`: the booking service. The job's own log: `k -n monitoring logs job/<latest synthetic-journey job>`.

### SyntheticJourneyNotRunning

**P2.** No journey result reached the Pushgateway for 15 minutes: the CronJob is not scheduled (`k -n monitoring get cronjob synthetic-journey`), cannot start, or cannot reach the Pushgateway. Until it runs again, the journey's alert cannot fire.

---

## Related

[runbook.md](runbook.md) · [observability.md](observability.md) · [capacity-and-slo.md](capacity-and-slo.md) · [failure-scenarios.md](failure-scenarios.md)
