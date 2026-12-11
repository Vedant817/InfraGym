# Feature research and benchmark matrix

Every feature below was read out of the code in `services/*/src/main/java` and
`frontend/` (not from the README). For each one: where it lives, what it does, the
open-source alternatives and how they differ, the research it stands on, a
benchmark that decides whether to keep it, and a decision.

**Decision vocabulary**

- **KEEP** -- the current approach is right; the benchmark is a regression guard.
- **EVALUATE** -- plausible win; run the benchmark before changing anything.
- **REPLACE** -- a clear win already established; migrate.

**Available benchmark harnesses** (see `docs/BENCHMARKS.md`):

- `infrastructure/loadtest/benchmark.py` -- warm read-path medians/p95 over the
  host port, one paced request at a time (gateway auth included).
- `infrastructure/loadtest/api.js` -- k6 ramping read load, one account per VU,
  with p95/p99 thresholds per endpoint kind.
- `infrastructure/dev/smoke-test.sh --full` -- end-to-end correctness through the
  whole compile -> simulate -> aggregate -> evaluate pipeline.
- The JUnit suites per service, including the property tests named in
  `docs/INVARIANTS.md` and the golden set `DeterministicEvaluatorGoldenSetTest`.
- `frontend` `npm test` (Node's test runner over `frontend/tests/*.test.mjs`).

**A note on sources.** Web search was unavailable in this environment, so the
alternative products and papers below come from model knowledge. Facts I am not
certain of are marked **(verify)**; no URLs were invented.

---

## 1. Canvas and collaborative session

### 1.1 Canvas persistence with optimistic concurrency
- **Where:** `services/design-service` -- `CanvasRepository`, `CanvasDocument`,
  `DesignController` (`PUT /designs/{id}/topology`); `frontend/lib/api.ts`.
- **What:** the canvas is a MongoDB document with a monotonic revision; saves must
  carry `If-Match: "<revision>"` and a stale revision gets 409, a missing one 428.
- **Alternatives:** CouchDB MVCC, DynamoDB conditional writes, Postgres
  `jsonb` + `xmin`/revision column. All implement the same compare-and-set idea;
  the difference is operational (MongoDB gives document-level atomicity without a
  schema, the relational options give joins and transactions across the rest of
  the data).
- **Research:** Kung & Robinson, *Optimistic Methods for Concurrency Control*
  (1981); Bernstein & Goodman, *Concurrency Control in Distributed Database
  Systems* (1981).
- **Benchmark:** `ConditionalTopologyWriteTest.concurrentConditionalWritesHaveExactlyOneWinner`
  against real MongoDB, plus k6 `PUT /designs/{id}/topology` with N concurrent
  writers on one design; measure winners (must be exactly one per revision),
  conflict responses and p95. Criterion: no lost update in 10 000 attempts and
  p95 under the k6 250 ms target at 100 VUs.
- **Decision: KEEP** -- benchmarked (`ConditionalWriteBenchmarkTest` and
  `infrastructure/loadtest/topology-writers.js`; full table in
  `docs/BENCHMARKS.md` 18). 8 writers racing one canvas for 10 000 attempts
  produced 4 176 accepted writes and 5 824 refusals (host run through the port
  proxy; a compose-network run: 2 058 / 7 942): every revision was won exactly
  once, no update was lost, no document was a merge, and one CAS round trip is
  1.0-1.4 ms at p95 on the compose network (8.7 ms through the Windows port
  proxy).
  At 100 VUs the PUT path held p95 77-178 ms against the 250 ms target in three
  30 s runs (54 000-110 000 writes), with the stored revision equal to
  accepted + 1. MongoDB's atomic `findAndModify` is the right mechanism, and the
  409/428 split gives the client enough to recover.

### 1.2 Realtime canvas session
- **Where:** `services/canvas-session` -- `CanvasSessionService`,
  `CanvasWebSocketHandler`, Redis-backed state.
- **What:** a WebSocket per editor broadcasts topology updates and cursors to a
  session's members, keeps the latest topology in Redis with a TTL, and holds a
  per-session lock.
- **Alternatives:** Yjs/Automerge (CRDTs) or ShareDB (operational transform)
  merge concurrent edits instead of broadcasting last-writer-wins; Liveblocks and
  Figma-style multiplayer are hosted versions of the same. The current design
  converges only if editors take the lock, and a lost message is simply lost.
- **Research:** Ellis & Gibbs, *Concurrency Control in Groupware Systems* (1989,
  OT); Shapiro et al., *Conflict-free Replicated Data Types* (2011); Nicolaescu
  et al., *Near Real-Time Peer-to-Peer Shared Editing on Extensible Data Types*
  (2016, Yjs).
- **Benchmark:** two WebSocket clients editing the same node set with the lock
  contended and with it bypassed; final states must converge to one of the inputs
  with no interleaved corruption, measured over 1 000 randomised edit sequences.
  Criterion: zero divergent final states; if divergence appears, CRDT is a
  correctness fix, not an optimisation.
- **Decision: KEEP** -- measured (`CanvasConvergencePropertyTest`,
  `BENCHMARKS.md` §12): 1 000 randomised two-client sequences through the real
  revision CAS produced zero divergent or lost final states. Every refused
  write was a real revision conflict with the stored document unchanged, and
  every reload-and-retry succeeded. The session broadcast is best-effort, but
  it is not the authority: the persisted document only changes through the CAS,
  so a client that ignores the lock loses its write instead of corrupting the
  canvas. A CRDT would merge both edits -- a different product decision, not a
  correctness fix for this contract.

---

## 2. Graph compilation and validation

### 2.1 Multi-stage topology validation
- **Where:** `services/graph-compiler` -- `TopologyValidator` orchestrating
  `SchemaValidator`, `NodeTypeValidator`, `EdgeValidator`, `OrphanNodeDetector`,
  `CycleDetector`, `SemanticValidator`.
- **What:** validates structure first (counts, types, sizes, dangling edges),
  then cycles, then design-level warnings (unreachable subsystem, single point of
  failure), returning every finding in one pass instead of failing fast.
- **Alternatives:** JGraphT plus bean validation, JSON Schema (2020-12) for the
  structural half, or OPA/Rego policies for the semantic rules. JSON Schema has no
  graph reachability or cycle constraints; JGraphT has the algorithms but no
  topology domain model; OPA is strong for policy but adds a runtime and a
  language for rules that are currently plain Java.
- **Research:** JSON Schema specification (2020-12); Cormen, Leiserson, Rivest,
  Stein, *Introduction to Algorithms* (3rd ed. 2009) for the graph primitives.
- **Benchmark:** JUnit over generated topologies at the limits (500 nodes,
  2 000 edges, max config bytes) and pathological shapes (fully connected,
  long chain); measure validation wall time and that every finding is unique.
  Criterion: p99 under 50 ms at the maximum legal topology and no duplicate
  findings.
- **Decision: KEEP** -- benchmarked (`TopologyValidationBenchmarkTest`; full
  table in `docs/BENCHMARKS.md` 14). At the legal maximum -- 500 nodes, 2 000
  edges, every node's config at the 32-entry budget -- validation takes 2.29 ms
  at p50 and 4.32 ms at p99 against the 50 ms criterion (15.35 ms worst run);
  the 500-node chain is 0.49 / 2.24 ms and the fully connected 45-node graph
  (1 980 edges, rejected by the bounded cycle report) is 0.40 / 0.90 ms. The
  maximum case returns 101 findings (100 unreachable nodes in a deliberate dead
  subsystem plus one single-network note) with no repeated
  (field, code, message), so collecting every finding instead of failing fast
  does not duplicate one. Limits, ordering and one-round-trip reporting are
  deliberately specified and tested; a policy engine would add a runtime without
  removing a single validator.

### 2.2 Cycle detection
- **Where:** `services/graph-compiler` -- `CycleDetector`.
- **What:** Johnson's algorithm enumerates elementary cycles exactly once, bounded
  at 10: whole-graph SCCs are computed once (Kosaraju), and for each root the
  search is confined to its component and to vertices ranked at or after it,
  pruned with a blocked set. Each reported cycle starts at its smallest member,
  so the output is canonical and deterministic.
- **Alternatives:** Tarjan's SCC algorithm (1972) detects cyclic components in
  O(V+E) but does not name a path; Johnson's algorithm (1975) enumerates every
  elementary cycle, which is exponential in a dense graph; JGraphT offers both.
  The current code is Johnson bounded at ten reports: complete up to the cap,
  one actionable list.
- **Research:** Tarjan, *Depth-first search and linear graph algorithms* (1972);
  Johnson, *Finding all the elementary circuits of a directed graph* (1975).
- **Benchmark:** dense worst case (e.g. 30 nodes with cyclomatic number 50) and
  the 500-node limit; measure time and the number of cycles reported. On small
  graphs where Johnson is feasible, compare the reported set against Johnson's
  complete set (must be a subset, must contain every distinct cycle up to the
  cap). Criterion: no hang on the dense case (bounded by the cap) and p99 under
  50 ms at 500 nodes.
- **Decision: KEEP** -- benchmarked (`CycleDetectionBenchmarkTest`; full table in
  `docs/BENCHMARKS.md` 15). The measurement falsified the old claim that the DFS
  found every cycle: of 454 small graphs whose complete set fits under the cap,
  83 were reported incompletely (196 distinct cycles missed), because a global
  visited set never re-enters a shared vertex -- a three-node complete graph
  reported 3 of 5. The enumeration is now Johnson's, complete by construction;
  re-measured, the same corpus misses nothing, and at 500 nodes p99 is 1.2 ms
  (chain), 2.0 ms (2 000-edge DAG) and 12.1 ms (one giant component with ten
  cycles) against the 50 ms criterion. The worst shape costs 4.8x the old DFS
  because of the per-root reachability pass, still with 4.1x headroom. Bounded
  output remains the product decision; completeness up to the cap was affordable.

### 2.3 Topological scheduling
- **Where:** `services/graph-compiler` -- `TopologicalSorter`.
- **What:** Kahn's algorithm with a `PriorityQueue` on node id, so the order is
  reproducible across JVMs; on failure it extracts a concrete cycle from the
  unsorted remainder for the error message.
- **Alternatives:** DFS-based topological sort (CLRS), JGraphT's
  `TopologicalOrderIterator`, Guava's `Graphs`. All are O(V+E); the difference is
  tie-breaking. Most libraries leave ties to hash order, which is exactly the
  non-determinism this code removed -- the same design could otherwise compile to
  two different DAGs and produce two different bottleneck reports.
- **Research:** Kahn, *Topological sorting of large networks* (1962); Pearce &
  Kelly, *A dynamic topological sort algorithm for directed acyclic graphs*
  (2004).
- **Benchmark:** 500-node chain, fan-out and random DAG; compile each 1 000 times
  in separate JVMs and diff the orders. Criterion: byte-identical order across
  runs and under 5 ms per sort at 500 nodes.
- **Decision: KEEP** -- benchmarked (`TopologicalSortBenchmarkTest`; full table
  in `docs/BENCHMARKS.md` 16). At 500 nodes the sort's p99 is 0.46 ms for a
  chain, 0.84 ms for a fan-out (499 nodes ready at once) and 1.32 ms for a
  2 000-edge random DAG, against the 5 ms criterion -- the priority queue costs
  a fraction of a millisecond, and even the worst single run (2.59 ms) fits.
  Order is independent of everything it should be: 3 000 reconstructions with
  shuffled node/edge declaration order and nine fresh child JVMs produced zero
  mismatches, and the output is exactly the forced chain order and
  root-then-lexicographic leaves for the fan-out, so the id tie-break is what
  decides. Determinism is a product requirement (reproducible evaluation) and
  it now has a regression guard; no alternative was adopted.

### 2.4 Structural graph metrics
- **Where:** `services/graph-compiler` -- `GraphMetricsCalculator`.
- **What:** per-node depth, fan-in/out, memoised upstream/downstream reachable
  counts, plus graph depth, breadth (max nodes per rank) and the critical path.
- **Alternatives:** JGraphT, NetworkX (`dag_longest_path`, `topological_generations`).
  Those are correct general implementations; the value here is doing it on the
  already-sorted internal graph and in O(V+E) without materialising the transitive
  closure (the previous version allocated ~250 000 set entries for a 500-node
  chain).
- **Research:** Kelley & Walker, *Critical Path Planning and Scheduling* (1959);
  CLRS (2009).
- **Benchmark:** 500-node chain, star and layered DAG; assert O(V+E) by timing at
  125/250/500 nodes (ratio within 2.5x per doubling) and compare reachable counts
  to a naive BFS on 100 random graphs. Criterion: exact match with BFS and
  sub-linear-per-doubling growth.
- **Decision: KEEP, with the implementation corrected** -- benchmarked
  (`GraphMetricsBenchmarkTest`; full table in `docs/BENCHMARKS.md` 17). The
  measurement falsified the O(V+E) claim this entry rested on: on the chain the
  per-node pass grew 3.93x per doubling and the graph-level trio 2.86x, because
  the "counts rather than materialising" reachable sets were still boxed
  `LinkedHashSet`s (~125 000 entries per direction at 500 nodes, the cost the
  comment blamed on the version before it) and depth restarted its walk with a
  fresh memo for every node. The counts are now bit sets indexed by topological
  position (one bit per reachable node, a word-wise OR per edge) and a node with
  one neighbour is counted as neighbour + 1, materialising a set only when a
  multi-neighbour union will read it -- a chain allocates none. Depth is one
  longest-path DP over the topological order already on the graph. Re-measured,
  every doubling is 1.79-2.31x on a quiet machine (the test's guard is 3.0x, the
  quadratic signature being 4x; a loaded machine reaches 2.9x), and the counts
  match a naive BFS on all 2 067 nodes of 100 random DAGs. Exact
  distinct-reachable counts stay closure-bound in the worst case, so the claim is
  now "linear plus that term", not O(V+E); the semantics (breadth = max rank
  width, depth = longest path) are unchanged and match what the canvas draws.

### 2.5 DAG compilation and enrichment
- **Where:** `services/graph-compiler` -- `DagCompiler`,
  `GraphEnrichmentPipeline`, `SimulationParameterRegistry`, `SimulationParameters`.
- **What:** turns a validated, sorted canvas into `CompiledGraph`: per-type
  default capacity/latency/failure modes are merged with user config, node
  metrics attached, and edge protocol/bandwidth/propagation delay inferred from
  the target type.
- **Alternatives:** JGraphT as a compiled model, or pushing the defaults into the
  simulation engine's node model. The current split keeps the simulator ignorant
  of canvas JSON and the compiler ignorant of queueing, which is why the
  simulator can be unit-tested with hand-built graphs.
- **Research:** no specific paper; this is domain modelling. The provenance
  discipline resembles feature-model configuration work (Kang et al., FODA,
  1990) **(verify)**.
- **Benchmark:** compile the maximum topology 1 000 times; measure time and that
  every node type gets non-empty capacity/latency from the registry. Fuzz with an
  unknown node type and assert a compile error, never a silent default. Criterion:
  p99 under 20 ms at 500 nodes and zero silent defaults.
- **Decision: KEEP** -- benchmarked (`DagCompilationBenchmarkTest`; full table in
  `docs/BENCHMARKS.md` 19). At the legal maximum (500 nodes, 2 000 edges, every
  node type, one override per routing slot) a full compile takes 6.42 ms at p50
  and 10.80 ms at p99 against the 20 ms criterion (14.83 ms worst run; the
  module-suite repeat measured p99 11.84). The "zero silent defaults" half found
  one: `CLIENT` had no registry entry, so a client node compiled with empty
  capacity and latency and -- being an entry point -- pinned the whole design at
  the simulator's 1 rps floor; the registry now declares it, and the benchmark
  asserts coverage over `NodeType.values()` so an absent type fails there rather
  than passing vacuously. An unknown node type still fails compilation with the
  node and type named, and every override still reaches its declared slot.

---

## 3. Simulation engine

### 3.1 Tick-based queueing simulation
- **Where:** `services/simulation-engine` -- `DiscreteEventSimulator`,
  `ComponentState`.
- **What:** a deterministic, fixed-tick fluid/queue model over the DAG: each tick
  routes offered load in topological order, each component serves up to its
  capacity, overflow buffers or fails by type, and backlog, queue age,
  utilisation, error rate and path latency are recorded per node.
- **Alternatives:** SimPy (process-based discrete-event simulation in Python),
  JaamSim, CloudSim (cloud datacenter modelling), OMNeT++ (network simulation),
  AnyLogic. They are event-driven and general; this engine is tick-driven and
  domain-specific. Event-driven is more accurate for arbitrary service-time
  distributions; fixed-tick is simpler to make reproducible and to publish
  telemetry from, but has a tick-resolution error and is a deterministic
  approximation, not a statistical DES.
- **Research:** Erlang, *Solution of some problems in the theory of probabilities
  in telephone and telegraph exchanges* (1917) **(verify title)**; Little,
  *A Proof for the Queuing Formula L = λW* (1961); Kingman, *The single server
  queue in heavy traffic* (1961); Law & Kelton, *Simulation Modeling and Analysis*
  (5th ed. 2015).
- **Benchmark:** single-node graphs with declared capacity `c`, concurrency and
  service time, driven at ρ = 0.5, 0.8, 0.95. Compare simulated p50/p95/p99 and
  mean queue depth against the closed-form M/M/c and M/D/1 values and Kingman's
  heavy-traffic approximation. Also assert the accounting identity on every run
  (`SimulationAccountingPropertyTest` already proves it for generated totals).
  Criterion: relative error under 10% for p50 and under 25% for p99 in stable
  regimes, monotone in ρ, and no simulated percentile below the analytic mean.
- **Decision: KEEP** -- benchmarked (`QueueingModelBenchmarkTest`; full table in
  `docs/BENCHMARKS.md` 4): at rho = 0.5 / 0.8 / 0.95 the engine reports p50
  11.53 ms and p99 12.97 ms at every rho for a 10 ms service, against M/D/1 p99
  44.8 / 114.1 / 459.4 ms and M/M/c 92.1 / 230.3 / 921.0 ms, with mean queue
  depth 0.000 against 0.25 / 1.6 / 9.0. The 10%/25% criterion therefore fails
  against every model at every rho -- structurally, not from a defect: the
  engine is a deterministic fluid model (flat arrivals, constant per-tick
  service) whose latency deliberately excludes queueing delay, reporting
  backlog as `queue_depth`/`queue_age_ms` instead. A Little's-law wait would
  change nothing because the queue is empty below capacity; matching the
  formulas needs stochastic arrivals or service times, a different model class
  rather than a fix to this one. The test now guards the defining property
  (latency independent of utilisation), so a future change that adds real
  waiting must revisit this decision.

### 3.2 Capacity and service-time model
- **Where:** `services/simulation-engine` -- `NodeCharacteristics`.
- **What:** resolves each node's sustained rate from capacity/throughput keys
  (min of rate and IOPS-derived ceiling), concurrency (rate = concurrency /
  service time), type-specific latency keys and a queue bound; undeclared values
  get documented defaults.
- **Alternatives:** Kubernetes-style requests/limits (a scheduling model, not a
  throughput model), PDQ (Pretty Damn Quick) for closed queueing networks, or
  handing capacity straight to the simulator with no defaults. The current model
  is the only one that maps a canvas component to a service rate.
- **Research:** Gunther, *Guerrilla Capacity Planning* (2007); Little (1961).
- **Benchmark:** `NodeCharacteristicsTest` extended with a table of every node
  type from `SimulationParameterRegistry`; recompute `sustainedRateRps()` by hand
  from concurrency and service time. Criterion: every declared type's rate equals
  the hand computation and no type falls back to an undeclared latency silently.
- **Decision: KEEP** -- benchmarked (`NodeCharacteristicsTest.RegistryTable`;
  full table in `docs/BENCHMARKS.md` 20). All 14 registry types resolve with
  both a rate and a latency declared, so none lands on the 1 rps / 1 ms floors,
  and every resolved value equals the hand computation from the registry's own
  numbers: client 100 000 rps / 1 ms, database 3 000 rps after its 3 000 IOPS
  ceiling, storage 1 250 rps from 100 Mbps, function 1 000 rps / 50 ms. The
  concurrency cap never binds below the advertised rate -- exact for the worker
  (10 / 100 ms = 100 rps), 2x headroom for the function (2 000 vs 1 000) -- so
  the type-keyed lookup is validated and nothing was changed. The table is an
  exhaustive switch over `NodeType`, so a new type must be derived before it
  compiles.

### 3.3 Workload generation
- **Where:** `services/simulation-engine` -- `WorkloadGenerator`,
  `WorkloadProfile`; scenarios declared in `ScenarioType`
  (`services/contracts`).
- **What:** derives nominal sustainable capacity from the graph's bottleneck and
  builds phase-shaped offered load for each of 10 scenarios (steady, 5x spike,
  10x flash sale, collapse, failure, saturation, partition, region loss), with
  warmup and post-run phase handling.
- **Alternatives:** k6/Locust traffic shapes (for real systems), open-model vs
  closed-model generators. The important difference is that this generator is
  relative to the design's own capacity, so one scenario works for 50 rps and
  500 000 rps alike; external load tools use absolute rates.
- **Research:** Schroeder, Wierman, Harchol-Balter, *Open Versus Closed: A
  Cautionary Tale* (2006) -- open-loop bursts are the right model for external
  traffic, closed loops hide saturation.
- **Benchmark:** `WorkloadGeneratorTest`/`WorkloadProfileTest` extended with
  assertions per scenario: peak multiplier equals the declared extreme, phases
  are monotone where intended, offered load integrates to the expected request
  count, and past-the-end holds the last rate. Criterion: all 10 scenarios match
  their declaration and no profile drops to zero at the end unless declared.
- **Decision: KEEP** -- benchmarked (`WorkloadProfileTest`; full table in
  `docs/BENCHMARKS.md` 13). At 10/60/600 s and 1 s/0.5 s ticks, all ten
  scenarios reach exactly the extreme they declare (peak for a burst, trough
  for a collapse, baseline for a 1.0 scenario), never leave
  `[0, max(declared, 1)] x baseline`, integrate to the declared request count
  within 3e-12, and hold their last rate past the end -- 540 s of hold for a
  600 s failure run, whose profile is 60 s. Zero violations, so no profile
  changed. One expectation was corrected: a bare `sum(arrivals) == integral`
  cannot hold for a ramp, because the engine samples at tick starts; the test
  records the exact half-tick-per-ramp term instead of bending a shape to fit
  it. Declarative scenarios next to the enum values are the right shape, and
  the property test is now the regression guard on profile arithmetic.

### 3.4 Failure injection
- **Where:** `services/simulation-engine` -- `FailureInjector`.
- **What:** deterministically selects matching components (by scenario target
  and fraction), gives each the node's own declared failure mode, schedules a
  start/end window inside the run, and derives the downstream blast radius from
  graph reachability.
- **Alternatives:** Chaos Mesh, LitmusChaos, Gremlin, Chaos Monkey. Those inject
  real faults into real infrastructure; this injects modelled faults into a
  simulated DAG. The model can therefore be replayed exactly (same seed, same
  plan), which real chaos tools cannot promise.
- **Research:** Basiri et al., *Chaos Engineering* (IEEE Software, 2016);
  *Principles of Chaos Engineering* (2019) **(verify year/venue)**.
- **Benchmark:** `FailureInjectionPropertyTest` runs every scenario x seed over
  1 000 generated topologies (1-20 nodes, every `NodeType`, random acyclic edges)
  and asserts on graphs with 0, 1 and N matching nodes: failed nodes stay inside
  the scenario's category whenever it matches anything, exactly
  `min(N, max(1, ceil(fraction * N)))` of the N resolved targets fail,
  `affectedNodeIds` equals the edge-list reachability closure and `blastRadius`
  the direct dependents, the same seed reproduces the ordered plan (another seed
  may differ), and `FailureTarget.NONE` or an empty graph fails nothing. Criterion:
  100% invariant holds across generated graphs. Result: 20 000 plans, zero
  violations (table in `docs/BENCHMARKS.md` 11).
- **Decision: KEEP** -- deterministic, derived propagation is exactly what a
  scoring platform needs, and the property test holds it on 20 000 generated
  plans. One recorded correction: when no node matches the requested category the
  injector deliberately widens to interior components (entry points last) rather
  than failing nothing, so the benchmark asserts that contract instead of an
  empty plan. Richer failure modes are an EVALUATE only if scenarios demand them.

### 3.5 Run execution and resource bounds
- **Where:** `services/simulation-engine` -- `SimulationRunService`,
  `SimulationProperties`, `SimulationExecutorConfig`.
- **What:** runs one simulation to completion with a wall-clock deadline
  (checked every N ticks), bounds ticks and total samples per run
  (attacker-influenced input), batches telemetry, flushes and awaits acknowledgement
  before publishing `COMPLETED`, and announces lifecycle transitions in order.
- **Alternatives:** virtual threads or Reactor for concurrency, or letting Kafka
  consumer concurrency bound the work. The current fixed worker pool with a
  caller-runs overflow policy trades latency for back-pressure; virtual threads
  would remove the pool sizing question but not the CPU bound of the tick loop.
- **Research:** Amdahl's law (1967) for the parallel fraction; Kleppmann,
  *Designing Data-Intensive Applications* (2017) for the ordering guarantees.
- **Benchmark:** submit K concurrent runs (K = workers, 2x workers) on the same
  fixed graph via `smoke-test.sh --full`/k6; measure wall time per run, queue
  wait, and that no run exceeds its sample or tick cap. Criterion: p95 wall time
  within 1.5x of the single-run time up to K workers and no abandoned run at the
  default caps.
- **Decision: KEEP** -- benchmarked (`RunExecutionBenchmarkTest`; full table in
  `docs/BENCHMARKS.md` 21). The caps hold on every run at the legal maximum
  (500 nodes, 60 ticks, 235 020 samples per run): no run was abandoned,
  rejected or failed, none dropped a sample, and the sample ceiling clamps a
  600-tick request to 444 ticks without abandoning it. The pool dispatches
  immediately up to its worker count (p95 queue wait 0.2 ms) and queues one
  run time beyond it. The 1.5x wall-time criterion is **not met**: two or four
  concurrent runs take 1.66-2.14x a solo run, and the bisect shows why -- the
  simulator itself scales 1.85-1.99x with a peer and event creation
  1.77-1.81x, but publication only 1.07-1.11x, because every sample crosses
  one bounded queue into one drain thread. Virtual threads or Reactor would
  not change that, so no alternative was adopted; per-run publication is the
  measured lever if it ever matters. The test guards the caps, the immediate
  dispatch and the shared-publication envelope.

---

## 4. Telemetry aggregation

### 4.1 Tick-window aggregation
- **Where:** `services/telemetry-aggregator` -- `RunAggregation`, `TickWindow`,
  `RunRegistry`, `TelemetryConsumer`.
- **What:** groups samples by `(simulationId, node, metric)` into windows of 10
  simulated ticks, closes a window when a later window arrives for that series,
  handles out-of-order and late samples (counted, not silently dropped), and
  emits empty windows because a gap is information.
- **Alternatives:** Kafka Streams windowed aggregation, Apache Flink event-time
  windows, ksqlDB. Those give watermarks, exactly-once and scaling for free but
  bring a processing framework and its runtime; the current code is a
  deterministic, single-partition-per-run fold with explicit ordering rules.
- **Research:** Akidau et al., *The Dataflow Model* (2015); Carbone et al.,
  *Apache Flink* (2015); Kreps, Narkhede, Rao, *Kafka: a Distributed Messaging
  System for Log Processing* (2011).
- **Benchmark:** replay a recorded run's telemetry twice -- in order and with a
  bounded shuffle -- and diff the published windows. Measure throughput
  (samples/s) and memory against the framework alternative only if scale demands
  it. Criterion: identical window contents under bounded reordering and no
  uncounted late sample.
- **Decision: KEEP** -- benchmarked (`TickWindowAggregationBenchmarkTest`; full
  table in `docs/BENCHMARKS.md` 22). At the engine's maximum shape (270 000
  samples, 4 500 series, 27 000 windows) the in-order replay matches a plain
  `tick / windowSize` oracle window for window, and a bounded skew of up to 25
  ticks per series -- the strongest reorder the one-partition guarantee still
  allows -- reproduces every window and roll-up field for field, with zero late
  samples. When order is deliberately broken every refused sample is counted: a
  reversed series accepts 10 and records 50 late, and three full shuffles each
  account for all 270 000 samples (about 54.5k accepted + 215.3k late). The fold
  sustains about half a million samples/s against the under-8k/s a maximum-shape
  run emits over the ~35 s pipeline, so there is no scale pressure to justify a
  stream framework; a framework would re-express the same ordering rules less
  transparently.

