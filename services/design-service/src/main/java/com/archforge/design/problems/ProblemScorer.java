package com.archforge.design.problems;

import com.archforge.contracts.canvas.Topology;
import com.archforge.design.domain.Evaluation;
import com.archforge.design.domain.NodeMetric;
import com.archforge.design.domain.ProblemEntity;
import com.archforge.design.domain.SimulationEntity;
import com.archforge.design.domain.SubmissionEntity;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

/**
 * Scores one finished run against a problem's rubric.
 *
 * <p>Pure by design: it takes the stored facts of a run and returns a verdict, touching no
 * database. That is what makes the scoring rules testable without a container, and what
 * keeps the arithmetic identical whether it runs live from a Kafka event or from a backfill.
 *
 * <p>Aggregation across components is deliberately conservative. Latency and error rate use
 * the <em>worst</em> component, because a system is as slow and as error-prone as its worst
 * service; cache hit rate uses the <em>lowest</em> measured cache, because one cold cache is
 * enough to send every request behind it to the database. Averaging would let one healthy
 * component hide a saturated one.
 */
@Slf4j
@Component
public class ProblemScorer {

    /** Metrics a rubric may name. Validated when a problem is proposed or published. */
    public static final Set<String> SUPPORTED_METRICS = Set.of(
            "p99_latency_ms", "p95_latency_ms", "p50_latency_ms",
            "error_rate", "peak_error_rate",
            "utilization", "cache_hit_rate",
            "throughput_rps", "completion_rate",
            "offered_requests", "failed_requests", "queue_depth",
            "reconciles", "evaluation_score");

    private final ObjectMapper objectMapper;

