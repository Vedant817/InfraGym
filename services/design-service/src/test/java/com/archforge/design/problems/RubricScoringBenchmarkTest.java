package com.archforge.design.problems;

import com.archforge.contracts.canvas.Topology;
import com.archforge.design.domain.Evaluation;
import com.archforge.design.domain.NodeMetric;
import com.archforge.design.domain.ProblemDifficulty;
import com.archforge.design.domain.ProblemEntity;
import com.archforge.design.domain.SimulationEntity;
import com.archforge.design.domain.SubmissionEntity;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

import java.io.InputStream;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Every built-in problem's rubric scored end to end against fixtures whose facts are
 * declared by hand.
 *
 * <p>{@code ProblemScorerTest} pins one rule per test on small synthetic rubrics. This
 * benchmark asks the question the entry's plan asks: do those rules still compose on the
 * rubrics the product actually ships? The eight catalog rubrics are content -- all four
 * criterion kinds, both operators, required and optional criteria, integer and fractional
 * thresholds, metrics that read the topology, the simulation or the evaluator -- and a
 * change to the scorer or to {@code catalog.json} can be individually correct and jointly
 * wrong (a metric renamed in the catalog, a weight edited past its required sibling).
 *
 * <p>Each fixture is a declared set of run facts (node counts, the four request totals,
 * one component's worst p99 / error rate / utilization, an evaluator score or null), and
 * the expectation is derived from those facts by the reference code below, not by the
 * production scorer: counts against the criterion's own threshold, the five metrics the
 * catalog uses aggregated from the raw numbers, the weighted share, and the required-
 * criterion veto. A fixture cannot "expect" whatever the scorer happens to return.
 *
 * <p>Four shapes per problem: everything passes, everything fails, a mixed run, and one
 * fixture per required criterion in which only it fails -- the last is what makes the
 * {@code required} flag load-bearing rather than decorative, since for every catalog
 * problem the remaining weight still clears the passing score.
 */
class RubricScoringBenchmarkTest {

    private static final double TOLERANCE = 1e-9;

    private final ObjectMapper mapper = new ObjectMapper();
    private final ProblemScorer scorer = new ProblemScorer(mapper);

    /**
     * The facts of one synthetic run, declared rather than computed.
     *
     * <p>The fields are exactly what the scorer reads -- node counts by type, the request
     * totals, one component's worst figures -- plus an evaluator score or null. Everything
     * else in this test is derived from them.
     */
    private record Fixture(String label, Map<String, Integer> nodes, double offered,
                           double served, double failed, double queued, double p99,
                           double errorRate, double utilization, Integer evaluationScore) {
    }

    /** One fixture's verdict, for the aggregate table and the final assertions. */
    private record Checked(int checks, List<String> mismatches, int total, boolean passed) {
    }

    @Test
    void everyCatalogRubricScoresExactlyOnItsFixtures() throws Exception {
        List<ProblemCatalogSeeder.SeedProblem> catalog = loadCatalog();
        List<String> mismatches = new ArrayList<>();
        int fixtures = 0;
        int checks = 0;
        int requiredFixtures = 0;
        int blockedAbovePassing = 0;
        StringBuilder table = new StringBuilder("\n");

        for (ProblemCatalogSeeder.SeedProblem seed : catalog) {
            ProblemEntity problem = problem(seed);
            List<RubricCriterion> criteria = seed.rubric();
            int problemFixtures = 0;
            int problemChecks = 0;
            int[] totals = new int[3];
            Fixture[] shapes = {allPassing(criteria), allFailing(criteria), mixed(criteria)};
            for (int i = 0; i < shapes.length; i++) {
                Checked checked = check(seed.slug(), problem, criteria, shapes[i], null);
                fixtures++;
                problemFixtures++;
                checks++;
                problemChecks += checked.checks();
                totals[i] = checked.total();
                mismatches.addAll(checked.mismatches());
            }
            int required = 0;
            int blocked = 0;
            for (RubricCriterion target : criteria.stream().filter(RubricCriterion::required).toList()) {
                Checked checked = check(seed.slug(), problem, criteria,
                        failingOnly(allPassing(criteria), target), target);
                fixtures++;
                problemFixtures++;
                required++;
                requiredFixtures++;
                checks++;
                problemChecks += checked.checks();
                mismatches.addAll(checked.mismatches());
                if (checked.total() >= problem.getPassingScore() && !checked.passed()) {
                    blocked++;
                }
            }
            blockedAbovePassing += blocked;
            table.append(String.format(
                    "%-18s %2d criteria  %2d fixtures  %3d checks  all-pass %3d  all-fail %3d  "
                            + "mixed %3d  required-fail %2d  blocked-above-passing %d%n",
                    seed.slug(), criteria.size(), problemFixtures, problemChecks,
                    totals[0], totals[1], totals[2], required, blocked));
        }

        assertThat(mismatches).as("rubric outcomes that disagreed with the hand reference")
                .isEmpty();
        // A shrunken catalog or a fixture that stopped being generated would make the
        // empty mismatch list vacuous.
        assertThat(catalog).hasSize(8);
        assertThat(fixtures).isEqualTo(3 * catalog.size() + requiredFixtures);
        // Every required criterion of every problem can be the only failure and the score
        // still clears the passing bar: the veto, not the weighted total, is what decides.
        assertThat(blockedAbovePassing).isEqualTo(requiredFixtures);

        System.out.print(table);
    }

    /**
     * A problem with no rubric keeps the run attributable: the evaluator's score is the
     * total, and a missing evaluation scores zero rather than pretending a pass.
     *
     * <p>This is the second half of the entry's criterion ("the fallback path when a
     * rubric is absent"). It is a data defect path -- published problems are validated to
     * have a rubric -- so the exact numbers matter more than usual: 73 against a passing
     * score of 70 passes, 69 does not, and null cannot.
     */
    @Test
    void aProblemWithoutARubricFallsBackToTheEvaluatorScore() {
        ProblemEntity problem = problem(List.of(), 70);

        ProblemScore high = scorer.score(problem, submission(fallback(73)), simulation(fallback(73)),
                evaluation(73), metrics(fallback(73)));
        assertThat(high.totalScore()).isEqualTo(73);
        assertThat(high.maxScore()).isEqualTo(100);
        assertThat(high.passed()).isTrue();
        assertThat(high.outcomes()).singleElement().satisfies(outcome -> {
            assertThat(outcome.key()).isEqualTo("evaluation");
            assertThat(outcome.passed()).isTrue();
            assertThat(outcome.observed()).isEqualTo(73.0);
            assertThat(outcome.expected()).isEqualTo(70.0);
        });

        ProblemScore low = scorer.score(problem, submission(fallback(73)), simulation(fallback(73)),
                evaluation(69), metrics(fallback(73)));
        assertThat(low.totalScore()).isEqualTo(69);
        assertThat(low.passed()).isFalse();

        ProblemScore missing = scorer.score(problem, submission(fallback(73)),
                simulation(fallback(73)), null, metrics(fallback(73)));
        assertThat(missing.totalScore()).isZero();
        assertThat(missing.passed()).isFalse();
        assertThat(missing.outcomes()).singleElement().satisfies(outcome -> {
            assertThat(outcome.observed()).isNull();
            assertThat(outcome.detail()).contains("no rubric");
        });
    }

    // ---------------------------------------------------------------- fixtures

    /** Nodes at exactly the count every topology criterion needs, so everything passes. */
    private static Fixture allPassing(List<RubricCriterion> criteria) {
        Map<String, Integer> nodes = new TreeMap<>();
        for (RubricCriterion criterion : criteria) {
            switch (criterion.kind()) {
                case COMPONENT -> nodes.merge(nodeType(criterion), 1, Math::max);
                case REDUNDANCY -> nodes.merge(nodeType(criterion), requiredCount(criterion), Math::max);
                default -> {
                }
            }
        }
        // p99 10 ms, 0.1% errors and 20% utilization clear every catalog threshold, the
        // tightest being 100 ms, 0.5% and 90%; 10 000/10 000 completes and reconciles;
        // an evaluator score of 100 clears the 70 bar.
        return new Fixture("all passing", nodes, 10_000, 10_000, 0, 0, 10, 0.001, 20, 100);
    }

    /**
     * Every criterion fails at once: no nodes, no served requests, a residual of two, and
     * worst figures past every threshold.
     *
     * <p>The residual is two and not one on purpose: one request is the documented
     * reconciliation tolerance, so a residual of one would legitimately pass the
     * {@code reconciles} criterion and this fixture would not fail everything.
     */
    private static Fixture allFailing(List<RubricCriterion> criteria) {
        return new Fixture("all failing", Map.of(), 100, 0, 90, 8, 100_000, 0.5, 100, 0);
    }

    /**
     * A run that lands between the two: half the redundancy each criterion wants, one
     * component's figures between the thresholds, and an evaluator score just under.
     *
     * <p>Its total is a genuine weighted share -- some criteria pass, some fail -- which is
     * the arithmetic the all-pass and all-fail fixtures cannot distinguish from a constant.
     */
    private static Fixture mixed(List<RubricCriterion> criteria) {
        Map<String, Integer> nodes = new TreeMap<>();
        for (RubricCriterion criterion : criteria) {
            switch (criterion.kind()) {
                case COMPONENT -> nodes.merge(nodeType(criterion), 1, Math::max);
                case REDUNDANCY -> nodes.merge(nodeType(criterion),
                        Math.max(1, requiredCount(criterion) / 2), Math::max);
                default -> {
                }
            }
        }
        // 250 ms passes the 250/300/400/500 ms bars and fails 100/200; 2% errors passes
        // 2%/3% and fails 1%/0.5%; 90% utilization fails; 960/1 000 completes at 96%,
        // passing 95% and failing 98/99/99.9%, and reconciles exactly.
        return new Fixture("mixed", nodes, 1_000, 960, 40, 0, 250, 0.02, 95, 69);
    }

    /** The all-passing run with exactly one criterion broken and everything else intact. */
    private static Fixture failingOnly(Fixture base, RubricCriterion target) {
        Map<String, Integer> nodes = new TreeMap<>(base.nodes());
        double served = base.served();
        double queued = base.queued();
        double p99 = base.p99();
        double errorRate = base.errorRate();
        double utilization = base.utilization();
        Integer evaluationScore = base.evaluationScore();

        switch (target.kind()) {
            case COMPONENT -> nodes.remove(nodeType(target));
            case REDUNDANCY -> nodes.put(nodeType(target), requiredCount(target) - 1);
            case EVALUATION -> evaluationScore = (int) target.threshold() - 1;
            case METRIC -> {
                switch (target.metric()) {
                    case "p99_latency_ms" -> p99 = target.threshold() + 1;
                    case "error_rate" -> errorRate = target.threshold() + 0.001;
                    case "utilization" -> utilization = target.threshold() + 1;
                    case "completion_rate" -> served = base.offered() * (target.threshold() - 0.001);
                    case "reconciles" -> queued = base.queued() + 2;
                    default -> throw new AssertionError(
                            "no way to break catalog metric '" + target.metric() + "'");
                }
            }
        }
        return new Fixture("only '" + target.key() + "' fails", nodes, base.offered(), served,
                base.failed(), queued, p99, errorRate, utilization, evaluationScore);
    }

    private static Fixture fallback(int evaluationScore) {
        return new Fixture("fallback", Map.of(), 100, 100, 0, 0, 10, 0, 10, evaluationScore);
    }

    // ------------------------------------------------------------- the check

    /**
     * Scores one fixture and compares every part of the verdict with the hand reference.
     *
     * @param mustFail a criterion the fixture was built to break, or null; its outcome is
     *                 additionally required to have failed, so a fixture that quietly
     *                 stopped exercising the veto cannot pass as green
     */
    private Checked check(String slug, ProblemEntity problem, List<RubricCriterion> criteria,
                          Fixture fixture, RubricCriterion mustFail) {
        ProblemScore score = scorer.score(problem, submission(fixture), simulation(fixture),
                evaluation(fixture.evaluationScore()), metrics(fixture));

        List<String> mismatches = new ArrayList<>();
        List<Boolean> expectedPasses = new ArrayList<>(criteria.size());
        long totalWeight = 0;
        long passedWeight = 0;
        boolean requiredFailed = false;
        for (RubricCriterion criterion : criteria) {
            boolean pass = expectedPass(criterion, fixture);
            expectedPasses.add(pass);
            totalWeight += criterion.weight();
            if (pass) {
                passedWeight += criterion.weight();
            } else if (criterion.required()) {
                requiredFailed = true;
            }
        }
        int expectedTotal = totalWeight == 0 ? 0
                : (int) Math.round(100.0 * passedWeight / totalWeight);
        boolean expectedVerdict = !requiredFailed && expectedTotal >= problem.getPassingScore();

        String where = slug + " / " + fixture.label();
        if (score.maxScore() != 100) {
            mismatches.add(where + ": maxScore " + score.maxScore() + " != 100");
        }
        if (score.totalScore() != expectedTotal) {
            mismatches.add(where + ": total " + score.totalScore() + " != " + expectedTotal);
        }
        if (score.passed() != expectedVerdict) {
            mismatches.add(where + ": passed " + score.passed() + " != " + expectedVerdict);
        }
        if (score.outcomes().size() != criteria.size()) {
            mismatches.add(where + ": " + score.outcomes().size() + " outcomes for "
                    + criteria.size() + " criteria");
        }

        int checks = 0;
        for (int i = 0; i < Math.min(criteria.size(), score.outcomes().size()); i++) {
            RubricCriterion criterion = criteria.get(i);
            RubricOutcome outcome = score.outcomes().get(i);
            checks++;
            Boolean expected = expectedPasses.get(i);
            Double observed = expectedObserved(criterion, fixture);
            Double expectedThreshold = expectedThreshold(criterion);
            if (!criterion.key().equals(outcome.key())) {
                mismatches.add(where + " [" + i + "]: key " + outcome.key() + " != " + criterion.key());
            }
            if (!criterion.title().equals(outcome.title())) {
                mismatches.add(where + " [" + criterion.key() + "]: title " + outcome.title()
                        + " != " + criterion.title());
            }
            if (criterion.weight() != outcome.weight()) {
                mismatches.add(where + " [" + criterion.key() + "]: weight " + outcome.weight()
                        + " != " + criterion.weight());
            }
            if (!expected.equals(outcome.passed())) {
                mismatches.add(where + " [" + criterion.key() + "]: passed " + outcome.passed()
                        + " != " + expected);
            }
            if (!same(observed, outcome.observed())) {
                mismatches.add(where + " [" + criterion.key() + "]: observed "
                        + outcome.observed() + " != " + observed);
            }
            if (!same(expectedThreshold, outcome.expected())) {
                mismatches.add(where + " [" + criterion.key() + "]: threshold "
                        + outcome.expected() + " != " + expectedThreshold);
            }
            if (!outcome.passed() && (outcome.detail() == null || outcome.detail().isBlank())) {
                mismatches.add(where + " [" + criterion.key() + "]: failed without a detail");
            }
        }

        if (mustFail != null) {
            if (expectedPass(mustFail, fixture)) {
                mismatches.add(where + ": fixture did not break required '" + mustFail.key() + "'");
            }
            score.outcomes().stream()
                    .filter(outcome -> mustFail.key().equals(outcome.key()))
                    .findFirst()
                    .ifPresentOrElse(
                            outcome -> {
                                if (outcome.passed()) {
                                    mismatches.add(where + ": required '" + mustFail.key()
                                            + "' passed");
                                }
                            },
                            () -> mismatches.add(where + ": no outcome for required '"
                                    + mustFail.key() + "'"));
        }
        return new Checked(checks, mismatches, expectedTotal, expectedVerdict);
    }

    // ------------------------------------------------- the hand reference

    /**
     * What the criterion must observe on the fixture, decided from the fixture alone.
     *
     * <p>The metric cases are the five the built-in catalog uses. Any other metric throws:
     * a new catalog metric must be given a reference here first, because otherwise this
     * test would silently stop seeing it.
     */
    private static Double expectedObserved(RubricCriterion criterion, Fixture fixture) {
        return switch (criterion.kind()) {
            case COMPONENT, REDUNDANCY -> (double) fixture.nodes()
                    .getOrDefault(nodeType(criterion), 0);
            case EVALUATION -> fixture.evaluationScore() == null
                    ? null : (double) fixture.evaluationScore();
            case METRIC -> switch (criterion.metric()) {
                // One component is measured, so its figure is the maximum.
                case "p99_latency_ms" -> fixture.p99();
                case "error_rate" -> fixture.errorRate();
                case "utilization" -> fixture.utilization();
                case "completion_rate" -> fixture.offered() > 0
                        ? fixture.served() / fixture.offered() : 0.0;
                case "reconciles" -> fixture.offered() <= 0
                        || Math.abs(fixture.offered()
                        - (fixture.served() + fixture.failed() + fixture.queued())) <= 1.0
                        ? 1.0 : 0.0;
                default -> throw new AssertionError(
                        "catalog metric '" + criterion.metric() + "' has no hand reference");
            };
        };
    }

    private static boolean expectedPass(RubricCriterion criterion, Fixture fixture) {
        Double observed = expectedObserved(criterion, fixture);
        if (observed == null) {
            return false;
        }
        return switch (criterion.kind()) {
            case COMPONENT -> observed >= 1;
            case REDUNDANCY -> observed >= Math.max(1, criterion.threshold());
            case EVALUATION -> observed >= criterion.threshold();
            case METRIC -> compare(observed,
                    criterion.operator() == null
                            ? RubricCriterion.Operator.GTE : criterion.operator(),
                    criterion.threshold());
        };
    }

    private static Double expectedThreshold(RubricCriterion criterion) {
        return switch (criterion.kind()) {
            case COMPONENT -> 1.0;
            case REDUNDANCY -> Math.max(1, criterion.threshold());
            case METRIC, EVALUATION -> criterion.threshold();
        };
    }

    private static boolean compare(double observed, RubricCriterion.Operator operator,
                                   double threshold) {
        return switch (operator) {
            case LTE -> observed <= threshold;
            case GTE -> observed >= threshold;
            case EQ -> Math.abs(observed - threshold) < TOLERANCE;
        };
    }

    private static boolean same(Double left, Double right) {
        if (left == null || right == null) {
            return left == right;
        }
        return Math.abs(left - right) <= TOLERANCE;
    }

    private static String nodeType(RubricCriterion criterion) {
        return criterion.nodeType().toUpperCase(Locale.ROOT);
    }

    private static int requiredCount(RubricCriterion criterion) {
        return (int) Math.ceil(Math.max(1, criterion.threshold()));
    }

    // ---------------------------------------------------- production objects

    private ProblemEntity problem(ProblemCatalogSeeder.SeedProblem seed) throws Exception {
        return ProblemEntity.proposal(seed.slug(), seed.title(), seed.summary(), seed.brief(),
                ProblemDifficulty.from(seed.difficulty()),
                seed.tags() == null ? "[]" : mapper.writeValueAsString(seed.tags()),
                seed.scenario() == null ? "normal" : seed.scenario(),
                seed.starterTopology() == null
                        ? null : mapper.writeValueAsString(seed.starterTopology()),
                mapper.writeValueAsString(seed.rubric()),
                seed.passingScore() == null ? 70 : seed.passingScore(),
                seed.timeLimitSeconds() == null ? 0 : seed.timeLimitSeconds(),
                ProblemEntity.SYSTEM_AUTHOR, "ArchForge");
    }

    private ProblemEntity problem(List<RubricCriterion> rubric, int passingScore) {
        try {
            return ProblemEntity.proposal("a-problem", "A problem", "summary", "statement",
                    ProblemDifficulty.MEDIUM, "[]", "normal", null,
                    mapper.writeValueAsString(rubric), passingScore, 0, "author", "Author");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private List<ProblemCatalogSeeder.SeedProblem> loadCatalog() throws Exception {
        try (InputStream in = new ClassPathResource("problems/catalog.json").getInputStream()) {
            return mapper.readValue(in, new TypeReference<>() {
            });
        }
    }

    private SubmissionEntity submission(Fixture fixture) {
        return SubmissionEntity.create(UUID.randomUUID(), UUID.randomUUID(), "solver",
                "normal", null, topology(fixture.nodes()), Topology.empty(), Instant.now(), null);
    }

    private static SimulationEntity simulation(Fixture fixture) {
        SimulationEntity simulation = SimulationEntity.of(UUID.randomUUID(), UUID.randomUUID(),
                "normal");
        simulation.apply("completed", 10, 10, 1000, fixture.offered(), fixture.served(),
                fixture.failed(), fixture.queued(), "[]", null, Instant.now(), Instant.now());
        return simulation;
    }

    private static List<NodeMetric> metrics(Fixture fixture) {
        return List.of(new NodeMetric(UUID.randomUUID(), "service-1", "SERVICE", 100,
                fixture.p99() / 2, fixture.p99() * 0.9, fixture.p99(), fixture.p99() * 1.2,
                fixture.errorRate(), fixture.errorRate() * 2, 500, 400, fixture.utilization(),
                0.5, 5, false, null));
    }

    private static Evaluation evaluation(int overallScore) {
        return new Evaluation(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                overallScore, "sound", "benchmark", List.of(), List.of(), List.of(), List.of(),
                List.of(), List.of(), List.of(), "benchmark", "1", Map.of(), null, 0, 0, 0,
                false, null, Instant.now());
    }

    /** The canvas JSON the scorer parses, built from the fixture's declared counts. */
    private String topology(Map<String, Integer> nodes) {
        List<Map<String, Object>> json = new ArrayList<>();
        int id = 0;
        for (Map.Entry<String, Integer> entry : nodes.entrySet()) {
            for (int i = 0; i < entry.getValue(); i++) {
                json.add(Map.of("id", "n" + id++, "type", entry.getKey(),
                        "data", Map.of("label", entry.getKey())));
            }
        }
        try {
            return mapper.writeValueAsString(Map.of("nodes", json, "edges", List.of()));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