### 4.2 Percentile computation
- **Where:** `services/telemetry-aggregator` -- `SampleWindow`;
  `services/contracts` -- `Distribution`.
- **What:** retains up to 2 000 samples per window, marks the window truncated
  beyond that, and computes exact nearest-rank p50/p95/p99, std-dev and
  fraction-at-or-below from the sorted samples; the engine shares the same
  `Distribution` so its report and the aggregator cannot disagree.
- **Alternatives:** HdrHistogram (bounded memory, configurable significant
  digits), DDSketch (relative-error guarantees, fully mergeable), t-digest
  (accurate tails, mergeable, no hard guarantee), KLL sketches (provable rank
  error), Prometheus native histograms. All trade exactness for bounded memory;
  this code trades memory for exactness and silently truncates at 2 000 samples.
- **Research:** Greenwald & Khanna, *Space-Efficient Online Computation of
  Quantile Summaries* (2001); Karnin, Lang, Liberty, *Optimal Quantile
  Approximation in Streams* (2016); Masson, Kipf, Kalkowski, *DDSketch* (2019);
  Dunning & Ertl, *Computing Extremely Accurate Quantiles Using t-Digests*
  (2019) **(verify venue)**.
- **Benchmark:** replay real runs through the aggregator and compare exact
  percentiles with HdrHistogram (3 significant digits) and DDSketch (relative
  accuracy 0.01); measure relative error at p50/p95/p99 and heap retained per
  run. Criterion: p99 relative error under 1% for either sketch and at least 5x
  less retained memory than the sample list; then it is a REPLACE.
