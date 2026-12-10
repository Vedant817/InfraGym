package com.archforge.ai.analysis;

import com.archforge.ai.analysis.DeterministicEvaluator.Thresholds;
import com.archforge.ai.support.Summaries;
import com.archforge.ai.support.Summaries.Node;
import com.archforge.contracts.canvas.NodeType;
import com.archforge.contracts.event.SimulationSummaryEvent;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Constructor;
import java.lang.reflect.RecordComponent;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * How much of the deterministic score's ordering is decided by each single threshold or weight
 * (the sweep {@code docs/FEATURE_RESEARCH.md} 5.1 asks for).
 *
 * <h2>Why this exists</h2>
 * The score is a weighted sum of threshold breaches, and every weight in it is a judgement.
 * The question a benchmark can answer is not whether the weights are "right" -- there is no
 * ground truth for that -- but whether they are <em>load-bearing</em>: if moving one weight by
 * 20% reshuffles the corpus, that weight is doing more than its evidence supports and the
 * ranking is an artefact of the number rather than of the measurements. If the ranking barely
 * moves, the exact weight matters little and the current value is safe to keep.
 *
 * <h2>What is measured</h2>
 * For each component of {@link Thresholds}: the whole corpus is scored with the defaults and
 * again with that one value at {@code +/-20%}, and the two orderings are compared with
 * Spearman's rho (average ranks for ties) plus the number of designs whose score band
 * changed. The matrix criterion is {@code rho > 0.9} in both directions for every parameter.
 * Only one parameter moves at a time on purpose: a joint sweep would conflate interactions
 * with sensitivity and could not attribute a reordering to any one weight.
 *
 * <h2>Why the corpus reuses {@link Summaries}</h2>
 * The golden set pins five exact numbers; a correlation over five cases is meaningless. This
 * corpus is built from the same fixture builders as the rest of the suite, but spans the
 * situations the evaluator distinguishes -- healthy, saturated, error-heavy, backlogged,
 * cache-failing, structurally weak, trace-incomplete and mixed -- and deliberately puts
 * several designs near each threshold, because a parameter only reveals its sensitivity on
 * designs that sit close enough to the boundary for it to matter. Healthy designs alone would
 * make every parameter look stable.
 *
 * <h2>Why the sweep reflects over the record</h2>
 * The list of parameters comes from {@link Thresholds}' own record components, so a threshold
 * added later cannot silently escape the sweep. A hand-written list fails exactly the way
 * this test is meant to catch: it stays green while covering less.
 */
class DeterministicEvaluatorSensitivityTest {

    /** The matrix's perturbation: each parameter is moved by a fifth in each direction. */
    private static final double PERTURBATION = 0.20;

    /** The matrix's criterion: below this, the ordering is decided by the weight, not the run. */
    private static final double CRITERION = 0.9;

    private static final String INCOMPLETE_TRACE =
            "This summary was computed from an incomplete trace: the engine reported 400 "
                    + "undelivered telemetry sample(s).";

    /** One named design in the corpus. The name is for the printed report, not the score. */
    private record Design(String name, SimulationSummaryEvent summary) {
    }

    /** A single-parameter result: rank correlation and verdict-band crossings against default. */
    private record Perturbation(double rho, int bandCrossings) {
    }

