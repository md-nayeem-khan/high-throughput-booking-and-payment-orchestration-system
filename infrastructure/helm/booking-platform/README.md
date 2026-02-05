# Helm chart: booking-platform

The whole platform on Kubernetes 1.30+: the API gateway, the five services and, where no managed
ones are used, PostgreSQL, Kafka (KRaft), the Schema Registry and Redis. One release per namespace;
the examples use the namespace `booking-platform`, which the [chaos experiments](../../chaos) expect.

| File | For |
|---|---|
| [values.yaml](values.yaml) | Every setting, with its default and what it does |
| [values-dev.yaml](values-dev.yaml) | A local cluster: one replica each, everything in the chart, `dev-token` tokens |
| [values-staging.yaml](values-staging.yaml) | Production's shape, smaller: HPA 2-4, three Kafka brokers, secrets from outside |
| [values-prod.yaml](values-prod.yaml) | The instance counts of [capacity-and-slo.md §8](../../../docs/capacity-and-slo.md), external PostgreSQL |

## Install

Development (kind, Docker Desktop, minikube; the images built by `scripts/docker-build.sh`):

```bash
sh infrastructure/dev/dev-token.sh > /dev/null           # the local signing key
sh scripts/docker-build.sh                                 # booking-platform/<service>:<sha>
kind load docker-image booking-platform/booking-service:<sha> ...   # kind only
helm upgrade --install booking-platform infrastructure/helm/booking-platform \
  -n booking-platform --create-namespace \
  -f infrastructure/helm/booking-platform/values-dev.yaml \
  --set-file auth.devToken.publicKey=target/dev-idp/public.pem \
  --set global.image.tag=<sha> --wait --timeout 10m
kubectl -n booking-platform port-forward svc/booking-service 8001:8001
```

Staging and production are deployed by the pipeline ([scripts/deploy.sh](../../../scripts/deploy.sh))
with their values file and `--set global.image.tag=<commit>`. Their credentials are not in the chart (`secrets.create: false`):
the secret `booking-platform` must exist first, with the keys listed in
[values.yaml](values.yaml) under `secrets`.

## What it creates

| Per service | |
|---|---|
| Deployment | Rolling update with `maxUnavailable: 0`; startup, liveness and readiness probes on `/actuator/health/*`; requests and memory limit (no CPU limit: throttling a JVM costs latency); `preStop` sleep then 30 s graceful shutdown; non-root, read-only root filesystem, no capabilities; spread over zones and nodes |
| Service | `ClusterIP`; the gateway's can be `LoadBalancer` (`services.api-gateway.service.type`) |
| ServiceAccount | One identity per service, without an API token |
| PodDisruptionBudget | At most `pdb.maxUnavailable` pods of a service drained at once |
| HorizontalPodAutoscaler | With `autoscaling.enabled`: CPU and memory, fast up, slow down (5 min) |

| Shared | |
|---|---|
| ConfigMap `booking-platform` | Kafka, Schema Registry, Redis, tracing, identity provider, service URLs |
| Secret `booking-platform` | Database, Redis, payment-gateway and provider credentials. Generated once by the chart in development, kept across upgrades and uninstalls |
| Ingress | The gateway only, on `ingress.host`, with TLS when `ingress.tlsSecretName` is set |
| NetworkPolicy | Default deny. The gateway accepts the ingress controller; each service only its callers (`allowFrom`); each data store only the services that use it; Prometheus the metrics ports. Egress: DNS, the namespace, HTTPS outside the cluster, plus `networkPolicy.egress.extraRules` |
| StatefulSets | `postgresql` (one instance, a database and owner per service), `kafka` (KRaft, node id = pod ordinal, `min.insync.replicas` 2 with three brokers), `redis` (append-only file, password) |
| Deployment `schema-registry` | Stateless; schemas live in Kafka |
| Job `kafka-topics` | After every install and upgrade: creates the missing topics and their `.DLT` topics |
| With `mesh.enabled` | Istio sidecars on the services; `PeerAuthentication` STRICT (mTLS only); an `AuthorizationPolicy` per service admitting the service accounts of `allowFrom`; with `mesh.gateway.enabled` a TLS 1.3 `Gateway` and `VirtualService` instead of the Ingress |
| With `vault.enabled` | The services log in to Vault with their service account and take their database users and secrets from it, not from the Secret ([docs/security.md](../../../docs/security.md#secrets-hashicorp-vault)) |
| With `encryptedStorageClass.create` | A StorageClass for encrypted volumes, to name in the stores' `storage.storageClassName` |

Who may call whom (`allowFrom`):

```
ingress controller -> api-gateway -> booking, inventory, payment (webhooks), orchestration
booking-service    -> inventory-service
orchestration      -> booking, inventory, payment
```

## Blue-green

With `rollouts.enabled` (staging and production) every service is an Argo Rollouts `Rollout` with a
`<service>-preview` Service: the new version starts beside the old one, the `smoke-test-<service>`
AnalysisTemplate checks it (health, metrics and `services.*.smokeTest.checks`), the Service switches to
it, and the `error-rate` AnalysisTemplate watches its 5xx share in Prometheus. The HPAs then scale the
Rollouts. How the pipeline drives it, and how to roll back: [docs/deployment.md](../../../docs/deployment.md).

## Managed infrastructure instead

Each of `postgresql`, `kafka`, `schemaRegistry` and `redis` has `enabled`; turned off, the services use
`externalPostgresql`, `externalKafka`, `externalSchemaRegistry` or `externalRedis`. Production turns
PostgreSQL off: the design needs a synchronous standby (RPO 0, failover within 60 s), which a single
StatefulSet cannot give. Add a `networkPolicy.egress.extraRules` entry for an external store.

## Check a change

```bash
helm lint infrastructure/helm/booking-platform -f infrastructure/helm/booking-platform/values-prod.yaml
helm template booking-platform infrastructure/helm/booking-platform -n booking-platform \
  -f infrastructure/helm/booking-platform/values-prod.yaml | kubeconform -strict -summary
```