- **Decision: KEEP** -- benchmarked (`PercentileSketchBenchmarkTest`; full table
  in `docs/BENCHMARKS.md` 5). At 1 000 000 samples a log-bucketed sketch
  (gamma = 1.01) does clear the criterion: p99 error at most 0.38% and 655-1157x
  less memory across uniform, lognormal, bimodal and Pareto. But sketch memory
  tracks the value span, not the sample count: a window holds 10 samples per
  series, where the sketch is 2x *larger*, and even at the 2 000-sample roll-up
  cap the best measured ratio is 4.31x, under the 5x bar. Exactness is also a
  contract -- the engine and aggregator share `Distribution`, and the telemetry
  tests assert exact values. Revisit only if percentiles move to a stream-scale
  setting where samples per sketch are in the tens of thousands.

### 4.3 Whole-run summary and accounting
- **Where:** `services/telemetry-aggregator` -- `AggregatePublisher`;
  `services/contracts` -- `AggregatedMetricEvent`, `SimulationSummaryEvent`.
- **What:** rolls every series up for the run, publishes windowed aggregates and
  the summary keyed by `simulationId`, and carries totals (offered/served/failed/
  backlogged) that reconcile.
- **Alternatives:** OpenTelemetry metrics with Prometheus/Micrometer. Those are
  for observing a running system; this is a per-run analytical summary tied to a
  submission. Micrometer is already used for the services' own metrics.