    @Test
    @DisplayName("every threshold and weight keeps the corpus ranking (rho > 0.9) at +/-20%")
    void rankingSurvivesEverySingleParameterPerturbation() throws ReflectiveOperationException {
        List<Design> corpus = corpus();
        assertThat(corpus)
                .as("the matrix asks for a corpus, not a handful of cases")
                .hasSizeGreaterThanOrEqualTo(30);
        assertThat(corpus.stream().map(Design::summary).distinct().count())
                .as("thirty copies of one design would make every correlation vacuous")
                .isEqualTo(corpus.size());

        double[] baseline = scores(corpus, Thresholds.defaults());
        assertThat(Arrays.stream(baseline).mapToObj(score -> band((int) score)).distinct())
                .as("the corpus must span every score band, or no perturbation could cross one")
                .containsExactlyInAnyOrder(ArchitectureAnalysis.Verdict.STRONG,
                        ArchitectureAnalysis.Verdict.SOUND,
                        ArchitectureAnalysis.Verdict.NEEDS_WORK,
                        ArchitectureAnalysis.Verdict.AT_RISK);
        assertThat(Arrays.stream(baseline).max().orElseThrow())
                .as("and reach a perfect score, so the top of the scale is represented")
                .isEqualTo(100);

        System.out.printf(Locale.ROOT,
                "%n deterministic-evaluator sensitivity: %d designs, each parameter moved "
                        + "+/-%.0f%%, criterion rho > %.1f%n",
                corpus.size(), PERTURBATION * 100, CRITERION);
        System.out.printf(Locale.ROOT, " %-26s %9s %9s %10s %10s%n",
                "parameter", "rho -20%", "rho +20%", "bands -20%", "bands +20%");

        for (RecordComponent component : Thresholds.class.getRecordComponents()) {
            double base = value(component, Thresholds.defaults());
            Perturbation lower = perturb(corpus, baseline, component, base * (1 - PERTURBATION));
            Perturbation upper = perturb(corpus, baseline, component, base * (1 + PERTURBATION));

            System.out.printf(Locale.ROOT, " %-26s %9.3f %9.3f %10d %10d%n",
                    component.getName(), lower.rho(), upper.rho(),
                    lower.bandCrossings(), upper.bandCrossings());

            assertThat(lower.rho())
                    .as("%s at -20%%: rho %.3f is at or below %.1f, so this one parameter "
                                    + "reorders the corpus more than the evidence supports -- "
                                    + "widen its tolerance or retune its weight before trusting "
                                    + "the ranking",
                            component.getName(), lower.rho(), CRITERION)
                    .isGreaterThan(CRITERION);
            assertThat(upper.rho())
                    .as("%s at +20%%: rho %.3f is at or below %.1f, so this one parameter "
                                    + "reorders the corpus more than the evidence supports -- "
                                    + "widen its tolerance or retune its weight before trusting "
                                    + "the ranking",
                            component.getName(), upper.rho(), CRITERION)
                    .isGreaterThan(CRITERION);
        }
    }

    // ------------------------------------------------------------- the sweep

    /**
     * Scores the corpus once with one parameter moved and compares it with the baseline.
     *
     * <p>Band crossings are counted on the score alone ({@code Verdict.forScore(score, false)}),
     * not on the published verdict: a backlogged design is pinned to "not viable" whatever its
     * number, so using the real verdict would hide exactly the movement this column exists to
     * show.
     */
    private static Perturbation perturb(List<Design> corpus, double[] baseline,
                                        RecordComponent component, double value)
            throws ReflectiveOperationException {
        double[] perturbed = scores(corpus, perturbed(Thresholds.defaults(), component, value));
        return new Perturbation(spearman(baseline, perturbed), bandCrossings(baseline, perturbed));
    }

    private static double[] scores(List<Design> corpus, Thresholds thresholds) {
        DeterministicEvaluator evaluator = new DeterministicEvaluator(thresholds);
        return corpus.stream()
                .mapToDouble(design -> evaluator.analyse(design.summary()).overallScore())
                .toArray();
    }

    /**
     * Rebuilds {@link Thresholds} with one record component replaced.
     *
     * <p>Reflection rather than a ten-way switch so the sweep is derived from the type itself:
     * a new threshold is covered the moment it is added to the record, and there is no second
     * list to forget to update. The record is immutable, so the other nine values are read back
     * through their accessors and passed to the canonical constructor unchanged.
     */
    private static Thresholds perturbed(Thresholds base, RecordComponent component, double value)
            throws ReflectiveOperationException {
        RecordComponent[] components = Thresholds.class.getRecordComponents();
        Class<?>[] types = new Class<?>[components.length];
        Object[] arguments = new Object[components.length];
        for (int i = 0; i < components.length; i++) {
            types[i] = components[i].getType();
            // By name, not equals: RecordComponent has identity equality and each
            // getRecordComponents() call returns fresh instances.
            arguments[i] = components[i].getName().equals(component.getName())
                    ? coerce(types[i], value)
                    : components[i].getAccessor().invoke(base);
        }
        Constructor<Thresholds> canonical = Thresholds.class.getDeclaredConstructor(types);
        return canonical.newInstance(arguments);
    }

