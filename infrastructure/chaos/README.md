# Chaos experiments

Automated experiments for [Chaos Mesh](https://chaos-mesh.org/) (2.6+). Each one is a `Schedule`, so the
cluster runs them without anyone starting them. Every experiment has a **steady-state hypothesis**:
what must still be true while the fault is on and after it ends. [verify-recovery.sh](verify-recovery.sh)
checks it, and the same checks run as the `Schedule`'s follow-up in CI (see below).

| Experiment | Fault | When | Hypothesis |
|---|---|---|---|
| [pod-kill](experiments/pod-kill.yaml) | One random service pod is killed | Weekly, Monday 03:00 | A second replica serves meanwhile, the pod comes back ready within 2 min, no booking is lost, no saga is left in progress |
| [network-latency](experiments/network-latency.yaml) | 200 ms (+/- 50 ms) delay on traffic between the services for 10 min | Daily, 03:30 | P99 of booking creation stays under 1 s, no 5xx beyond the error budget, circuit breakers close again afterwards |
| [kafka-failure](experiments/kafka-failure.yaml) | The Kafka broker pods fail for 2 min | Monthly, 1st, 04:00 | Bookings are still accepted (the outbox absorbs events), the relay drains the backlog after recovery, consumers lose no event |
| [database-failure](experiments/database-failure.yaml) | A service's PostgreSQL pod fails for 1 min | Monthly, 1st, 04:30 | Readiness goes down and traffic is shed with 503, nothing is corrupted, the service recovers on its own |

## Install

```bash
helm repo add chaos-mesh https://charts.chaos-mesh.org
helm install chaos-mesh chaos-mesh/chaos-mesh -n chaos-mesh --create-namespace
kubectl apply -f infrastructure/chaos/experiments/
```

The experiments assume the platform runs in the `booking-platform` namespace with the labels of
the [Helm chart](../helm/booking-platform) (`app.kubernetes.io/part-of: booking-platform`),
and that Kafka and PostgreSQL pods carry `app.kubernetes.io/name: kafka` and `postgresql`. Change the
selectors if yours differ. Run an experiment once by hand to see it work:

```bash
kubectl create -f - <<'YAML'
apiVersion: chaos-mesh.org/v1alpha1
kind: PodChaos
metadata: {name: manual-pod-kill, namespace: booking-platform}
spec: {action: pod-kill, mode: one, selector: {namespaces: [booking-platform], labelSelectors: {"app.kubernetes.io/part-of": booking-platform}}}
YAML
infrastructure/chaos/verify-recovery.sh
```

## Verify

`verify-recovery.sh` waits until every deployment (or blue-green Rollout) is available again, no saga is left in progress, and the outbox is
drained, then creates and cancels a booking as a smoke test. It exits non-zero if the platform does not
recover within `TIMEOUT` seconds (default 300). To run it after each experiment automatically, use the
`Workflow` in [workflows/pod-kill-and-verify.yaml](workflows/pod-kill-and-verify.yaml).
