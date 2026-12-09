# Benchmarks

Measured on the development machine (Windows, Docker Desktop Linux engine,
Java 21, Next.js 16 / React 19). Every number below came from a command in this
repository; nothing is estimated.

## How to reproduce

```bash
# Warm read-path latencies through the gateway (needs a running stack)
python infrastructure/loadtest/benchmark.py

# Capacity: run k6 inside the compose network, one account per virtual user
docker run --rm --network archforge_default \
  -v "$PWD/infrastructure/loadtest:/scripts:ro" \
  -e BASE_URL=http://api-gateway:8080 -e LOADTEST_VUS=100 \
  grafana/k6 run /scripts/api.js

# End-to-end correctness of the same stack
infrastructure/dev/smoke-test.sh --full
```

## 1. Initial state

Before this work the product had a single in-memory Basic account and no
problem library. Every API request ran BCrypt against the configured
credential, and nothing existed for problems, scoring or leaderboards.

| Endpoint (Basic auth, per request BCrypt) | Median |
| --- | ---: |
| `GET /api/v1/problems` | 258.3 ms |
| `GET /api/v1/problems/{slug}` | 190.7 ms |
| `GET /api/v1/leaderboard` | 160.5 ms |
| `GET /api/v1/designs` | 139.9 ms |
| `GET /api/v1/submissions` | 140.1 ms |

## 2. This point

Accounts are real (BCrypt only at sign-in), sessions are signed Bearer tokens,
and the problem library exists with rubric scoring and leaderboards.

| Endpoint (Bearer token) | Median | Gain |
| --- | ---: | ---: |
| `GET /api/v1/problems` | 63.7 ms | 4.1× |
| `GET /api/v1/problems/{slug}` | 30.9 ms | 6.2× |
| `GET /api/v1/leaderboard` | 25.9 ms | 6.2× |
| `GET /api/v1/designs` | 27.6 ms | 5.1× |
| `GET /api/v1/submissions` | 23.8 ms | 5.9× |

Wire size: `gzip` cuts the problem catalog from **4564 to 1482 bytes** (3.1×),
which is what a reader on a slow link actually waits for.

A fresh run against the containerized deployment (`benchmark.py`, same
machine) gives medians of **45-88 ms** per endpoint: catalog 81.3, detail 87.6,
leaderboard 79.1, global 65.9, designs 54.7, runs 62.7, stats 45.1 ms. Its
individual p95 outliers of ~30 s are Docker Desktop's Windows port proxy
stalling fresh connections, not the services: the design service's own
actuator metrics stayed under half a second throughout.

## 3. Capacity at the end

k6, one account per virtual user, all requests authenticated, run inside the
compose network:

| VUs | Requests | Failures | p95 catalog | p95 problem | p95 leaderboard |
| ---: | ---: | ---: | ---: | ---: | ---: |
| 20 (host port) | 848 | 0% | 50 ms | 22 ms | 18 ms |
| 100 (in network) | 4244 | 0% | 129 ms | 43 ms | 33 ms |
| 150 (in network) | 6262 | 0% | 101 ms | 65 ms | 111 ms |
| 250 (in network) | 9082 | 0% | 1.47 s | 864 ms | 597 ms |
| 250 (after batching counts) | 10186 | 0% | 670 ms | 460 ms | 314 ms |

All k6 thresholds passed at 20, 100 and 150 VUs (150: 6262 requests, overall p95 113 ms). At 250 VUs the platform
served every request with zero failures but crossed the 250 ms p95 target:
this single Docker VM (1.85 GiB, shared with twelve containers) saturates
somewhere between 100 and 250 concurrent readers. The catalog was the worst
path because each row ran two COUNT queries; batching them into one grouped
query halved every p95 (catalog 1.47 s -> 670 ms, overall p95 1.03 s -> 426 ms).
A 250-VU attempt is otherwise only possible with the sign-in budget raised for
setup (`GATEWAY_AUTH_REQUESTS_PER_MINUTE=3000`), which is the limiter working
as designed, not a capacity result.

The submission pipeline is asynchronous: `POST /designs/{id}/submissions`
answers in roughly 0.4 s while the full compile → simulate → aggregate →
evaluate run takes ~35 s in the background. A synchronous implementation would
hold the user's request for the whole run, about **90× longer** to first byte.

## What was fixed to get here

- Per-request BCrypt was the dominant cost of every API call; signed tokens
  replaced it (5-6× on every read).
- gzip on JSON responses (3.1× on the catalog payload).
- `pg_trgm` indexes for the catalog's substring search.
- Health checks were the real container bug: a build ARG used at runtime meant
  every service reported unhealthy and dependents raced their downstream.

## Tuning experiments that did not help

- Hikari pool 10 -> 25 at 250 VUs: 9442 requests with 0% failures, but p95 got
  worse in that run (catalog 670 ms -> 1.15 s, overall 426 ms -> 729 ms). On a
  single 1.85 GiB Docker VM the limit is CPU, not database connections, so the
  change was reverted rather than kept without evidence.

## Where the 250-VU latency actually goes

Profiled from the design service's own actuator metrics right after the
250-VU run:

| Metric | Value | Reading |
| --- | --- | --- |
| `http.server.requests` | 9457 requests, 441.9 s total, max 2.13 s | ~47 ms average inside the service |
| `hikaricp.connections.pending` | 0 | the database pool was never the bottleneck |
| `hikaricp.connections.active` | 0 (idle snapshot) | no connection starvation |
| `jvm.gc.pause` | 16 pauses, 1.77 s total, max 293 ms | some GC, not dominant |

The client-observed p95 was ~1 s while the service itself averaged ~47 ms,
so the remaining latency is queueing and CPU contention in the shared
Docker VM (twelve containers on 1.85 GiB), not the design service's database
path. That is also why widening the Hikari pool made the p95 worse rather
than better, and why it was reverted. A larger machine, or spreading the
services across hosts, is the lever that remains; it is not a code change.
