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

## 4. Simulation engine: queueing model against analytical formulas

Reproduce with:

```bash
./mvnw -pl services/simulation-engine -am \
  -Dtest=QueueingModelBenchmarkTest -Dsurefire.failIfNoSpecifiedTests=false test
```

`QueueingModelBenchmarkTest` drives one bottleneck -- a load balancer rated at
100 rps with a 10 ms service time, so `S = 1/C` -- at rho = 0.5, 0.8 and 0.95 for
4 000 one-second ticks with seed 42. p50/p99 are nearest-rank over the node's
per-tick latency samples (the same `Distribution` the aggregator uses), and Lq is
the mean queue depth. The analytical columns are the exact M/M/c sojourn (Erlang
C plus exponential service), the exact M/D/1 sojourn (departure chain solved
numerically, its mean checked against `rho^2/2(1-rho)`), and Kingman's G/G/1
approximation with Poisson arrivals and deterministic service
(`Ca^2 = 1, Cs^2 = 0`), so all three rows describe the same mean service.

All times in milliseconds.

| rho | model | p50 model | p50 measured | p50 error | p99 model | p99 measured | p99 error | Lq model | Lq measured |
| --: | :-- | --: | --: | --: | --: | --: | --: | --: | --: |
| 0.50 | M/M/c (c=1) | 13.863 | 11.531 | -16.8% | 92.103 | 12.972 | -85.9% | 0.500 | 0.000 |
| 0.50 | M/D/1 | 10.000 | 11.531 | +15.3% | 44.814 | 12.972 | -71.1% | 0.250 | 0.000 |
| 0.50 | Kingman | 13.466 | 11.531 | -14.4% | 33.026 | 12.972 | -60.7% | 0.250 | 0.000 |
| 0.80 | M/M/c (c=1) | 34.657 | 11.531 | -66.7% | 230.259 | 12.972 | -94.4% | 3.200 | 0.000 |
| 0.80 | M/D/1 | 22.898 | 11.531 | -49.6% | 114.061 | 12.972 | -88.6% | 1.600 | 0.000 |
| 0.80 | Kingman | 23.863 | 11.531 | -51.7% | 102.103 | 12.972 | -87.3% | 1.600 | 0.000 |
| 0.95 | M/M/c (c=1) | 138.629 | 11.531 | -91.7% | 921.034 | 12.972 | -98.6% | 18.050 | 0.000 |
| 0.95 | M/D/1 | 74.934 | 11.531 | -84.6% | 459.407 | 12.972 | -97.2% | 9.025 | 0.000 |
| 0.95 | Kingman | 75.849 | 11.531 | -84.8% | 447.491 | 12.972 | -97.1% | 9.025 | 0.000 |

**Reading.** The engine's p50 and p99 are *identical* at every utilisation --
11.531 and 12.972 ms, which is the 10 ms service plus 0-30% uniform jitter -- and
its mean queue depth is exactly zero at every rho below one. That is the
behaviour of a deterministic fluid model: a flat arrival rate below a constant
per-tick service ceiling is served in the tick it arrives, so no request ever
waits. The analytical models are stochastic; everything they predict above the
service time is variability-driven, which is why they diverge as `1/(1-rho)`
while the measured curve is flat. No model is within the research matrix's
10% p50 / 25% p99 criterion at any rho, and the closest by p50 (M/D/1 at
rho = 0.5, +15.3%) is still outside it.

The queueing signal in the product is therefore backlog, not latency:
`queue_depth` and `queue_age_ms` stay zero below capacity and grow linearly
above it, while latency is the service path. That split is deliberate and
documented in `DiscreteEventSimulator.pathLatency` (charging a backlog's drain
time to the request that caused it once produced a 26 000 000 ms p99 for
messages that took 5 ms to publish). Matching the formulas above would need
stochastic arrivals or service times -- a different model class -- not a
correction to this one, so the benchmark now pins the defining property
(latency independent of utilisation) as a regression guard.

## 5. Telemetry aggregation: exact percentiles against a log-bucketed sketch

Reproduce with:

```bash
./mvnw -pl services/telemetry-aggregator -am \
  -Dtest=PercentileSketchBenchmarkTest -Dsurefire.failIfNoSpecifiedTests=false test
```

`PercentileSketchBenchmarkTest` generates 1 000 000 latency samples from four
seeded shapes (uniform 10-1000 ms, lognormal median 40 ms, an 80/20 bimodal mix
around 20 and 400 ms, and Pareto alpha = 1.5 -- finite mean, infinite variance),
then for each compares the exact nearest-rank p50/p95/p99 from the production
`Distribution` with a DDSketch-style sketch: bucket `i = ceil(log(v)/log(gamma))`,
`gamma = 1.01` (231 buckets per decade), value reported as the bucket's geometric
midpoint `gamma^(i-0.5)`, quantile by the same nearest-rank walk over sorted
buckets. Memory is charged as the research matrix states it: 8 bytes per retained
sample, 16 bytes per non-empty bucket (8 value + 8 count). Container overhead is
ignored on both sides.

| distribution | p50 exact | p50 sketch | err | p95 exact | p95 sketch | err | p99 exact | p99 sketch | err | buckets | exact | sketch | ratio |
| --- | --: | --: | --: | --: | --: | --: | --: | --: | --: | --: | --: | --: | --: |
| uniform | 505.041 | 504.684 | -0.07% | 950.267 | 954.085 | +0.40% | 990.000 | 992.825 | +0.29% | 464 | 7.6 MiB | 7.3 KiB | 1078x |
| lognormal | 40.033 | 39.909 | -0.31% | 175.650 | 175.774 | +0.07% | 324.521 | 325.746 | +0.38% | 763 | 7.6 MiB | 11.9 KiB | 655x |
| bimodal | 21.319 | 21.322 | +0.01% | 489.538 | 489.841 | +0.06% | 654.928 | 653.695 | -0.19% | 432 | 7.6 MiB | 6.8 KiB | 1157x |
| pareto(1.5) | 7.938 | 7.962 | +0.29% | 36.909 | 36.855 | -0.15% | 107.639 | 107.946 | +0.28% | 683 | 7.6 MiB | 10.7 KiB | 732x |

At a million samples the sketch clears both halves of the matrix criterion on
every distribution: p99 error at most 0.38% (guarantee 0.50%) and 655-1157x less
memory.

The same test then measures the counts production actually computes over -- 10
samples per (node, metric) per 10-tick window (one sample per tick), and the
whole-run roll-up, which `SampleWindow.mergeInto` caps at 2 000:

| distribution | n | exact | buckets | sketch | ratio |
| --- | --: | --: | --: | --: | --: |
| uniform | 10 | 80 B | 10 | 160 B | 0.50x |
| uniform | 2 000 | 16 000 B | 343 | 5 488 B | 2.92x |
| lognormal | 10 | 80 B | 10 | 160 B | 0.50x |
| lognormal | 2 000 | 16 000 B | 419 | 6 704 B | 2.39x |
| bimodal | 10 | 80 B | 10 | 160 B | 0.50x |
| bimodal | 2 000 | 16 000 B | 232 | 3 712 B | 4.31x |
| pareto(1.5) | 10 | 80 B | 9 | 144 B | 0.56x |
| pareto(1.5) | 2 000 | 16 000 B | 275 | 4 400 B | 3.64x |

**Reading.** Sketch memory is set by the value span, not the sample count:
roughly `16 * 231 * decades` bytes at gamma = 1.01 against `8n` for exact
samples, so 5x needs thousands of samples. A window has ten, where the sketch is
2x larger (one bucket per sample, but 16 bytes per bucket against 8 per sample);
at the 2 000-sample cap the best measured ratio is 4.31x, still under 5x. Where
production keeps samples: one `SampleWindow` per (node, metric, window) and
`RunAggregation.history` for the whole run, with the engine bounded at 500 nodes
x 9 metrics and 2 000 000 samples per run -- but every percentile is computed
over at most 2 000 samples per series, because that is where the roll-up caps.

**Decision: KEEP.** The sketch is the right tool at stream scale, not at this
fold's scale, and exactness is a contract: the engine and the aggregator share
`Distribution` so their p99s cannot disagree, and the telemetry tests assert
exact values. The sketch would need its own tests weakened to land, for a memory
win that does not exist at the real sample counts.

## 6. LLM judge: self-consistency aggregation calibrated with a controlled stub

Reproduce with:

```bash
./mvnw -pl services/ai-evaluator -am \
  -Dtest=JudgeCalibrationTest -Dsurefire.failIfNoSpecifiedTests=false test
```

`JudgeCalibrationTest` cannot measure a live judge -- no model API key is
configured in this environment -- so it measures the part that is code: the
k-sample aggregation in `ArchitectureEvaluationService` and the agreement
arithmetic in `AgreementMetrics`. The stub judge repeats the design's true band
80% of the time, flips to a neighbouring band 20%, and fails 5%, from a fixed
seed (20261211). Each of 200 designs is evaluated 5 times at k = 1, 3 and 5
(3 000 batches), and every batch is checked against its draws alone: a spread
is published exactly when a sample disagreed or a sample failed, the kept band
is the majority (ties to the worse band), and the spread's attempted / failed /
voted counts, distinct bands and min / max are what the draws imply. A batch
where every sample failed is checked separately: the evaluation is degraded and
publishes no spread, because there is no verdict to call unstable.

| k | batches | repeat agreement | unstable batches | kept = true band | tie batches |
| --: | --: | --: | --: | --: | --: |
| 1 | 1000 | 0.205 | 0.000 | 0.746 | 0 |
| 3 | 1000 | 0.545 | 0.559 | 0.873 | 95 |
| 5 | 1000 | 0.785 | 0.745 | 0.956 | 52 |

"Repeat agreement" is the fraction of designs whose five repeats all kept the
same, non-null band. The k=1 row has no unstable batches by construction: one
failed sample leaves no votes at all, so the batch is degraded rather than
flagged.

The same test cross-checks `AgreementMetrics` against contingency tables whose
kappa it computes independently from the marginals (a different path from the
utility's per-label loop), requiring 1e-9:

| table | n | observed | expected | delta |
| --- | --: | --: | --: | --: |
| 2x2 classic | 50 | 0.400000 | 0.400000 | 0 |
| 2x2 skewed | 30 | 0.666667 | 0.666667 | 0 |
| 5-band ordinal | 62 | 0.675393 | 0.675393 | 0 |

For the five ordinal bands (`strong`, `sound`, `needs work`, `at risk`, `not
viable`) the test also computes the quadratic-weighted kappa with
`w(i,j) = (i-j)^2/(K-1)^2`: **0.925926** (= 25/27, hand-computed) against
0.675393 unweighted. Partial credit for a neighbouring band moves the
coefficient from "substantial" to "almost perfect", which is the gap the
research matrix's §5.3 names: production still reports the unweighted value.

**Reading.** The aggregation's contract holds in every one of the 3 000
batches: no disagreement or failed sample went unflagged, no stable batch was
flagged, and every kept band matched the independently computed majority,
including every tie (95 at k=3, 52 at k=5). What the table also shows is that
the matrix's ">=90% repeat band agreement" is a statement about the judge's
per-sample noise, not about the aggregation: at a 20% flip rate k=3 reaches only
54.5% all-repeat agreement (k=5: 78.5%), while the kept band is the true band
87.3% / 95.6% of the time. A real judge with a lower flip rate would clear 90%;
this stub cannot, by construction.

**Decision: KEEP.** The aggregation flags every disagreement, keeps the
documented majority, and the agreement arithmetic matches independently
computed kappa to 1e-9 (weighted 25/27 exactly). The remaining calibration work
is external: a real judge's flip rate and human labels.

## 7. Deterministic evaluator: threshold and weight sensitivity

Reproduce with:

```bash
./mvnw -pl services/ai-evaluator -am \
  -Dtest=DeterministicEvaluatorSensitivityTest -Dsurefire.failIfNoSpecifiedTests=false test
```

`DeterministicEvaluatorSensitivityTest` scores a corpus of 47 distinct designs
(built from `Summaries`, spanning healthy, saturated, error-heavy, backlogged,
cache-failing, structurally weak, trace-incomplete and mixed runs, with several
designs deliberately near each threshold), then moves one component of
`Thresholds` at a time by +/-20% and compares the perturbed ordering with the
default one. The statistic is Spearman's rho with average ranks for ties (the
score is an integer, so ties are normal and must not be broken by corpus order),
and a design counts as a band crossing when its score moves between the verdict
bands strong (>= 85), sound (>= 70), needs work (>= 50) and at risk. Defaults:
p99 250 ms, error 1%, weights 35/30/18/35, backlog ratio 0.20, queue alert 100,
trace cap 60, trace penalty 15.

| parameter | rho -20% | rho +20% | bands -20% | bands +20% |
| --- | --: | --: | --: | --: |
| p99LatencyMs | 0.951 | 0.970 | 4 | 6 |
| peakErrorRate | 0.988 | 0.993 | 0 | 1 |
| latencyWeight | 0.991 | 0.995 | 3 | 2 |
| errorWeight | 0.999 | 0.992 | 0 | 2 |
| saturationWeight | 0.997 | 0.997 | 2 | 1 |
| backlogWeight | 0.988 | 0.993 | 5 | 1 |
| backlogSaturatingRatio | 0.997 | 0.996 | 1 | 1 |
| queueDepthAlert | 0.989 | 0.989 | 0 | 0 |
| incompleteTraceCap | 1.000 | 0.991 | 3 | 1 |
| incompleteTracePenalty | 1.000 | 1.000 | 0 | 0 |