- **Research:** OpenTelemetry metrics specification **(verify version)**;
  Prometheus documentation on histograms and summaries **(verify version)**;
  JCGM 100:2008 (GUM) for the value-plus-uncertainty presentation.
- **Benchmark:** `SimulationAccountingPropertyTest` (exists) plus a replay check
  that the summary's p99 equals the merged window distribution's p99. Criterion:
  accounting residual within one request and summary/window percentiles
  identical.
- **Decision: KEEP** -- benchmarked (`SummaryAccountingBenchmarkTest`; full
  table in `docs/BENCHMARKS.md` 23), with `SimulationAccountingPropertyTest`
  still green. On a maximum-shape run (500 components x 9 metrics x 60 ticks,
  270 000 samples) the summary's P50/P95/P99 equal the merged window
  distribution for all 500 components (0 mismatches of any percentile), and the
  merged windows equal a plain sort of the raw corpus, so the windows partition
  the run. All 2 000 carried window aggregates match their windows' counts,
  tick ranges and latency-only percentiles. The accounting warning flips exactly
  at the documented one-request tolerance: residual 0 and 1 reconcile silently,
  residual 2 does not and is warned. One measured bound: at this shape the
  summary carries 2 000 of 27 000 window aggregates (7.4%, `MAX_SUMMARY_WINDOWS`)
  with a caveat on the record -- the per-component percentiles come from the
  roll-up, not that capped list, so this is a stated limit, not a defect. The
  identity is now measured end to end as well as proven over generated totals,
  and the summary is the deterministic evaluator's only input, so inconsistency
  there would poison every score.

---

## 5. Evaluation

### 5.1 Deterministic evaluator criteria
- **Where:** `services/ai-evaluator` -- `DeterministicEvaluator`,
  `ArchitectureAnalysis`.
- **What:** starts at 100 and deducts `weight * min(1, (observed - threshold) /
  threshold)` for each breached threshold across eight criteria (latency, errors,
  capacity, backlog, queueing, resilience, structure, observability), caps the
  score when the trace is incomplete, and emits typed findings, strengths,
  caveats and recommendations.
- **Alternatives:** Drools/OPA for rules as data, OpenSSF Scorecard for a
  published weighted-checklist model, SLO error budgets (Google SRE) for
  threshold-based scoring. Drools/OPA make weights editable without a build but
  add a runtime and a language for arithmetic that is currently pure and
  exhaustively testable; error budgets are the closest conceptual model but
  assume production SLIs, not one simulated run.
- **Research:** Beyer et al., *Site Reliability Engineering* (2016); Saaty,
  *The Analytic Hierarchy Process* (1980) for weight elicitation **(verify
  applicability)**; JCGM 100:2008.
- **Benchmark:** the golden set (`DeterministicEvaluatorGoldenSetTest`) plus a
  sensitivity sweep: perturb each threshold/weight by +/-20%, re-score the
  golden summaries, and measure rank correlation between the original and
  perturbed orderings. Criterion: all golden cases pass and Spearman rank
  correlation above 0.9 for every single-parameter perturbation; a lower value
  means the weight is doing more than its evidence supports.
- **Decision: KEEP** -- arithmetic is the strongest consistency measure
  available; the weights deserve the EVALUATE sweep, not the mechanism. The
  sweep is now measured (`DeterministicEvaluatorSensitivityTest`; full table in
  `docs/BENCHMARKS.md` 7): across 47 designs every parameter keeps Spearman rho
  above 0.9 at +/-20% (lowest 0.951, `p99LatencyMs`), so no weight is
  over-sensitive enough to revisit. `incompleteTracePenalty` is declared but
  never read, so its 1.000 is vacuous -- wire it in or remove it.

### 5.2 LLM narrative judge and self-consistency
- **Where:** `services/ai-evaluator` -- `ArchitectureEvaluationService`,
  `NarrativeModel`, `SpringAiNarrativeModel`, `EvaluationPrompt`,
  `EvaluatorProperties`.
- **What:** samples the model k=3 times in parallel at temperature 0 with seed 42
  (provider permitting), gets one band per rubric criterion as typed JSON, takes
  a majority per criterion (ties to the worse band), records the spread when
  samples disagree or fail to vote, and stores prompt version and decoding
  parameters with the evaluation. The model cannot change the deterministic
  score.
- **Alternatives:** RAGAS (metric suite for RAG: faithfulness, answer
  relevance), DeepEval (pytest-style LLM evaluation with built-in judges),
  promptfoo (prompt/assertion harness with model-graded asserts), OpenAI Evals,
  lm-evaluation-harness. They package metric libraries and test harnesses but do
  not do per-criterion self-consistency over the same structured rubric, nor tie
  the judge to a deterministic arithmetic score. G-Eval is the closest method
  (criterion decomposition with reasoning).
- **Research:** Wang et al., *Self-Consistency Improves Chain of Thought
  Reasoning in Language Models* (2022/ICLR 2023); Liu et al., *G-Eval* (2023);
  Zheng et al., *Judging LLM-as-a-Judge with MT-Bench and Chatbot Arena* (2023);
  Cohen (1960); Krippendorff (1970); Guo et al., *On Calibration of Modern
  Neural Networks* (2017).
- **Benchmark:** N fixed designs x 3 samples x 5 repeats; measure band agreement
  across repeats, the fraction flagged unstable, judge latency and token cost.
  Then, once human labels exist, kappa against them. Criterion: at least 90%
  repeated band agreement on designs that are not flagged, every disagreement
  flagged, and cost per evaluation recorded (not guessed).
- **Decision: KEEP** -- the architecture (deterministic score, model as advisory
  with recorded spread) is the right one. Calibrated with a controlled stub
  (`JudgeCalibrationTest`, docs/BENCHMARKS.md 6): every disagreement and every
  failed sample is flagged, the majority is kept with ties to the worse band,
  and the agreement arithmetic reproduces hand-computed kappa to 1e-9. Kappa
  against people stays EVALUATE because it needs labelled data that does not
  exist yet.

### 5.3 Judge agreement metrics
- **Where:** `services/ai-evaluator` -- `AgreementMetrics` (CLI).
- **What:** reads `submissionId,judgeLabel,humanLabel` CSV rows, computes exact
  agreement and unweighted Cohen's kappa, bands the result with Landis & Koch,
  and prints every disagreement. Nothing calls it; no labels exist in the repo.
- **Alternatives:** scikit-learn `cohen_kappa_score` (supports weighted kappa),
  statsmodels inter-rater agreement, the R `irr` package, Krippendorff's alpha
  implementations. They cover more statistic (weighted kappa, alpha, confidence
  intervals) and are battle-tested; this one is dependency-free Java.
- **Research:** Cohen, *A Coefficient of Agreement for Nominal Scales* (1960);
  Landis & Koch, *The Measurement of Observer Agreement for Categorical Data*
  (1977); Krippendorff, *Content Analysis* (1970; 2nd ed. 2004).
- **Benchmark:** a synthetic CSV with known label counts; compare kappa against
  scikit-learn's value (computed once in a script) and against a hand-worked
  example. Criterion: exact match to 1e-9; then add weighted kappa because bands
  are ordinal (adjacent-band disagreements currently count as full
  disagreements).