    private static double value(RecordComponent component, Thresholds thresholds)
            throws ReflectiveOperationException {
        return ((Number) component.getAccessor().invoke(thresholds)).doubleValue();
    }

    /** The only non-double component is the integer trace penalty; everything else is a double. */
    private static Object coerce(Class<?> type, double value) {
        // An explicit if, not a ternary: a ternary with an int and a double branch promotes
        // the int to double, and the reflective constructor then rejects a Double for int.
        if (type == int.class) {
            return (int) Math.round(value);
        }
        return value;
    }

    private static int bandCrossings(double[] baseline, double[] perturbed) {
        int crossings = 0;
        for (int i = 0; i < baseline.length; i++) {
            if (band((int) baseline[i]) != band((int) perturbed[i])) {
                crossings++;
            }
        }
        return crossings;
    }

    private static ArchitectureAnalysis.Verdict band(int score) {
        return ArchitectureAnalysis.Verdict.forScore(score, false);
    }

    // ------------------------------------------------------------- the statistics

    /**
     * Spearman's rho: the Pearson correlation of the two rank vectors.
     *
     * <p>Ranks are averaged within ties because the score is an integer: several designs
     * legitimately land on the same number, and breaking those ties by corpus order would
     * manufacture an ordering the evaluator never produced. With average ranks a tie is a
     * tie in both vectors, which is the standard treatment (and the only one that keeps rho
     * in [-1, 1] under ties).
     */
    static double spearman(double[] left, double[] right) {
        double[] leftRanks = ranks(left);
        double[] rightRanks = ranks(right);
        double leftMean = Arrays.stream(leftRanks).average().orElse(0);
        double rightMean = Arrays.stream(rightRanks).average().orElse(0);

        double covariance = 0;
        double leftVariance = 0;
        double rightVariance = 0;
        for (int i = 0; i < leftRanks.length; i++) {
            double leftDeviation = leftRanks[i] - leftMean;
            double rightDeviation = rightRanks[i] - rightMean;
            covariance += leftDeviation * rightDeviation;
            leftVariance += leftDeviation * leftDeviation;
            rightVariance += rightDeviation * rightDeviation;
        }
        if (leftVariance == 0 || rightVariance == 0) {
            // A constant vector carries no ranking. If both are constant there was nothing to
            // reorder (rho 1); if only one collapsed, the ordering was lost completely (rho 0).
            return leftVariance == 0 && rightVariance == 0 ? 1.0 : 0.0;
        }
        return covariance / Math.sqrt(leftVariance * rightVariance);
    }

    /** Competition ranks (1-based) with ties sharing the average of the positions they span. */
    static double[] ranks(double[] values) {
        Integer[] order = new Integer[values.length];
        for (int i = 0; i < order.length; i++) {
            order[i] = i;
        }
        Arrays.sort(order, (left, right) -> Double.compare(values[left], values[right]));

        double[] ranks = new double[values.length];
        int start = 0;
        while (start < order.length) {
            int end = start;
            // Scores are whole numbers held exactly in a double, so exact equality is the
            // tie definition -- no tolerance is needed or wanted.
            while (end + 1 < order.length && values[order[end + 1]] == values[order[start]]) {
                end++;
            }
            double averageRank = (start + end) / 2.0 + 1;
            for (int i = start; i <= end; i++) {
                ranks[order[i]] = averageRank;
            }
            start = end + 1;
        }
        return ranks;
    }

    // ------------------------------------------------------------- the corpus

