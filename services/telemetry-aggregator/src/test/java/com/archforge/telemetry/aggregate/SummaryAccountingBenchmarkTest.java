package com.archforge.telemetry.aggregate;

import com.archforge.contracts.canvas.NodeType;
import com.archforge.contracts.event.AggregatedMetricEvent;
import com.archforge.contracts.event.SimulationLifecycleEvent;
import com.archforge.contracts.event.SimulationSummaryEvent;
import com.archforge.contracts.event.TelemetryEvent;
import com.archforge.contracts.lifecycle.MetricNames;
import com.archforge.contracts.lifecycle.MetricUnits;
import com.archforge.contracts.lifecycle.SimulationStatus;
import com.archforge.contracts.stats.Distribution;
import com.archforge.telemetry.config.AggregatorProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.kafka.core.KafkaTemplate;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The whole-run summary against the windows it was folded from, and the accounting identity
 * it carries.
 *
 * <h2>Why this exists</h2>
 * The research matrix ({@code docs/FEATURE_RESEARCH.md} 4.3) records this entry as KEEP on an
 * argument: the identity is proven over generated totals and the summary is the deterministic
 * evaluator's only input, so an inconsistency there would poison every score. Its benchmark
 * plan names exactly two claims to measure: a replay check that the summary's P99 equals the
 * merged window distribution's P99, and an accounting residual within one request. Both are
 * about the seam between three representations of one run -- the raw samples, the closed
 * windows, and the summary the evaluator reads -- which is precisely where a fold can lose a
 * window or a percentile can be computed over the wrong set without anything failing.
 *
 * <h2>What is measured</h2>
 * The corpus is a run at the engine's documented maximum shape -- {@value #NODES}
 * components, {@value #METRICS} metrics each, {@value #TICKS} ticks, one sample per
 * (component, metric, tick) -- generated from a fixed seed because no recorded telemetry
 * capture exists in the repository (the same reason {@code TickWindowAggregationBenchmarkTest}
 * generates its own). It is delivered through the production {@link RunAggregation}, the
 * terminal event goes through {@link RunAggregation#applyTerminal}, the remaining windows are
 * drained exactly as {@code TelemetryConsumer.finish} does, and the summary is published by
 * the real {@link AggregatePublisher} through a mocked {@link KafkaTemplate} and read back
 * from the JSON it would have put on the wire -- so the code under test is the production
 * fold and projection, not a copy of them.
 *
 * <ul>
 *   <li><b>Percentiles.</b> For every component, the summary's P50/P95/P99 are compared with
 *       two independent computations: the merge of that component's closed windows, and a
 *       plain sort of its raw latency samples from the corpus. The first checks the roll-up
 *       against the windows it claims to fold; the second checks that the windows partition
 *       the run (a sample lost or duplicated between them fails it) without going through
 *       any production merge. Every carried window aggregate is also checked against its
 *       window's own distribution, including the rule that non-latency metrics publish no
 *       percentile rather than a meaningless one.</li>
 *   <li><b>Accounting.</b> Three terminal events -- an exact identity, a one-request residual
 *       and a two-request residual -- are pushed through the same run, and the summary's four
 *       totals, its offered throughput, and whether it carries the reconciliation warning are
 *       checked against the arithmetic of what was submitted. One request is the documented
 *       tolerance in {@link RunAggregation#reconciles()}; the table shows where the warning
 *       flips.</li>
 * </ul>
 *
 * <p>No timing is reported because the plan asks for none: the criterion is equality, not
 * cost. The per-window detail on the summary is deliberately capped
 * ({@code AggregatePublisher.MAX_SUMMARY_WINDOWS}), so at the maximum shape most windows are
 * not carried -- that is recorded below rather than treated as a failure, because it is a
 * stated bound with a warning on the record, and the per-component percentiles are computed
 * from the roll-up, not from the capped list.
 */
class SummaryAccountingBenchmarkTest {

    private static final String SIM = "sim-1";
    private static final String SUB = "sub-1";

    /** The aggregator's production window: 10 simulated ticks. */
    private static final long WINDOW = 10;
    private static final long TICK_MILLIS = 1_000;

    /** The engine's documented maximum: 500 components, 9 metrics, a 60-tick run. */
    private static final int NODES = 500;
    private static final int TICKS = 60;

    private static final String[] METRICS = {
            MetricNames.LATENCY_MS,
            MetricNames.ERROR_RATE,
            MetricNames.CPU_UTILIZATION,
            MetricNames.MEMORY_UTILIZATION,
            MetricNames.QUEUE_DEPTH,
            MetricNames.THROUGHPUT_RPS,
            MetricNames.SUCCESS_RPS,
            MetricNames.CACHE_HIT_RATE,
            MetricNames.DB_UTILIZATION
    };

    /** Fixed, so every number in the table reproduces. */
    private static final long SEED = 20261211L;

    private static final Instant EPOCH = Instant.parse("2026-01-01T00:00:00Z");

    /** The wire codec, as far as this test needs it: records plus {@link Instant}. */
    private static final ObjectMapper JSON = new ObjectMapper().registerModule(new JavaTimeModule());

    /** One generated run, shared by the tests; nothing mutates it. */
    private static final List<TelemetryEvent> CORPUS = recordedRun();

    // ------------------------------------------------------------ the percentiles

    @Test
    @DisplayName("the summary's per-component P99 is the merged window distribution's P99")
    void summaryPercentilesAreTheMergedWindowDistribution() {
        Measured measured = measure(17_260, 15_607, 0, 1_653);
        SimulationSummaryEvent summary = measured.summary();

        assertThat(summary.nodeSummaries()).hasSize(NODES);
        assertThat(measured.windows())
                .as("4 500 series x 6 windows, every window published exactly once")
                .hasSize((int) ((long) NODES * METRICS.length * TICKS / WINDOW));

        // The per-window detail is bounded on purpose; at the maximum shape the bound is what
        // binds. The warning is the record's own statement of how much is missing.
        assertThat(summary.windowAggregates())
                .as("the summary carries the stated cap, not the whole run")
                .hasSize(AggregatePublisher.MAX_SUMMARY_WINDOWS);
        assertThat(summary.warnings())
                .anyMatch(warning -> warning.contains("27000 metric windows"));

        int p50Mismatches = 0;
        int p95Mismatches = 0;
        int p99Mismatches = 0;
        int partitionMismatches = 0;
        long samples = 0;
        for (SimulationSummaryEvent.NodeSummary node : summary.nodeSummaries()) {
            Distribution merged = measured.mergedLatency().get(node.nodeId());
            Distribution raw = measured.corpusLatency().get(node.nodeId());
            assertThat(merged).as(node.nodeId() + " reported latency").isNotNull();
            assertThat(raw).as(node.nodeId() + " is in the corpus").isNotNull();

            // The windows are a partition of the run's samples. If these disagree, a sample
            // was lost or counted twice between accept() and drain() -- independently of
            // anything the roll-up does.
            if (merged.count() != raw.count()
                    || merged.p50() != raw.p50()
                    || merged.p95() != raw.p95()
                    || merged.p99() != raw.p99()) {
                partitionMismatches++;
            }

            // And the summary must be the merge of those windows, for every percentile it
            // publishes -- not the last window's, not an average of window percentiles.
            if (node.p50LatencyMs() != merged.p50()) {
                p50Mismatches++;
            }
            if (node.p95LatencyMs() != merged.p95()) {
                p95Mismatches++;
            }
            if (node.p99LatencyMs() != merged.p99()) {
                p99Mismatches++;
            }
            samples += node.sampleCount();
        }

        assertThat(partitionMismatches).as("windows partition the corpus").isZero();
        assertThat(p50Mismatches).isZero();
        assertThat(p95Mismatches).isZero();
        assertThat(p99Mismatches).isZero();
        assertThat(samples).as("each component's latency sample count").isEqualTo((long) NODES * TICKS);

        // Every carried window aggregate is the projection of its own window: same identity,
        // same tick range, and a P99 only where a percentile means something.
        int latencyWindows = 0;
        int projectionMismatches = 0;
        for (int index = 0; index < summary.windowAggregates().size(); index++) {
            AggregatedMetricEvent event = summary.windowAggregates().get(index);
            RunAggregation.ClosedWindow closed = measured.windows().get(index);
            if (!event.nodeId().equals(closed.nodeId())
                    || !event.metricName().equals(closed.metricName())
                    || event.windowStartTick() != closed.windowIndex() * WINDOW
                    || event.count() != closed.window().count()) {
                projectionMismatches++;
                continue;
            }
            Distribution distribution = closed.window().distribution();
            if (event.isLatencyShaped()) {
                latencyWindows++;
                if (event.p50() != distribution.p50()
                        || event.p95() != distribution.p95()
                        || event.p99() != distribution.p99()) {
                    projectionMismatches++;
                }
            } else if (event.p99() != 0 || event.p50() != 0 || event.p95() != 0) {
                projectionMismatches++;
            }
        }
        assertThat(projectionMismatches).as("carried window projections").isZero();

        System.out.printf(Locale.ROOT,
                "%n summary replay, %d samples, %d components, %d windows (%d carried)%n",
                CORPUS.size(), summary.nodeSummaries().size(), measured.windows().size(),
                summary.windowAggregates().size());
        System.out.printf(Locale.ROOT, " %-10s %8s %12s %12s %12s%n",
                "component", "samples", "raw p99", "merged p99", "summary p99");
        for (int index = 0; index < 3; index++) {
            SimulationSummaryEvent.NodeSummary node = summary.nodeSummaries().get(index);
            System.out.printf(Locale.ROOT, " %-10s %8d %12.3f %12.3f %12.3f%n",
                    node.nodeId(), node.sampleCount(),
                    measured.corpusLatency().get(node.nodeId()).p99(),
                    measured.mergedLatency().get(node.nodeId()).p99(),
                    node.p99LatencyMs());
        }
        System.out.printf(Locale.ROOT,
                " all %d components identical: p50 %d mismatches, p95 %d, p99 %d, partition %d%n",
                summary.nodeSummaries().size(), p50Mismatches, p95Mismatches,
                p99Mismatches, partitionMismatches);
        System.out.printf(Locale.ROOT,
                " carried window projections: %d checked, %d latency-shaped, %d mismatches%n",
                summary.windowAggregates().size(), latencyWindows, projectionMismatches);
    }

    // ------------------------------------------------------------- the accounting

    @Test
    @DisplayName("the summary carries the terminal totals and warns exactly past a one-request residual")
    void accountingResidualIsTheOneRequestIdentity() {
        record Case(String name, long offered, long served, long failed, long backlogged) {
            long residual() {
                return offered - (served + failed + backlogged);
            }
        }
        List<Case> cases = List.of(
                new Case("exact", 17_260, 15_607, 0, 1_653),
                new Case("residual 1", 1_000, 600, 100, 299),
                new Case("residual 2", 1_000, 600, 100, 298));

        System.out.printf(Locale.ROOT, "%n accounting, offered vs served + failed + queued%n");
        System.out.printf(Locale.ROOT, " %-10s %9s %9s %8s %9s %10s %11s %8s%n",
                "case", "offered", "served", "failed", "queued", "residual", "reconciles", "warns");

        for (Case c : cases) {
            Measured measured = measure(c.offered(), c.served(), c.failed(), c.backlogged());
            SimulationSummaryEvent summary = measured.summary();
            SimulationSummaryEvent.Totals totals = summary.totals();
            boolean reconciles = Math.abs(c.residual()) <= 1;

            // The summary must carry the engine's totals verbatim -- they cannot be
            // reconstructed from samples, which is why the terminal event supplies them.
            assertThat(totals.totalRequests()).isEqualTo(c.offered());
            assertThat(totals.totalErrors()).isEqualTo(c.failed());
            assertThat(totals.backloggedRequests()).isEqualTo(c.backlogged());
            // Offered load per simulated second, derived from the run's own tick range.
            assertThat(totals.offeredThroughputRps())
                    .isEqualTo(c.offered() * 1_000.0 / (TICKS * TICK_MILLIS));
            // The headline P99 is the worst component's, as documented on Totals.
            assertThat(totals.p99LatencyMs()).isEqualTo(summary.worstNodeP99());

            boolean warned = summary.warnings().stream()
                    .anyMatch(warning -> warning.contains("do not reconcile"));
            assertThat(warned)
                    .as("%s: one request is the tolerance, so the warning flips at %d",
                            c.name(), c.residual())
                    .isEqualTo(!reconciles);
            // At the maximum shape the only other caveat is the window cap.
            assertThat(summary.warnings()).hasSize(reconciles ? 1 : 2);

            System.out.printf(Locale.ROOT, " %-10s %9d %9d %8d %9d %10d %11s %8s%n",
                    c.name(), c.offered(), c.served(), c.failed(), c.backlogged(),
                    c.residual(), reconciles ? "yes" : "no", warned ? "yes" : "no");
        }
    }

    // ---------------------------------------------------------------- the harness

    /** What one replay of the corpus produced, and the two independent latency views of it. */
    private record Measured(SimulationSummaryEvent summary,
                            Map<String, Distribution> mergedLatency,
                            Map<String, Distribution> corpusLatency,
                            List<RunAggregation.ClosedWindow> windows) {
    }

    /**
     * Replays the corpus through the production fold, applies one terminal event, drains as
     * the consumer does, publishes the summary, and derives the expected latency
     * distributions independently.
     */
    private static Measured measure(long offered, long served, long failed, long backlogged) {
        RunAggregation run = new RunAggregation(SIM, WINDOW, TICK_MILLIS);
        List<RunAggregation.ClosedWindow> windows = new ArrayList<>();
        for (TelemetryEvent event : CORPUS) {
            windows.addAll(run.accept(event));
        }
        run.applyTerminal(completed(offered, served, failed, backlogged));
        windows.addAll(run.drain());

        SimulationSummaryEvent summary = publishSummary(run, windows);

        // Expected view 1: merge the closed windows exactly as the roll-up claims to. The
        // merge is the production one, so this checks the summary against the windows, not
        // against a second hand-written percentile.
        Map<String, List<Double>> merged = new LinkedHashMap<>();
        for (RunAggregation.ClosedWindow closed : windows) {
            if (!MetricNames.LATENCY_MS.equals(closed.metricName())) {
                continue;
            }
            closed.window().mergeInto(merged.computeIfAbsent(closed.nodeId(),
                    ignored -> new ArrayList<>()));
        }
        Map<String, Distribution> mergedLatency = new LinkedHashMap<>();
        merged.forEach((node, values) -> mergedLatency.put(node, Distribution.of(toArray(values))));

        // Expected view 2: the raw corpus, grouped and sorted with no production code in
        // the path at all. Equal to view 1 exactly when the windows partition the samples.
        Map<String, List<Double>> raw = new LinkedHashMap<>();
        for (TelemetryEvent event : CORPUS) {
            if (MetricNames.LATENCY_MS.equals(event.metricName())) {
                raw.computeIfAbsent(event.nodeId(), ignored -> new ArrayList<>()).add(event.value());
            }
        }
        Map<String, Distribution> corpusLatency = new LinkedHashMap<>();
        raw.forEach((node, values) -> corpusLatency.put(node, Distribution.of(toArray(values))));

        return new Measured(summary, mergedLatency, corpusLatency, windows);
    }

    /**
     * Publishes through the real {@link AggregatePublisher} and reads the summary back from
     * the JSON it handed to Kafka, so both the projection and the contract's round trip are
     * under test.
     */
    private static SimulationSummaryEvent publishSummary(RunAggregation run,
                                                         List<RunAggregation.ClosedWindow> windows) {
        @SuppressWarnings("unchecked")
        KafkaTemplate<String, String> kafka = mock(KafkaTemplate.class);
        when(kafka.send(anyString(), anyString(), anyString()))
                .thenAnswer(invocation -> CompletableFuture.completedFuture(null));

        AggregatorProperties properties = new AggregatorProperties();
        new AggregatePublisher(kafka, JSON, properties, new SimpleMeterRegistry())
                .publishSummary(run, windows);

        ArgumentCaptor<String> topic = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> key = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> payload = ArgumentCaptor.forClass(String.class);
        verify(kafka).send(topic.capture(), key.capture(), payload.capture());
        assertThat(topic.getValue()).isEqualTo(properties.getAggregatedSummaryTopic());
        assertThat(key.getValue()).as("one partition per run, preserved").isEqualTo(SIM);

        try {
            return JSON.readValue(payload.getValue(), SimulationSummaryEvent.class);
        } catch (Exception e) {
            throw new AssertionError(
                    "the summary the publisher wrote is not readable back: " + e.getMessage(), e);
        }
    }

    private static SimulationLifecycleEvent completed(long offered, long served, long failed,
                                                      long backlogged) {
        return new SimulationLifecycleEvent("evt", "corr-1", SIM, SUB, "flash_sale",
                SimulationStatus.COMPLETED, "Completed 60 ticks", TICKS, TICKS, null,
                Map.of("offeredRequests", offered,
                        "servedRequests", served,
                        "failedRequests", failed,
                        "backloggedRequests", backlogged,
                        "telemetryComplete", true),
                Instant.parse("2026-01-01T00:01:00Z"));
    }

    // --------------------------------------------------------------- the corpus

    /**
     * One run's telemetry in the engine's emission order: tick-major, then component, then
     * metric, so consecutive samples of a series are one whole tick's worth of other series
     * apart.
     */
    private static List<TelemetryEvent> recordedRun() {
        Random random = new Random(SEED);
        List<TelemetryEvent> samples = new ArrayList<>(NODES * METRICS.length * TICKS);
        for (long tick = 0; tick < TICKS; tick++) {
            for (int node = 0; node < NODES; node++) {
                String nodeId = "node-" + node;
                String nodeType = NodeType.values()[node % NodeType.values().length].getValue();
                for (String metric : METRICS) {
                    samples.add(sample(tick, nodeId, nodeType, metric, value(metric, random)));
                }
            }
        }
        return samples;
    }

    private static TelemetryEvent sample(long tick, String nodeId, String nodeType,
                                         String metric, double value) {
        return new TelemetryEvent(SIM, SUB, nodeId, nodeType, metric, value,
                MetricUnits.forMetric(metric), tick, "steady", false, EPOCH);
    }

    /** Values shaped like the engine's: milliseconds, fractions in [0, 1], rates, depths. */
    private static double value(String metric, Random random) {
        return switch (metric) {
            case MetricNames.LATENCY_MS -> 5 + random.nextDouble() * 40;
            case MetricNames.ERROR_RATE -> random.nextDouble() * 0.05;
            case MetricNames.QUEUE_DEPTH -> random.nextInt(20);
            case MetricNames.THROUGHPUT_RPS, MetricNames.SUCCESS_RPS ->
                    100 + random.nextDouble() * 100;
            default -> random.nextDouble();
        };
    }

    private static double[] toArray(List<Double> values) {
        double[] array = new double[values.size()];
        for (int i = 0; i < array.length; i++) {
            array[i] = values.get(i);
        }
        return array;
    }
}