- **Decision: EVALUATE** -- the metric is right but unweighted and unwired; the
  cheapest improvement is quadratic-weighted kappa plus a labelled set. Not
  executed: the calibration needs human labels, and its arithmetic half is
  already measured in `docs/BENCHMARKS.md` 6.

### 5.4 Knowledge retrieval (RAG)
- **Where:** `services/ai-evaluator` -- `KnowledgeRetriever`; Spring AI
  `VectorStore` over pgvector.
- **What:** when enabled, embeds a query derived from the run summary and fetches
  top-k reference documents above a similarity threshold, reporting the
  references (with similarity) or a note when the store is off/unreachable/empty.
  Disabled by default.
- **Alternatives:** pgvector (current), Qdrant, Weaviate, Milvus, Chroma, FAISS.
  They differ in index type, filtering and ops burden; pgvector is the right
  default when Postgres already exists. The retrieval side also has hybrid
  (BM25 + dense) alternatives, which matter for architecture names and metrics
  that exact-match poorly under embeddings.
- **Research:** Lewis et al., *Retrieval-Augmented Generation for
  Knowledge-Intensive NLP Tasks* (2020); Karpukhin et al., *Dense Passage
  Retrieval* (2020); Malkov & Yashunin, *HNSW* (2018/TPAMI 2020).
- **Benchmark:** a labelled set of design summaries mapped to the reference document a
  human would cite; measure recall@4 and MRR with and without hybrid search,
  plus retrieval latency per evaluation. Criterion: enable only if recall@4 is
  above the no-retrieval baseline (measured by judge agreement or human rating),
  not merely because retrieval runs.
- **Decision: EVALUATE** -- disabled by default is correct until there is
  evidence that references improve the narrative; the failure reporting is
  already right. Not executed: blocked on an embedding model and a labelled
  retrieval set, neither of which exists here.

---

## 6. Problem library and scoring

### 6.1 Rubric model
- **Where:** `services/design-service` -- `RubricCriterion`.
- **What:** a typed criterion (METRIC/COMPONENT/REDUNDANCY/EVALUATION) with
  metric, operator, threshold, node type, weight and a `required` flag, validated
  at construction and parsed from stored JSON with a named error for a malformed
  entry.
- **Alternatives:** JSON Schema for shape plus OPA for semantics, or rubric rows
  in a normalised table. The record is the middle: schema and semantics in one
  place, no runtime.
- **Research:** Brookhart, *How to Create and Use Rubrics* (2013); Saaty (1980)
  for weighting.
- **Benchmark:** fuzz malformed JSON (missing kind, metric-less METRIC,
  non-positive weight, redundancy threshold 0) and assert a specific error each
  time; property-test that arbitrary positive weights cannot overflow the sum
  (`ProblemScorerTest` already proves this for 50 generated pairs). Criterion:
  no malformed rubric is accepted.
- **Decision: KEEP** -- benchmarked (`RubricModelBenchmarkTest`; full table in
  `docs/BENCHMARKS.md` 24). All 16 malformed shapes are refused -- a blank key, a
  missing kind, a METRIC without metric or operator, a COMPONENT/REDUNDANCY
  without node type, a zero redundancy threshold, zero and negative weights, a
  null element, unknown enums, a non-array, truncated JSON, a wrong-typed weight
  and a duplicate key -- and none is accepted. Fifteen already named the
  offending entry; the sixteenth, a null array element, surfaced as
  "Rubric is not a valid JSON array of criteria: null" because an NPE from
  `List.of` was wrapped by the catch-all, so `parseList` now refuses null elements
  with their index. 250 seeded legal rubrics (1 169 criteria, weights up to
  `Integer.MAX_VALUE`, every kind) survive the Jackson round trip and revalidate
  idempotently, 0 mismatches. The weight-sum overflow is already proven by
  `ProblemScorerTest` over generated pairs (invariant #12), so it was not redone.
  Validation lives with the type and is now measured as complete.

### 6.2 Rubric scoring
- **Where:** `services/design-service` -- `ProblemScorer`, `ProblemScore`,
  `RubricOutcome`.
- **What:** aggregates the run's metrics conservatively (worst component for
  latency/errors, lowest cache hit rate), evaluates each criterion, and returns
  the weight-normalised share (long arithmetic), with `required` failures
  blocking a pass regardless of score.
- **Alternatives:** hidden unit-test graders (LeetCode style), OPA policies, or
  human review. Unit tests grade code, not architectures; OPA would make the
  rubric a policy but cannot easily read the run's telemetry model. The weighted
  rubric is the right abstraction for a design exercise.
- **Research:** Brookhart (2013); Dawes, *The Robust Beauty of Improper Linear
  Models in Decision Making* (1979) -- simple weighted sums are hard to beat and
  easy to explain.
- **Benchmark:** one fixture per built-in problem with the expected per-criterion
  outcome and total; assert exact scores and required-criterion blocking.
  Criterion: exact match for all catalog problems and the fallback path when a
  rubric is absent.
- **Decision: KEEP** -- benchmarked (`RubricScoringBenchmarkTest`; full table in
  `docs/BENCHMARKS.md` 25). All eight built-in rubrics x four fixture shapes
  (all-pass, all-fail, mixed, and each required criterion failing alone) give
  50 fixtures and 289 checked outcomes, every one equal to a hand reference
  derived from the fixture's declared facts rather than from the scorer: zero
  mismatches. In all 26 required-criterion fixtures the weighted total still
  clears the passing score, so the `required` veto -- not the arithmetic -- is
  what fails them. The fallback path is exact too (73 against 70 passes, 69
  fails, no evaluation cannot), and it surfaced one contract defect: with no
  stored evaluation the outcome reported `observed = 0` and claimed the
  evaluator's score was used, while the frontend contract declares null as
  unmeasured and renders it "unmeasured"; the fallback now reports null with an
  honest detail, and a real evaluator score of zero still reports 0. The rubric
  is the right abstraction, the arithmetic composes on the shipped content, and
  the conservative aggregation is unchanged.

### 6.3 Catalog state machine, proposals and seeding
- **Where:** `services/design-service` -- `ProblemService`, `ProblemEntity`,
  `ProblemCatalogSeeder`, `ProblemStatus`.
- **What:** problems move DRAFT -> IN_REVIEW -> PUBLISHED/REJECTED -> ARCHIVED
  with author/admin rules, slugs are unique, published content cannot be
  rewritten by a stale draft save, and the built-in catalog is seeded idempotently
  by slug through the same state machine.
- **Alternatives:** a workflow engine (Camunda), a CMS, or GitHub-based content
  review. Those bring process definition and UI for a five-state lifecycle that
  is already modelled explicitly.
