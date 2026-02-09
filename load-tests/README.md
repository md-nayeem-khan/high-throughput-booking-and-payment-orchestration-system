# Load tests

[Gatling](https://gatling.io/) simulations for the booking path (create, get, cancel). They need a
running system and are not part of `./mvnw verify`. The targets come from
[docs/capacity-and-slo.md](../docs/capacity-and-slo.md): **P99 of creating a booking under 300 ms**, and
more than 99 % of requests successful. A simulation fails (non-zero exit) if either is missed.

| Simulation | Load | Duration |
|---|---|---|
| `NormalLoadSimulation` | 1,000 concurrent users | 10 min |
| `PeakLoadSimulation` | ramp to 10,000 concurrent users, hold | 1 + 5 min |
| `SpikeSimulation` | 0 to 10,000 concurrent users in 1 min, then down to 100 and hold | 4 min |
| `SoakSimulation` | 5,000 concurrent users | 1 h |

Each user is a closed-model virtual user that books one unit of an item, looks at the booking and
cancels it, then starts over as a new user. Every journey is a new user (its own signed token), so the
per-user hold limit does not decide the outcome.

## Run

```bash
docker compose --profile apps up -d --wait                  # or start the services on the host
sh infrastructure/dev/dev-token.sh > /dev/null             # the dev signing key the services trust
sh load-tests/scripts/seed-load-test-data.sh               # the item with a huge capacity

cd load-tests
../mvnw gatling:test -Dgatling.simulationClass=com.booking.orchestration.loadtest.NormalLoadSimulation
```

Reports are written to `load-tests/target/gatling/`. Options (system properties):

| Property | Default | Meaning |
|---|---|---|
| `baseUrl` | `http://localhost:8001` | The booking service; use the gateway's address (`:8000`) with `-Dtoken=` and a real identity provider to include the edge |
| `scale` | `1` | Multiplies the number of users. `-Dscale=0.05` runs a scenario at 5 % on a laptop (try it first) |
| `itemId` | `load-test-item` | The item to book |
| `items` | `1` | Book one of `itemId-0` .. `itemId-(N-1)` at random instead (seed them with `ITEMS=N sh scripts/seed-load-test-data.sh`). With one item every reservation waits for the same row lock, which is a flash sale; with many the run measures the platform |
| `token` | none | A fixed bearer token of a `PARTNER` (for example the `partner-demo` client of `infrastructure/keycloak`), which books for each virtual user by `userId`; otherwise each user signs its own token with the dev key. Through the gateway, raise `gateway.rate-limits.user` for the run: the partner is one subject |
| `devKey` | `../target/dev-idp/private.pem` | The dev signing key |

10,000 concurrent users need a load generator of their own (several cores) and a system sized like
production (the capacity document's numbers); on one laptop with Docker Compose the 1 h soak and the
full peak are not meaningful. Run them against a staging cluster, and watch the Grafana dashboards
(system overview, booking funnel, saga monitoring) during the run.
