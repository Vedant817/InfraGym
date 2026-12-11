package com.archforge.telemetry.aggregate;

import com.archforge.contracts.canvas.NodeType;
import com.archforge.contracts.event.TelemetryEvent;
import com.archforge.contracts.lifecycle.MetricNames;
import com.archforge.contracts.lifecycle.MetricUnits;
import com.archforge.contracts.stats.Distribution;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Replay equivalence of {@link RunAggregation}: one run delivered in order and under
 * bounded skew must publish the same windows and roll-ups, and every refused sample must
 * be counted.
 *
 * <h2>Why this exists</h2>
 * The research matrix ({@code docs/FEATURE_RESEARCH.md} 4.1) records this fold as KEEP on
 * an argument -- the ordering rules are the product's correctness requirements and a
 * framework would only re-express them less transparently -- with no measurement behind
 * it. Its benchmark plan names exactly two claims to measure: identical published window
 * contents under bounded reordering, and no uncounted late sample. Both are about
 * <em>delivery order</em>, not arithmetic, which is the right thing to doubt: the class is
 * correct only because the engine keys telemetry so a run arrives in tick order, and a
 * reordering that breaks that guarantee must degrade into a counted refusal rather than a
 * silent gap.
 *
 * <h2>What is measured</h2>
 * The corpus is a run at the engine's documented maximum shape -- {@value #NODES}
 * components, {@value #METRICS_PER_NODE} metrics each, {@value #TICKS} ticks, one sample
 * per (component, metric, tick), with values shaped like the engine's own (latency in
 * milliseconds, rates, utilisation, queue depth). No recorded telemetry capture exists in
 * the repository, so it is generated from a fixed seed in exactly the shape the engine
 * emits; a recorded run would differ in values, not in structure. {@code RunRegistry}'s
 * terminal parking is not part of this criterion and is covered by {@code RunRegistryTest}.
 *
 * <ul>
 *   <li><b>Oracle.</b> The in-order replay's windows are compared with the corpus grouped
 *       by {@code tick / windowSize} in a plain map -- an independent implementation of
 *       the window arithmetic, so a boundary error cannot pass by being the same on both
 *       sides of the reorder comparison.</li>
 *   <li><b>Bounded skew.</b> Every series is delayed by a constant 0..{@value
 *       #SKEW_BOUND_TICKS} ticks, then the stream is stably sorted by the delayed tick.
 *       That preserves exactly what the documented guarantee provides -- no sample
 *       overtakes another of its own series (asserted, not assumed) -- while fully
 *       disturbing the cross-series interleaving: different series drift up to 2.5
 *       windows apart, the "components do not report in lockstep" case the class's own
 *       Javadoc calls out. Every window and every roll-up must match the in-order replay
 *       field for field, including the sum, because per-series order -- the order values
 *       are added in -- is preserved.</li>
 *   <li><b>Refusals.</b> A fully reversed single series gives exact expected counts
 *       (one window accepted, the rest late), and arbitrary full shuffles must conserve
 *       every sample across accepted + late + non-finite. Non-finite values are injected
 *       to prove they are counted in their own bucket, not folded into a window.</li>
 * </ul>
 *
 * <p>Throughput is reported (samples per second, best of {@value #TIMED_REPEATS} replays
 * after warmup) because the plan asks for it; the framework alternative is not measured
 * because there is no scale pressure to justify it -- the fold runs far above a run's real
 * emission rate, so Kafka Streams or Flink would add a runtime without removing work. All
 * times are wall clock on the shared development machine.
 */
class TickWindowAggregationBenchmarkTest {

    private static final String SIM = "sim-1";
    private static final String SUB = "sub-1";

    /** The aggregator's production window: 10 simulated ticks. */
    private static final long WINDOW = 10;
    private static final long TICK_MILLIS = 1_000;

    /** The engine's documented maximum: 500 components, 9 metrics, a 60-tick run. */
    private static final int NODES = 500;
    private static final int METRICS_PER_NODE = 9;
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

    /** How far a series may drift from the others, in simulated ticks (2.5 windows). */
    private static final int SKEW_BOUND_TICKS = 25;

    /** Arbitrary (not order-preserving) shuffles that must still conserve every sample. */
    private static final int ARBITRARY_SHUFFLES = 3;

    private static final int TIMED_REPEATS = 3;

    private static final Instant EPOCH = Instant.parse("2026-01-01T00:00:00Z");

    /** One generated run, shared by the tests; nothing mutates it. */
    private static final List<TelemetryEvent> CORPUS = recordedRun();

    // ------------------------------------------------------------------ the oracle

    @Test
    @DisplayName("in-order windows are exactly the corpus grouped by tick window")
    void inOrderWindowsAreTheCorpusGroupedByTicks() {
        Replay replay = replay(CORPUS);
        Map<String, List<Double>> expected = new LinkedHashMap<>();
        for (TelemetryEvent event : CORPUS) {
            expected.computeIfAbsent(key(event.nodeId(), event.metricName(),
                            event.tick() / WINDOW), ignored -> new ArrayList<>())
                    .add(event.value());
        }

        assertEquals(expected.keySet(), replay.windows().keySet(),
                "the fold produced a different set of (component, metric, window) than tick division");
        expected.forEach((key, values) -> {
            SampleWindow window = replay.windows().get(key).window();
            Distribution distribution = Distribution.of(toArray(values));
            assertEquals(values.size(), window.count(), key + " count");
            assertEquals(distribution.min(), window.min(), key + " min");
            assertEquals(distribution.max(), window.max(), key + " max");
            assertEquals(distribution.p50(), window.distribution().p50(), key + " p50");
            assertEquals(distribution.p95(), window.distribution().p95(), key + " p95");
            assertEquals(distribution.p99(), window.distribution().p99(), key + " p99");
        });

        assertEquals(CORPUS.size(), replay.accepted(),
                "every sample of the run must land in exactly one window");
        assertEquals(0, replay.late(), "an in-order replay refuses nothing");
        assertEquals(0, replay.nonFinite(), "the corpus is finite");
    }

    // ------------------------------------------------------- bounded reordering

    @Test
    @DisplayName("bounded skew replays to identical windows and roll-ups")
    void boundedSkewPublishesIdenticalWindows() {
        // Warm the JIT on the fold itself, in both delivery modes, before timing either.
        replay(CORPUS);
        replay(boundedSkew(CORPUS, SKEW_BOUND_TICKS, SEED + 1));

        Replay inOrder = bestOf(CORPUS);

        List<TelemetryEvent> skewedStream = boundedSkew(CORPUS, SKEW_BOUND_TICKS, SEED + 1);
        assertPerSeriesOrder(skewedStream);
        Replay skewed = bestOf(skewedStream);

        long series = (long) NODES * METRICS_PER_NODE;
        long windows = series * (TICKS / WINDOW);
        assertEquals(windows, inOrder.windows().size(),
                "every (series, window) pair must be published exactly once");
        assertEquals(windows, skewed.windows().size(),
                "bounded skew lost or duplicated a window");

        assertEquals(inOrder.windows().keySet(), skewed.windows().keySet(),
                "bounded skew published a different set of windows");
        inOrder.windows().forEach((key, expected) ->
                assertSameWindow(key, expected, skewed.windows().get(key)));

        assertEquals(inOrder.rollups().keySet(), skewed.rollups().keySet(),
                "bounded skew produced a different set of roll-up series");
        inOrder.rollups().forEach((key, expected) ->
                assertSameRollup(key, expected, skewed.rollups().get(key)));

        assertEquals(0, skewed.late(),
                "the skew preserves per-series order, so nothing is late");
        assertEquals(0, skewed.nonFinite());
        assertEquals(CORPUS.size(), skewed.accepted());

        System.out.printf(Locale.ROOT,
                "%n telemetry replay, %d samples, %d series, %d windows, skew bound %d ticks%n",
                CORPUS.size(), series, windows, SKEW_BOUND_TICKS);
        System.out.printf(Locale.ROOT,
                " %-13s %9s %9s %10s %10s%n",
                "delivery", "windows", "late", "samples/s", "replay ms");
        printReplayRow("in order", inOrder);
        printReplayRow("bounded skew", skewed);
    }

    // ------------------------------------------------------------ the refusals

    @Test
    @DisplayName("every refused sample is counted, never silently dropped")
    void refusedSamplesAreAlwaysCounted() {
        // One series, fully reversed: the first ten arrivals are the last window and are
        // accepted into it; every earlier window is already behind the high-water mark.
        List<TelemetryEvent> oneSeries = new ArrayList<>();
        for (long tick = 0; tick < TICKS; tick++) {
            oneSeries.add(sample(tick, "api", NodeType.SERVICE.getValue(),
                    MetricNames.LATENCY_MS, tick));
        }
        Collections.reverse(oneSeries);
        Replay reversed = replay(oneSeries);
        assertEquals(WINDOW, reversed.accepted(),
                "exactly the final window's ten samples can be accepted");
        assertEquals(TICKS - WINDOW, reversed.late(),
                "every sample that arrived after its window closed is counted");
        assertEquals(oneSeries.size(), reversed.accepted() + reversed.late());
        System.out.printf(Locale.ROOT,
                " one series reversed: offered %d, accepted %d, late %d%n",
                oneSeries.size(), reversed.accepted(), reversed.late());

        // Arbitrary shuffles: no per-series order at all. The window contents are
        // meaningless now, but no sample may vanish: each one is accepted into some
        // window or counted as late.
        for (int shuffle = 0; shuffle < ARBITRARY_SHUFFLES; shuffle++) {
            List<TelemetryEvent> arbitrary = new ArrayList<>(CORPUS);
            Collections.shuffle(arbitrary, new Random(SEED + shuffle));
            Replay replay = replay(arbitrary);
            assertTrue(replay.late() > 0,
                    "a full shuffle must have delivered something after its window closed");
            assertEquals(CORPUS.size(),
                    replay.accepted() + replay.late() + replay.nonFinite(),
                    "shuffle " + shuffle + " lost or invented a sample");
            System.out.printf(Locale.ROOT,
                    " arbitrary shuffle %d: offered %d, accepted %d, late %d, non-finite %d%n",
                    shuffle, CORPUS.size(), replay.accepted(), replay.late(),
                    replay.nonFinite());
        }

        // Non-finite values are refused into their own bucket -- a NaN must not reach a
        // window, because one would make every percentile downstream NaN.
        List<TelemetryEvent> withNonFinite = new ArrayList<>(CORPUS.subList(0, 1_000));
        withNonFinite.add(sample(0, "api", NodeType.SERVICE.getValue(),
                MetricNames.LATENCY_MS, Double.NaN));
        withNonFinite.add(sample(0, "api", NodeType.SERVICE.getValue(),
                MetricNames.LATENCY_MS, Double.POSITIVE_INFINITY));
        Replay nonFinite = replay(withNonFinite);
        assertEquals(2, nonFinite.nonFinite());
        assertEquals(withNonFinite.size(),
                nonFinite.accepted() + nonFinite.late() + nonFinite.nonFinite());
        System.out.printf(Locale.ROOT,
                " two non-finite values injected: offered %d, accepted %d, late %d, non-finite %d%n",
                withNonFinite.size(), nonFinite.accepted(), nonFinite.late(),
                nonFinite.nonFinite());
    }

    // ---------------------------------------------------------------- the replay

    /** What one full replay published, and what it charged for it. */
    private record Replay(Map<String, RunAggregation.ClosedWindow> windows,
                          Map<String, RunAggregation.SeriesRollup> rollups,
                          long accepted, long late, long nonFinite, long nanos) {

        double samplesPerSecond() {
            return accepted * 1_000_000_000.0 / Math.max(1, nanos);
        }

        double millis() {
            return nanos / 1_000_000.0;
        }
    }

    /**
     * Feeds the whole stream through the production fold and drains it, exactly as the
     * consumer does at the run's terminal event, recording every published window once.
     *
     * <p>The timing covers only the fold (the {@code accept}/{@code drain} calls), not the
     * corpus generation or the assertions -- this entry measures the aggregator, not the
     * harness. A window published twice would collide in the map and fail the replay that
     * produced it, so a duplicate cannot hide behind a later comparison.
     */
    private static Replay replay(List<TelemetryEvent> stream) {
        RunAggregation run = new RunAggregation(SIM, WINDOW, TICK_MILLIS);
        Map<String, RunAggregation.ClosedWindow> windows = new LinkedHashMap<>();
        long accepted = 0;

        long start = System.nanoTime();
        for (TelemetryEvent event : stream) {
            for (RunAggregation.ClosedWindow closed : run.accept(event)) {
                remember(windows, closed);
                accepted += closed.window().count();
            }
        }
        for (RunAggregation.ClosedWindow closed : run.drain()) {
            remember(windows, closed);
            accepted += closed.window().count();
        }
        long nanos = System.nanoTime() - start;

        Map<String, RunAggregation.SeriesRollup> rollups = new LinkedHashMap<>();
        for (RunAggregation.SeriesRollup rollup : run.rollup()) {
            rollups.put(key(rollup.nodeId(), rollup.metricName()), rollup);
        }
        return new Replay(windows, rollups, accepted, run.lateSamples(),
                run.nonFiniteSamples(), nanos);
    }

    private static void remember(Map<String, RunAggregation.ClosedWindow> windows,
                                 RunAggregation.ClosedWindow closed) {
        RunAggregation.ClosedWindow previous = windows.putIfAbsent(
                key(closed.nodeId(), closed.metricName(), closed.windowIndex()), closed);
        if (previous != null) {
            throw new AssertionError("window published twice: "
                    + key(closed.nodeId(), closed.metricName(), closed.windowIndex()));
        }
    }

    /** Best of {@link #TIMED_REPEATS}: machine noise can only make a replay slower. */
    private static Replay bestOf(List<TelemetryEvent> stream) {
        Replay best = null;
        for (int repeat = 0; repeat < TIMED_REPEATS; repeat++) {
            Replay next = replay(stream);
            if (best == null || next.nanos() < best.nanos()) {
                best = next;
            }
        }
        return best;
    }

    // --------------------------------------------------------------- the corpus

    /**
     * One run's telemetry in the engine's emission order: tick-major, then component,
     * then metric, so consecutive samples of one series are one whole tick's worth of
     * other series apart -- the real spacing the ordering guarantee has to survive.
     */
    private static List<TelemetryEvent> recordedRun() {
        Random random = new Random(SEED);
        List<TelemetryEvent> samples = new ArrayList<>(NODES * METRICS_PER_NODE * TICKS);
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
                MetricUnits.forMetric(metric), tick, phase(tick), false, EPOCH);
    }

    private static String phase(long tick) {
        return tick < 10 ? "warmup" : tick < 40 ? "spike" : "recovery";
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

    // ------------------------------------------------------------- the shuffles

    /**
     * Delays every series by a constant 0..{@code boundTicks} and stably sorts by the
     * delayed tick.
     *
     * <p>This keeps exactly the property the guarantee provides: a constant per series
     * means no sample can overtake another of its own series, while the series themselves
     * drift up to the bound apart -- the skew between components that do not report in
     * lockstep. A positional shuffle is weaker: two samples of one series are
     * {@code NODES * METRICS} apart, so a displacement bound small enough to preserve
     * their order is smaller than one tick.
     */
    private static List<TelemetryEvent> boundedSkew(List<TelemetryEvent> inOrder,
                                                    int boundTicks, long seed) {
        Random random = new Random(seed);
        Map<String, Integer> skew = new HashMap<>();
        List<Keyed> keyed = new ArrayList<>(inOrder.size());
        for (int index = 0; index < inOrder.size(); index++) {
            TelemetryEvent event = inOrder.get(index);
            int delay = skew.computeIfAbsent(key(event.nodeId(), event.metricName()),
                    ignored -> random.nextInt(boundTicks + 1));
            keyed.add(new Keyed(event.tick() + delay, index, event));
        }
        keyed.sort(Comparator.comparingLong(Keyed::delayedTick)
                .thenComparingInt(Keyed::originalIndex));

        List<TelemetryEvent> shuffled = new ArrayList<>(inOrder.size());
        keyed.forEach(entry -> shuffled.add(entry.event()));
        return shuffled;
    }

    private record Keyed(long delayedTick, int originalIndex, TelemetryEvent event) {
    }

    /**
     * Asserts the property the bounded shuffle is supposed to have: within one series the
     * ticks are still ascending. If this failed, the equivalence test below would be
     * comparing a shuffled replay that is not actually bounded.
     */
    private static void assertPerSeriesOrder(List<TelemetryEvent> stream) {
        Map<String, Long> lastTick = new HashMap<>();
        for (TelemetryEvent event : stream) {
            Long previous = lastTick.put(key(event.nodeId(), event.metricName()), event.tick());
            if (previous != null) {
                assertTrue(event.tick() > previous,
                        "series " + key(event.nodeId(), event.metricName())
                                + " went from tick " + previous + " back to " + event.tick());
            }
        }
    }

    // ------------------------------------------------------------ the comparisons

    private static void assertSameWindow(String key, RunAggregation.ClosedWindow expected,
                                         RunAggregation.ClosedWindow actual) {
        assertNotNull(actual, key + " is missing from the skewed replay");
        assertEquals(expected.nodeId(), actual.nodeId(), key + " node");
        assertEquals(expected.metricName(), actual.metricName(), key + " metric");
        assertEquals(expected.windowIndex(), actual.windowIndex(), key + " index");

        SampleWindow expectedWindow = expected.window();
        SampleWindow actualWindow = actual.window();
        assertEquals(expectedWindow.count(), actualWindow.count(), key + " count");
        assertEquals(expectedWindow.retainedCount(), actualWindow.retainedCount(),
                key + " retained");
        assertEquals(expectedWindow.truncated(), actualWindow.truncated(), key + " truncated");
        assertEquals(expectedWindow.min(), actualWindow.min(), key + " min");
        assertEquals(expectedWindow.max(), actualWindow.max(), key + " max");
        // Exact, not approximate: per-series order is preserved, so the values of one
        // window are added in the same order and the floating-point sum is bit-identical.
        assertEquals(expectedWindow.sum(), actualWindow.sum(), key + " sum");
        assertEquals(expectedWindow.avg(), actualWindow.avg(), key + " avg");
        assertEquals(expectedWindow.firstTick(), actualWindow.firstTick(), key + " first tick");
        assertEquals(expectedWindow.lastTick(), actualWindow.lastTick(), key + " last tick");

        Distribution expectedDistribution = expectedWindow.distribution();
        Distribution actualDistribution = actualWindow.distribution();
        assertEquals(expectedDistribution.p50(), actualDistribution.p50(), key + " p50");
        assertEquals(expectedDistribution.p95(), actualDistribution.p95(), key + " p95");
        assertEquals(expectedDistribution.p99(), actualDistribution.p99(), key + " p99");
        assertEquals(expectedDistribution.stdDev(), actualDistribution.stdDev(), key + " stdDev");
    }

    private static void assertSameRollup(String key, RunAggregation.SeriesRollup expected,
                                         RunAggregation.SeriesRollup actual) {
        assertNotNull(actual, key + " is missing from the skewed roll-up");
        assertEquals(expected.count(), actual.count(), key + " count");
        assertEquals(expected.firstTick(), actual.firstTick(), key + " first tick");
        assertEquals(expected.lastTick(), actual.lastTick(), key + " last tick");
        assertEquals(Distribution.of(toArray(expected.values())).p50(),
                Distribution.of(toArray(actual.values())).p50(), key + " p50");
        assertEquals(Distribution.of(toArray(expected.values())).p99(),
                Distribution.of(toArray(actual.values())).p99(), key + " p99");
    }

    // --------------------------------------------------------------- utilities

    private static void printReplayRow(String delivery, Replay replay) {
        System.out.printf(Locale.ROOT,
                " %-13s %9d %9d %10.0f %10.2f%n",
                delivery, replay.windows().size(), replay.late(),
                replay.samplesPerSecond(), replay.millis());
    }

    private static String key(String nodeId, String metricName) {
        return nodeId + '/' + metricName;
    }

    private static String key(String nodeId, String metricName, long windowIndex) {
        return key(nodeId, metricName) + '@' + windowIndex;
    }

    private static double[] toArray(List<Double> values) {
        double[] array = new double[values.size()];
        for (int i = 0; i < array.length; i++) {
            array[i] = values.get(i);
        }
        return array;
    }
}