**Reading.** Every parameter clears the matrix's 0.9 bar in both directions.
The least stable is `p99LatencyMs` (0.951 at 200 ms, 0.970 at 300 ms), and it
also produces the most band crossings: the 250 ms target is the one number the
ranking leans on hardest, because latency is the only penalty that applies per
component without a cap below twice the target. The weights themselves are far
from sensitive -- `latencyWeight` 0.991/0.995 and `backlogWeight` 0.988/0.993 --
so there is no evidence for retuning any of them. `queueDepthAlert` reorders
near-ties (0.989) but crosses no band: its fixed 8-point penalty is too small to
move a design across a boundary on its own. `incompleteTracePenalty` scores a
flat 1.000 because nothing in `DeterministicEvaluator` reads it -- it is declared
configuration with no effect, so the perfect correlation is vacuous rather than
evidence that 15 is a good value. Wire it into the cap arithmetic or remove it
before counting it as calibrated.

**Decision: KEEP.** No threshold or weight is over-sensitive under the
matrix's criterion, so the production defaults stay as they are. The sweep is
now a regression guard: a future weight change that makes the ranking depend on
one number will fail the test with the parameter's name.

## 8. Catalog search: relevance and latency

Reproduce with:

```bash
./mvnw -pl services/design-service -am \
  -Dtest=CatalogSearchRelevanceTest -Dsurefire.failIfNoSpecifiedTests=false \
  -Darchforge.test.postgres-url=jdbc:postgresql://localhost:15432/archforge \
  -Darchforge.test.postgres-user=archforge -Darchforge.test.postgres-password=archforge \
  -Duser.timezone=UTC test

MSYS_NO_PATHCONV=1 docker run --rm --network archforge_default \
  -v "$(pwd)/infrastructure/loadtest:/scripts:ro" \
  -e BASE_URL=http://api-gateway:8080 -e LOADTEST_VUS=150 \
  grafana/k6:latest run /scripts/api.js
```

`CatalogSearchRelevanceTest` seeds the real `problems/catalog.json` into an
isolated Postgres schema and queries through `ProblemService.list` -- the same
path the frontend uses -- with a hand-labelled fixture read from the catalog's
visible fields (title, summary, tags), not from what the query returns. P@10 is
over the returned prefix (a short list is not padded with non-relevant rows, so
a correct five-row tag filter scores 1.0); an empty result scores 0. R@10 is
against the full expected set, and "exact" is set equality, because precision
alone cannot see a query that returns a relevant subset.

| case | returned | P@10 | R@10 | exact |
| --- | --- | --: | --: | :-- |
| `q=cache` | [distributed-cache, ticketmaster, news-feed, rate-limiter, url-shortener] | 1.00 | 1.00 | yes |
| `q=caching` | [distributed-cache, ticketmaster, news-feed, rate-limiter, url-shortener] | 1.00 | 1.00 | yes |
| `q=queue` | [ticketmaster] | 1.00 | 1.00 | yes |
| `q=hashing` | [distributed-cache, url-shortener] | 1.00 | 1.00 | yes |
| `q=latency` | [url-shortener] | 1.00 | 1.00 | yes |
| `q=distributed` | [rate-limiter, distributed-cache] | 1.00 | 1.00 | yes |
| `q=payment` | [payment-ledger] | 1.00 | 1.00 | yes |
| `q=chat` | [chat-service] | 1.00 | 1.00 | yes |
| `q=video` | [video-streaming] | 1.00 | 1.00 | yes |
| `q=url` | [url-shortener] | 1.00 | 1.00 | yes |
| `tag=caching` | [distributed-cache, ticketmaster, news-feed, rate-limiter, url-shortener] | 1.00 | 1.00 | yes |
| `tag=consistency` | [payment-ledger, ticketmaster] | 1.00 | 1.00 | yes |
| `tag=hashing` | [distributed-cache, url-shortener] | 1.00 | 1.00 | yes |
| `tag=cdn` | [video-streaming, news-feed] | 1.00 | 1.00 | yes |
| `tag=queueing` | [ticketmaster] | 1.00 | 1.00 | yes |
| `tag=fan-out` | [news-feed] | 1.00 | 1.00 | yes |

Capacity, k6 `api.js` inside the compose network, one account per VU. The first
table is the recorded LIKE baseline; the second is the same profile after V11
(the generated tsvector, GIN index and ranked query):

| VUs | requests | failures | p95 catalog | p95 problem | p95 leaderboard | overall p95 |
| --: | --: | --: | --: | --: | --: | --: |
| 100 | 4 200 | 0% | 137.61 ms | 96.29 ms | 67.33 ms | 109.64 ms |
| 150 | 6 398 | 0% | 47.75 ms | 30.97 ms | 27.04 ms | 44.42 ms |

| VUs | requests | failures | p95 catalog | p95 problem | p95 leaderboard | overall p95 |
| --: | --: | --: | --: | --: | --: | --: |
| 100 | 4 256 | 0% | 90.06 ms | 43.14 ms | 30.92 ms | 68.21 ms |
| 100 (repeat) | 4 280 | 0% | 21.79 ms | 17.55 ms | 13.20 ms | 22.36 ms |
| 150 | 6 430 | 0% | 15.53 ms | 11.71 ms | 9.91 ms | 14.74 ms |

Every k6 threshold passed on every run (catalog p95/p99, problem and
leaderboard p95/p99, request failure rate). The 90.06 ms row is host
contention, not query cost: an old-build run immediately before the rebuild
measured catalog p95 25.24 ms on the same machine, and the repeat lands at
21.79 ms. Numbers on this shared Docker VM vary run to run -- an earlier pair
of baseline runs under a competing container reported 348.04 ms and 2.12 s --
so the repeat and the 150-VU run are the honest after numbers.

**Reading.** Relevance is now complete: 16 of 16 labelled cases are exact, up
from 12, and P@10 is 1.0 on every non-empty result. The four under-returns are
gone for the right reasons -- `cache`/`caching` meet on the stemmed lexeme,
`queue` finds the `queueing` tag, and `hashing` finds both tagged problems --
while the trigram half still answers partial words that stemming would miss.
No case returns an irrelevant row, and the tag filter is unchanged and exact.
Latency still clears the 250 ms target with room at both 100 and 150 VUs.

**Decision: KEEP.** V11 adds a generated `tsvector` over title (A), tags (A) and
summary (B) with a GIN index; the catalog query ORs `search_vector @@
websearch_to_tsquery('english', q)` with the trigram `LIKE` and orders by
`ts_rank_cd`, then `updatedAt`. It closes every recorded relevance gap at no
measured latency cost, and the column is additive: existing inserts and the
tag/status/author filters keep working unchanged.

## 9. Frontend: LCP and duplicate in-flight requests

Reproduce with:

```bash
# Production build of the frontend on the host; the API gateway stays in compose.
cd frontend && npm run build
PORT=3210 HOSTNAME=127.0.0.1 API_GATEWAY_URL=http://localhost:8080 \
  node .next/standalone/server.js

# In another shell, signed in as a real account, three runs per page.
FRONTEND_URL=http://localhost:3210 \
ARCHFORGE_USER=... ARCHFORGE_PASSWORD=... \
  node infrastructure/loadtest/frontend-lcp.mjs
```

`frontend-lcp.mjs` launches headless Chrome (`--headless
--force-device-scale-factor=1 --window-size=1440,900`), drives it over CDP with
Node's built-in WebSocket, signs in through the same-origin proxy
(`POST /api/v1/auth/login`) and writes the session exactly as
`session-store.ts` does (`archforge.session` holds JSON with the Bearer token
and username). Per page it records the navigation timings and the last Largest
Contentful Paint entry from a `PerformanceObserver` injected with
`Page.addScriptToEvaluateOnNewDocument`, and counts a duplicate as a URL
requested again while the first request is still pending
(`Network.requestWillBeSent` against `loadingFinished`/`loadingFailed`).

The frontend is served from the host, not from `archforge-frontend-1`, because
Docker Desktop's Windows port proxy stalls a fresh connection for ~30 s
(section 2's outliers) and a stalled chunk would be recorded as LCP. API calls
still cross to the gateway through the Docker hop, which is why the sign-in
step retries like the app does. Two independent rounds, three runs per page,
browser cache cleared before each run; all times in milliseconds.

| Page | LCP runs, round 1 | Median | LCP runs, round 2 | Median | DCL / load, six-run median | Duplicate in-flight |
| --- | --- | --: | --- | --: | --: | --: |
| `/` | 44 / 120 / 200 | 120 | 40 / 44 / 152 | 44 | 22 / 51 | 0 of 6 runs |
| `/problems` | 36 / 40 / 48 | 40 | 36 / 72 / 92 | 72 | 24 / 50 | 0 of 6 runs |
| `/problems/url-shortener` | 132 / 152 / 720 | 152 | 140 / 160 / 236 | 160 | 36 / 56 | 0 of 6 runs |
| `/profile` | 44 / 136 / 136 | 136 | 124 / 172 / 180 | 172 | 21 / 48 | 0 of 6 runs |

Zero duplicate in-flight requests on every URL of every run, and zero repeats
(the same URL fetched again after the first finished). The account is the
bootstrap admin: the catalog is seeded, it had three designs created for this
run, and no scored runs, so the profile tables are empty.

**Reading.** Every page is far under the 2.5 s criterion: the worst median is
172 ms and the worst single run 720 ms, whose 496 ms DCL is the problem-detail
API call on a cold connection rather than render work. The resources per page
are all distinct URLs -- `/` loads designs + scenarios, `/problems` the catalog
+ stats, `/problems/url-shortener` the problem + leaderboard + discussion,
`/profile` the profile + the editor's `/auth/me` -- so there is no duplicate
request for a cache to remove. The hook's remaining gap is that it has no
cross-component cache: if a page ever mounts two consumers of one resource,
both would fetch. That is hypothetical today, not measured.

**React Flow warning.** In `next dev` under React 19 StrictMode,
`/designs/{id}` logs `[React Flow]: It looks like you've created a new
nodeTypes or edgeTypes object...` twice; the production build logs nothing.
The object is already hoisted: `const nodeTypes = { component: ComponentNode }`
is module scope in `SystemDesignCanvas.tsx`, outside the component.
`@reactflow/core`'s `useNodeOrEdgeTypes` warns when the key set equals the
previous `useMemo` result, and StrictMode deliberately double-invokes that memo
on mount, so any `nodeTypes` object warns in development. Memoizing further
cannot silence it; the library upgrade already tracked in
`FEATURE_RESEARCH.md` §9.3 is the real fix.

**Decision: KEEP.** The custom hook already meets the entry's criterion on the
four main pages, so TanStack Query's dedupe would remove nothing that was
measured. Revisit when a page mounts two consumers of the same resource.

## 10. Auth: token codec throughput and session properties

Reproduce with:

```bash
./mvnw -pl services/contracts -am \
  -Dtest=JwtCodecBenchmarkTest -Dsurefire.failIfNoSpecifiedTests=false test
```

`JwtCodecBenchmarkTest` times `JwtCodec.issue`/`verify` against a reference HS256
codec written in the test with `javax.crypto.Mac` and `Base64`: the same Jackson
payload write/read, Base64url without padding, constant-time signature compare
and 30-second expiry skew, without JwtCodec's defensive checks and with the
constant header encoded once. Both sides are first checked to produce a
byte-identical token for the same claims and to read back equal claims, so the
two loops do the same job on the same input. Per operation: 20 000 warmup calls,
then 11 paired rounds of 100 000 calls per implementation, alternating which
goes first; the ratio is computed from the summed thread CPU time, because wall
time on this shared machine varied by more than the 10% the matrix's rule turns
on (the same verify loop measured 217k and 416k ops/s in consecutive runs),
while CPU time does not. Microseconds per op is the reciprocal.

Nimbus is not on the classpath: no pom in the repository declares an
OAuth2/JOSE starter, `dependency:tree` for `services/contracts` and
`services/api-gateway` contains no `com.nimbusds` artifact, and the local Maven
repository has none either, so it cannot be resolved offline. The Nimbus
sign/verify row is therefore pending. The Mac + Base64 reference is a lower
bound on what any library costs, because Nimbus does strictly more.

Recorded run before the optimization (the numbers the EVALUATE rested on):

| implementation | issue ops/s | us/op | verify ops/s | us/op |
| --- | --: | --: | --: | --: |
| JwtCodec (hand-rolled) | 492 308 | 2.031 | 488 889 | 2.045 |
| Mac + Base64 reference | 563 200 | 1.776 | 537 405 | 1.861 |
| ratio codec/reference | 0.874 | | 0.910 | |

Four runs of the old code gave issue ratios **0.82 / 0.86 / 0.87 / 0.98** and
verify ratios **0.96 / 0.89 / 0.94 / 0.91**: within roughly +/-10% of each other,
reference never clearly slower. The matrix's strict rule -- keep when JwtCodec
is at least 0.9x the reference on both operations -- was not reliably met on
issue (median ~0.87); verify sat at the boundary (~0.92).

Recorded run after the optimization (header encoded once, Jackson's payload
bytes handed straight to the encoder, signing input assembled as bytes):

| implementation | issue ops/s | us/op | verify ops/s | us/op |
| --- | --: | --: | --: | --: |
| JwtCodec (hand-rolled) | 634 234 | 1.577 | 537 405 | 1.861 |
| Mac + Base64 reference | 697 030 | 1.435 | 541 538 | 1.847 |
| ratio codec/reference | 0.910 | | 0.992 | |

Six runs of the new code gave issue ratios **0.89 / 0.91 / 0.92 / 0.92 / 0.98 /
1.01** (median **0.92**) and verify ratios **0.88 / 0.90 / 0.93 / 0.96 / 0.98 /
0.99** (median **0.95**); the old code re-run in the same session gave issue
0.84 / 0.91 / 0.92 and verify 0.83 / 0.90 / 0.94. Individual runs still straddle
the line -- the benchmark's spread is roughly +/-10% -- but both medians now
clear 0.9, and no run is far below it.

**Reading.** The medians moved on both operations (issue ~0.87-0.91 -> 0.92,
verify ~0.92 -> 0.95), which is the size the earlier reading predicted for the
two removed allocations: the constant `{"alg":"HS256","typ":"JWT"}` header was
re-encoded on every call, and Jackson's payload bytes became a String only to be
re-encoded as UTF-8. The remaining difference from the reference is JwtCodec's
defensive checks, branches on a two-microsecond operation. No measurement now
supports swapping in a JWT library for throughput: the plain codec, which does
less than Nimbus, is at parity, and Nimbus parses a JOSE header, resolves keys
and validates claims on top of that.

**Decision: KEEP.** The recorded proposal was executed and re-measured; both
medians are >= 0.9x the plain reference (issue 0.92, verify 0.95), so the
throughput rule keeps the hand-rolled codec. The Nimbus comparison remains
pending until the dependency is available offline -- and since Nimbus does
strictly more than the reference, it cannot be assumed faster than what was
measured.

**Security properties asserted alongside (all hold):**

- The frontend never writes the session to `localStorage`:
  `frontend/tests/defects.test.mjs`, *"the session store reads and writes
  sessionStorage, never localStorage"* strips comments from
  `lib/session-store.ts`, asserts no `localStorage` in the remaining code and
  `window.sessionStorage`, and reads the entry through a `window` whose
  `localStorage` getter throws if touched.
- A 401 clears only the matching credential (`frontend/tests/api.test.mjs`):
  *"a 401 on a bearer request clears the stored session"*, *"a stale 401 does
  not clear a newer session"* and *"endSession clears exactly when the stored
  credential matches, over generated pairs"* (50 generated pairs).
- The gateway rejects unauthenticated requests (`GatewaySecurityTest`):
  `identityHeadersAndInvalidCredentialsCannotAuthenticate` (spoofed `X-User-Id`
  and a wrong Basic credential are 401 on both HTTP and the WebSocket route),
  `aForgedOrExpiredBearerTokenIsRejected` (garbage, expired and foreign-signed
  tokens), `healthIsPublicButActuatorRoutesRequireAnAdministrator` (actuator
  401 without a credential, 403 for a user, refresh denied even for an admin)
  and `adminApiRejectsOrdinaryUsersAndRoutesAuthorizedOperators`. On the
  servlet side `JwtAuthenticationFilterTest.anInvalidOrForeignTokenLeavesTheRequestUnauthenticated`
  and `withoutAConfiguredSecretNothingIsAuthenticated`. No unauthenticated pass
  is expected by any of them.

## 11. Failure injection: category, count, determinism and blast radius over generated topologies

Reproduce with:

```bash
./mvnw -pl services/simulation-engine -am \
  -Dtest=FailureInjectionPropertyTest -Dsurefire.failIfNoSpecifiedTests=false test
```

`FailureInjectionPropertyTest` generates 1 000 topologies from a fixed seed --
one to twenty nodes, each type drawn from all of `NodeType`, random acyclic
edges at 30% density -- and for every `ScenarioType` and two seeds (1 and 42)
checks the failure plan against expectations derived independently of the
injector: the failed node's category (a cache is storage by `NodeType` but not
for a database scenario), the count rule `min(N, max(1, ceil(fraction * N)))`
for N resolved targets, the reachability closure recomputed from the edge list
(and `blastRadius` = distinct direct dependents), same-seed plan equality, and
that `FailureTarget.NONE` and an empty graph fail nothing. The corpus is also
asserted to cover every `NodeType` and, for every injecting scenario, at least
one graph each with 0, 1 and N>1 matching nodes.