- **Research:** Gamma et al., *Design Patterns* (1994, State pattern).
- **Benchmark:** transition coverage test (every legal and illegal pair) plus a
  concurrent publish-vs-save test against the locked row (the open item
  `docs/INVARIANTS.md` #13). Criterion: no illegal transition, no stale overwrite
  under concurrency.
- **Decision: KEEP** -- benchmarked (`ProblemStateMachineBenchmarkTest`; full
  table in `docs/BENCHMARKS.md` 26). All 25 (status, action) pairs match the
  documented lifecycle: 11 legal with their side effects (publish stamps the
  time and notes, a resubmission clears stale rejection notes, a rewrite changes
  only an editable brief), 14 refused with `IllegalStateException` and the
  entity untouched. Archive is legal from every status, deliberately. In 40
  save-vs-submit-and-publish races through the real service the published row
  survived every round (26 saves committed first and were published, 14 were
  refused with 409, zero stale overwrites; a repeat split 2/38, so the split is
  scheduling, not the invariant). The gated test then proves the mechanism: a
  save blocked on the held row lock re-reads `PUBLISHED` and refuses after the
  release -- with `findByIdForUpdate` swapped for `findById` it succeeds and
  overwrites the published row, so the lock is what the invariant rests on.
  Invariant #13 is now proven on the concurrent path, not just the state guard.

### 6.4 Catalog search and tag filtering
- **Where:** `services/design-service` -- `ProblemRepository.search`,
  `ProblemService.list`; migrations `V4__problem_search_index.sql` and
  `V11__problem_search_fulltext.sql`.
- **What:** one native query filters by status/author/difficulty, matches `q`
  against a generated `tsvector` over title/tags/summary with a GIN index
  (`websearch_to_tsquery`, ORed with the old `LOWER(title)/summary LIKE %q%`) and
  against a tag by `LIKE %"tag"%` on the JSON text; results are ranked by
  `ts_rank_cd`, then newest first. A pg_trgm GIN index on title and summary keeps
  the leading-wildcard half indexable. Counts for the page are batched into one
  grouped query.
- **Alternatives:** Postgres full-text search alone (loses partial words);
  Elasticsearch/OpenSearch (BM25 over Lucene); Meilisearch; Typesense. FTS gives
  stemming and ranking but not fuzzy substrings; the search engines give both
  plus facets and typo tolerance at the cost of another service and an index to
  keep consistent. Tag filtering on JSON text is still the weak point -- a jsonb
  GIN index (or a tag join table) is the standard fix.
- **Research:** Robertson & Zaragoza, *The Probabilistic Relevance Framework:
  BM25 and Beyond* (2009); Manning, Raghavan, Schütze, *Introduction to
  Information Retrieval* (2008); PostgreSQL `pg_trgm` documentation **(verify
  version)**.
- **Benchmark:** `python infrastructure/loadtest/benchmark.py` (catalog
  endpoint) and k6 `api.js` at 100/150 VUs; relevance measured on a labelled
  query set with precision@10 against the current LIKE baseline. Criterion: p95
  under 250 ms at 150 VUs (the k6 threshold) and no relevance regression; adopt
  jsonb GIN for tags regardless if the query plan shows a sequence scan.
- **Decision: KEEP** -- benchmarked (`CatalogSearchRelevanceTest` plus k6; full
  tables in `docs/BENCHMARKS.md` 8). The tsvector over title/tags/summary with a
  GIN index, ORed with the trigram predicate and ranked by `ts_rank_cd`, closes
  all four relevance gaps: 16 of 16 labelled cases are exact (was 12), P@10 is
  1.0 on every non-empty result, and no case returns an irrelevant row. Latency
  is unchanged within run-to-run noise: catalog p95 21.79 ms (repeat) / 90.06 ms
  (contended run) at 100 VUs and 15.53 ms at 150 VUs, against a 250 ms target.
  The tag filter is still exact. A jsonb GIN index for tags remains unnecessary
  while the tag `LIKE` reads the small catalog, but the FTS index now covers tag
  terms for free-text `q`.

### 6.5 Saved lists
- **Where:** `services/design-service` -- `SavedProblemEntity`,
  `SavedProblemRepository`, `ProblemService.saveProblem/unsaveProblem/
  savedProblems`; frontend `saved-list.tsx`.
- **What:** a `(userId, problemId)` join row with a saved-at timestamp;
  saving is idempotent, unsaving a non-saved problem is a no-op, and the list is
  newest-first.
- **Alternatives:** a generic collection/bookmark table, Redis sets, or a
  document array on the user. The current two-column key is the simplest thing
  that supports the query and cannot duplicate.
- **Research:** no research literature applies; this is a join table.
- **Benchmark:** k6 mix of list/save/unsave at 150 VUs; measure p95 and assert
  no duplicate rows after concurrent double-saves. Criterion: p95 under 250 ms
  and exactly one row per pair.
- **Decision: KEEP, with the concurrent save fixed** -- benchmarked
  (`infrastructure/loadtest/saved-lists.js` and `SavedListConcurrencyTest`; full
  table in `docs/BENCHMARKS.md` 28). Two 150-VU runs served 6 481 / 6 516
  requests with 0 failures and 0 duplicate rows over 1 266 / 1 273 double-saves;
  the list read is 11-31 ms at the median, but its p95 is 418-495 ms, so the
  250 ms target is **not met** on this shared VM (save 246-260, unsave
  122-137). The service's own actuator shows the list averaging 14.5 ms with a
  359 ms max, and even the trivial unsave sees a 1.93 s client max, so the tail
  is queueing in front of the service -- §3 already places saturation between
  100 and 250 read-only VUs -- not the saved-list query. The double-save did
  find a real bug: check-then-insert let both callers insert and the loser got
  a duplicate-key 500 (11 of 25 at 3 VUs; 7 of 8 racers in the first JUnit
  round). It is now one `ON CONFLICT DO NOTHING` insert (as
  `SubmissionEventRepository.append`), green over 10 rounds x 8 racers.

### 6.6 Discussions
- **Where:** `services/design-service` -- `DiscussionService`,
  `ProblemService.post/discussion`, `DiscussionController`,
  `ProblemController`; entities `DiscussionPostEntity`, `ProblemPostEntity`;
  frontend `global-discussion.tsx`, `problem-discussion.tsx`.
- **What:** authenticated, bounded-body posts attached either to a published
  problem or to the global board, listed newest-first with a limit.
- **Alternatives:** Discourse, Forem (dev.to), Commento, Hacker News-style threaded
  discussions. Those add threading, moderation, notifications and spam controls;
  this is a flat, minimal board.
- **Research:** Grimmelmann, *The Virtues of Moderation* (2015) **(verify
  citation)** for why moderation tooling matters once a board is public.
- **Benchmark:** k6 GET/POST on both boards at 150 VUs; measure p95, payload size
  and N+1 queries (assert a fixed query count per page). Criterion: p95 under
  250 ms and constant queries per request.
- **Decision: KEEP** -- flat posts are proportionate today; threading would be an
  EVALUATE only with real usage data. Not executed: its benchmark is k6 against
  the live stack.

### 6.7 Leaderboard folding and profile
- **Where:** `services/design-service` -- `ProblemProgressService`
  (`foldLeaderboard`), `LeaderboardEntryEntity`, `LeaderboardEntryRepository`,
  `ProblemService.leaderboard/globalLeaderboard/profile`.
- **What:** each scored run folds into one row per (problem, user) under a
  pessimistic lock: best score is monotone, attempts always increment,
  first-solve time never moves; leaderboards are one indexed read and the
  profile assembles standing plus recent runs in a fixed number of queries.
- **Alternatives:** Redis sorted sets (O(log n) ranking, but a second source of
  truth), a materialised view over results (accurate but expensive to refresh),
  event sourcing with a projected ranking. The transactional fold is the only
  one that cannot produce a leaderboard row for an evaluation that was not
  committed.
- **Research:** Lamport, *Time, Clocks, and the Ordering of Events* (1978);
  Shapiro et al. (2011, PN-counter semantics for the monotone best score).
- **Benchmark:** `LeaderboardEntryPropertyTest` (3 000 steps, already proves
  monotonicity/attempts/first-solve) plus a concurrent-evaluation soak: N
  evaluations for one user/problem delivered on multiple listener threads;
  assert final best equals max, attempts equals N, and read p95 on the
  leaderboard endpoint from `benchmark.py`. Criterion: zero lost updates and
  p95 under 250 ms.
- **Decision: KEEP** -- the fold's invariants are property-proven and the read
  path is a single index. Not executed: the soak half could run as a JUnit test,
  but its p95 half needs the live stack.

### 6.8 Streak calculation
- **Where:** `services/design-service` -- `StreakCalculator`; frontend
  `streak-calendar.tsx`.
- **What:** from distinct active calendar days, counts the current streak back
  from today (or yesterday, so an in-progress day is not a break) and the longest
  consecutive run; pure, no database.
- **Alternatives:** SQL window functions over activity dates, or a library
  (date-fns/`differenceInDays`). The SQL version needs a date-truncated distinct
  scan and a gaps-and-islands query; the pure function is testable without a
  database and is already shared by the profile endpoint.
- **Research:** Lally et al., *How are habits formed: Modelling habit formation
  in the real world* (2010); ISO 8601 for calendar dates. Timezone handling is
  the real correctness question, not the algorithm.
- **Benchmark:** property test against a brute-force reference over 10 000
  generated day sets, including empty sets, duplicates, future days, and
  month/year boundaries; assert the today-vs-yesterday rule at both sides of a
  DST transition (the function takes `LocalDate`, so the caller's zone decides --
  test the UTC and a local zone).
- **Decision: KEEP** -- benchmarked (`StreakCalculationBenchmarkTest`; full table
  in `docs/BENCHMARKS.md` 27). 10 000 generated day sets across nine shapes
  (empty, the today/yesterday edge, a scattered window with future days, a run
  with duplicates, New Year, a leap day, a dense window, duplicate-heavy, null
  elements) match a day-by-day calendar walk exactly -- 110 440 offered entries,
  60 659 distinct days, zero mismatches of current, longest or activeDays, and
  no streak-invariant violation. Around both Europe/Berlin DST transitions (23 h
  and 25 h days) the same evening runs give streak 3 in UTC and in Berlin, the
  yesterday rule reads 3 with today blank, and a whole blank day gives 0, in
  both zones. The algorithm is right once timezone input is fixed; the benchmark
  is the timezone boundary test.

---

## 7. Accounts, auth, sessions

### 7.1 JWT session codec
- **Where:** `services/contracts` -- `JwtCodec`.
- **What:** hand-rolled HS256 issue/verify with `sub`, `role`, `name`, `iat`,
  `exp`; always verifies HS256 with the configured secret and never reads the
  header's `alg`, uses a constant-time signature compare, enforces a 32-byte
  minimum secret and a 30-second clock skew.
- **Alternatives:** Nimbus JOSE + JWT (the de-facto Java implementation),
  jjwt, Auth0 java-jwt, or Spring Security's OAuth2 resource server. They support
  key rotation, multiple algorithms, JWK sets and audited parsing. The current
  code is deliberately algorithm-pinned (the classic `alg: none` / algorithm
  confusion pitfalls are already closed) but has no key id, no audience/issuer
  claim and no revocation.
- **Research:** RFC 7519, *JSON Web Token* (2015); RFC 8725, *JSON Web Token
  Best Current Practices* (2020); RFC 6750, *Bearer Token Usage* (2012).
- **Benchmark:** microbenchmark issue/verify ops/s (JMH or a looped JUnit timing)
  for this codec vs Nimbus with the same secret; plus the existing tamper tests
  (`JwtCodecTest` proves every single-byte signature flip is rejected). Criterion:
  if a vetted library is within ~10% throughput, prefer it for maintenance and
  claim handling.
- **Decision: KEEP** -- benchmarked (`JwtCodecBenchmarkTest`; full table in
  `docs/BENCHMARKS.md` 10). The recorded proposal was executed: the constant
  header is encoded once, Jackson's payload bytes go straight to the encoder,
  and the signing input is assembled as bytes. Six runs after the change gave
  issue ratios 0.89 / 0.91 / 0.92 / 0.92 / 0.98 / 1.01 (median 0.92) and verify
  ratios 0.88 / 0.90 / 0.93 / 0.96 / 0.98 / 0.99 (median 0.95) against a plain
  Mac + Base64 HS256 codec, so both medians clear the strict 0.9x rule (before:
  issue median ~0.87, verify ~0.92). The remaining difference is the safety
  checks, branches on a two-microsecond operation. Nimbus itself stays
  unmeasured: it is on no module's classpath and not in the local Maven
  repository, and it does strictly more work (JOSE parsing, claim registry), so
  it cannot be assumed faster than the reference. The maintenance case for a
  library (key rotation, JWK sets, claim handling) is still real, but the
  criterion this entry was judged on -- throughput -- does not support a swap.

### 7.2 Registration and sign-in
- **Where:** `services/design-service` -- `AuthService`, `LoginThrottle`,
  `AuthController`, `AdminBootstrap`.
- **What:** BCrypt password hashes, a dummy hash so unknown usernames cost the
  same time, reserved identity names, 12-hour tokens, and a Redis-backed
  per-account failure counter (10 failures / 15 minutes) that refuses only a
  *wrong* password while locked (so knowing a username cannot sign its owner out)
  and fails open when Redis is down.
- **Alternatives:** Keycloak, Ory Kratos, Spring Authorization Server, Auth0,
  Clerk, Zitadel, SuperTokens. They provide SSO, MFA, social login, password
  reset, email verification and session revocation; this is a minimal local
  credential store with one token per login.
- **Research:** Provos & Mazières, *A Future-Adaptable Password Scheme* (1999,
  BCrypt); RFC 9106, *Argon2* (2021); NIST SP 800-63B, *Digital Identity
  Guidelines* (2017; revision 2024 **(verify)**); OWASP ASVS 4.0.3 **(verify
  current version)**.
- **Benchmark:** sign-in/register latency under k6 with the auth bucket raised
  (BCrypt cost dominates); throttle behaviour test (10 wrong passwords -> 429 for
  wrong, correct still accepted); measure token issue rate. Criterion: sign-in
  p95 under 500 ms and exactly 10 wrong guesses allowed per account per window.
- **Decision: KEEP** -- for a single-tenant practice platform the controls match
  the threat model; an external IdP is an EVALUATE only if SSO/social/MFA is a
  product requirement. Not executed: the sign-in latency and token-issue halves
  need k6 against the live stack.

### 7.3 Gateway authentication and authorization
- **Where:** `services/api-gateway` -- `SecurityConfig`,
  `JwtAuthenticationWebFilter`; `services/design-service` --
  `JwtAuthenticationFilter`, `LocalDevelopmentPrincipalFilter`.
- **What:** the edge verifies the Bearer token and sets a reactive principal;
  only login/register are public; `/api/v1/admin/**` requires ADMIN; actuator
  mutations are denied outright; downstream services re-verify the same token
  instead of trusting an edge-stripped header.
- **Alternatives:** Envoy `ext_authz`, Keycloak gatekeeper, OPA at the edge,
  Traefik forward-auth. They centralise policy in an external service; this
  keeps two small verifiers with the same pinned codec.
- **Research:** RFC 8725 (2020); OWASP API Security Top 10 (2023).
- **Benchmark:** a method x path matrix in the gateway tests (public, user,
  admin, no token) asserting 200/401/403; k6 with and without tokens to measure
  the filter overhead per request. Criterion: zero unauthenticated passes and
  filter overhead under 1 ms p95.
- **Decision: KEEP** -- defence in depth at both hops is the right call, and the
  public-route list is explicit. Not executed: the method x path matrix already
  exists as `GatewaySecurityTest`, but the k6 filter-overhead half needs the live
  stack.

### 7.4 Frontend session storage
- **Where:** `frontend/lib/session-store.ts`, `frontend/components/session-provider.tsx`;
  tests `frontend/tests/defects.test.mjs`, `api.test.mjs`.
- **What:** stores the Bearer token plus username in `sessionStorage` (tab-scoped,
  not persistent), validates the entry on read, and a 401 clears the stored
  session only if it still holds the credential the failed request used.
- **Alternatives:** HttpOnly cookie with a server-side session/BFF (the
  standard defence against token theft via XSS), Auth.js/NextAuth, or in-memory
  only. The current choice is explicit: the proxy does not own a server-side
  session yet.
- **Research:** OWASP XSS Prevention Cheat Sheet **(verify version)**; RFC 6265
  (cookies, 2011) and its bis draft; OWASP ASVS session management requirements.
- **Benchmark:** not a latency question -- measure exposure: assert no token in
  `localStorage`, no token in a URL or log line, and the scoped-401 property
  (already property-tested over 50 generated pairs); add a CSP regression test.
  Criterion: token never leaves `sessionStorage` except as an Authorization
  header.
- **Decision: EVALUATE** -- an HttpOnly cookie via the proxy is strictly better
  against XSS; the current storage is the narrowest option until the proxy owns
  a session.

---

## 8. Edge and API surface

### 8.1 Rate limiting
- **Where:** `services/api-gateway` -- `RateLimitConfig`;
  `services/design-service` -- `LoginThrottle`.
- **What:** Redis token buckets: per authenticated user 60 requests/min with
  burst 10, public auth routes 300/min with burst 60 keyed by socket address
  (not `X-Forwarded-For`, which is caller-controlled), plus the per-account sign-in
  throttle.
- **Alternatives:** Bucket4j (in-process token bucket), Envoy's global rate-limit
  service, Kong, HAProxy stick tables, GCRA (cell rate) as in Redis's own
  rate-limiting recipes. The current Redis-backed bucket is cluster-wide, which
  an in-process limiter is not.
- **Research:** Turner, *New Directions in Communications* (1986) -- token
  bucket **(verify exact title)**; RFC 6585, *Additional HTTP Status Codes*
  (2012, 429); GCRA is the ATM Forum/ITU-T formulation **(verify)**.
- **Benchmark:** the existing k6 ramp (20/100/150/250 VUs) in
  `docs/BENCHMARKS.md`; measure 429 rate, p95 and fairness across VUs.
  Criterion: zero unexpected 429 at 150 VUs, p95 under 250 ms, and no single VU
  starved.
- **Decision: KEEP** -- the limiter is already the documented capacity lever and
  the separate auth bucket is a thoughtful split. Not executed: its benchmark is
  the existing k6 ramp, which needs the live stack.

### 8.2 Same-origin proxy allowlist
- **Where:** `frontend/app/api/v1/[...path]/route.ts`,
  `frontend/lib/proxy-policy.ts`.
- **What:** every browser request goes to the same origin and is forwarded only
  if `allowedRoute(parts, method)` allows that exact method/path shape; the
  gateway origin comes from configuration.
- **Alternatives:** Next.js `rewrites` (no per-method policy), nginx/Traefik
  reverse proxies, or calling the gateway cross-origin with CORS. The explicit
  allowlist is a small application-level firewall that a generic rewrite cannot
  express.
- **Research:** OWASP API Security Top 10 (2023), especially broken
  object-level authorization; Same-Origin Policy (RFC 6454, 2011).
- **Benchmark:** exhaustive table test over the route grammar x methods in
  `frontend/tests` (extend `api.test.mjs`); assert every API method the UI uses is
  allowed and everything else is denied. Criterion: zero denied routes that the
  app calls, zero allowed routes that the app does not call.
- **Decision: KEEP** -- the allowlist is exactly the kind of cheap, testable
  control that prevents an open proxy.

### 8.3 Request size limits
- **Where:** `services/design-service` -- `RequestSizeLimitFilter`; also
  `SchemaValidator` config-byte caps.
- **Alternatives:** gateway max request size, Tomcat `maxPostSize`, nginx
  `client_max_body_size`. The current filter rejects before parsing; the others
  are container-level and would still be worth having as defence in depth.
- **Research:** OWASP ASVS input validation requirements **(verify version)**.
- **Benchmark:** oversized payload test (e.g. 50 MB topology) must return 413
  before JSON parsing; the maximum legal topology must pass. Criterion: 413 for
  oversized and no OOM under 10 concurrent oversized requests.
- **Decision: KEEP** -- benchmarked (`RequestSizeLimitBenchmarkTest`; full table in
  `docs/BENCHMARKS.md` 29). A topology built from the contract classes at every
  documented limit -- 500 nodes, 2 000 edges, 128-char ids, 200-char labels, 32
  config entries totalling 4 096 characters per node -- serialises to 3 966 076
  bytes, 2.12x under the 8 MB cap, and the filter passes it. A declared 50 MiB body
  is answered 413 with the body stream never opened and the chain behind the filter
  never run, so the refusal is proven to come before parsing rather than after; the
  cap itself passes while one byte over is refused; and ten concurrent 50 MiB
  declarations are all refused with zero reads, which is the no-OOM property of a
  length-only check. A chunked body is the documented exception -- no declared
  length, no up-front check, bounded by the container and the gateway. No
  alternative was adopted.

---

## 9. Frontend

### 9.1 App Router composition and resource loading
- **Where:** `frontend/app/*` (thin server components), `frontend/lib/use-resource.ts`,
  `frontend/lib/api.ts`, `frontend/components/session-provider.tsx`.
- **What:** pages are Server Components that render one client component;
  every fetch is a client-side `useResource` call through the same-origin proxy
  with `cache: "no-store"`, AbortController cancellation, and bounded retries
  (2, exponential 300 ms/900 ms) only for transient failures. There is no
  server-side data fetching, no request deduplication and no cache.
- **Alternatives:** TanStack Query (dedupe, stale-while-revalidate, retries,
  mutations, cache invalidation), SWR, Next.js server components with `fetch`
  caching, Relay/Apollo for GraphQL. TanStack Query is the direct upgrade: same
  client-side model, plus a cache and dedupe across components that currently
  each fetch independently.
- **Research:** RFC 9111, *HTTP Caching* (2022); RFC 5861,
  *stale-while-revalidate* (2010); Nielsen, *Usability Engineering* (1993) --
  0.1 s/1 s/10 s response-time limits.
- **Benchmark:** Chrome DevTools/Lighthouse (the browser tooling in this
  environment) on `/problems`, `/problems/url-shortener`, `/leaderboard`,
  `/profile`: LCP, TBT, request count per page, duplicate in-flight requests.
  Criterion: LCP under 2.5 s on the lab profile and no duplicate request for the
  same resource within a page load; if duplicates exist, TanStack Query wins.
- **Decision: KEEP** -- benchmarked (`docs/BENCHMARKS.md` 9): on `/`,
  `/problems`, `/problems/url-shortener` and `/profile`, LCP medians are
  44-172 ms against the 2.5 s criterion and there is not one duplicate in-flight
  request across 24 page loads -- each component's resource is a distinct URL,
  so nothing is fetched twice. TanStack Query's dedupe would have nothing to
  remove that was measured. The hook still has no cross-component cache;
  revisit this the first time a page mounts two consumers of the same resource.

### 9.2 Submission polling and result views
- **Where:** `frontend/lib/use-submission.ts`,
  `frontend/components/results/*` (`run-results`, `stage-timeline`,
  `latency-series`, `measurements-panel`, `evaluation-panel`,
  `problem-result-panel`).
- **What:** polls the submission every 2 s (backoff to 30 s after failures)
  until a terminal status, rendering the stage timeline, node measurements,
  latency series and the evaluation narrative as each becomes available.
- **Alternatives:** Server-Sent Events or WebSocket push from the design service
  (the canvas-session service already has WebSocket infrastructure), or
  TanStack Query polling with cache.
- **Research:** Nielsen (1993) for progress feedback; polling vs push is not
  research-heavy, the key metric is time-to-verdict after the server commits.
- **Benchmark:** measure lag between the server's terminal status timestamp and
  the UI's terminal render over 100 runs, plus requests per run (~18 at 2 s over
  ~35 s). Criterion: p95 lag under 2.5 s and no more than one request in flight
  per submission.
