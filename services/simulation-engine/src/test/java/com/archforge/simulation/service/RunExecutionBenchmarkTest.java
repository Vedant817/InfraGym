package com.archforge.simulation.service;

import com.archforge.contracts.event.SimulationLifecycleEvent;
import com.archforge.contracts.event.SimulationRequestedEvent;
import com.archforge.contracts.event.SubmissionLifecycleEvent;
import com.archforge.contracts.event.TelemetryEvent;
import com.archforge.contracts.graph.CompiledEdge;
import com.archforge.contracts.graph.CompiledGraph;
import com.archforge.contracts.graph.CompiledNode;
import com.archforge.contracts.lifecycle.ScenarioType;
import com.archforge.contracts.lifecycle.SimulationStatus;
import com.archforge.messaging.KafkaTopics;
import com.archforge.simulation.config.SimulationExecutorConfig;
import com.archforge.simulation.config.SimulationProperties;
import com.archforge.simulation.engine.DiscreteEventSimulator;
import com.archforge.simulation.engine.SimulationOutcome;
import com.archforge.simulation.engine.TickObserver;
import com.archforge.simulation.event.TelemetryPublisher;
import com.archforge.simulation.failure.FailureInjector;
import com.archforge.simulation.support.TestGraphs;
import com.archforge.simulation.workload.WorkloadGenerator;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Run execution under concurrency: per-run wall time, queue wait, and the resource caps.
 *
 * <h2>Why this exists</h2>
 * The research matrix ({@code docs/FEATURE_RESEARCH.md} 3.5) records run execution as
 * KEEP on the argument that its bounds are security-relevant, but it was the only entry
 * in the simulation engine with no numbers. Its benchmark plan asks for K concurrent runs
 * ({@code K = workers} and {@code 2 x workers}) on one fixed graph, measuring wall time
 * per run, queue wait, and that no run exceeds its sample or tick cap, with the criterion
 * "p95 wall time within 1.5x of the single-run time up to K workers and no abandoned run
 * at the default caps". The plan's harness is {@code smoke-test.sh --full} / k6 against a
 * running stack; this drives the same quantities through the production
 * {@link SimulationRunService} and the real {@link SimulationExecutorConfig} pool instead,
 * because nothing in the measurement needs a broker -- the publishers are the only
 * external collaborator and they are replaced by recorders, exactly as
 * {@link SimulationRunServiceTest} does.
 *
 * <h2>What is measured</h2>
 * One fixed graph -- 500 nodes and 2 000 edges, the legal maximum -- run at
 * {@link #RUN_SECONDS} simulated seconds of 1 s ticks. Every round runs one solo run,
 * one burst of K = workers runs and one burst of K = 2 x workers, so all three are
 * sampled in the same machine state; the concurrent bursts are submitted together, so
 * the queue actually forms. For every run:
 * <ul>
 *   <li><b>wall time</b> -- callable start to return, which is the run itself;</li>
 *   <li><b>queue wait</b> -- submission to callable start, i.e. time spent waiting for a
 *       worker. At K = 2 x workers half the runs must wait roughly one run; that is the
 *       pool doing its job, so it is recorded, not asserted against zero;</li>
 *   <li><b>caps</b> -- the run reached COMPLETED (never TIMED_OUT / REJECTED / FAILED),
 *       published {@code telemetryComplete}, dropped nothing, emitted no more samples
 *       than {@code maxSamplesPerRun}, and executed no more ticks than requested.</li>
 * </ul>
 *
 * <h2>What the benchmark found</h2>
 * The caps hold on every run, but the matrix's 1.5x criterion does <em>not</em>:
 * two concurrent runs each take about 1.7-2.1x a solo run, and four (on two workers)
 * the same, so the second worker barely adds throughput. The pool is not the cause.
 * {@link #publicationPathIsWhereWorkerScalingGoes()} repeats one run with three
 * observers -- do nothing, create the telemetry event, create and publish it -- and the
 * simulator's own arithmetic is exactly 1x with a peer while the publish path is the
 * one that doubles. A max-size run emits 235 020 samples, so publication is most of a
 * run's work. The numbers are in {@code docs/BENCHMARKS.md} 21. No alternative the
 * entry researches (virtual threads, Reactor) addresses that path, so the pool is kept
 * and the miss is recorded rather than tuned away.
 */
class RunExecutionBenchmarkTest {

    /** The legal maximum from {@code SchemaValidator}; the worst case for the caps. */
    private static final int MAX_NODES = 500;
    private static final int MAX_EDGES = 2_000;

    private static final long TICK_MS = 1_000L;

    /** Long enough that one run is a measurable wall time, short of the sample ceiling. */
    private static final long RUN_SECONDS = 60;

    /** Requested seconds for the ceiling test: 600 ticks against a 444-tick ceiling. */
    private static final long CAPPED_RUN_SECONDS = 600;

    /** Runs discarded before timing, so the baseline is not the interpreter. */
    private static final int WARMUP_RUNS = 2;

    /**
     * Rounds of the interleaved measurement: every round runs one solo run, one burst of
     * K = workers and one of K = 2 x workers, so all three are sampled in the same
     * machine state (the same reason {@code GraphMetricsBenchmarkTest} alternates its
     * sizes). p95 is then over 20 solo samples, 40 at K = 2 and 80 at K = 4.
     */
    private static final int ROUNDS = 20;

    /** Runs per thread in the publication bisect: long enough for wall time to be stable. */
    private static final int BISECT_RUNS = 10;

    /**
     * Guard on the p95 ratio, not the matrix criterion.
     *
     * <p>The criterion is 1.5x and the measurement does not meet it (about 1.8x; see the
     * class Javadoc and {@code docs/BENCHMARKS.md} 21). What this bound still catches is
     * a regression past the shared-publication envelope: with one telemetry path a run's
     * wall time can include its peer's work, which is 2x, while a serialised pool is K x
     * (4x at K = 4). 3.0 sits between them with room for this machine's +/-15% p95
     * spread.
     */
    private static final double P95_GUARD = 3.0;

    /** Built once: the graph is the fixed input of every run, and ranks cost O(V x rounds). */
    private static final CompiledGraph FIXED_GRAPH = fixedGraph();

    private SimulationProperties properties;
    private ThreadPoolTaskExecutor executor;
    private TelemetryPublisher telemetry;
    private CountingSender sender;
    private RecordingLifecyclePublisher lifecycle;
    private RecordingSubmissionPublisher submissions;
    private SimulationOutcomeRegistry registry;
    private SimulationRunService service;

    @BeforeEach
    void setUp() {
        // Defaults on purpose: 2 worker threads, queue 8, 20 000 ticks, 2 000 000 samples.
        // The entry is about the defaults; changing them here would measure a different
        // configuration than the one that ships.
        properties = new SimulationProperties();

        sender = new CountingSender();
        lifecycle = new RecordingLifecyclePublisher();
        submissions = new RecordingSubmissionPublisher();
        registry = new SimulationOutcomeRegistry(properties);

        KafkaTopics topics = KafkaTopics.withContractNames();
        telemetry = new TelemetryPublisher(topics, properties, new SimpleMeterRegistry(), sender);
        telemetry.afterPropertiesSet();

        service = new SimulationRunService(
                new WorkloadGenerator(),
                new FailureInjector(),
                telemetry,
                submissions,
                lifecycle,
                topics,
                properties,
                new SimpleMeterRegistry(),
                registry);

        executor = (ThreadPoolTaskExecutor) new SimulationExecutorConfig()
                .simulationExecutor(properties);
    }

    @AfterEach
    void tearDown() {
        executor.shutdown();
        telemetry.close();
    }

    @Test
    @DisplayName("K concurrent runs: wall time, queue wait and every resource cap")
    void concurrentRunsStayWithinTheCaps() throws Exception {
        // Warmup before anything is timed. Without it the first solo runs carry the
        // interpreter and the later concurrent ones would look fast for the wrong reason.
        for (int i = 0; i < WARMUP_RUNS; i++) {
            round("warmup-" + i, 1, RUN_SECONDS);
        }

        int workers = properties.getWorkerThreads();
        List<TimedRun> solo = new ArrayList<>();
        List<TimedRun> atWorkersRuns = new ArrayList<>();
        List<TimedRun> atTwiceWorkersRuns = new ArrayList<>();
        for (int r = 0; r < ROUNDS; r++) {
            solo.addAll(round("solo-" + r, 1, RUN_SECONDS));
            atWorkersRuns.addAll(round("k" + workers + "-" + r, workers, RUN_SECONDS));
            atTwiceWorkersRuns.addAll(round("k" + (2 * workers) + "-" + r, 2 * workers, RUN_SECONDS));
        }
        Phase atWorkers = new Phase("k=" + workers, workers, atWorkersRuns);
        Phase atTwiceWorkers = new Phase("k=" + (2 * workers), 2 * workers, atTwiceWorkersRuns);

        double soloP95 = percentileMs(wallNanos(solo), 0.95);
        printTable(solo, List.of(atWorkers, atTwiceWorkers), workers);

        for (Phase phase : List.of(atWorkers, atTwiceWorkers)) {
            assertThat(percentileMs(wallNanos(phase.runs()), 0.95))
                    .as("p95 wall time at %d concurrent runs against %.1f ms solo p95 "
                                    + "(the matrix criterion is 1.5x; the guard is the envelope)",
                            phase.concurrency(), soloP95)
                    .isLessThanOrEqualTo(P95_GUARD * soloP95);
        }

        // With as many runs as workers, every one starts immediately: the pool is not
        // what makes concurrency slow.
        assertThat(percentileMs(queueWaitNanos(atWorkers.runs()), 0.95))
                .as("p95 queue wait when runs == workers")
                .isLessThan(5.0);

        List<TimedRun> everyRun = new ArrayList<>(solo);
        atWorkers.runs().forEach(everyRun::add);
        atTwiceWorkers.runs().forEach(everyRun::add);
        for (TimedRun run : everyRun) {
            assertCompletedWithinCaps(run);
        }
    }

    @Test
    @DisplayName("the sample ceiling clamps a 600-tick request to 444 ticks and still completes")
    void sampleCeilingBindsWithoutAbandoningTheRun() throws Exception {
        // 500 nodes x 9 metrics = 4 500 samples per tick, so 2 000 000 samples buys 444.
        long expectedTicks = properties.getMaxSamplesPerRun()
                / (MAX_NODES * (long) properties.getMetricsPerNode());

        TimedRun run = round("capped", 1, CAPPED_RUN_SECONDS).get(0);

        assertThat(run.outcome()).as("the clamped run still produced an outcome").isNotNull();
        assertThat(run.outcome().totalTicks()).as("ticks requested").isEqualTo(CAPPED_RUN_SECONDS);
        assertThat(run.outcome().tickCount())
                .as("ticks executed, clamped by the sample ceiling")
                .isEqualTo(expectedTicks)
                .isLessThan(properties.getMaxTicksPerRun());
        assertThat(run.outcome().truncated()).isTrue();

        assertCompletedWithinCaps(run);
    }

    /**
     * Where the second worker's time goes: the simulator, the event, or the publication.
     *
     * <p>One run is repeated with three observers on the same graph and tick count: one
     * that does nothing, one that builds the {@link TelemetryEvent} and discards it, and
     * one that builds and publishes it (the production path). Each mode is timed as
     * {@link #BISECT_RUNS} runs on one thread, then the same number of runs on each of
     * two threads, all by wall time -- thread CPU time on Windows has a 15.6 ms quantum,
     * which is the same size as the effect. The speedup column is
     * {@code 2 x solo / pair}: 2.0 is perfect scaling, 1.0 is none. The simulator's
     * arithmetic must scale (that is what the pool is for); the other rows are printed
     * for the record and are the evidence behind the reading in
     * {@code docs/BENCHMARKS.md} 21.
     */
    @Test
    void publicationPathIsWhereWorkerScalingGoes() throws Exception {
        WorkloadGenerator generator = new WorkloadGenerator();
        var workload = generator.generate(FIXED_GRAPH, ScenarioType.NORMAL, RUN_SECONDS);
        double nominal = generator.nominalCapacityOf(FIXED_GRAPH);

        TickObserver noop = (node, state, metric, value, tick, phase, failing) -> {
        };
        TickObserver create = (node, state, metric, value, tick, phase, failing) -> {
            TelemetryEvent event = TelemetryEvent.of("s", "sub", node.getId(), node.getType(),
                    metric, value, tick, phase, failing);
            if (event.value() == 42) {
                System.out.print("");
            }
        };
        TickObserver publish = (node, state, metric, value, tick, phase, failing) ->
                telemetry.publish(TelemetryEvent.of("s", "sub", node.getId(), node.getType(),
                        metric, value, tick, phase, failing));

        System.out.printf(Locale.ROOT,
                "%n Publication path, %d runs of %d ticks on the maximum graph, wall time (milliseconds)%n",
                BISECT_RUNS, RUN_SECONDS);
        System.out.printf(Locale.ROOT, " %-8s %10s %10s %9s%n",
                "observer", "solo", "pair", "speedup");

        for (Map.Entry<String, TickObserver> mode : List.of(
                Map.entry("noop", noop),
                Map.entry("create", create),
                Map.entry("publish", publish))) {
            TickObserver observer = mode.getValue();
            Runnable run = () -> {
                DiscreteEventSimulator simulator = new DiscreteEventSimulator(
                        FIXED_GRAPH, workload, List.of(), nominal, 42L, TICK_MS);
                simulator.run(RUN_SECONDS, observer);
            };
            run.run();
            run.run();

            long start = System.nanoTime();
            for (int i = 0; i < BISECT_RUNS; i++) {
                run.run();
            }
            long solo = System.nanoTime() - start;

            Thread[] threads = new Thread[2];
            for (int i = 0; i < 2; i++) {
                threads[i] = new Thread(() -> {
                    for (int r = 0; r < BISECT_RUNS; r++) {
                        run.run();
                    }
                });
            }
            start = System.nanoTime();
            threads[0].start();
            threads[1].start();
            threads[0].join();
            threads[1].join();
            long pair = System.nanoTime() - start;
            double speedup = 2.0 * solo / pair;

            System.out.printf(Locale.ROOT, " %-8s %10.1f %10.1f %8.2fx%n",
                    mode.getKey(), solo / 1e6, pair / 1e6, speedup);

            if (mode.getKey().equals("noop")) {
                // The claim the reading makes: the simulation arithmetic is not what
                // limits worker scaling. 1.4 is the midpoint between no scaling (1.0)
                // and perfect (2.0): it still catches a regression to serialisation,
                // with room for this machine's noise.
                assertThat(speedup)
                        .as("simulator scaling with a peer (2.0 is perfect)")
                        .isGreaterThanOrEqualTo(1.4);
            }
        }
        telemetry.flush();
    }

    // ------------------------------------------------------------------ the harness

    /**
     * One measured run: when it waited, how long it ran, and what it produced.
     *
     * <p>Wall time starts when the worker picks the run up, so it is the run and not the
     * queue; queue wait is kept separately because at oversubscription it is the
     * dominant part of the user-visible latency and must not be hidden inside the run's
     * own number.
     */
    private record TimedRun(String simulationId,
                            long durationSeconds,
                            long queueWaitNanos,
                            long wallNanos,
                            long samples,
                            SimulationOutcome outcome) {
    }

    private record Phase(String label, int concurrency, List<TimedRun> runs) {
    }

    /**
     * Submits K runs together through the production executor and waits for all of them.
     *
     * <p>All K are submitted before any is collected, so the pool sees them as a burst --
     * collecting one at a time would serialise the rounds and measure nothing.
     */
    private List<TimedRun> round(String prefix, int k, long durationSeconds) throws Exception {
        List<Future<TimedRun>> futures = new ArrayList<>(k);
        for (int i = 0; i < k; i++) {
            String simulationId = prefix + "-" + i;
            long submittedAt = System.nanoTime();
            futures.add(executor.submit(() -> {
                long startedAt = System.nanoTime();
                SimulationOutcome outcome = service.run(task(simulationId, durationSeconds));
                return new TimedRun(simulationId, durationSeconds,
                        startedAt - submittedAt, System.nanoTime() - startedAt,
                        lifecycle.emittedFor(simulationId), outcome);
            }));
        }

        List<TimedRun> runs = new ArrayList<>(k);
        for (Future<TimedRun> future : futures) {
            runs.add(future.get(300, TimeUnit.SECONDS));
        }
        return runs;
    }

    private SimulationRequestedEvent task(String simulationId, long durationSeconds) {
        return new SimulationRequestedEvent(
                "evt-" + simulationId, "corr-" + simulationId, simulationId,
                "sub-" + simulationId, "user-1", null,
                FIXED_GRAPH, "normal", durationSeconds, TICK_MS, 42L, Map.of(), Instant.now());
    }

    /**
     * The cap half of the criterion for one run.
     *
     * <p>Asserts on the run's own terminal lifecycle event, not on the aggregate: a run
     * that was abandoned (TIMED_OUT), rejected, or that dropped samples must fail here by
     * its own record. The emitted count is also cross-checked against what the broker
     * stand-in actually accepted, so a publisher that loses a batch cannot report a
     * complete trace.
     */
    private void assertCompletedWithinCaps(TimedRun run) {
        List<SimulationLifecycleEvent> events = lifecycle.eventsFor(run.simulationId());
        assertThat(events).as("%s published a lifecycle", run.simulationId()).isNotEmpty();

        List<SimulationStatus> statuses = events.stream()
                .map(SimulationLifecycleEvent::status)
                .toList();
        assertThat(statuses)
                .as("%s must never be abandoned or rejected at the default caps", run.simulationId())
                .doesNotContain(SimulationStatus.TIMED_OUT, SimulationStatus.REJECTED,
                        SimulationStatus.FAILED);
        assertThat(statuses.get(statuses.size() - 1))
                .as("%s terminal state", run.simulationId())
                .isEqualTo(SimulationStatus.COMPLETED);

        SimulationLifecycleEvent completed = events.get(events.size() - 1);
        long emitted = ((Number) completed.details().get("telemetrySamplesEmitted")).longValue();
        long dropped = ((Number) completed.details().get("telemetrySamplesDropped")).longValue();

        assertThat(completed.details().get("telemetryComplete"))
                .as("%s telemetry complete", run.simulationId())
                .isEqualTo(true);
        assertThat(dropped).as("%s dropped samples", run.simulationId()).isZero();
        assertThat(emitted)
                .as("%s emitted samples against maxSamplesPerRun", run.simulationId())
                .isLessThanOrEqualTo(properties.getMaxSamplesPerRun());
        assertThat(sender.count(run.simulationId()))
                .as("%s accepted by the broker stand-in", run.simulationId())
                .isEqualTo(emitted);
        assertThat(run.outcome().tickCount())
                .as("%s executed ticks", run.simulationId())
                .isLessThanOrEqualTo(Math.min(run.durationSeconds(), properties.getMaxTicksPerRun()));
    }

    // ------------------------------------------------------------------ the fixture

    /**
     * The fixed graph: 500 nodes, exactly 2 000 edges, every edge pointing forward.
     *
     * <p>The chain first, then skip edges of increasing length, so it is acyclic by
     * construction and n0 (the load balancer, an entry point) reaches every node. Types
     * cycle through the registry helpers because a run's cost and its sample count per
     * tick depend on the node types -- a graph of one type would measure that type.
     */
    private static CompiledGraph fixedGraph() {
        List<CompiledNode> nodes = new ArrayList<>(MAX_NODES);
        nodes.add(TestGraphs.loadBalancer("n0"));
        for (int i = 1; i < MAX_NODES; i++) {
            nodes.add(switch (i % 6) {
                case 0 -> TestGraphs.cache("n" + i);
                case 1 -> TestGraphs.database("n" + i);
                case 2 -> TestGraphs.queue("n" + i);
                case 3 -> TestGraphs.worker("n" + i);
                case 4 -> TestGraphs.external("n" + i);
                default -> TestGraphs.service("n" + i);
            });
        }

        List<CompiledEdge> edges = new ArrayList<>(MAX_EDGES);
        for (int i = 1; i < MAX_NODES; i++) {
            edges.add(TestGraphs.edge("n" + (i - 1), "n" + i));
        }
        for (int gap = 2; edges.size() < MAX_EDGES; gap++) {
            for (int i = 0; i + gap < MAX_NODES && edges.size() < MAX_EDGES; i++) {
                edges.add(TestGraphs.edge("n" + i, "n" + (i + gap)));
            }
        }
        return TestGraphs.graph("Fixed 500-node DAG", nodes, edges);
    }

    // ------------------------------------------------------------------ the table

    private static long[] wallNanos(List<TimedRun> runs) {
        return runs.stream().mapToLong(TimedRun::wallNanos).toArray();
    }

    private static long[] queueWaitNanos(List<TimedRun> runs) {
        return runs.stream().mapToLong(TimedRun::queueWaitNanos).toArray();
    }

    /** Nearest-rank percentile, matching the {@code Distribution} the platform reports. */
    private static double percentileMs(long[] nanos, double percentile) {
        long[] sorted = nanos.clone();
        Arrays.sort(sorted);
        int rank = (int) Math.ceil(percentile * sorted.length);
        return sorted[Math.max(0, rank - 1)] / 1_000_000.0;
    }

    private static void printTable(List<TimedRun> solo, List<Phase> phases, int workers) {
        System.out.printf(Locale.ROOT,
                "%n Run execution, fixed %d-node / %d-edge DAG, %d s at %d ms ticks, "
                        + "%d worker threads (milliseconds)%n",
                MAX_NODES, MAX_EDGES, RUN_SECONDS, TICK_MS, workers);
        System.out.printf(Locale.ROOT,
                " %-10s %5s %9s %9s %9s %13s %9s %11s%n",
                "phase", "runs", "p50", "p95", "max", "p95 queue wait",
                "samples/run", "p95 / solo");
        double soloP95 = percentileMs(wallNanos(solo), 0.95);
        printRow("solo", solo, soloP95);
        for (Phase phase : phases) {
            printRow(phase.label(), phase.runs(), soloP95);
        }
    }

    private static void printRow(String label, List<TimedRun> runs, double soloP95) {
        long[] wall = wallNanos(runs);
        double p95 = percentileMs(wall, 0.95);
        double medianSamples = runs.stream().mapToLong(TimedRun::samples).sorted()
                .skip(runs.size() / 2).findFirst().orElse(0);
        System.out.printf(Locale.ROOT,
                " %-10s %5d %9.1f %9.1f %9.1f %13.1f %9.0f %10.2fx%n",
                label, runs.size(),
                percentileMs(wall, 0.50), p95,
                Arrays.stream(wall).max().orElse(0) / 1_000_000.0,
                percentileMs(queueWaitNanos(runs), 0.95),
                medianSamples,
                soloP95 == 0 ? 0 : p95 / soloP95);
    }

    // ------------------------------------------------------------------ stand-ins

    /** Counts accepted samples per simulation; keeps nothing, so the trace does not grow. */
    private static final class CountingSender implements TelemetryPublisher.BatchSender {

        private final Map<String, AtomicLong> acceptedBySimulation = new ConcurrentHashMap<>();

        @Override
        public int send(String topic, List<TelemetryEvent> events) {
            for (TelemetryEvent event : events) {
                acceptedBySimulation
                        .computeIfAbsent(event.simulationId(), key -> new AtomicLong())
                        .incrementAndGet();
            }
            return events.size();
        }

        long count(String simulationId) {
            AtomicLong count = acceptedBySimulation.get(simulationId);
            return count == null ? 0 : count.get();
        }
    }

    /** Records lifecycle events per simulation; the terminal event is what the caps read. */
    private static final class RecordingLifecyclePublisher
            extends com.archforge.simulation.event.SimulationLifecyclePublisher {

        private final Map<String, List<SimulationLifecycleEvent>> bySimulation =
                new ConcurrentHashMap<>();

        RecordingLifecyclePublisher() {
            super(null, null, new SimpleMeterRegistry());
        }

        @Override
        public boolean publish(String topic, SimulationLifecycleEvent event) {
            bySimulation
                    .computeIfAbsent(event.simulationId(),
                            key -> Collections.synchronizedList(new ArrayList<>()))
                    .add(event);
            return true;
        }

        /** Samples the run's terminal event says it emitted; 0 before it is terminal. */
        long emittedFor(String simulationId) {
            List<SimulationLifecycleEvent> events = eventsFor(simulationId);
            if (events.isEmpty()) {
                return 0;
            }
            Object emitted = events.get(events.size() - 1).details().get("telemetrySamplesEmitted");
            return emitted == null ? 0 : ((Number) emitted).longValue();
        }

        List<SimulationLifecycleEvent> eventsFor(String simulationId) {
            List<SimulationLifecycleEvent> events = bySimulation.get(simulationId);
            if (events == null) {
                return List.of();
            }
            synchronized (events) {
                return List.copyOf(events);
            }
        }
    }

    /** Counts submission transitions; nothing here asserts on them, but the service needs one. */
    private static final class RecordingSubmissionPublisher
            extends com.archforge.messaging.SubmissionLifecyclePublisher {

        private final AtomicLong published = new AtomicLong();

        RecordingSubmissionPublisher() {
            super(null, null, null, new SimpleMeterRegistry());
        }

        @Override
        public void publish(SubmissionLifecycleEvent event) {
            published.incrementAndGet();
        }
    }
}