Table over 1 000 graphs x 2 seeds per scenario. Matching = non-observability
nodes of the scenario's category, summed over the 2 000 runs; failed = planned
failures, summed; widened = runs where the category matched nothing and the
plan widened to other components:

| scenario | runs | matching nodes | failed nodes | widened runs | violations |
| --- | --: | --: | --: | --: | --: |
| normal | 2 000 | 0 | 0 | 0 | 0 |
| traffic_spike | 2 000 | 0 | 0 | 0 | 0 |
| flash_sale | 2 000 | 0 | 0 | 0 | 0 |
| traffic_drop | 2 000 | 0 | 0 | 0 | 0 |
| service_failure | 2 000 | 4 530 | 2 050 | 332 | 0 |
| database_overload | 2 000 | 3 092 | 2 322 | 558 | 0 |
| cache_failure | 2 000 | 1 476 | 2 560 | 1 032 | 0 |
| kafka_consumer_failure | 2 000 | 1 576 | 2 472 | 976 | 0 |
| network_degradation | 2 000 | 3 116 | 2 230 | 514 | 0 |
| region_failure | 2 000 | 3 092 | 2 592 | 558 | 0 |
| total | 20 000 | 16 882 | 14 226 | 3 970 | 0 |

**Reading.** Zero violations across 20 000 plans: every plan's count is the
ceiling rule, every failed node is in the scenario's category whenever the
graph has one, every blast radius equals the independently computed closure,
and the same seed reproduces the ordered plan. For the 3 970 widened runs the
failed-node total can exceed the matching-node total (`cache_failure` 2 560 vs
1 476; `kafka_consumer_failure` 2 472 vs 1 576): the injector deliberately
widens to interior components when the requested category is absent, so those
runs still fail something and the count is taken over the widened set. That is
also the one place where the research matrix's original wording -- "no failure
when none match (with a warning)" -- was wrong about the code: a graph with no
database still gets a `database_overload` failure, because a run labelled as a
database test that broke nothing measures nothing. The only 0-matching case
that fails nothing is a graph of observability nodes alone (nothing a caller
could observe), and the injector returns an empty plan rather than throwing.
`FailureInjectorTest.widensWhenNothingMatches` pins the same contract by hand.

**Fix: shuffle instead of sorting by a random key.** Site selection used to order
the targets with `shuffled.sort(Comparator.comparingInt(target -> random.nextInt()))`.
A comparator must be a pure function of the elements it compares: TimSort is free
to compare the same pair repeatedly and relies on the answers agreeing. This one
consumed the random source, so it answered differently each time the same pair
came back, and TimSort aborted with:

```text
java.lang.IllegalArgumentException: Comparison method violates its general contract!
```

Reproduced on the pre-fix line in 1 of 100 sorts of 40 targets (first at seed 90),
and reliably in the new 500-target regression test with the old line restored. On
a large graph the exception escapes `FailureInjector.plan` and aborts the whole
simulation run.

The line is now `Collections.shuffle(shuffled, random)` (Fisher-Yates): exactly one
draw per position, uniform over permutations, and still reproducible for a given
seed because it consumes the same `Random` sequence every time. The permutation for
a given seed changes -- it has to, the old one was a function of TimSort's
comparison order -- but the contract does not: same seed, same ordered plan;
different seeds, different selections.

`FailureInjectionPropertyTest.ceilingSizedPlansNeverThrow` is the regression guard:
three 500-node graphs (the configured `MAX_NODES`), every node a compute target so
the shuffle always sees the full 500 elements, 100 seeds each, asserting no throw,
same-seed plan equality, and that orders differ across seeds. It runs in about 2 s.

One existing test needed its sample fixed, not its property:
`selectionIsSeedDrivenAndCoversThePopulation` used seeds 1..40, and
`java.util.Random`'s first draws for consecutive small seeds are correlated enough
that under Fisher-Yates no permutation put service `f` in the top 3 -- `(5/8)^40`
would be the probability if those draws were independent. It now draws 40 seeds
from a seeded `Random` across the long range, which is what "seed-driven coverage"
actually means.

**Before/after.** Before: the sort could throw (1 in 100 at 40 targets) and did in
the 500-node guard. After: `./mvnw -pl services/simulation-engine -am test` is
green, 270 tests, 0 failures.

**Decision: KEEP.** The plan is deterministic and its category, count and
blast-radius rules hold on every generated topology, so the decision stays as
the matrix records it. The property test is now the regression guard: a change
to selection, rounding or propagation fails with the graph's node types and
edges in the message.

## 12. Canvas convergence: two-client edit sequences against the revision CAS

Reproduce with (a MongoDB URI reuses the running fleet; without it the test
starts an isolated Testcontainers MongoDB, as the existing CAS test does):

```bash
./mvnw -pl services/design-service -am \
  -Dtest=CanvasConvergencePropertyTest -Dsurefire.failIfNoSpecifiedTests=false \
  -Darchforge.test.mongo-uri='mongodb://archforge:archforge@localhost:17017/archforge?authSource=admin' \
  -Duser.timezone=UTC test
```

`CanvasConvergencePropertyTest` runs 1 000 randomised sequences of two clients
editing one canvas through the real `CanvasRepository.compareAndSetRevision`
(`findAndModify` with the revision in its query). Each sequence is 4-12
operations: a client edits and autosaves, retries whatever it still holds, or
reloads the stored document; a refused save is immediately retried after a
reload, which is the documented client recovery. After every operation the test
checks that an accepted write advanced the revision by exactly one and stored
exactly the writer's document, and that a refused write was a real revision
mismatch with the stored document unchanged. At the end it checks revision =
1 + accepted writes and document = last accepted write. Seed 20261211, so a
failure reproduces the same sequence.

| sequences | ops per sequence | accepted writes | refused writes | reload + retry recoveries | divergent final states | lost updates |
| --: | --: | --: | --: | --: | --: | --: |
| 1 000 | 4-12 | 6 707 | 2 713 | 2 713 | 0 | 0 |

The same numbers came from a run against the fleet MongoDB over the Docker
network and from the host run above (18.07 s): the sequence is seeded and the
CAS is deterministic.

**Reading.** The design is last-writer-wins with an explicit conflict, not a
CRDT, and "convergent" here means the persisted document is always exactly one
client's last accepted write: never a merge of two, never a silently
overwritten newer one. That held in all 1 000 sequences. The 2 713 refusals were
all real conflicts -- the stored revision differed from the one the write was
based on, the document still equalled the previous accepted write -- and every
one of them was recovered by reloading and retrying. The WebSocket session in
`services/canvas-session` is a broadcast cache with a cooperative lock, so a
client that ignores the lock can still display a stale or foreign frame, but it
cannot persist over somebody else's revision: the CAS refuses the write. A
CRDT would merge both edits instead of refusing one; that is a different
product decision (both edits survive, with merge semantics to define), not a
correctness fix for this contract. Multi-process atomicity of the same CAS is
pinned separately by
`ConditionalTopologyWriteTest.concurrentConditionalWritesHaveExactlyOneWinner`.

**Decision: KEEP.** Zero divergent final states over 1 000 two-client
sequences: last-writer-wins with explicit conflict converges on the persisted
document, and the refusal plus reload is the recovery path the API already
documents. The property test is the regression guard -- dropping the revision
predicate, returning a stale post-image or merging two documents fails it at
the operation that caused it.



## 13. Workload generation: every scenario against its declared extreme, integral and hold

Reproduce with:

```bash
./mvnw -pl services/simulation-engine -am \
  -Dtest=WorkloadProfileTest -Dsurefire.failIfNoSpecifiedTests=false test
```

`WorkloadProfileTest` now holds the scenario contract over every
`ScenarioType` at durations 10, 60 and 600 s and at tick lengths 1 s (the
engine default) and 0.5 s. Four parameterized tests per scenario:

- **Declared extreme.** The profile's extreme is the peak for a burst, the
  trough for a collapse, and the peak for a scenario declared at 1.0, and it
  must equal `ScenarioType.getExtremeLoadMultiplier()` times the graph's own
  nominal rate (100 rps for the deep-chain fixture). The sampled extreme is
  allowed one ramp tick of slack, because a ramp reaches its end value only at
  the instant the phase ends and a run reads the rate once per tick; the
  steepest ramp per tick is derived from the phases.
- **Band.** Every sampled multiplier stays in
  `[0, max(declared, 1.0)]` -- a collapse legitimately starts at baseline on
  its way down, so its bound cannot be the trough alone.