- **Decision: EVALUATE** -- polling is fine at current scale; SSE would cut the
  lag and the request count, but only if the run page is opened often enough to
  matter.
- **Measured (conditional GET, `docs/BENCHMARKS.md` section 30):** the poll now
  keeps the last `ETag` and sends it as `If-None-Match`; an unchanged run answers
  `304` with no body, so the 1719-byte gzipped detail (5054 identity) becomes
  0 bytes of body on every poll that changes nothing -- 91% fewer total wire
  bytes counting headers, with no p95 latency regression. The bandwidth
  argument for SSE is gone; what remains is the 2 s lag and the request count.

### 9.3 Canvas editor
- **Where:** `frontend/components/canvas/SystemDesignCanvas.tsx`,
  `node-inspector.tsx`, `nodes/component-node.tsx`; `reactflow` 11.
- **What:** React Flow canvas with a component palette, node inspector, keyboard
  movement, minimap and connection handling; topology state is serialised to the
  same contract the backend validates.
- **Alternatives:** `@xyflow/react` 12 (the maintained successor of React
  Flow 11), D3, Konva, Excalidraw, tldraw. React Flow is purpose-built for node
  editors; the v12 upgrade brings performance and React 19 compatibility fixes.
- **Research:** no research literature; measure instead.
- **Benchmark:** render 50/100/200 nodes, drag a node and measure dropped
  frames (Chrome performance profile), plus bundle size of the canvas chunk.
  Criterion: 60 fps drag at 100 nodes and no long tasks over 50 ms on load at
  200.