    /**
     * Forty-seven distinct designs, each near at least one parameter so the sweep has something
     * to move.
     *
     * <p>The groups are the situations the evaluator distinguishes: healthy baselines (which
     * anchor the top at 100), a latency ladder crossing the 250 ms target and its saturation,
     * error spikes either side of the 1% target, one to five saturated components, queue depths
     * either side of the 100 alert, backlog ratios either side of the 20% saturating point, a
     * cache that failed and did or did not recover, incomplete traces that hit the cap, a
     * component that reported nothing, and mixed designs that reach the bottom of the scale.
     */
    private List<Design> corpus() {
        return List.of(
                // ---- healthy: what a clean run looks like, and what structure adds to it ----
                design("healthy pair", Summaries.summary()
                        .nodes(healthy("api", NodeType.SERVICE, 20),
                                healthy("db", NodeType.DATABASE, 40))
                        .offered(1_000).build()),
                design("healthy pair, one entry point", Summaries.summary()
                        .architecture(Summaries.statelessGraph("lb", "api"))
                        .nodes(healthy("lb", NodeType.LOAD_BALANCER, 1),
                                healthy("api", NodeType.SERVICE, 20))
                        .offered(1_000).build()),
                design("healthy pair, lone stateful database", Summaries.summary()
                        .architecture(Summaries.graph("load_balancer:lb", "service:api",
                                "database:db"))
                        .nodes(healthy("lb", NodeType.LOAD_BALANCER, 1),
                                healthy("api", NodeType.SERVICE, 20),
                                healthy("db", NodeType.DATABASE, 40))
                        .offered(1_000).build()),
                design("healthy replicated database", Summaries.summary()
                        .architecture(Summaries.graph("load_balancer:lb", "database:db1",
                                "database:db2"))
                        .nodes(healthy("lb", NodeType.LOAD_BALANCER, 1),
                                healthy("db1", NodeType.DATABASE, 40),
                                healthy("db2", NodeType.DATABASE, 45))
                        .offered(1_000).build()),
                design("healthy cache with a cold hit rate", Summaries.summary()
                        .nodes(healthy("api", NodeType.SERVICE, 20), cache("cache", 0.1))
                        .offered(1_000).build()),
                design("healthy without a digest", Summaries.summary()
                        .node(healthy("api", NodeType.SERVICE, 20))
                        .offered(1_000).build()),

                // ---- latency: the ladder around the 250 ms target and its 2x saturation ----
                design("latency 260 ms (just past target)", Summaries.summary()
                        .node(node("api", NodeType.SERVICE, 260, 0, 0.4, 0)).build()),
                design("latency 275 ms", Summaries.summary()
                        .node(node("api", NodeType.SERVICE, 275, 0, 0.4, 0)).build()),
                design("latency 300 ms", Summaries.summary()
                        .node(node("api", NodeType.SERVICE, 300, 0, 0.4, 0)).build()),
                design("latency 350 ms", Summaries.summary()
                        .node(node("api", NodeType.SERVICE, 350, 0, 0.4, 0)).build()),
                design("latency 400 ms", Summaries.summary()
                        .node(node("api", NodeType.SERVICE, 400, 0, 0.4, 0)).build()),
                design("latency 500 ms (weight spent)", Summaries.summary()
                        .node(node("api", NodeType.SERVICE, 500, 0, 0.4, 0)).build()),
                design("latency 900 ms (still capped)", Summaries.summary()
                        .node(node("api", NodeType.SERVICE, 900, 0, 0.4, 0)).build()),
                design("two slow components", Summaries.summary()
                        .nodes(node("api", NodeType.SERVICE, 300, 0, 0.4, 0),
                                node("db", NodeType.DATABASE, 400, 0, 0.6, 0))
                        .build()),

                // ---- errors: either side of the 1% target, then the weight cap ----
                design("errors 0.5% (inside target)", Summaries.summary()
                        .node(node("db", NodeType.DATABASE, 20, 0.005, 0.5, 0)).build()),
                design("errors 0.8% (still inside)", Summaries.summary()
                        .node(node("db", NodeType.DATABASE, 20, 0.008, 0.5, 0)).build()),
                design("errors 1.1% (just past)", Summaries.summary()
                        .node(node("db", NodeType.DATABASE, 20, 0.011, 0.5, 0)).build()),
                design("errors 1.2%", Summaries.summary()
                        .node(node("db", NodeType.DATABASE, 20, 0.012, 0.5, 0)).build()),
                design("errors 2% (weight spent)", Summaries.summary()
                        .node(node("db", NodeType.DATABASE, 20, 0.02, 0.5, 0)).build()),
                design("errors 5% (still capped)", Summaries.summary()
                        .node(node("db", NodeType.DATABASE, 20, 0.05, 0.5, 0)).build()),

                // ---- saturation: the penalty grows 40% of the weight per component, capped ----
                design("one saturated component", saturated(1)),
                design("two saturated components", saturated(2)),
                design("three saturated components", saturated(3)),
                design("five saturated components", saturated(5)),

                // ---- queues: either side of the 100-request alert ----
                design("queue 90 (below alert)", queueRun(90)),
                design("queue 110 (just past alert)", queueRun(110)),
                design("queue 150", queueRun(150)),
                design("two queues of 500", queues(2, 500)),
                design("three queues of 5000", queues(3, 5_000)),

                // ---- backlog: the 20% saturating point and the 50% floor around it ----
                design("backlog 1%", backlog(10_000, 100)),
                design("backlog 5% (floor)", backlog(10_000, 500)),
                design("backlog 12%", backlog(10_000, 1_200)),
                design("backlog 16%", backlog(10_000, 1_600)),
                design("backlog 20% (saturating)", backlog(10_000, 2_000)),
                design("backlog 30%", backlog(10_000, 3_000)),
                design("backlog 50%", backlog(10_000, 5_000)),

                // ---- cache failures: never cleared, recovered slowly, recovered quickly ----
                design("cache failure never cleared", Summaries.summary()
                        .node(cache("cache", 0.3))
                        .failure(failure("cache", NodeType.CACHE, false, -1))
                        .build()),
                design("cache failure recovered in 4.5 s", Summaries.summary()
                        .node(cache("cache", 0.3))
                        .failure(failure("cache", NodeType.CACHE, true, 4_500))
                        .build()),
                design("cache failure recovered in 250 ms", Summaries.summary()
                        .node(cache("cache", 0.3))
                        .failure(failure("cache", NodeType.CACHE, true, 250))
                        .build()),

                // ---- incomplete trace: the cap must dominate whatever the arithmetic says ----
                design("incomplete trace, otherwise healthy", Summaries.summary()
                        .node(healthy("api", NodeType.SERVICE, 20))
                        .warnings(List.of(INCOMPLETE_TRACE))
                        .build()),
                design("incomplete trace over a latency breach", Summaries.summary()
                        .node(node("api", NodeType.SERVICE, 900, 0, 0.4, 0))
                        .warnings(List.of(INCOMPLETE_TRACE))
                        .build()),
                design("incomplete trace over a backlog", Summaries.summary()
                        .node(healthy("api", NodeType.SERVICE, 20))
                        .offered(10_000).queued(3_000)
                        .warnings(List.of(INCOMPLETE_TRACE))
                        .build()),

                // ---- observability: a component that reported nothing is unknown, not fast ----
                design("component that reported no samples", Summaries.summary()
                        .nodes(healthy("api", NodeType.SERVICE, 20), SILENT)
                        .offered(1_000).build()),

                // ---- mixed: several weights interacting, down to the bottom of the scale ----
                design("mixed moderate", Summaries.summary()
                        .node(node("api", NodeType.SERVICE, 350, 0, 0.4, 0))
                        .node(node("db", NodeType.DATABASE, 20, 0.012, 0.5, 0))
                        .node(node("cache", NodeType.CACHE, 10, 0, 1.3, 0))
                        .node(node("worker", NodeType.SERVICE, 30, 0, 0.4, 150))
                        .offered(10_000).queued(1_200)
                        .build()),
                design("mixed severe", Summaries.summary()
                        .architecture(Summaries.graph("load_balancer:lb", "service:api",
                                "database:db"))
                        .nodes(node("lb", NodeType.LOAD_BALANCER, 1, 0, 0.4, 0),
                                node("api", NodeType.SERVICE, 450, 0.02, 0.5, 0),
                                node("db", NodeType.DATABASE, 400, 0.02, 1.5, 5_000),
                                node("worker", NodeType.SERVICE, 300, 0.02, 1.4, 5_000))
                        .failure(failure("db", NodeType.DATABASE, false, -1))
                        .offered(10_000).errors(2_000).queued(3_000)
                        .build()),
                design("structural heavy", Summaries.summary()
                        .architecture(Summaries.graph("load_balancer:lb", "service:api",
                                "cache:cache", "queue:queue", "database:db"))
                        .nodes(healthy("lb", NodeType.LOAD_BALANCER, 1),
                                node("api", NodeType.SERVICE, 300, 0, 0.4, 0),
                                cache("cache", 0.2),
                                healthy("queue", NodeType.QUEUE, 10),
                                healthy("db", NodeType.DATABASE, 40))
                        .offered(1_000).build()),
                design("recovered failure, slow and saturated", Summaries.summary()
                        .node(node("api", NodeType.SERVICE, 400, 0, 1.3, 0))
                        .failure(failure("db", NodeType.DATABASE, true, 4_500))
                        .build()));
    }