- **Integral.** The area under the phase list (trapezoids for ramps,
  rectangles for holds) equals the sum of per-tick arrivals. For the
  tick-average arrivals (a linear phase's exact mean) this holds directly; for
  the engine's left-endpoint sampling it holds after the exact half-tick-per-
  ramp correction, derived in the test.
- **Hold.** A trailing flat phase holds its target throughout, and every
  profile holds its last rate past the end (`multiplierAt(end + 10 000)`), which
  matters for the failure shapes: their profile is 60 s, so a 600 s run is
  540 s of hold.

There is no seed to vary: the generator draws nothing random. Determinism is
therefore asserted as input determinism -- the same scenario and duration give
an equal profile -- and the shape is also asserted identical across two graphs
of different nominal capacity (single service 1 000 rps vs deep chain 100 rps),
which is the multiplier design's core claim.

Table at duration 60 s (every shape spans exactly 60 s there), nominal
100 rps, so counts are in requests. "Observed" is the peak, or the trough for
the collapse. "Half-tick term" is `tick/2 * sum(end - start)` over ramp phases.

| scenario | declared | observed extreme | integrated | summed, 1 s left | half-tick term | hold |
| --- | --: | --: | --: | --: | --: | --- |
| normal | 1.0 | 1.0 | 4 775.0 | 4 755.0 | 20.0 | ok |
| traffic_spike | 5.0 | 5.0 | 11 225.0 | 11 190.0 | 35.0 | ok |
| flash_sale | 10.0 | 10.0 | 17 300.0 | 17 260.0 | 40.0 | ok |
| traffic_drop | 0.1 | 0.1 (trough) | 3 825.0 | 3 815.0 | 10.0 | ok |
| service_failure | 1.0 | 1.0 | 5 350.0 | 5 335.0 | 15.0 | ok |
| database_overload | 3.0 | 3.0 | 10 350.0 | 10 340.0 | 10.0 | ok |
| cache_failure | 1.0 | 1.0 | 5 350.0 | 5 335.0 | 15.0 | ok |
| kafka_consumer_failure | 1.0 | 1.0 | 5 350.0 | 5 335.0 | 15.0 | ok |
| network_degradation | 1.0 | 1.0 | 5 350.0 | 5 335.0 | 15.0 | ok |
| region_failure | 1.0 | 1.0 | 5 850.0 | 5 840.0 | 10.0 | ok |

**Reading.** Zero violations across 10 scenarios x 3 durations x 2 tick
lengths: every scenario reaches exactly its declared extreme and never
overshoots it, every profile holds where it says it holds, and the integrated
count matches the summed arrivals with a worst residual of 3e-12 requests
against a 1e-6 tolerance. The one expectation that had to be corrected is the
naive `sum(arrivals) == integral`: a left Riemann sum of a ramp is short by
exactly half a tick's rise per ramp (the engine samples at tick starts), so the
test asserts the exact correction instead of bending a profile to make the
bare equality pass. The observed extremes also show why the warmup is excluded
from the reported peak/trough: a run always opens by ramping up from a fraction
of capacity (0.2-0.8x here), so a raw minimum cannot tell a deliberate 0.1x
collapse from that ramp -- `traffic_drop`'s reported trough is its real
collapse, not its warmup.

**Decision: KEEP.** All ten declared profiles match their declarations, so no
profile was changed. The property test is now the regression guard: a wrong
phase level, a ramp read backwards, a boundary that double-counts, or a
past-the-end drop to zero each fails it with the scenario and duration named.

## 14. Graph validation: cost at the legal limits and finding uniqueness

Reproduce with:

```bash
./mvnw -pl services/graph-compiler -am \
  -Dtest=TopologyValidationBenchmarkTest -Dsurefire.failIfNoSpecifiedTests=false test
```

`TopologyValidationBenchmarkTest` runs the production `TopologyValidator` with
every validator over three shapes. The **maximum legal** shape is 500 nodes and
exactly 2 000 edges, every node carrying a config at the documented entry budget
(32 entries, 3 840 characters, under the 4 096-byte cap); edges only point
forward, so it is a DAG, and it deliberately contains a dead subsystem -- 100
nodes connected to each other but with no path from the only entry point -- so
the run produces a hundred distinct warnings and a de-duplication defect would
show. The **long chain** is 500 nodes in one path, the deepest legal shape for
the recursive parts. The **fully connected** shape is 45 nodes with every
ordered pair as an edge (1 980, the densest under the cap); it is cyclic by
construction, so validation ends in a bounded rejection. Each shape is warmed
up for 200 validations and timed over 1 000; percentiles are nearest-rank over
the sorted nanosecond times, all times in milliseconds.

| shape | nodes | edges | findings | p50 | p95 | p99 | max |
| --- | --: | --: | --: | --: | --: | --: | --: |
| maximum legal | 500 | 2 000 | 101 | 2.292 | 3.533 | 4.316 | 15.347 |
| long chain | 500 | 499 | 2 | 0.489 | 1.575 | 2.242 | 2.927 |
| fully connected | 45 | 1 980 | 10 | 0.396 | 0.742 | 0.895 | 2.420 |

**Reading.** The maximum legal topology's p99 is 4.32 ms against the 50 ms
criterion -- 11.6x headroom -- so the limits are not near any cost cliff, and
the 15.35 ms worst run is a single outlier rather than a tail (p95 is 3.53 ms).
The chain shows the depth cost is negligible at the legal depth, and the dense
rejection stays under a millisecond at p99 because the cycle search is bounded
at 10 reports. Finding uniqueness is exact on every shape: the 101 findings of the
maximum case (100 `UNREACHABLE_NODE` plus one `SINGLE_NETWORK_NODE`), the two
of the chain and the ten cycle findings of the dense graph are all distinct by
(field, code, message) -- collecting every finding into one result instead of
failing fast never emits the same one twice. A repeat inside the full module
suite measured p99 4.69 ms (maximum legal), 3.86 ms (chain) and 1.25 ms
(dense): run-to-run noise on the shared machine, same conclusion.

**Decision: KEEP.** The multi-stage validator is cheap at the documented limits
and its one-round-trip reporting is duplicate-free, so no validator was changed.
The benchmark is the regression guard: a validator that starts reporting the
same finding twice, or a validation path that crosses the 50 ms p99 budget at
500 nodes / 2 000 edges, fails it.

## 15. Cycle detection: bounded cost at the limits and completeness against full enumeration

Reproduce with:

```bash
./mvnw -pl services/graph-compiler -am \
  -Dtest=CycleDetectionBenchmarkTest -Dsurefire.failIfNoSpecifiedTests=false test
```

`CycleDetectionBenchmarkTest` drives the production `CycleDetector` over three
kinds of shape. **Timed shapes** (warmed up 50 runs, then 500 timed runs,
nearest-rank percentiles): the 500-node chain; a 500-node / 2 000-edge forward
DAG at the legal edge cap; a 500-node chain with a back edge and a skip edge
every 25 nodes (10 cycles, one giant strongly connected component); and a
30-node strongly connected graph with cyclomatic number 50 (79 edges), which
must stop at the 10-cycle cap. **Completeness corpus**: 600 seeded random
graphs (2-7 nodes, edge density 0.2 / 0.35 / 0.5 / 0.75) where an exhaustive DFS
over every simple cycle -- the complete set Johnson's algorithm produces -- is
cheap enough to be the independent reference. Each reported cycle is checked to
be a real elementary cycle that closes, and each is compared with the reference:
a reported cycle must exist, and when the complete set has at most the cap's 10
cycles the detector must have reported all of them.

The first run is the old global-visited DFS, the second the Johnson enumeration
that replaced it:

| shape | nodes | edges | reported | p50 | p95 | p99 | max |
| --- | --: | --: | --: | --: | --: | --: | --: |
| old DFS: chain | 500 | 499 | 0 | 0.272 | 0.606 | 0.882 | 4.789 |
| old DFS: forward DAG | 500 | 2 000 | 0 | 0.403 | 0.601 | 0.891 | 46.136 |
| old DFS: cyclic blocks | 500 | 537 | 10 | 0.546 | 1.578 | 2.535 | 6.271 |
| Johnson: chain | 500 | 499 | 0 | 0.423 | 0.899 | 1.160 | 2.631 |
| Johnson: forward DAG | 500 | 2 000 | 0 | 0.905 | 1.495 | 2.006 | 3.391 |
| Johnson: cyclic blocks | 500 | 537 | 10 | 7.587 | 10.821 | 12.124 | 15.433 |
| Johnson: dense, cyclomatic 50 | 30 | 79 | 10 | 0.051 | 0.066 | 0.082 | 0.151 |

All times in milliseconds. The dense row was added after the replacement, so
the old DFS has no number for it; its output was already capped at 10.

| completeness corpus | graphs | complete set under the cap | graphs reported incompletely | distinct cycles missed |
| --- | --: | --: | --: | --: |
| old DFS | 600 | 454 | 83 | 196 |
| Johnson | 600 | 454 | 0 | 0 |

The corpus is the same seeded one (20261211) in both runs, so the 454 is the
same set of graphs.

**Reading.** The old DFS was fast but wrong about its own contract. It always
finds at least one cycle -- a directed graph is cyclic exactly when its DFS
produces a back-edge, which is why validation never accepted a cyclic graph --
but a vertex reached first through one branch is never re-entered from another,
so 18% of the graphs whose complete cycle set fits under the cap lost at least
one distinct cycle. On a three-node complete graph it reported 3 of the 5
cycles. The user fixes what is shown, resubmits, and only then sees the next one:
the same one-per-submission defect that multi-stage validation already removed.
Johnson's enumeration is complete by construction, and the re-measurement shows
zero missed cycles on the same corpus.

The cost is Johnson's per-root SCC phase before the bounded circuit: on the
500-node shape that is one giant component with only ten cycles, p99 rises from
2.54 to 12.12 ms (4.8x) because every root does a reachability pass over its
component. That is still 4.1x inside the 50 ms criterion, and the acyclic shapes
stay at 1.2-2.0 ms. The dense case is 0.1 ms because the cap stops the
enumeration after ten cycles, which is the bound doing its job.

**Decision: KEEP, with the enumeration replaced.** The bounded, canonical list
is the right product shape; the global-visited DFS was not a correct way to fill
it. The enumeration is now Johnson's algorithm, its output is complete up to the
cap, and the test is the regression guard: a detector that misses a distinct
cycle under the cap, reports a cycle that does not exist, or crosses the 50 ms
p99 budget at 500 nodes fails it.

## 16. Topological scheduling: order independence and cost at 500 nodes

Reproduce with:

```bash
./mvnw -pl services/graph-compiler -am \
  -Dtest=TopologicalSortBenchmarkTest -Dsurefire.failIfNoSpecifiedTests=false test
```

`TopologicalSortBenchmarkTest` drives the production `TopologicalSorter` over
three 500-node shapes, each rebuilt from scratch for every sample so no object
or identity hash survives between runs: a **chain** (one path, the deepest
shape), a **fan-out** (one root feeding 499 leaves, so 499 nodes are ready at
once and the priority queue's tie-break runs on every poll) and a **random DAG**
(500 nodes, 1 998 forward edges -- the legal cap is 2 000 -- seeded so the shape
is identical in every JVM). Determinism is 1 000 reconstructions per shape with
the node and edge declaration order shuffled, each order compared with the
first; the plan's "separate JVMs" is also done literally: three child JVMs per
shape print their order and it is diffed against the parent's reference,
because hash iteration order can differ between JVM runs even when it cannot
within one. Cost is 200 warmup sorts then 1 000 timed, nearest-rank percentiles;
the graph is built once outside the timed region because this entry is the
sort, and construction is measured under its own entry. All times in
milliseconds.

| shape | nodes | edges | p50 | p95 | p99 | max |
| --- | --: | --: | --: | --: | --: | --: |
| chain | 500 | 499 | 0.167 | 0.237 | 0.459 | 2.586 |
| fan-out | 500 | 499 | 0.278 | 0.450 | 0.837 | 1.240 |
| random DAG | 500 | 1 998 | 0.415 | 0.806 | 1.316 | 1.979 |

| shape | shuffled reconstructions | fresh JVMs | order mismatches |
| --- | --: | --: | --: |
| chain | 1 000 | 3 | 0 |
| fan-out | 1 000 | 3 | 0 |
| random DAG | 1 000 | 3 | 0 |

**Reading.** The order is a function of the graph alone: 3 000 reconstructions
with shuffled declaration order and nine independent JVMs produced zero
mismatches, so the `PriorityQueue` tie-break, not `HashMap` iteration order or
input order, decides the result. The order is also exactly right, not merely
stable -- the chain comes out `n0..n499`, and the fan-out is the root followed
by the 499 leaves in lexicographic id order, which is the tie-break observed
directly. The cost is a fraction of a millisecond at the 500-node limit: the
worst p99 is the random DAG's 1.32 ms against the 5 ms criterion (3.8x
headroom), the chain is 0.46 ms, and the widest ready set -- the case that
would expose a linear scan in place of the heap -- is 0.84 ms. Even the single
worst run of any shape (2.59 ms, chain) is inside the budget, so the one-priority-
queue claim holds with room for noise on a shared machine.

**Decision: KEEP.** Determinism is a product requirement (reproducible
evaluation) and it is now measured across input order and JVM identity, while
the cost stays far under the criterion; no alternative was adopted. The test is
the regression guard: a sort that starts depending on insertion or hash order,
that loses the id tie-break, or that crosses the 5 ms p99 budget at 500 nodes
fails it.

## 17. Graph metrics: exact reachable counts and depth at the legal limit

Reproduce with:

```bash
./mvnw -pl services/graph-compiler -am \
  -Dtest=GraphMetricsBenchmarkTest -Dsurefire.failIfNoSpecifiedTests=false test
```

`GraphMetricsBenchmarkTest` drives the production `GraphMetricsCalculator` over
three shapes at 125, 250 and 500 nodes -- 500 is `SchemaValidator`'s legal
maximum, so the doubling window is the whole range the platform can produce. The
**chain** is the shape where a materialised closure is quadratic (every node's
reachable set is its whole prefix); the **star** is one root feeding every other
node, the widest adjacency list; the **layered** DAG is a root, every remaining
node in one middle rank and a sink, the diamond where memoised unions share work.
Edges at the three sizes: chain and star 124 / 249 / 499, layered 246 / 496 / 996.

Two groups are timed because they are two production calls: `calculate` (the
per-node metrics, called by `GraphCompiler`) and the graph-level trio
`calculateGraphDepth` + `calculateGraphBreadth` + `findCriticalPath` (called
together by `GraphMetadataGenerator`). Each size is warmed up for 200 rounds and
timed over 400, alternating the three sizes call by call so every size is
sampled in the same machine state; percentiles are nearest-rank per-call times.
The ratio is the p25 per-call time -- the fastest quarter is the part least
disturbed by the machine -- and the test asserts 3.0x per doubling. A quadratic
algorithm is 4x, and the previous implementation measured 3.9x; the matrix's
2.5x target is what the fixed code measures on a quiet machine (1.79-2.31x), but
a loaded machine pushes the longest call to 2.9x, which no statistic removes, so
the asserted bound is the one that still detects the quadratic signature.

| group | shape | p50 125 | p50 250 | p50 500 | ratio 125 -> 250 | ratio 250 -> 500 |
| --- | --- | --: | --: | --: | --: | --: |
| calculate | chain | 0.0979 | 0.2009 | 0.4334 | 2.02x | 2.31x |
| calculate | star | 0.0926 | 0.1840 | 0.3961 | 2.03x | 2.13x |
| calculate | layered | 0.0788 | 0.1638 | 0.3603 | 1.99x | 2.19x |
| graph-level | chain | 0.0966 | 0.1896 | 0.4232 | 1.96x | 2.24x |
| graph-level | star | 0.0665 | 0.1253 | 0.2600 | 1.79x | 2.15x |
| graph-level | layered | 0.0652 | 0.1277 | 0.2861 | 1.92x | 2.26x |

All times in milliseconds per call. Across four consecutive runs every ratio
stayed between 1.90x and 2.31x; a run under load measured up to 2.88x on the
500-node layered calculate, with its p50 50-80% above the quiet run above.

**Correctness.** 100 seeded random DAGs (2-40 nodes, edges only along a shuffled
order so they are acyclic by construction) compare every node's upstream and
downstream count with a naive per-node BFS over the same adjacency lists:
**2 067 nodes compared, zero mismatches**.

**Before.** The same test against the previous implementation failed at the
first doubling: chain `calculate` 1.3881 -> 5.4595 ms (3.93x) and graph-level
1.8617 -> 5.3287 ms (2.86x), so its 500-node row was never reached. Those numbers
came from a block measurement (60 runs per size); the table above is per-call
interleaved, which is conservative for absolute times but is what makes the
ratios stable.

**Reading.** The O(V+E) claim in the class Javadoc was false in three places,
and the measurement found all three. The reachable counts stored a
`LinkedHashSet` per node -- a 500-node chain held ~125 000 entries per direction,
exactly the cost the comment attributed to the version before it -- so the fix
is a bit set per node indexed by topological position (one bit instead of a
boxed id, a word-wise OR per edge), plus the observation that a node with one
neighbour is counted as its neighbour plus one and only needs a set if a
multi-neighbour union will read it: a chain now allocates no reachable sets at
all. Depth restarted its walk per node (fresh memo) in `calculate`,
`calculateGraphDepth` and `calculateGraphBreadth`; it is now one longest-path DP
over the already-present topological order. The exactness is unchanged -- the
BFS cross-check is the definition and it matches on every generated node -- and
exact distinct-reachable counts remain closure-bound in the worst case, which is
why the ratio grows from 2 toward 2.3 as the bitset term gains on the linear one
rather than staying at exactly 2.

**Decision: KEEP, with the implementation corrected.** The approach -- one pass
over the topological order of the compiled graph -- is right and the semantics
(breadth = max rank width, depth = longest path) match what the canvas draws; the
boxed sets and per-node depth walks were not. The benchmark is the regression
guard: a return to materialised sets, a lost exactness, or a doubling over 3x
fails it.

## 18. Canvas conditional writes: 10 000 racing attempts and the write-path p95 at 100 VUs

Reproduce with (the URI reuses the running fleet; without it the JUnit test
starts an isolated Testcontainers MongoDB, as the other MongoDB tests do):

```bash
./mvnw -pl services/design-service -am \
  -Dtest=ConditionalWriteBenchmarkTest -Dsurefire.failIfNoSpecifiedTests=false \
  -Darchforge.test.mongo-uri='mongodb://archforge:archforge@localhost:17017/archforge?authSource=admin' \
  -Duser.timezone=UTC test

MSYS_NO_PATHCONV=1 docker run --rm --network archforge_default \
  -v "C:/Users/vedan/Documents/Resources/Code/InfraGym/infrastructure/loadtest:/scripts:ro" \
  -e LOADTEST_VUS=100 grafana/k6 run /scripts/topology-writers.js
```

`ConditionalWriteBenchmarkTest` races 8 writers over one canvas through the real
`CanvasRepository.compareAndSetRevision` -- one `findAndModify` whose query
carries the expected revision -- on real MongoDB: 1 250 attempts each, 10 000 in
total, the entry's criterion. Every attempt is recorded (expected revision,
outcome, post-image revision and node, and the revision observed after a
refusal), and all assertions run afterwards on one thread so no writer can hide
a failure inside an executor. An accepted write must advance its expected
revision by exactly one and return its own document as the post-image; a refused
write must have observed a strictly newer stored revision (revisions are
monotonic, so that is a real conflict, not a lost write); every revision from 1
to the final one must have exactly one winner; the final document must be the
last winner's document, never a merge; and the final revision must be one plus
the accepted count. 200 uncontended writes on a throwaway design warm the
connection pool before timing. Latency is the `findAndModify` round trip,
nearest-rank percentiles.