    public ProblemScorer(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    public ProblemScore score(ProblemEntity problem, SubmissionEntity submission,
                              SimulationEntity simulation, Evaluation evaluation,
                              List<NodeMetric> metrics) {
        List<RubricCriterion> criteria = RubricCriterion.parseList(problem.getRubric(), objectMapper);
        if (criteria.isEmpty()) {
            // A published problem is validated to have a rubric, so this is a data defect.
            // Falling back to the evaluator's own score keeps the run attributable rather
            // than pretending it scored zero.
            int fallback = evaluation == null ? 0 : evaluation.overallScore();
            return new ProblemScore(fallback, 100, fallback >= problem.getPassingScore(),
                    List.of(new RubricOutcome("evaluation", "Evaluator overall score", 100,
                            fallback >= problem.getPassingScore(),
                            // Unmeasured is null, not zero -- the same rule the metric
                            // aggregate and the normal EVALUATION path already follow, and
                            // what the frontend contract promises ("null when it could not
                            // be measured"). A stored zero would read as a real verdict.
                            evaluation == null ? null : (double) fallback,
                            (double) problem.getPassingScore(),
                            evaluation == null
                                    ? "The problem has no rubric and no evaluation was "
                                    + "stored; the run scores zero."
                                    : "The problem has no rubric; the evaluator's score "
                                    + "was used.")));
        }

        Topology topology = readTopology(submission);
        Map<String, Long> nodeCounts = topology.getNodes().stream()
                .map(node -> node.getType() == null ? "unknown" : node.getType().toUpperCase(Locale.ROOT))
                .collect(Collectors.groupingBy(type -> type, TreeMap::new, Collectors.counting()));

        List<RubricOutcome> outcomes = new ArrayList<>(criteria.size());
        // long, not int: a rubric is user data, and two criteria with a weight near
        // Integer.MAX_VALUE would overflow an int sum into a negative score.
        long totalWeight = 0;
        long passedWeight = 0;
        boolean requiredFailed = false;

        for (RubricCriterion criterion : criteria) {
            RubricOutcome outcome = evaluate(criterion, simulation, evaluation, metrics, nodeCounts);
            outcomes.add(outcome);
            totalWeight += criterion.weight();
            if (outcome.passed()) {
                passedWeight += criterion.weight();
            } else if (criterion.required()) {
                requiredFailed = true;
            }
        }

        int total = totalWeight == 0 ? 0
                : (int) Math.round(100.0 * passedWeight / totalWeight);
        boolean passed = !requiredFailed && total >= problem.getPassingScore();
        return new ProblemScore(total, 100, passed, List.copyOf(outcomes));
    }

    private RubricOutcome evaluate(RubricCriterion criterion, SimulationEntity simulation,
                                   Evaluation evaluation, List<NodeMetric> metrics,
                                   Map<String, Long> nodeCounts) {
        return switch (criterion.kind()) {
            case COMPONENT -> component(criterion, nodeCounts);
            case REDUNDANCY -> redundancy(criterion, nodeCounts);
            case EVALUATION -> evaluation(criterion, evaluation);
            case METRIC -> metric(criterion, simulation, evaluation, metrics);
        };
    }

    private static RubricOutcome component(RubricCriterion criterion, Map<String, Long> nodeCounts) {
        String type = criterion.nodeType().toUpperCase(Locale.ROOT);
        long count = nodeCounts.getOrDefault(type, 0L);
        boolean passed = count >= 1;
        return new RubricOutcome(criterion.key(), criterion.title(), criterion.weight(), passed,
                (double) count, 1.0,
                passed ? "The design uses a " + type + " component."
                        : "The design has no " + type + " component.");
    }

    private static RubricOutcome redundancy(RubricCriterion criterion, Map<String, Long> nodeCounts) {
        String type = criterion.nodeType().toUpperCase(Locale.ROOT);
        long count = nodeCounts.getOrDefault(type, 0L);
        double required = Math.max(1, criterion.threshold());
        boolean passed = count >= required;
        return new RubricOutcome(criterion.key(), criterion.title(), criterion.weight(), passed,
                (double) count, required,
                passed ? count + " " + type + " components, so one failure is survivable."
                        : "Only " + count + " " + type + " component(s); " + (int) required
                        + " needed so one failure is survivable.");
    }

    private static RubricOutcome evaluation(RubricCriterion criterion, Evaluation evaluation) {
        Double observed = evaluation == null ? null : (double) evaluation.overallScore();
        boolean passed = observed != null && compare(observed, RubricCriterion.Operator.GTE,
                criterion.threshold());
        return new RubricOutcome(criterion.key(), criterion.title(), criterion.weight(), passed,
                observed, criterion.threshold(),
                observed == null ? "No evaluation was stored for this run."
                        : "The evaluator gave " + observed.intValue() + "; at least "
                        + (int) criterion.threshold() + " was required.");
    }

    private RubricOutcome metric(RubricCriterion criterion, SimulationEntity simulation,
                                 Evaluation evaluation, List<NodeMetric> metrics) {
        Double observed = aggregate(criterion.metric(), simulation, evaluation, metrics);
        if (observed == null) {
            return new RubricOutcome(criterion.key(), criterion.title(), criterion.weight(), false,
                    null, criterion.threshold(),
                    "Metric '" + criterion.metric() + "' could not be measured on this run.");
        }
        RubricCriterion.Operator operator = criterion.operator() == null
                ? RubricCriterion.Operator.GTE : criterion.operator();
        boolean passed = compare(observed, operator, criterion.threshold());
        return new RubricOutcome(criterion.key(), criterion.title(), criterion.weight(), passed,
                observed, criterion.threshold(),
                "Observed " + format(observed) + " must be " + describe(operator) + " "
                + format(criterion.threshold()) + ".");
    }

    /**
     * One number for a named metric, or null when the run has nothing to say about it.
     *
     * <p>Null rather than zero for an unmeasured value: a missing cache is not a cache with a
     * 0% hit rate, and reporting it as 0 would fail a criterion for the wrong reason.
     */
    Double aggregate(String metric, SimulationEntity simulation, Evaluation evaluation,
                     List<NodeMetric> metrics) {
        if (metric == null) {
            return null;
        }
        List<NodeMetric> nodes = metrics == null ? List.of() : metrics;
        return switch (metric) {
            case "p99_latency_ms" -> max(nodes, NodeMetric::p99Ms);
            case "p95_latency_ms" -> max(nodes, NodeMetric::p95Ms);
            case "p50_latency_ms" -> max(nodes, NodeMetric::p50Ms);
            case "error_rate" -> max(nodes, NodeMetric::avgErrorRate);
            case "peak_error_rate" -> max(nodes, NodeMetric::peakErrorRate);
            case "utilization" -> max(nodes, NodeMetric::peakUtilization);
            case "queue_depth" -> nodes.isEmpty() ? null
                    : (double) nodes.stream().mapToLong(NodeMetric::peakQueueDepth).max().orElse(0);
            case "cache_hit_rate" -> nodes.stream()
                    // Only caches have a hit rate. A non-cache component's placeholder
                    // (a zero or a sentinel) is not a cold cache, and a minimum that
                    // includes it would fail a criterion for a node that has no cache.
                    .filter(node -> node.nodeType() != null
                            && node.nodeType().toLowerCase(Locale.ROOT).contains("cache"))
                    .filter(node -> node.avgCacheHitRate() >= 0)
                    .mapToDouble(NodeMetric::avgCacheHitRate)
                    .min().stream().boxed().findFirst().orElse(null);
            case "throughput_rps" -> simulation == null ? null
                    // tickMillis is one tick's length, so the run spans tickCount of them.
                    : simulation.getTickMillis() > 0 && simulation.getTickCount() > 0
                    ? simulation.getServed() / (simulation.getTickCount()
                    * simulation.getTickMillis() / 1000.0)
                    : simulation.getServed();
            case "completion_rate" -> simulation == null ? null
                    : simulation.getOffered() > 0
                    ? simulation.getServed() / simulation.getOffered()
                    : simulation.completionRate();
            case "offered_requests" -> simulation == null ? null : simulation.getOffered();
            case "failed_requests" -> simulation == null ? null : simulation.getFailed();
            case "reconciles" -> simulation == null ? null : simulation.reconciles() ? 1.0 : 0.0;
            case "evaluation_score" -> evaluation == null ? null : (double) evaluation.overallScore();
            default -> null;
        };
    }

    private static Double max(List<NodeMetric> nodes,
                              java.util.function.ToDoubleFunction<NodeMetric> extractor) {
        return nodes.isEmpty() ? null
                : nodes.stream().mapToDouble(extractor).max().stream().boxed().findFirst().orElse(null);
    }

    private Topology readTopology(SubmissionEntity submission) {
        if (submission == null || submission.getTopology() == null) {
            return Topology.empty();
        }
        try {
            return objectMapper.readValue(submission.getTopology(), Topology.class);
        } catch (Exception e) {
            log.warn("Submission {} has an unreadable stored topology; scoring with no components",
                    submission.getId(), e);
            return Topology.empty();
        }
    }

    private static boolean compare(double observed, RubricCriterion.Operator operator,
                                   double threshold) {
        return switch (operator) {
            case LTE -> observed <= threshold;
            case GTE -> observed >= threshold;
            case EQ -> Math.abs(observed - threshold) < 1e-9;
        };
    }

    private static String describe(RubricCriterion.Operator operator) {
        return switch (operator) {
            case LTE -> "at most";
            case GTE -> "at least";
            case EQ -> "exactly";
        };
    }

    private static String format(double value) {
        return Math.abs(value - Math.rint(value)) < 1e-9
                ? String.valueOf((long) value)
                : String.format(Locale.ROOT, "%.2f", value);
    }
}