    /**
     * A component with the given tail, peak error rate, utilisation and queue depth.
     *
     * <p>The average error rate is a quarter of the peak so the peak/average gap that the
     * error finding reads is present, and every component reports samples -- the
     * silent-component case is its own fixture, not a default.
     */
    private static Node node(String id, NodeType type, double p99, double peakErrorRate,
                             double peakUtilization, long peakQueueDepth) {
        return new Node(id, type.getValue(), p99 / 3, p99 / 1.5, p99, p99,
                peakErrorRate / 4, peakErrorRate, 100, peakUtilization, -1, peakQueueDepth, 60);
    }

    /** {@link Node#healthy} with the type as an enum, matching {@link #node}'s call shape. */
    private static Node healthy(String id, NodeType type, double p50) {
        return Node.healthy(id, type.getValue(), p50);
    }

    private static Node cache(String id, double hitRate) {
        return new Node(id, NodeType.CACHE.getValue(), 5, 8, 10, 12, 0, 0, 200, 0.3,
                hitRate, 0, 60);
    }

    /** A component that published no samples at all -- latency unknown rather than zero. */
    private static final Node SILENT = new Node("worker", NodeType.SERVICE.getValue(),
            0, 0, 0, 0, 0, 0, 0, 0, -1, 0, 0);

