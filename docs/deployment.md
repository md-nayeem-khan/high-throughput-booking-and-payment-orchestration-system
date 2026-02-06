# Deployment: CI/CD and blue-green releases

How a change gets from a pull request to production. The pipeline is
[.github/workflows/ci-cd.yml](../.github/workflows/ci-cd.yml); the Kubernetes side is the Helm chart
[infrastructure/helm/booking-platform](../infrastructure/helm/booking-platform).

## 1. The pipeline

| # | Stage | Job | When | Fails when |
|---|---|---|---|---|
| 1 | Build and test | `build-and-test` | every PR and push | a unit or integration test fails, the code is not formatted, a package is below the coverage gate (80 % lines, 75 % branches) |
| 2 | Static analysis | `static-analysis`, and SonarQube in `build-and-test` | every PR and push | SpotBugs or FindSecBugs reports anything not excluded in [config/spotbugs/exclude.xml](../config/spotbugs/exclude.xml); the SonarQube quality gate fails (only where `SONAR_TOKEN` is set) |
| 3 | Contract tests | `contract-tests` | every PR and push | a producer breaks its contract, or a consumer no longer works against the producer's stubs |
| – | Chart | `chart` | every PR and push | the chart does not lint or render to valid objects, for any environment |
| 4 | Images | `images` | push to `main` | an image does not build. Tag: the commit's first 7 characters, never reused |
| 5 | Deploy to staging | `deploy-staging` | after 4 | a service's new version fails its smoke test or its error rate (see 2.) |
| 6 | Smoke tests | in `deploy-staging` and `deploy-production` | after each deployment | [scripts/smoke-test.sh](../scripts/smoke-test.sh) through the public address. A failure rolls the release back |
| – | Load test | `load-test-staging` | after 5 | the normal-load simulation, at `LOAD_TEST_SCALE` of its users, misses P99 < 300 ms for creating a booking or 99 % successful requests |
| 7 | Deploy to production | `deploy-production` | after the load test, **and after a required reviewer approves** | as in staging |

A second workflow, [security.yml](../.github/workflows/security.yml), scans for vulnerabilities: Trivy
on the libraries, committed secrets and the six images on every pull request and push, and OWASP ZAP
(a baseline scan of the gateway, active API scans of the services) against the platform in Docker
Compose on `main`, every Monday and by hand. What fails it, and the external tests it does not
replace: [pci-dss.md](pci-dss.md#4-security-testing).

Pull requests run stages 1 to 3 and the chart check only. Nothing reaches production without passing
staging, the load test and a person's approval (the `production` environment's required reviewers).

## 2. Blue-green releases

With `rollouts.enabled` (staging and production), every service is an
[Argo Rollouts](https://argoproj.github.io/rollouts/) `Rollout` instead of a `Deployment`. For each
service whose version changes:

```
         running version (blue)                        new version (green)
  <service>  ──────────► pods of v1           <service>-preview ──► pods of v2 (started beside v1)
                                                     │
                       1. smoke-test-<service> (a Job): readiness, liveness, metrics, and the
                          service's own checks (values.yaml: services.*.smokeTest.checks)
                                                     │ passed
                       2. <service> switches to v2 at once (the selector gets v2's hash)
                                                     │
                       3. error-rate: share of 5xx of the service in Prometheus, every minute,
                          5 times (10 in production); above 1 % twice: abort, back to v1
                                                     │ passed
                       4. v1 is scaled down after scaleDownDelaySeconds
```

- **Before the switch** the new version gets no user traffic; a failed smoke test aborts the rollout and
  v1 never notices.
- **After the switch** v1 keeps running for `scaleDownDelaySeconds` (10 min staging, 15 production),
  longer than the error-rate analysis, so going back is a selector change, not a restart.
- The pipeline waits for every Rollout to be `Healthy` ([scripts/deploy.sh](../scripts/deploy.sh)). If
  one is not, it aborts them all and runs `helm rollback`: since the old pods still run, Argo Rollouts
  switches back to them at once, without a new analysis.

### What makes it safe here

Blue-green runs two versions at once against the **same** databases and topics. That is safe because:

- **Database changes are expand/contract** (Flyway, ADR in [architecture-decision-records.md](architecture-decision-records.md)):
  a release only adds what the old version can ignore; the old shape is removed a release later.
  A migration that breaks the running version must not ship.
- **Event schemas are Avro with BACKWARD compatibility** in the Schema Registry, so v1 and v2 read each
  other's events.
- **The new version consumes from Kafka as soon as it starts**, before the switch: consumer groups do not
  know about blue and green. That is acceptable because every consumer is idempotent (dedup table and
  compare-and-set state changes) — the same property that makes redelivery safe. A version whose
  consumers must not run before the switch cannot be released this way.
- **Scheduled jobs** run under ShedLock, so v1 and v2 never run the same job twice.

## 3. Setting it up

The cluster of each environment needs:

| Component | For |
|---|---|
| [Argo Rollouts](https://argoproj.github.io/argo-rollouts/installation/) controller | blue-green (`kubectl create namespace argo-rollouts && kubectl apply -n argo-rollouts -f https://github.com/argoproj/argo-rollouts/releases/latest/download/install.yaml`) |
| ingress-nginx, in namespace `ingress-nginx` | the Ingress (the NetworkPolicies let only that namespace reach the gateway) |
| Prometheus, in namespace `monitoring`, at `prometheus.monitoring:9090` | the error-rate analysis and the dashboards |
| cert-manager with a `letsencrypt` ClusterIssuer | the Ingress certificate |
| The secret `booking-platform` in namespace `booking-platform` | credentials ([values.yaml](../infrastructure/helm/booking-platform/values.yaml), `secrets`) |

In the GitHub repository (Settings → Environments), two environments, `staging` and `production`;
`production` with **required reviewers** — that is the manual approval of stage 7. Each environment
has:

| Name | Kind | Value |
|---|---|---|
| `KUBECONFIG` | secret | a kubeconfig whose user may manage the namespace `booking-platform` |
| `SMOKE_TOKEN` | secret, optional | a token of a `USER`; without it, the smoke test checks only what needs no token |
| `STAGING_URL` / `PRODUCTION_URL` | variable | the public address, e.g. `https://api.staging.booking.example.com` |
| `LOAD_TEST_CLIENT_ID`, `LOAD_TEST_CLIENT_SECRET` | secret (staging) | a `PARTNER` client at the identity provider: the load test signs in with it and books for its virtual users |
| `LOAD_TEST_SCALE` | variable (staging), optional | share of the simulation's users, default `0.1` |

Repository-wide, optional: `SONAR_TOKEN` (secret), `SONAR_HOST_URL`, `SONAR_ORGANIZATION` and
`SONAR_PROJECT_KEY` (variables) for SonarQube or SonarCloud.

## 4. Rolling back by hand

```bash
kubectl argo rollouts get rollout booking-service -n booking-platform --watch   # where a release is
kubectl argo rollouts abort booking-service -n booking-platform                 # stop it, traffic to the old version
sh scripts/deploy.sh --rollback prod                                            # the whole release back
helm history booking-platform -n booking-platform                               # which release is which commit
```

To deploy a given commit by hand: `sh scripts/deploy.sh staging <7-character commit>`.

## 5. Without Argo Rollouts

`rollouts.enabled: false` (the default, and development) renders plain `Deployment`s with rolling
updates (`maxUnavailable: 0`): new pods replace old ones one batch at a time, each only after the new one
is ready. `scripts/deploy.sh` works for both.
