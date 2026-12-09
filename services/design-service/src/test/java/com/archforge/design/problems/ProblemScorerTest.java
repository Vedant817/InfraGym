package com.archforge.design.problems;

import com.archforge.design.domain.NodeMetric;
import com.archforge.design.domain.ProblemDifficulty;
import com.archforge.design.domain.ProblemEntity;
import com.archforge.design.domain.SimulationEntity;
import com.archforge.design.domain.SubmissionEntity;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The rubric arithmetic, without a database or a container.
 *
 * <p>Each test pins one rule that a leaderboard depends on: the worst component decides
 * latency, an unmeasured metric is not a zero, a required criterion cannot be outweighed,
 * and a topology criterion reads the topology that was actually submitted.
 */
class ProblemScorerTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private final ProblemScorer scorer = new ProblemScorer(mapper);

    private static final String TWO_SERVICES = """
            {"nodes":[
              {"id":"api","type":"service","data":{"label":"API"}},
              {"id":"api2","type":"service","data":{"label":"API 2"}},
              {"id":"cache","type":"cache","data":{"label":"Cache"}}
            ],"edges":[]}""";

    private ProblemEntity problem(List<RubricCriterion> rubric, int passingScore) {
        try {
            return ProblemEntity.proposal("a-problem", "A problem", "summary", "statement",
                    ProblemDifficulty.MEDIUM, "[]", "normal", null,
                    mapper.writeValueAsString(rubric), passingScore, 0, "author", "Author");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private SubmissionEntity submission(String topologyJson) {
        return SubmissionEntity.create(UUID.randomUUID(), UUID.randomUUID(), "solver",
                "normal", null, topologyJson,
                com.archforge.contracts.canvas.Topology.empty(), Instant.now(), null);
    }

    private SimulationEntity simulation(double offered, double served, double failed,
                                        long tickMillis, boolean reconciles) {
        SimulationEntity simulation = SimulationEntity.of(UUID.randomUUID(), UUID.randomUUID(), "normal");
        simulation.apply("completed", 10, 10, tickMillis, offered, served, failed,
                Math.max(0, offered - served - failed), "[]", null, Instant.now(), Instant.now());
        assert reconciles == simulation.reconciles();
        return simulation;
    }

    private static NodeMetric node(String type, double p99, double errorRate,
                                   double cacheHit, double utilization, long queueDepth) {
        return new NodeMetric(UUID.randomUUID(), type + "-1", type, 100, p99 / 2, p99 * 0.9, p99,
                p99 * 1.2, errorRate, errorRate * 2, 500, 400, utilization, cacheHit, queueDepth,
                false, null);
    }

    private ProblemScore score(ProblemEntity problem, String topology,
                               SimulationEntity simulation, List<NodeMetric> metrics) {
        return scorer.score(problem, submission(topology), simulation, null, metrics);
    }

    @Test
    void componentCriteriaReadTheSubmittedTopology() {
        ProblemEntity problem = problem(List.of(
                new RubricCriterion("has-cache", "Cache", null, 10,
                        RubricCriterion.Kind.COMPONENT, null, null, 0, "CACHE", false)), 50);

        assertThat(score(problem, TWO_SERVICES, simulation(100, 100, 0, 1000, true), List.of())
                .outcomes().get(0).passed()).isTrue();
        assertThat(score(problem, "{\"nodes\":[],\"edges\":[]}",
                simulation(100, 100, 0, 1000, true), List.of()).outcomes().get(0).passed()).isFalse();
    }

    @Test
    void redundancyNeedsTheConfiguredNumberOfInstances() {
        ProblemEntity problem = problem(List.of(
                new RubricCriterion("two-apis", "Two APIs", null, 10,
                        RubricCriterion.Kind.REDUNDANCY, null, null, 2, "SERVICE", false)), 50);

        assertThat(score(problem, TWO_SERVICES, simulation(100, 100, 0, 1000, true), List.of())
                .outcomes().get(0).passed()).isTrue();
        assertThat(score(problem, "{\"nodes\":[{\"id\":\"api\",\"type\":\"service\"}]}",
                simulation(100, 100, 0, 1000, true), List.of()).outcomes().get(0).passed()).isFalse();
    }

    @Test
    void theWorstComponentDecidesLatency() {
        ProblemEntity problem = problem(List.of(
                new RubricCriterion("p99", "p99", null, 10,
                        RubricCriterion.Kind.METRIC, "p99_latency_ms", RubricCriterion.Operator.LTE,
                        200, null, false)), 50);

        ProblemScore score = score(problem, TWO_SERVICES, simulation(100, 100, 0, 1000, true),
                List.of(node("service", 100, 0, -1, 10, 0), node("database", 400, 0, -1, 10, 0)));

        assertThat(score.outcomes().get(0).passed()).isFalse();
        assertThat(score.outcomes().get(0).observed()).isEqualTo(400);
    }

    @Test
    void aRequiredCriterionCannotBeOutweighed() {
        ProblemEntity problem = problem(List.of(
                new RubricCriterion("cheap", "Cheap", null, 90,
                        RubricCriterion.Kind.COMPONENT, null, null, 0, "CACHE", false),
                new RubricCriterion("must", "Must", null, 10,
                        RubricCriterion.Kind.COMPONENT, null, null, 0, "QUEUE", true)), 50);

        ProblemScore score = score(problem, TWO_SERVICES, simulation(100, 100, 0, 1000, true), List.of());

        assertThat(score.totalScore()).isEqualTo(90);
        assertThat(score.passed()).isFalse();
    }

    @Test
    void theScoreIsTheWeightedShareThatPassed() {
        ProblemEntity problem = problem(List.of(
                new RubricCriterion("a", "A", null, 30,
                        RubricCriterion.Kind.COMPONENT, null, null, 0, "CACHE", false),
                new RubricCriterion("b", "B", null, 70,
                        RubricCriterion.Kind.COMPONENT, null, null, 0, "QUEUE", false)), 40);

        ProblemScore score = score(problem, TWO_SERVICES, simulation(100, 100, 0, 1000, true), List.of());

        assertThat(score.totalScore()).isEqualTo(30);
        assertThat(score.passed()).isFalse();
    }

    @Test
    void anUnmeasuredMetricFailsRatherThanScoringZero() {
        ProblemEntity problem = problem(List.of(
                new RubricCriterion("hit", "Cache hit rate", null, 10,
                        RubricCriterion.Kind.METRIC, "cache_hit_rate", RubricCriterion.Operator.GTE,
                        0.5, null, false)), 50);

        RubricOutcome outcome = score(problem, TWO_SERVICES, simulation(100, 100, 0, 1000, true),
                List.of(node("service", 100, 0, -1, 10, 0))).outcomes().get(0);

        assertThat(outcome.passed()).isFalse();
        assertThat(outcome.observed()).isNull();
        assertThat(outcome.detail()).contains("could not be measured");
    }

    @Test
    void throughputIsServedRequestsOverTheWholeSimulatedDuration() {
        ProblemEntity problem = problem(List.of(
                new RubricCriterion("rps", "Throughput", null, 10,
                        RubricCriterion.Kind.METRIC, "throughput_rps", RubricCriterion.Operator.GTE,
                        20, null, false)), 50);

        RubricOutcome outcome = score(problem, TWO_SERVICES,
                simulation(500, 480, 20, 2000, true), List.of()).outcomes().get(0);

        // 480 served over 10 ticks of 2000 ms: 20 simulated seconds, 24 rps.
        assertThat(outcome.observed()).isEqualTo(24);
        assertThat(outcome.passed()).isTrue();
    }

    @Test
    void cacheHitRateIgnoresNodesThatAreNotCaches() {
        ProblemEntity problem = problem(List.of(
                new RubricCriterion("hit", "Cache hit rate", null, 10,
                        RubricCriterion.Kind.METRIC, "cache_hit_rate", RubricCriterion.Operator.GTE,
                        0.8, null, false)), 50);

        // The service reports a zero placeholder; only the cache's 90% is a real figure.
        RubricOutcome outcome = score(problem, TWO_SERVICES, simulation(100, 100, 0, 1000, true),
                List.of(node("service", 10, 0, 0, 10, 0), node("cache", 10, 0, 0.9, 10, 0)))
                .outcomes().get(0);

        assertThat(outcome.observed()).isEqualTo(0.9);
        assertThat(outcome.passed()).isTrue();
    }

    @Test
    void anUnsupportedMetricFailsWithItsNameInTheDetail() {
        ProblemEntity problem = problem(List.of(
                new RubricCriterion("odd", "Odd", null, 10,
                        RubricCriterion.Kind.METRIC, "vibes", RubricCriterion.Operator.GTE,
                        1, null, false)), 50);

        RubricOutcome outcome = score(problem, TWO_SERVICES, simulation(100, 100, 0, 1000, true),
                List.of()).outcomes().get(0);

        assertThat(outcome.passed()).isFalse();
        assertThat(outcome.detail()).contains("vibes");
    }

    @Test
    void rubricValidationRejectsDuplicatesAndNonPositiveWeights() {
        assertThatThrownBy(() -> RubricCriterion.validate(List.of(
                new RubricCriterion("same", "One", null, 10,
                        RubricCriterion.Kind.COMPONENT, null, null, 0, "CACHE", false),
                new RubricCriterion("same", "Two", null, 10,
                        RubricCriterion.Kind.COMPONENT, null, null, 0, "CACHE", false))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Duplicate");

        assertThatThrownBy(() -> new RubricCriterion("zero", "Zero", null, 0,
                RubricCriterion.Kind.COMPONENT, null, null, 0, "CACHE", false))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("weight");
    }

    @Test
    void aRubricWithNoCriteriaFallsBackToTheEvaluatorScore() {
        ProblemEntity problem = problem(List.of(), 50);

        ProblemScore score = score(problem, TWO_SERVICES, simulation(100, 100, 0, 1000, true), List.of());

        assertThat(score.maxScore()).isEqualTo(100);
        assertThat(score.outcomes()).hasSize(1);
        assertThat(score.outcomes().get(0).key()).isEqualTo("evaluation");
    }

    /**
     * Invariant: the weighted share never overflows into a negative or out-of-range score.
     *
     * Weights are user data. Two criteria near {@code Integer.MAX_VALUE} used to sum past
     * {@code int} and produce a negative score, which a leaderboard would read as a
     * catastrophically bad run. The accumulators are {@code long}; this checks the result
     * against an independently computed expected value over generated weights.
     */
    @Test
    void arbitrarilyLargeWeightsAlwaysProduceTheWeightedShare() {
        java.util.Random random = new java.util.Random(11);
        for (int trial = 0; trial < 50; trial++) {
            int passing = 1 + random.nextInt(Integer.MAX_VALUE - 1);
            int failing = 1 + random.nextInt(Integer.MAX_VALUE - 1);
            ProblemEntity problem = problem(List.of(
                    new RubricCriterion("a", "A", null, passing,
                            RubricCriterion.Kind.COMPONENT, null, null, 0, "CACHE", false),
                    new RubricCriterion("b", "B", null, failing,
                            RubricCriterion.Kind.COMPONENT, null, null, 0, "QUEUE", false)), 50);

            ProblemScore score = score(problem, TWO_SERVICES,
                    simulation(100, 100, 0, 1000, true), List.of());

            long expected = Math.round(100.0 * passing / ((long) passing + failing));
            assertThat(score.totalScore()).as("trial %d", trial)
                    .isEqualTo((int) expected)
                    .isBetween(0, 100);
        }
    }
}