    /** {@code components} nodes at or above 100% utilisation, each deeper into saturation. */
    private static SimulationSummaryEvent saturated(int components) {
        Summaries.Builder builder = Summaries.summary();
        for (int i = 0; i < components; i++) {
            builder.node(node("sat" + i, NodeType.SERVICE, 20, 0, 1.2 + 0.1 * i, 0));
        }
        return builder.build();
    }

    private static SimulationSummaryEvent queueRun(long depth) {
        return Summaries.summary()
                .node(node("worker", NodeType.SERVICE, 20, 0, 0.4, depth))
                .offered(1_000)
                .build();
    }

    private static SimulationSummaryEvent queues(int components, long depth) {
        Summaries.Builder builder = Summaries.summary().offered(10_000);
        for (int i = 0; i < components; i++) {
            builder.node(node("worker" + i, NodeType.SERVICE, 20, 0, 0.4, depth));
        }
        return builder.build();
    }

    private static SimulationSummaryEvent backlog(double offered, double queued) {
        return Summaries.summary()
                .node(healthy("api", NodeType.SERVICE, 20))
                .offered(offered).queued(queued)
                .build();
    }

    private static SimulationSummaryEvent.FailureRecord failure(String nodeId, NodeType type,
                                                                boolean recovered,
                                                                long recoveryTimeMs) {
        return new SimulationSummaryEvent.FailureRecord(nodeId, type.getValue(), "node_down",
                10, 30, recovered, recoveryTimeMs, List.of("api"), 900, 0.4);
    }

    private static Design design(String name, SimulationSummaryEvent summary) {
        return new Design(name, summary);
    }
}