| run | writers | attempts | accepted | refused | revisions won twice | p50 | p95 | p99 | max |
| --- | --: | --: | --: | --: | --: | --: | --: | --: | --: |
| host, through the published port | 8 | 10 000 | 4 176 | 5 824 | 0 | 5.118 | 8.706 | 10.835 | 21.434 |
| container, compose network | 8 | 10 000 | 2 058 | 7 942 | 0 | 0.728 | 1.177 | 2.398 | 24.897 |

All times in milliseconds. The two rows are the same test and the same invariant;
the difference is the path to MongoDB. The host row crosses Docker Desktop's
Windows port proxy (the source of section 2's 30 s outliers), the container row
talks to the database over the compose network, and only the latter is the CAS's
own cost. Two further container runs measured p50 0.842 / p95 1.394 / p99 2.785 ms
(2 040 accepted) and p50 0.651 / p95 0.970 / p99 1.975 ms (2 026 accepted). The
accepted counts differ run to run because a faster round trip means less time
spent colliding, so each of the 10 000 attempts is more likely to find the
revision it read still current -- the winner-per-revision check is what the
count has to satisfy, and it does in every run.

`infrastructure/loadtest/topology-writers.js` is the HTTP half. 100 virtual
users save one design for 30 s, straight at the design service rather than the
gateway: the gateway's per-user token bucket (60/min, burst 10) would answer
almost every request with 429 at 100 VUs sharing one account, measuring the
limiter -- which section 3 already records as working as designed -- instead of
the write path. Each VU is one editor tab: it sends its remembered revision as
`If-Match`, advances on 200, and adopts `storedRevision` from a 409. The
threshold is the entry's `p95 < 250 ms` on the PUT. Three runs:

| run | VUs | duration | PUTs | accepted | conflicts | final revision | p50 | p90 | p95 | p99 | max |
| --: | --: | --: | --: | --: | --: | --: | --: | --: | --: | --: | --: |
| 1 | 100 | 30 s | 57 973 | 2 594 | 55 379 | not read | 19.54 | 97.13 | 120.57 | not printed | 3.95 s |
| 2 | 100 | 30 s | 54 450 | 2 150 | 52 300 | not read | 25.65 | 117.75 | 178.13 | 544.78 | 789.16 |
| 3 | 100 | 30 s | 109 983 | 4 103 | 105 880 | 4 104 = accepted + 1 | 12.41 | 64.33 | 76.93 | 109.54 | 743.35 |

All times in milliseconds except run 1's max, which k6 printed as seconds. Run 1
predates the p99 summary option and runs 1-2 predate the teardown read; run 3
logs the stored revision after the run. Every run passed the threshold with zero
unexpected statuses (`http_req_failed` is 0% once 409 is declared an expected
response). Two setup requests and, in run 3, one teardown GET are outside the
PUT counts.

**Reading.** No lost update: of 10 000 racing attempts, 4 176 were accepted --
exactly the revisions created -- and each of revisions 1 through 4 176 was won
exactly once, while all 5 824 refusals observed a strictly newer stored revision
and the final document was the last winner's own write. The 409/428 split and the
reload-and-retry recovery are the right client contract for last-writer-wins
with an explicit conflict, which is what this is: the alternatives (CouchDB
MVCC, DynamoDB conditional writes, a Postgres revision column) implement the same
compare-and-set with different operational trade-offs, and nothing measured
here distinguishes them. The CAS round trip is 0.97-1.39 ms at p95 on the
compose network (8.7 ms through the Windows port proxy) against the 250 ms
target. The HTTP path holds the same target at 100 VUs in all three runs
(77-178 ms p95 over 54 000-110 000 writes in 30 s), and run 3's stored revision
equals its accepted count plus one, so the endpoint-level winners also
reconcile.
The tail is the machine, not the CAS: medians are 12-26 ms while p95 moves 2.3x
between runs on this shared Docker VM, and run 2's p99 (545 ms) sits far from its
p95. At 100 concurrent writers on one document the CAS is contended thousands of
times per second and still refuses rather than overwrites.

**Decision: KEEP.** The revision check is proven under real concurrency, at the
repository and over HTTP: exactly one winner per revision across 10 000
attempts, zero lost updates, and a write-path p95 well inside 250 ms at 100 VUs.
The 409/428 split gives the client enough to recover, and no alternative
mechanism was justified by the numbers. The tests are the regression guards: a
dropped revision predicate, a stale post-image, a merge instead of a refusal, or
a p95 over 250 ms fails them.

## 19. DAG compilation: cost at the legal limit and no silently defaulted node type

Reproduce with:

```bash
./mvnw -pl services/graph-compiler -am \
  -Dtest=DagCompilationBenchmarkTest -Dsurefire.failIfNoSpecifiedTests=false test
```

`DagCompilationBenchmarkTest` drives the production `DagCompiler` over
`GraphEnrichmentPipeline` (`NodeEnricher` + `GraphMetadataGenerator`) reading
`SimulationParameterRegistry`, on a topology at the legal maximum: 500 nodes and
exactly 2 000 edges. Node types cycle through every `NodeType` value, so the
registry is asked for each one, and every node carries one override per routing
slot (`requestsPerSecond`, `p99Ms`, `maxThroughputRps`, `retryCount`) plus
`recoveryTimeMs`, so every branch of the merge runs. Edges only point forward, so
the graph is a DAG and the builder rejects none. The graph is built, sorted and
measured once outside the timed region -- those stages have their own entries --
then compiled 200 times for warmup and 1 000 times for the percentiles;
nearest-rank, all times in milliseconds.

| topology | nodes | edges | p50 | p95 | p99 | max |
| --- | --: | --: | --: | --: | --: | --: |
| maximum legal | 500 | 2 000 | 6.415 | 9.082 | 10.796 | 14.826 |

The full module suite repeated the measurement at p50 7.809 / p95 10.757 /
p99 11.842 / max 15.367 ms: run-to-run noise on the shared machine, same
conclusion.

**Reading.** p99 is 10.8 ms against the entry's 20 ms criterion -- 1.85x
headroom, with the worst single compile at 14.8 ms -- so the last stage before
simulation is not near a cost cliff at the limits. The other half of the
criterion, zero silent defaults, is where the measurement found something.
`SimulationParameterRegistry` had no entry for `CLIENT`: `getParameters` answered
`SimulationParameters.empty()`, so a client node compiled with empty capacity and
latency maps. The existing `everyRegistryKeyIsRoutable` test cannot see that --
it walks the registry's declared keys, and an absent type has none to fail on.
`CLIENT` is also an entry point (`NodeType.canBeEntryPoint`), so
`WorkloadGenerator`'s bottleneck path includes it and `NodeCharacteristics`
floors it at 1 rps / 1 ms: any design containing a client node was simulated at
1 rps, whatever the rest of it declared. The registry now declares `CLIENT`
(origin rate 100 000 rps, one-hop latency, timeout/retry properties, its failure
modes), and the benchmark asserts coverage over `NodeType.values()` rather than
over the registry, so the next missing type fails there instead.

The same compile also proves the routing half of "no silent defaults": on all
500 nodes `requestsPerSecond` lands in capacity, `p99Ms` in latency,
`maxThroughputRps` in throughput, `retryCount` keeps its value in properties,
`recoveryTimeMs` reaches its dedicated field, and none of the routed keys is left
behind in `properties`. The unknown-type counterexample is pinned separately: a
node typed `quantum_flux_capacitor` makes `DagCompiler.compile` throw a
`CompilationException` naming both the node and the type, never a defaulted node.

**Decision: KEEP.** The fail-loud contract holds and the compile is cheap at the
maximum: p99 10.8 ms against 20 ms. No alternative was adopted -- the one change
is the missing registry entry, which is a defect the criterion named, not a
different design. The benchmark is the regression guard: a type without
capacity or latency, an override that stops being routed, or a p99 over 20 ms
fails it.

## 20. Capacity and service-time model: every registry type resolved without a silent default

Reproduce with:

```bash
./mvnw -pl services/simulation-engine -am \
  -Dtest=NodeCharacteristicsTest -Dsurefire.failIfNoSpecifiedTests=false test
```

`NodeCharacteristicsTest.RegistryTable` builds one `CompiledNode` per
`NodeType` from the production `SimulationParameterRegistry` -- capacity,
latency profile, throughput and properties exactly as the compiler publishes
them -- resolves it with the production `NodeCharacteristics.of`, and compares
the answer with a hand-written table. The registry is read through a
test-scoped dependency on the shared `simulation-model` library -- the same
plain jar the compiler uses, not the compiler's runnable executable jar -- so a
registry change fails in the module that consumes it instead of drifting from a
hand-copied fixture.

The expected table is the entry's hand computation: the first of `RATE_KEYS`
present in either map, capped for storage at `iops / 1` (one IOPS per small
read), or derived from `throughputMbps` when no rate key exists, floored at
1 rps; the service time is the first of the type's own `latencyKeys`, floored
at 1 ms. It is an exhaustive switch over `NodeType`, so a new type does not
compile until its row is derived. Per type the test asserts that both figures
are *declared* (the flags, not just the values), that rate and service time
equal the hand computation, that the service time came from the type's own key
list, and that a declared concurrency cap can never serve less than the
advertised rate.

| type | rate source | physical ceiling | sustained rps | latency key | service ms | concurrency / service |
| --- | --- | --- | --: | --- | --: | --: |
| CLIENT | requestsPerSecond 100 000 | -- | 100 000 | p50Ms | 1 | -- |
| SERVICE | requestsPerSecond 1 000 | -- | 1 000 | p50Ms | 20 | -- |
| CACHE | operationsPerSecond 50 000 | -- | 50 000 | p50Ms | 1 | -- |
| DATABASE | queriesPerSecond 5 000 | iops 3 000 | 3 000 | readP50Ms | 5 | -- |
| QUEUE | messagesPerSecond 10 000 | -- | 10 000 | p50Ms | 5 | -- |
| LOAD_BALANCER | requestsPerSecond 50 000 | -- | 50 000 | p50Ms | 1 | -- |
| CDN | requestsPerSecond 100 000 | -- | 100 000 | p50Ms | 10 | -- |
| WORKER | tasksPerSecond 100 | -- | 100 | processingTimeMs | 100 | 100 |
| EXTERNAL | requestsPerSecond 100 | -- | 100 | p50Ms | 100 | -- |
| GATEWAY | requestsPerSecond 10 000 | -- | 10 000 | p50Ms | 5 | -- |
| AUTH | requestsPerSecond 1 000 | -- | 1 000 | p50Ms | 10 | -- |
| MONITORING | metricsPerSecond 1 000 | -- | 1 000 | p50Ms | 50 | -- |
| FUNCTION | invocationsPerSecond 1 000 | -- | 1 000 | p50Ms | 50 | 2 000 |
| STORAGE | throughputMbps 100 -> 1 250 | iops 10 000 | 1 250 | p50Ms | 5 | -- |

**Reading.** Fourteen of fourteen types declare both a rate and a latency, so
not one type lands on `UNDECLARED_RATE_RPS` or `UNDECLARED_LATENCY_MS`: the
criterion's "no silent fallback" half holds for the whole registry. Every
resolved value equals the hand computation -- including the two rows where the
physical ceiling is what decides (the database's 5 000 queries/s is capped by
its 3 000 IOPS, and the object store's 100 Mbps becomes 1 250 rps, under its
10 000 IOPS). The three types whose declared service time is exactly the 1 ms
floor (client, cache, load balancer) are why the assertion is on
`declaresLatency()` and on the source key rather than on the value: a
value-only check cannot tell a declared 1 ms from the floor.

The concurrency column is the plan's "recompute from concurrency and service
time". Only the worker and the function declare a cap. The worker's arithmetic
is exact: 10 in flight x 1000 / 100 ms = 100 rps, the same number as its
`tasksPerSecond`, so the two declarations describe one capacity. The function's
cap allows 100 x 1000 / 50 ms = 2 000 rps against a declared 1 000, so the
advertised rate binds first and the cap is not a second, hidden rate. No type
has the cap below its advertised rate.

**Decision: KEEP.** Every registry type resolves from its own declared keys to
the hand-computed figure, with no fallback and no concurrency cap that silently
throttles below the advertised rate, so the type-keyed lookup is validated and
nothing was changed. The test is the regression guard: a registry entry that
drops a rate or latency key, a lookup that stops seeing one, or a new
`NodeType` with no derived row fails it with the type named.

## 21. Run execution: K concurrent runs through the worker pool, wall time, queue wait and caps

Reproduce with:

```bash
./mvnw -pl services/simulation-engine -am \
  -Dtest=RunExecutionBenchmarkTest -Dsurefire.failIfNoSpecifiedTests=false test
```

`RunExecutionBenchmarkTest` drives the production `SimulationRunService` on the
real `SimulationExecutorConfig` pool (2 worker threads, queue 8 -- the defaults)
over one fixed graph: 500 nodes, 2 000 edges, the legal maximum, run for 60
simulated seconds at 1 s ticks. That emits **235 020 telemetry samples per run**,
identical every run because the engine is deterministic. The publishers are
recorders and the telemetry sender is an in-memory counter, so no broker is
involved -- which is also the most favourable case for publication, since the
production sender serialises every sample to JSON and awaits each batch.

Every round runs one solo run, one burst of K = workers runs and one burst of
K = 2 x workers, so all three phases are sampled in the same machine state (the
reason `GraphMetricsBenchmarkTest` alternates its sizes). 20 rounds: 20 solo
runs, 40 at K = 2, 80 at K = 4. Wall time starts when a worker picks the run up;
queue wait is submission to that start. Percentiles nearest-rank, all times in
milliseconds.

| phase | runs | p50 | p95 | max | p95 queue wait | p95 / solo |
| --- | --: | --: | --: | --: | --: | --: |
| solo | 20 | 81.9 | 120.0 | 123.8 | 0.2 | 1.00x |
| K = 2 | 40 | 173.5 | 214.9 | 237.5 | 0.2 | 1.79x |
| K = 4 | 80 | 168.9 | 248.4 | 299.7 | 248.0 | 2.07x |

A repeat run measured 1.83x (K = 2) and 2.02x (K = 4).

Where the time goes -- `publicationPathIsWhereWorkerScalingGoes`, 10 runs per
thread on the same graph, wall time:

| observer | solo (10 runs) | pair (20 runs) | speedup |
| --- | --: | --: | --: |
| noop | 216.1 | 217.3 | 1.99x |
| create event | 300.6 | 332.6 | 1.81x |
| create + publish | 871.0 | 1 576.0 | 1.11x |

Speedup is `2 x solo / pair`: 2.0 is perfect scaling, 1.0 is none. A repeat
measured 1.85x (noop), 1.77x (create) and 1.07x (publish).

**Reading.** The caps hold on all 140 runs: every one reached COMPLETED and none
was abandoned, rejected or failed; every run published `telemetryComplete` with
zero dropped samples; its emitted count equals what the sender accepted and is
under `maxSamplesPerRun`; and every run executed the 60 ticks it asked for. The
clamp is exercised separately: a 600-tick request executes 444
(= 2 000 000 / (500 x 9)) ticks, reports `truncated`, and still completes. With
as many runs as workers the p95 queue wait is 0.2 ms -- the pool starts them
immediately -- and at twice the workers it is one run time, as the queue implies.

The matrix's 1.5x wall-time criterion is **not met**: 1.79-2.07x in this run,
1.66-2.14x across every run of the harness. The pool is not why. The bisect
repeats one run with three observers, and the only one that stops scaling is
publication: the simulator's arithmetic is 1.99x with a peer (2.0 is perfect),
building the event 1.81x, publishing it 1.11x. Publication is also most of the
work -- of a solo run's ~87 ms, 22 ms is simulation, 8 ms event creation and 57 ms
publication -- because all 235 020 samples cross one bounded queue into one drain
thread. Two workers therefore queue behind one publication path: throughput is
flat (2 runs per 173 ms is the runs/s of 1 per 82 ms) and each run's p95 includes
its peer's samples. That is the trade the publisher documents (one queue per
process, one partition per run, a process-wide flush barrier); the alternatives
the entry researches -- virtual threads or Reactor for the worker pool -- do not
touch it, so none was adopted.

