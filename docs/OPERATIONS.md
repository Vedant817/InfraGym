# Operations

How to run, watch, scale and recover ArchForge. Every command here was used in
this repository's own verification; nothing is aspirational.

## Services

| Service | Module | Port | Depends on |
| --- | --- | --- | --- |
| API gateway | `services/api-gateway` | 8080 | Valkey, all downstreams |
| Graph compiler | `services/graph-compiler` | 8081 | Kafka |
| Simulation engine | `services/simulation-engine` | 8082 | Kafka |
| Telemetry aggregator | `services/telemetry-aggregator` | 8083 | Kafka |
| AI evaluator | `services/ai-evaluator` | 8084 | Kafka, optional model key |
| Design service | `services/design-service` | 8085 | PostgreSQL, MongoDB, Valkey, Kafka |
| Canvas session | `services/canvas-session` | 8086 | Valkey |
| Frontend | `frontend` | 3000 | API gateway |

Infrastructure ports in `docker-compose.yml` are offset from the defaults
(Kafka 19092, PostgreSQL 15432, Valkey 16379, MongoDB 17017) so the stack can
coexist with other projects on one machine.

## Configuration

All configuration is environment variables; the defaults are in
`docker-compose.yml`, `docker-compose.services.yml` and each
`services/*/src/main/resources/application.yml`. `.env.example` is the complete
list.

Nothing security-relevant has a working default. Missing credentials fail
startup rather than falling back:

- `ARCHFORGE_SECURITY_USER` / `ARCHFORGE_SECURITY_PASSWORD` -- a Basic account
  for the design service and gateway.
- `OPERATOR_ADMIN_USER` / `OPERATOR_ADMIN_PASSWORD` -- the gateway operator (and
  compiler admin); the services receive them as `ADMIN_USER` / `ADMIN_PASSWORD`.
- `DESIGN_ADMIN_USER` / `DESIGN_ADMIN_PASSWORD` -- the design service's Basic
  administrator; the gateway also receives them as its design-admin slot.
- `COMPILE_USER` / `COMPILE_PASSWORD` -- the compiler account.
- `ARCHFORGE_AUTH_SECRET` -- at least 32 characters; signs user sessions. The
  gateway and design service must share it.
- `ARCHFORGE_AUTH_BOOTSTRAP_ADMIN_USER` / `..._PASSWORD` -- creates the first
  reviewer once. Never overwrites an existing account.
- `OPENAI_API_KEY` / `OPENAI_MODEL` -- optional. Without them the evaluator
  still produces its complete arithmetic assessment and marks itself degraded.

## Health and readiness

Every service exposes:

```bash
curl -s http://localhost:8085/actuator/health/readiness
curl -s http://localhost:8085/actuator/health/liveness
curl -s http://localhost:8085/actuator/health      # detailed for an admin credential
```

The container images use readiness as their `HEALTHCHECK`. A service whose
Kafka or database dependency is down reports DOWN rather than serving quietly --
for the design service, a broker it cannot consume from means it hears about no
runs at all.

## Observability

- `/actuator/metrics`, `/actuator/prometheus` on every service (admin for
  details). The gateway exposes `/actuator/gateway` read-only.
- Logs go to stdout and, in the images, `/var/log/archforge`. Every service pins
  its JVM to UTC; timestamps are UTC everywhere.
- Business counters worth alerting on: `design.submission.publish_failed`,
  `design.summary.non_reconciling`, `design.evaluation.degraded`,
  `design.summary.incomplete_trace`.

## Scaling

The simulation is the expensive stage, and it is already asynchronous: the
gateway accepts a submission, Kafka buffers it, and simulation workers scale
horizontally (`docker compose up --scale simulation-engine=4` behind the same
consumer group). The design service and gateway are stateless apart from their
stores and can be replicated; the auth rate limiter and counters live in Valkey.

The read paths were load-tested with k6 (`infrastructure/loadtest/api.js`,
one account per virtual user because the gateway limits per user):

- 20 concurrent readers through the host port: 848 requests, 0% failures,
  p95 catalog 50 ms, problem 22 ms, leaderboard 18 ms.
- 100 concurrent readers inside the compose network: 4244 requests, 0%
  failures, all checks passed, p95 catalog 129 ms, problem 43 ms,
  leaderboard 33 ms.

Run k6 from inside the compose network for capacity numbers:

```bash
docker run --rm --network archforge_default \
  -v "$PWD/infrastructure/loadtest:/scripts:ro" \
  -e BASE_URL=http://api-gateway:8080 -e LOADTEST_VUS=100 \
  grafana/k6 run /scripts/api.js
```

From the host on Windows, Docker Desktop's port proxy can stall or reset
fresh connections under a burst; that is the proxy, not the services (the
design service's own actuator metrics showed sub-second maximums while the
host-side run reported 30-second client waits). Judge capacity from the
in-network run.

The remaining cost is dominated by network + Postgres, not by
authentication: replacing per-request BCrypt with signed tokens cut every API
call by 5-6x, and gzip cuts the catalog payload from 4564 to 1482 bytes.

## Backup and restore

- PostgreSQL: `docker exec archforge-postgres pg_dump -U archforge archforge > archforge.sql`
  and `psql -f archforge.sql`. This holds designs' metadata, submissions, events,
  results, leaderboard and accounts.
- MongoDB: `docker exec archforge-mongo mongodump --archive --username archforge --password <pw> --authenticationDatabase admin > canvas.archive`
  (topologies live here; the relational rows only cache their counts).
- Kafka holds in-flight work, not the system of record. Its topics are declared
  in `infrastructure/kafka/topics.conf` and recreated idempotently by the
  `kafka-init` container.
- Valkey holds rate limits, session counters and the failed-login counts. It is
  safe to lose: everything reloads.

Restore order: infrastructure, PostgreSQL and MongoDB, then services. Replays
are safe -- every projection is an idempotent upsert keyed by the producer's id.

## Failure handling

- At-least-once is assumed everywhere: lifecycle events are keyed by producer id,
  node metrics upsert on `(simulation_id, node_id)`, evaluations on their id, and
  problem results on the submission id.
- A poison message goes to the service's DLT (`*.dlt` topics) rather than
  blocking its partition.
- The design service reconciles stalled submissions (`findStalled`) so a run that
  went quiet is visible instead of spinning forever.
- A run can finish without a model narrative; the evaluation is then marked
  `degraded` with the reason stored next to the score.

## Security notes

- Serve the frontend over HTTPS. The session token is in `sessionStorage`: any
  script on the origin can read it, which is why it is short-lived.
- Rotate `ARCHFORGE_AUTH_SECRET` by signing everyone out (tokens are invalidated
  instantly), then re-issuing.
- Basic service accounts and registered users share the ownership namespace, so
  Basic usernames are reserved from registration.
- CORS is an exact-origin allowlist (`GATEWAY_ALLOWED_ORIGINS`); wildcards are
  rejected at startup.

## Windows notes

- `JAVA_HOME` is read by `./mvnw`; set it to a real JDK 21 if the machine's is
  stale.
- Docker Desktop exposes `npipe:////./pipe/dockerDesktopLinuxEngine`. Current
  Testcontainers negotiates it; a machine-local `~/.docker-java.properties`
  pinning `api.version` is only needed for older clients.
- Running services lock their jars, so stop them (`infrastructure/dev/stop-services.sh`)
  before `./mvnw package`.