- **Decision: EVALUATE** -- staying on React Flow 11 is a maintenance risk
  (React 19), and the v12 upgrade is a contained dependency change worth
  measuring.

---

## 10. Event pipeline

### 10.1 Event contracts and lifecycle topics
- **Where:** `services/contracts` -- `TopicNames`, event records;
  `services/messaging` -- `KafkaTopics`, `KafkaClientConfig`,
  `ContractJacksonConfig`, `SubmissionLifecyclePublisher`.
- **What:** typed JSON event records for design submission, simulation
  request/lifecycle/summary, telemetry, aggregation, evaluation and submission
  lifecycle, with one place that owns topic names and per-service defaults.
- **Alternatives:** Avro/Protobuf with a schema registry (Confluent), CloudEvents
  envelopes, or AsyncAPI-described contracts. Those give schema evolution and
  cross-language clients; JSON records in a shared Java module are simpler while
  every participant is Java.
- **Research:** Kreps, Narkhede, Rao (2011); Hohpe & Woolf, *Enterprise
  Integration Patterns* (2003); CloudEvents specification **(verify version)**.
- **Benchmark:** round-trip serialization for every event type
  (`ContractSerializationTest` exists), plus a schema-evolution test: add an
  optional field and assert old consumers still deserialize. Criterion: every
  type round-trips and an added optional field is backwards compatible.
- **Decision: KEEP** -- a shared contract module is the right size for a
  single-language platform; revisit only if a non-JVM producer appears.

### 10.2 Asynchronous submission pipeline
- **Where:** `services/design-service` -- `SubmissionService`,
  `SubmissionEventPublisher`; `services/graph-compiler` --
  `DesignSubmissionConsumer`, `CompilationService`, `SimulationTaskProducer`;
  `services/simulation-engine` -- `SimulationTaskConsumer`,
  `SimulationRunService`; `services/ai-evaluator` -- `SummaryListener`,
  `EvaluationResultPublisher`; `services/design-service` ingest listeners.
- **What:** a submission row is written before an event is published, then
  compile -> simulate -> aggregate -> evaluate -> problem-score proceeds
  asynchronously, with status events at each stage and a final terminal state.
  `docs/BENCHMARKS.md` measures ~0.4 s to accept and ~35 s end to end.
- **Alternatives:** an orchestrator (Temporal, Camunda), Spring Statemachine, or
  Kafka Streams for the stateful part. The current choreography is simple and
  observable via the status table; an orchestrator buys retries/visibility but
  adds a runtime and moves the state out of the domain tables.
- **Research:** Hohpe & Woolf (2003); Richardson, *Microservices Patterns*
  (2018, saga/outbox discussions).
- **Benchmark:** `smoke-test.sh --full` for correctness and a 10-concurrent
  submission soak; measure per-stage latency from the stage timeline and
  end-to-end p95. Criterion: no run stuck in a non-terminal state for more than
  one timeout window and p95 end-to-end under 60 s at 10 concurrent.
- **Decision: KEEP** -- the ordering (row before event, flush before COMPLETED)
  is deliberate and measured; the 35 s is dominated by the simulation, not the
  choreography.

### 10.3 Dead-letter handling
- **Where:** `services/graph-compiler` -- `SimulationTaskProducer`
  (`publishToDeadLetter`), `DeadLetterController`; `KafkaTopics.deadLetterFor`.
- **What:** non-retryable failures are routed to the owning service's DLT with
  the reason and original topic attached, instead of retrying forever or being
  dropped.
- **Alternatives:** Spring Kafka's `DefaultErrorHandler` alone (already used),
  retry topics with backoff, or an outbox + manual replay. The current code adds
  origin-topic mapping on top of the handler.
- **Research:** Hohpe & Woolf (2003, dead letter channel).
- **Benchmark:** inject a poison message per stage and assert it lands in the
  right DLT with reason and origin, that the consumer continues with the next
  message, and that no message is lost (count in = count processed + count in
  DLT). Criterion: exact conservation across 1 000 mixed messages.
- **Decision: KEEP** -- conservation of messages is the property that matters
  and the origin-topic mapping fixes a real cross-topic bug.

---

## Priority table

Ten features with the highest expected accuracy/performance payoff if
re-examined, best first.

| # | Feature | Why it pays | One-line benchmark |
| --- | --- | --- | --- |
| 1 | Queueing/simulation model (§3.1) | It is the number every score and narrative is built on; it has never been validated against a known queueing answer. | Compare single-node simulated p50/p99 against M/M/c, M/D/1 and Kingman at ρ = 0.5/0.8/0.95; require <10% p50 and <25% p99 relative error. |
| 2 | Percentile computation (§4.2) | Exact percentiles are truncated at 2 000 samples per window, so the tail is silently approximate and memory grows with the run. | Replay real runs through exact vs HdrHistogram/DDSketch; require p99 error <1% and >=5x less retained memory before replacing. |
| 3 | LLM-judge consistency and calibration (§5.2, §5.3) | The narrative is advisory but user-visible, and kappa against people is unwired with no labels. | 5 repeats x 3 samples on fixed designs: measure repeat band agreement, unstable-flag coverage, and (once labelled) weighted kappa; require >=90% agreement and every disagreement flagged. |
| 4 | Deterministic evaluator criteria and weights (§5.1) | Eight hand-chosen weights decide every score; sensitivity is unknown. | Perturb each threshold/weight +/-20% and re-score the golden set; require Spearman rank correlation >0.9 per perturbation. |
| 5 | Catalog search and tag filtering (§6.4) | The tag predicate is a JSON-text LIKE and the catalog is the hottest read path at 250 VUs. | `benchmark.py` + k6 at 100/150 VUs with precision@10 on labelled queries; require p95 <250 ms and no relevance regression vs LIKE. |
| 6 | Frontend data loading and rendering (§9.1) | Every component fetches on its own with no cache or dedupe, which shows up directly in LCP and request count. | Lighthouse on the four main pages: require LCP <2.5 s and zero duplicate in-flight requests; adopt TanStack Query if duplicates exist. |
| 7 | Auth/session/JWT (§7.1, §7.4) | Correct today, but no key rotation, revocation or HttpOnly cookie; the hand-rolled codec is maintenance risk. | Microbenchmark codec ops/s vs Nimbus (replace if within 10%) and verify the scoped-401 / no-localStorage properties; require zero unauthenticated passes. |
| 8 | Canvas realtime collaboration (§1.2) | Last-writer-wins broadcast plus a cooperative lock diverges whenever a client ignores the lock. | 1 000 randomised concurrent edit sequences over two WebSocket clients: require zero divergent final states; otherwise adopt a CRDT. |
| 9 | Failure injection (§3.4) | Scenario realism and blast radius feed both score and narrative; only seeded plans are tested. | For each scenario x graphs with 0/1/N matching nodes: assert target count, reachability blast radius and identical plans for the same seed across 1 000 generated graphs. |
| 10 | Workload generation (§3.3) | Every scenario's shape is a design choice that has never been checked against the declared multipliers. | Per-scenario assertions on phase multipliers, integrated request count and end-of-profile hold; require all 10 profiles to match their declarations. |