Per-run publication (with per-run flush accounting) is the measured lever if the
limit ever matters. A striped counter for the in-flight count was tried: it
lowered the publication cost in isolation but did not move the run ratio beyond
this machine's noise, so it was reverted rather than kept on a hunch.

**Decision: KEEP.** The pool's contract is validated where it is testable --
immediate dispatch up to its worker count, bounded queueing beyond it,
caller-runs overflow, no abandoned run, every cap held -- and the concurrency
ceiling is the single telemetry publication path, not the pool. The test is the
regression guard: a run that is abandoned, drops a sample, exceeds its tick or
sample cap, queues at K = workers, or scales worse than the shared-publication
envelope (3.0x p95) fails it, and the bisect fails if the simulator itself stops
scaling.

## 22. Telemetry aggregation: replay equivalence under bounded skew and exact refusal accounting

Reproduce with:

```bash
./mvnw -pl services/telemetry-aggregator -am \
  -Dtest=TickWindowAggregationBenchmarkTest -Dsurefire.failIfNoSpecifiedTests=false test
```

`TickWindowAggregationBenchmarkTest` generates one run at the engine's documented
maximum shape -- 500 components x 9 metrics x 60 ticks = **270 000 samples**, one
per (component, metric, tick), seeded (20261211) with values shaped like the
engine's own (latency in milliseconds, fractions in [0, 1], rates, queue depths)
-- because no recorded telemetry capture exists in the repository and the plan's
replay needs a run, not bytes. Windows are the production 10-tick ones, so the run
is 4 500 series x 6 windows = **27 000 windows**. The in-order replay is first
checked against an oracle that groups the corpus by `tick / 10` in a plain map --
an implementation independent of `TickWindow` -- on the window key set, count,
min, max and p50/p95/p99. A bounded-skew shuffle then delays each series by a
constant 0..25 ticks (2.5 windows) and stable-sorts by the delayed tick; the test
asserts per-series tick order is still ascending -- the only property the
one-partition guarantee provides -- while the cross-series interleaving is fully
disturbed (a positional shuffle bound small enough to preserve per-series order
would be under one tick, since two samples of a series are 4 500 apart). Every
window and every roll-up is then compared field by
field: count, retained count, truncation, min, max, sum, avg, first/last tick and
p50/p95/p99/stdDev. The sum is compared exactly because per-series order -- the
order values are added in -- is unchanged. Throughput is the best of three
replays after warmup of the fold alone.

| replay | samples | windows | late | non-finite | window mismatches | roll-up mismatches | samples/s |
| --- | --: | --: | --: | --: | --: | --: | --: |
| in order | 270 000 | 27 000 | 0 | 0 | oracle: 0 | -- | 576 579 |
| bounded skew, 25 ticks | 270 000 | 27 000 | 0 | 0 | 0 | 0 | 476 047 |

Repeated runs land between 522k and 622k samples/s in order and between 450k
and 499k under skew: run-to-run noise on the shared machine, same conclusion.
Refusal accounting, where "offered" is every sample fed in and "accounted" is
accepted + late + non-finite:

| delivery | offered | accepted | late | non-finite | accounted |
| --- | --: | --: | --: | --: | --: |
| one series reversed | 60 | 10 | 50 | 0 | 60 |
| full shuffle, seed 20261211 | 270 000 | 54 708 | 215 292 | 0 | 270 000 |
| full shuffle, seed 20261212 | 270 000 | 54 472 | 215 528 | 0 | 270 000 |
| full shuffle, seed 20261213 | 270 000 | 54 828 | 215 172 | 0 | 270 000 |
| two non-finite values injected | 1 002 | 1 000 | 0 | 2 | 1 002 |

**Reading.** The fold is a function of per-series order, not of global
interleaving: with every series drifting up to 2.5 windows apart, all 27 000
windows and all 4 500 roll-ups are identical field for field, and no sample is
refused. The in-order windows are exactly the corpus grouped by tick division, so
the equivalence is not two copies of one mistake. When order is deliberately
broken nothing vanishes silently: the reversed series accepts exactly its final
window (10) and records the other 50 as late, and each full shuffle accounts for
all 270 000 samples as roughly 54.5k accepted into windows plus 215.3k counted
late -- the accepted ones are those that happened to arrive before their window
closed, and the counter carries the rest. Non-finite values land in their own
bucket and never reach a window. Throughput is half a million samples/s
(450-622k across repeated runs) while a maximum-shape run emits 270 000 samples
over the ~35 s pipeline (section 3), under 8 000 samples/s, so the plan's "measure
the framework alternative only if scale demands it" is answered: it does not.
Windows are compared keyed by (component, metric, window) rather than as a list,
because the order across series is arrival order, which reordering legitimately
changes; the criterion is about contents.

**Decision: KEEP.** The ordering semantics are the product's correctness
requirements and the fold states them explicitly: per-series order decides every
window, out-of-order delivery is counted rather than absorbed, and the maximum
shape is folded about 60x faster than it is emitted. A Kafka Streams or
Flink version would re-express the same rules behind a watermark model that this
pipeline's shared partition and restarted tick clocks do not fit. The test is the
regression guard: a window closed on the wrong high-water mark, a reorder that
changes a published field, or a refusal that stops being counted fails it.

## 23. Whole-run summary: per-component percentiles against the merged windows and the accounting identity

Reproduce with:

```bash
./mvnw -pl services/telemetry-aggregator -am \
  -Dtest=SummaryAccountingBenchmarkTest -Dsurefire.failIfNoSpecifiedTests=false test
```

`SummaryAccountingBenchmarkTest` replays one run at the engine's maximum shape --
500 components x 9 metrics x 60 ticks = 270 000 samples, the same seeded corpus
family as section 22 -- through the production `RunAggregation`, applies a
terminal lifecycle event, drains the remaining windows exactly as
`TelemetryConsumer.finish` does, and publishes the summary with the real
`AggregatePublisher` through a mocked `KafkaTemplate`. The summary is read back
from the JSON it would have put on the wire, so the projection and the contract's
round trip are both exercised. No timing is reported because the entry's
benchmark plan asks for none; its criterion is equality.

For every component, the summary's P50/P95/P99 are compared with two independent
computations: the merge of that component's closed windows (the production
`mergeInto`, checked against the roll-up that claims to fold them), and a plain
sort of its raw latency samples straight from the corpus (no production code in
the path). The second equals the first exactly when the windows partition the
run, so a sample lost or duplicated between `accept()` and `drain()` fails it.
Every carried window aggregate is also compared with its own window's
distribution, including the rule that non-latency metrics publish no percentile
rather than a meaningless one. Three representative rows of the 500:

| component | samples | raw p99 | merged-window p99 | summary p99 | match |
| --- | --: | --: | --: | --: | :-- |
| node-0 | 60 | 44.832 | 44.832 | 44.832 | yes |
| node-1 | 60 | 44.595 | 44.595 | 44.595 | yes |
| node-10 | 60 | 44.629 | 44.629 | 44.629 | yes |

Across all 500 components: 0 P50 mismatches, 0 P95, 0 P99, 0 partition
mismatches (30 000 latency samples). All times in milliseconds.

| windows published | carried on the summary | cap | carried latency-shaped | projection mismatches |
| --: | --: | --: | --: | --: |
| 27 000 | 2 000 | 2 000 | 223 | 0 |

The accounting half submits three terminal events through the same run and
checks the summary's totals against them. `residual` is
`offered - (served + failed + queued)`; one request is the documented tolerance
in `RunAggregation.reconciles()`.

| case | offered | served | failed | queued | residual | reconciles | warning |
| --- | --: | --: | --: | --: | --: | :-- | :-- |
| exact | 17 260 | 15 607 | 0 | 1 653 | 0 | yes | no |
| residual 1 | 1 000 | 600 | 100 | 299 | 1 | yes | no |
| residual 2 | 1 000 | 600 | 100 | 298 | 2 | no | yes |

**Reading.** The summary's per-component percentiles are the merged window
distribution exactly, for all 500 components and all three percentiles -- not the
last window's, not an average of window percentiles -- and the merged windows are
the raw corpus, so nothing is lost or double-counted on the way. The carried
window aggregates are their windows' own counts, tick ranges and (latency-only)
percentiles. The accounting identity flips exactly at the documented boundary:
residual 1 still reconciles and warns nothing, residual 2 does not and the
summary says so on the record. At the maximum shape the summary carries exactly
one caveat, the window cap: only 2 000 of 27 000 window aggregates fit
(`MAX_SUMMARY_WINDOWS`), which is a stated bound rather than a defect -- the
per-component percentiles come from the roll-up, not from that capped list --
but it does mean the evaluator's per-window tools see 7.4% of a maximum-shape
run's windows. The same run with a non-reconciling residual carries two warnings.
The headline `Totals.p99LatencyMs` is asserted to be the worst component P99
(`worstNodeP99()`), which is what its Javadoc documents.

**Decision: KEEP.** Both claims in the entry's plan hold on the maximum shape:
summary and merged-window percentiles are identical, and the residual is within
one request exactly when the run reconciles. The summary is the deterministic
evaluator's only input, and its per-component figures are now pinned to the
windows they claim to fold. The test is the regression guard: a summary built
from the last window, a roll-up that drops or duplicates a sample, a window
projection that publishes a rate's P99, or a warning that stops flipping at the
one-request boundary fails it.

## 24. Rubric model: malformed JSON refused by name, legal rubrics round-tripped

Reproduce with:

```bash
./mvnw -pl services/design-service -am \
  -Dtest=RubricModelBenchmarkTest -Dsurefire.failIfNoSpecifiedTests=false test
```

`RubricModelBenchmarkTest` drives the production `RubricCriterion` on the path a
rubric actually takes: `parseList` (what reads stored JSON) followed by
`validate` (what a proposal applies before storing). The malformed corpus has one
shape per rule the model enforces -- a blank key, a missing kind, a METRIC
without its metric or operator, a COMPONENT or REDUNDANCY without a node type, a
redundancy threshold of zero, a zero and a negative weight, a null array
element, an unknown kind and operator, a non-array, truncated JSON, a weight of
the wrong JSON type and a duplicate key. For each row the test requires that
nothing is accepted, that the failure is an `IllegalArgumentException` (the
documented named error, never an NPE), and that the message contains the
offending entry -- its key, or its `[index]` when the failure is Jackson's
enum/type error -- and the problem it states.

The legal half generates 250 seeded rubrics across all four kinds with weights
up to `Integer.MAX_VALUE`, negative and fractional thresholds, missing titles
and mixed-case node types, writes each through Jackson, reads it back, and
compares with `validate` of the original, then validates a second time.

| malformed shapes | refused | accepted | named, before | named, after | wrong failure type |
| --: | --: | --: | --: | --: | --: |
| 16 | 16 | 0 | 15 | 16 | 0 |

| generated rubrics | criteria | storage round-trip mismatches | revalidation mismatches |
| --: | --: | --: | --: |
| 250 | 1 169 | 0 | 0 |

**Reading.** Every malformed shape was already refused, and all but one named the
entry. The exception was a null array element: Jackson deserialises it to a null
element, `List.of` then throws a `NullPointerException` whose message is "null",
and the catch-all wraps that into "Rubric is not a valid JSON array of criteria:
null" -- a refusal an operator cannot act on. `parseList` now refuses null
elements with their index before `List.of`, so the message is "Rubric entry 0 is
null; every criterion needs a key and a kind". Everything else held without a
change: the constructor rules name the key, Jackson's enum and type errors carry
the entry index in their reference chain, and a duplicate key is named by
`validate`. The weight-overflow half of this entry's plan is not repeated: it is
already proven over generated weight pairs by
`ProblemScorerTest.arbitrarilyLargeWeightsAlwaysProduceTheWeightedShare`
(invariant #12 in `docs/INVARIANTS.md`).

**Decision: KEEP.** Refusal is complete and now uniformly actionable, and legal
rubrics cross storage unchanged; validation stays with the type. The test is the
regression guard: a malformed shape that starts being accepted, a refusal that
stops naming its entry, or a legal rubric that changes across the round trip
fails it.

## 25. Rubric scoring: every built-in problem's rubric against a hand reference, and the fallback path

Reproduce with:

```bash
./mvnw -pl services/design-service -am \
  -Dtest=RubricScoringBenchmarkTest -Dsurefire.failIfNoSpecifiedTests=false test
```

`RubricScoringBenchmarkTest` reads the eight built-in problems from
`problems/catalog.json` and, for each, scores four kinds of fixture through the
production `ProblemScorer` (real `ProblemEntity`, `SubmissionEntity`,
`SimulationEntity`, `Evaluation` and `NodeMetric` objects): everything passes,
everything fails, a mixed run, and -- one per required criterion -- the
all-passing run with only that criterion broken. The expectation is derived from
the fixture's declared facts by a hand reference in the test, not from the
scorer: the criterion's own kind and threshold, the five metrics the catalog
actually uses (`p99_latency_ms`, `error_rate`, `utilization`,
`completion_rate`, `reconciles`) computed from the raw offered / served /
failed / queued numbers, the weighted share in long arithmetic, and the
required-criterion veto. Every outcome is compared field by field (key, title,
weight, passed, observed, expected, a non-blank detail when failed) and so are
the problem's total, its maximum and its verdict. The reference throws on a
catalog metric it does not know, so a new metric cannot slip past unexamined.

The catalog and the fixture count are asserted so the empty mismatch list cannot
be vacuous, and the last assertion is the one the `required` flag exists for:
for every required-criterion fixture the weighted total still clears the
problem's passing score, so only the veto can fail the run.

| problem | criteria | fixtures | checks | all-pass total | all-fail total | mixed total | required-fail fixtures | blocked above passing |
| --- | --: | --: | --: | --: | --: | --: | --: | --: |
| url-shortener | 6 | 5 | 30 | 100 | 0 | 65 | 2 | 2 |
| rate-limiter | 5 | 6 | 30 | 100 | 0 | 35 | 3 | 3 |
| chat-service | 6 | 6 | 36 | 100 | 0 | 70 | 3 | 3 |
| news-feed | 6 | 6 | 36 | 100 | 0 | 100 | 3 | 3 |
| ticketmaster | 6 | 7 | 42 | 100 | 0 | 80 | 4 | 4 |
| payment-ledger | 6 | 7 | 42 | 100 | 0 | 35 | 4 | 4 |
| distributed-cache | 4 | 6 | 24 | 100 | 0 | 0 | 3 | 3 |
| video-streaming | 7 | 7 | 49 | 100 | 0 | 70 | 4 | 4 |

Totals: 46 criteria, 50 fixtures, 289 outcome checks, 26 required-criterion
fixtures, all 26 blocked above the passing score. Zero mismatches. The mixed
totals spread over the whole range (0, 35, 65, 70, 80, 100) because the
catalog's rubrics use every criterion kind -- component, redundancy, metric and
evaluation -- both operators, required and optional criteria, integer and
fractional thresholds, and metrics that read the topology, the simulation or the
evaluator; a constant would not reproduce them.

The fallback half scores a problem whose rubric is absent: 73 against a passing
score of 70 passes, 69 does not, and a run with no stored evaluation scores 0
and does not pass. That last case surfaced a contract defect: the fallback
outcome reported `observed = 0` and the detail "the evaluator's score was used"
when there was no evaluator score at all. The frontend contract
(`frontend/lib/contracts.ts`) declares `observed` nullable and the result panel
renders null as "unmeasured" -- a stored zero reads as a real verdict of zero.
The metric aggregate and the normal EVALUATION path already answer null for an
unmeasured value; the fallback now does too, with a detail that says no
evaluation was stored. A real evaluator score of zero still reports 0.

**Reading.** The scorer's rules compose exactly on the rubrics the product
ships: 289 checked outcomes across 50 fixtures and eight problems, all equal to
the independently derived reference, with the required veto demonstrated to be
what decides 26 runs whose weighted total alone would have passed them. The
eight rubrics are content and can be edited independently of the scorer, which
is why this is measured on the catalog rather than only on synthetic criteria:
a renamed metric, a threshold edited past its required sibling, or a weight
change that breaks the share arithmetic fails here with the problem and the
criterion named. The fallback path is a data-defect path, and its exact numbers
(73/70 pass, 69 fail, null cannot) are pinned rather than eyeballed.

**Decision: KEEP.** The weighted rubric is the right abstraction and its
arithmetic is exact on every shipped problem; no alternative was adopted. The
only production change is the fallback's unmeasured observation, which is a
contract fix, not a tuned value. The test is the regression guard: a scorer
rule that stops composing, a catalog rubric that drifts from its hand
reference, a required criterion that stops vetoing, or a fallback that reports
a zero for an unmeasured evaluator fails it.

## 26. Problem state machine: every transition pair, and the publish-vs-save race the row lock settles

Reproduce with (a Postgres URI reuses the running server; without it the test starts an isolated Testcontainers Postgres, as the other Postgres tests do):

```bash
./mvnw -pl services/design-service -am \
  -Dtest=ProblemStateMachineBenchmarkTest -Dsurefire.failIfNoSpecifiedTests=false test
```

`ProblemStateMachineBenchmarkTest` measures the two halves of invariant #13 -- the status guard and the row lock that makes the guard read the current row.

The **matrix** drives `ProblemEntity` through all 25 (status, action) pairs: five statuses reached through the legal path (`DRAFT`, `IN_REVIEW`, `PUBLISHED`, `REJECTED`, `ARCHIVED`) and five actions (`submitForReview`, `publish`, `reject`, `archive`, `rewrite`). The expected legality is written out in the test from the lifecycle, not asked from the entity (a reference calling `isEditable()` would agree with the code even when both were wrong). A legal action must land in the expected status and write the expected side effects -- a rewrite changes the title, a publish sets `publishedAt` and the notes, a reject sets the notes, a resubmission clears stale rejection notes. A refused action must throw `IllegalStateException` and leave the status, the brief, the notes and the timestamp untouched.

| status | submit | publish | reject | archive | rewrite |
| --- | :--: | :--: | :--: | :--: | :--: |
| DRAFT | legal | refused | refused | legal | legal |
| IN_REVIEW | refused | legal | legal | legal | refused |
| PUBLISHED | refused | refused | refused | legal | refused |
| REJECTED | legal | refused | refused | legal | legal |
| ARCHIVED | refused | refused | refused | legal | refused |

| pairs | legal | refused | wrong status after a legal action | illegal action that changed state | wrong exception type |
| --: | --: | --: | --: | --: | --: |
| 25 | 11 | 14 | 0 | 0 | 0 |

Archive is the one action legal from every status (withdraw a draft, a proposal or a live problem) and it is idempotent from `ARCHIVED`; that is the recorded contract, not an oversight. The status predicates are checked over all five values too (`isPublic` only for `PUBLISHED`, `isEditable` only for `DRAFT`/`REJECTED`).

The **race** creates 40 drafts and, per round, releases one save (`ProblemService.update`) and one submit-and-publish (`submitForReview` then `review(APPROVE)` by a different account) on one barrier, on real transactions through the production service and the production `findByIdForUpdate`. "Accepted" means the save won the lock and committed before the publish, so its brief is the one published; "refused" means the save saw a non-editable status and got 409. The assertion is the same in both orders: the stored row is still `PUBLISHED`, and a refused save left no trace.

| run | race rounds | save accepted before publish | save refused (409) | stale overwrites | publish failures |
| --- | --: | --: | --: | --: | --: |
| focused | 40 | 26 | 14 | 0 | 0 |
| full module suite | 40 | 2 | 38 | 0 | 0 |

The split moves with thread scheduling -- 26/14 in one run, 2/38 in the next -- which is why the invariant, not the split, is what the test asserts: both orders occur, and neither can lose the published row.

The **gated** test makes the lock's role deterministic instead of racy. One transaction locks the row with `findByIdForUpdate`, publishes it and holds the lock; a save is started and cannot finish while the lock is held; when the lock is released the save must re-read `PUBLISHED` and refuse with 409, and the stored row must still be `PUBLISHED` with the publisher's title. As a check that the proof is not vacuous, the same test was run with `findByIdForUpdate` temporarily replaced by `findById`: it fails, because the save succeeds instead of refusing -- it read the pre-publish snapshot -- which is exactly the stale overwrite the invariant forbids. The shipped code passes.

**Reading.** The state machine is exactly the documented lifecycle on every pair, and the concurrent path -- the one docs/INVARIANTS.md #13 recorded as untested -- now holds under both orders of a real race and under a held lock. No transition was changed: the only production code involved is the existing guard and the existing pessimistic lock, and the mutation run shows the lock is what the proof rests on rather than luck.

**Decision: KEEP.** The five-state enum with guards on the entity and `findByIdForUpdate` on every state-changing read is the right mechanism, and no alternative was adopted. The test is the regression guard: a pair that becomes legal in the wrong state, a refusal that mutates the entity, a save that clobbers a published row, or a lock that stops being taken fails it.

## 27. Streak calculation: ten thousand generated day sets against a calendar walk, and both sides of a DST transition

Reproduce with:

```bash
./mvnw -pl services/design-service -am \
  -Dtest=StreakCalculationBenchmarkTest -Dsurefire.failIfNoSpecifiedTests=false test
```

`StreakCalculationBenchmarkTest` drives the production `StreakCalculator` over
10 000 seeded day lists (seed 20261211) rotating through nine shapes: empty; the
today/yesterday edge, including a day in the future; a scattered +/-120-day
window; a solved run with one to three duplicate entries per day; activity
around New Year; the days around 2028's leap day; a 40-day window at 50%
density; three days repeated 5-20 times; and a set with null elements. Each set
is compared with a brute-force reference that walks the calendar day by day
from the first to the last active day and counts runs -- the slowest honest
reading of the same rules, not a share of the production sort-and-gaps logic.
All three answers (current, longest, distinct active days) are compared per
set, plus the invariant `current <= longest <= activeDays` (and both zero
exactly when nothing is active). "Offered" counts every entry the calculator
was given, duplicates and nulls included; "distinct" is what the reference
counts as active days.

| shape | sets | offered | distinct | current mismatches | longest mismatches | activeDays mismatches | invariant violations |
| --- | --: | --: | --: | --: | --: | --: | --: |
| empty | 1 112 | 0 | 0 | 0 | 0 | 0 | 0 |
| today/yesterday edge | 1 111 | 2 379 | 2 379 | 0 | 0 | 0 | 0 |
| scattered window | 1 111 | 16 333 | 15 754 | 0 | 0 | 0 | 0 |
| run with duplicates | 1 111 | 12 302 | 6 142 | 0 | 0 | 0 | 0 |
| New Year | 1 111 | 8 334 | 6 781 | 0 | 0 | 0 | 0 |
| leap day | 1 111 | 2 304 | 1 802 | 0 | 0 | 0 | 0 |
| dense window | 1 111 | 22 377 | 22 377 | 0 | 0 | 0 | 0 |
| duplicate-heavy | 1 111 | 41 499 | 2 879 | 0 | 0 | 0 | 0 |
| with nulls | 1 111 | 4 912 | 2 545 | 0 | 0 | 0 | 0 |
| **total** | **10 000** | **110 440** | **60 659** | **0** | **0** | **0** | **0** |

The timezone half derives the dates from instants instead of handing the
calculator hand-written days: one run each evening at 23:30 local, on the
transition day and the two days before it, mapped to `LocalDate` in UTC and in
Europe/Berlin, for both 2026 transitions. The Berlin day is asserted to be 23 h
(spring forward) or 25 h (fall back), so the table is not testing ordinary
days. "Today" is the last run's date; "blank today" asks the same days with
today + 1 (nothing happened today); "two days later" is today + 2.

| zone | transition | day length | current with today | current with today blank | current two days later |
| --- | --- | --: | --: | --: | --: |
| UTC | 2026-03-29 | 24 h | 3 | 3 | 0 |
| Europe/Berlin | 2026-03-29 | 23 h | 3 | 3 | 0 |
| UTC | 2026-10-25 | 24 h | 3 | 3 | 0 |
| Europe/Berlin | 2026-10-25 | 25 h | 3 | 3 | 0 |

**Reading.** Every generated set matches the calendar walk: 10 000 sets,
110 440 offered entries and 60 659 distinct days with zero mismatches in any of
the three answers and no invariant violation, so duplicates are counted once,
nulls are ignored, a future day extends the longest run without being counted
as current, and the year and leap-day boundaries are consecutive days like any
other. The DST table is the same result read the other way: across a 23-hour
and a 25-hour day, the same evening runs give a three-day streak in UTC and in
the zone that observes the transition, the yesterday rule reads the same with
today blank, and a whole blank day breaks it in both. The calculator never sees
an elapsed time, only calendar dates -- the 23/25-hour day lives entirely in
the caller's timestamp-to-date mapping, which is why the two zones agree.

**Decision: KEEP.** The algorithm is right once the timezone input is fixed,
and nothing was changed: the benchmark is the timezone boundary test. The test
is the regression guard: a current streak that ignores the yesterday rule, a
duplicate counted twice, a future day taken as current, a leap day treated as
a gap, or a DST day breaking a run fails it with the shape and the set.

## 28. Saved lists: the concurrent double-save race, and the list/save/unsave mix at 150 VUs

Reproduce with (the k6 profile needs the compose stack; the JUnit test reuses
the running Postgres when the URI is passed, otherwise it starts a container):

```bash
docker compose -f docker-compose.yml -f docker-compose.services.yml up -d

MSYS_NO_PATHCONV=1 docker run --rm --network archforge_default \
  -v "$(pwd)/infrastructure/loadtest:/scripts:ro" \
  -e BASE_URL=http://api-gateway:8080 -e LOADTEST_VUS=150 \
  grafana/k6:latest run /scripts/saved-lists.js

./mvnw -pl services/design-service -am \
  -Dtest=SavedListConcurrencyTest -Dsurefire.failIfNoSpecifiedTests=false \
  -Darchforge.test.postgres-url=jdbc:postgresql://localhost:15432/archforge \
  -Darchforge.test.postgres-user=archforge -Darchforge.test.postgres-password=archforge \
  -Duser.timezone=UTC test
```

`infrastructure/loadtest/saved-lists.js` is the k6 mix: one account per virtual
user (the list is owner-scoped and the gateway rate-limits per user), and per
iteration `GET /problems/saved`, two concurrent `POST`s of the same problem,
`GET` again, `DELETE` -- five requests per six seconds, ~50/minute per user
under the 60/minute budget. The double-save is the matrix's "concurrent
double-save": the VU asserts both saves return 204 and that the list still
contains the problem exactly once. Each run is a 60 s profile (10 s ramp, 40 s
hold, 10 s down) at 150 VUs; the summary is k6's nearest-rank percentile over
the whole run.

`SavedListConcurrencyTest` is the same race in the small: eight callers
released on a barrier against one published problem, ten rounds with a fresh
user each. Every caller must succeed, and exactly one row must remain.
Postgres is real because the race lives in the gap between a read and a commit;
the test creates its own schema and drops it, like the other Postgres tests.

The race, before and after the fix:

| run | double-saves / racers | failed saves | duplicate rows seen |
| --- | --: | --: | --: |
| 3-VU k6 smoke, old code | 25 | 11 (HTTP 500, duplicate key) | 0 |
| `SavedListConcurrencyTest`, old code | 8 in round 0 | 7 | 0 |
| `SavedListConcurrencyTest`, fixed | 10 rounds x 8 | 0 | 0 |
| 150-VU k6, fixed, run 1 | 1 266 | 0 | 0 |
| 150-VU k6, fixed, run 2 | 1 273 | 0 | 0 |

The two 150-VU runs on the fixed code (all times in milliseconds):

| run | VUs | requests | failures | list p95 (median) | save p95 (median) | unsave p95 (median) | duplicate rows |
| --- | --: | --: | --: | --: | --: | --: | --: |
| 1 | 150 | 6 481 | 0 | 495.44 (31.2) | 260.37 (34.8) | 137.03 (24.6) | 0 / 1 266 |
| 2 | 150 | 6 516 | 0 | 418.39 (11.4) | 245.51 (14.4) | 122.13 (12.2) | 0 / 1 273 |

Server-side, from the design service's own actuator after the runs (all
requests: 13 018, 249.36 s total, max 1.384 s):

| endpoint | requests | total | mean | max |
| --- | --: | --: | --: | --: |
| `GET /problems/saved` | 5 078 | 73.49 s | 14.5 ms | 359 ms |
| `POST`/`DELETE /problems/{id}/save` | 7 617 | 128.39 s | 16.9 ms | 324 ms |

**Reading.** The pair-uniqueness half of the criterion passes and the p95 half
does not. Zero requests failed and no list ever showed a problem twice, but the
250 ms p95 target was missed on the list GET in both runs (495 / 418 ms; the
save sat at 260 / 246, the unsave at 137 / 122). The miss is queueing in front
of the service, not the saved-list query: the service itself averages ~15 ms
with a 359 ms max, and the trivial unsave also has a 1.93 s client max --
section 3 already places this platform's saturation between 100 and 250
read-only VUs on the shared 1.85 GiB Docker VM. What the double-save really
found is a correctness bug: `saveProblem` was check-then-insert, so two
concurrent saves both read no row, both inserted, and the loser got a
duplicate-key 500 (11 of 25 at 3 VUs, 7 of 8 racers in the first JUnit round).
The insert is now one `ON CONFLICT DO NOTHING` statement -- the same pattern
`SubmissionEventRepository.append` already uses -- so there is no window, and
the first save's timestamp is kept. The counterexample is green and the 150-VU
runs have no failed request.

**Decision: KEEP, with the concurrent save fixed.** The (user, problem) key is
still the right shape, and none of the researched alternatives (Redis sets, a
materialised view, event sourcing) addresses a p95 dominated by shared-VM
queueing while the list read costs 15 ms server-side. The k6 profile and
`SavedListConcurrencyTest` are the regression guards: a save path that returns
500 under a race, a list that shows a pair twice, or a further p95 collapse
fails them.

## 29. Request size limits: the largest documented topology, and oversized bodies refused before they are read

Reproduce with:

```bash
./mvnw -pl services/design-service -am \
  -Dtest=RequestSizeLimitBenchmarkTest -Dsurefire.failIfNoSpecifiedTests=false test
```

`RequestSizeLimitBenchmarkTest` drives the production `RequestSizeLimitFilter`
(8 MB, `application.yml`'s default) two ways. The **maximum topology** is built
from the real `Topology`/`CanvasNode`/`CanvasEdge` contract model at every limit
`SchemaValidator` documents -- 500 nodes, 2 000 edges, 128-char ids, 200-char
labels, 32 config entries whose values total 4 096 characters per node -- and
serialised with Jackson; the test first asserts the fixture is at those limits
(so "it fits" cannot pass because the payload shrank), then measures its bytes and
pushes the same bytes through the filter. The **oversized** requests declare a
length but offer a body only through `getInputStream()`: that call is counted and
the stream throws on its first read. A filter that answered 413 only after
touching the body would fail on the read, not on the status. The cap boundary and
the no-length case are pinned too, and ten 50 MiB requests run concurrently.

| nodes | edges | config entries | config chars | payload bytes | cap bytes | headroom | filter |
| --: | --: | --: | --: | --: | --: | --: | :-- |
| 500 | 2 000 | 32 | 4 096 | 3 966 076 | 8 388 608 | 2.12x | passed |

| case | declared bytes | status | body opened | parser ran |
| --- | --: | --: | --: | :-- |
| exactly the cap | 8 388 608 | 200 | 0 | yes |
| one byte over the cap | 8 388 609 | 413 | 0 | no |
| 50 MiB body | 52 428 800 | 413 | 0 | no |
| no declared length (chunked) | -1 | 200 | 0 | yes |
| ten concurrent 50 MiB bodies | 52 428 800 each | 413 each | 0 | no |

**Reading.** The maximum documented topology is 3.97 MB, less than half the cap,
so the 8 MB default has 2.12x headroom over everything the schema bounds. Free-text
fields (description, handles, labels on edges) have no documented maximum and are
filled generously here; they are bounded only by this cap, so the measured size is
a lower bound on the worst case and the headroom is the honest one. The refusal is
an ordering, not just a status: for a 50 MiB declared body the body stream is
never opened and the chain behind the filter never runs, which is what "before
Jackson parses it" means. Ten of those at once request zero bytes in total, so the
no-OOM half is a property of the mechanism -- the check is a length comparison and
nothing is buffered -- rather than a heap observation that a GC pause could
confuse. The boundary is the documented one: the cap itself passes (`>`), one byte
over is refused, and a chunked body with no declared length is deliberately not
checked here because the container and the gateway bound it.

**Decision: KEEP.** The filter is the right mechanism -- O(1) memory, a real
bound, and 413 before any parser -- and no alternative was adopted. The test is
the regression guard: a filter that reads the body, refuses at the wrong
boundary, stops refusing an oversized request, or lets a topology at the
documented limits be rejected fails it.

## 30. Conditional GET: bytes on the wire for repeated reads

The run page polls `GET /api/v1/submissions/{id}` every 2 s while a run is in
progress, and most of those polls find nothing changed. The design service now
answers these reads with a strong `ETag` (SHA-256 of the representation's JSON)
and `Cache-Control: private, no-cache`, and a poll that sends the tag back as
`If-None-Match` gets `304 Not Modified` with no body. The tag is computed from
the body *after* the ownership check, so it is never a cross-account validator:
another user's request is refused (404) before any comparison happens.

Reproduce with the stack up and a completed run:

```bash
ETAG=$(curl -s -D - -o /dev/null -H "Authorization: Bearer $TOKEN" \
  http://localhost:8080/api/v1/submissions/$ID | awk 'BEGIN{IGNORECASE=1}/^etag:/{print $2}')
curl -s -o /dev/null -w '%{http_code} %{size_download} %{time_total}\n' \
  -H "Authorization: Bearer $TOKEN" -H "If-None-Match: $ETAG" \
  http://localhost:8080/api/v1/submissions/$ID
# 304 0 0.077
```

`size_download` is the body, median of five runs on the same machine. The
baseline is the same request without `If-None-Match` (a full 200), measured
before the change; `304` is the unchanged poll afterwards.

| Endpoint | 200 identity | 200 gzip | 304 unchanged poll | body reduction |
| --- | --: | --: | --: | --: |
| `GET /submissions/{id}` (detail) | 5054 B | 1719 B | 0 B | 100% |
| `GET /submissions` | 513 B | 353 B | 0 B | 100% |
| `GET /problems` | 4564 B | 1482 B | 0 B | 100% |
| `GET /leaderboard` | 164 B | 108 B | 0 B | 100% |

Headers are not free, so the honest total on the wire for the detail read is
5601 B identity, 2290 B gzipped, and 497 B for a 304: 91.1% fewer bytes than
identity and 78.3% fewer than gzip. The body -- the part the poll exists to
avoid resending -- is eliminated; the remaining ~500 B is the HTTP response
line plus the gateway's rate-limit and CORS headers, which no representation
change can remove.

Latency does not regress, and the 304 is not a shortcut: the service still runs
the same queries and serialises the same body to hash it. Paired 20x200/20x304
against the detail endpoint: median 90.3 ms vs 77.1 ms, p95 222.8 ms vs
125.0 ms (excluding the ~30 s Docker Desktop port-proxy stalls documented in
section 2, which hit both paths -- three times on the 200 side, twice on the
304 side). The saving is bytes, not server time.

**Decision: KEEP.** 100% of the polled body on an unchanged run, with no
latency cost and no cross-user reuse (the body is built for the caller before
the tag is compared). Push (SSE) would still cut the request count and the
2 s lag, but its bandwidth argument is now gone.
