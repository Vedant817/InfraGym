package com.archforge.design.problems;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The rubric model against the two promises it makes to the rest of the platform.
 *
 * <p>A rubric is user data: it arrives as JSON from a proposal, is stored as JSON, and is
 * read back by scoring, so the model is the boundary between an operator's typo and a
 * leaderboard. The first promise is therefore refusal -- no malformed entry may be
 * accepted, and the error must name the entry so the operator can find it (the Javadoc of
 * {@link RubricCriterion#parseList} says exactly that). The second is fidelity: a legal
 * rubric must survive the write/read/validate round trip unchanged, because a criterion
 * that changes shape in the database changes what a submission is scored against.
 *
 * <p>The corpus below is one shape per rule the model enforces, not random JSON: each row
 * is a distinct way a hand-written rubric goes wrong (a kind without its metric, a metric
 * without its operator, a redundancy of zero, a weight of zero, an unknown enum, a null
 * element, a wrong JSON type, truncated input, a duplicate key). A random fuzz would find
 * the same rules more slowly and fail with less specific messages.
 *
 * <p>The weight-overflow half of this entry's plan is not repeated here:
 * {@code ProblemScorerTest.arbitrarilyLargeWeightsAlwaysProduceTheWeightedShare} already
 * proves it over generated weight pairs (invariant #12 in {@code docs/INVARIANTS.md}).
 */
class RubricModelBenchmarkTest {

    private final ObjectMapper mapper = new ObjectMapper();

    /**
     * One malformed rubric.
     *
     * @param name     what rule the shape breaks, for the failure message
     * @param json     the stored JSON
     * @param entry    a string the error must contain to identify the offending entry, or
     *                 null when the JSON has no entry to identify
     * @param fragment the part of the problem the error must state
     */
    private record Malformed(String name, String json, String entry, String fragment) {
    }

    private static final String COMPONENT = """
            {"key":"%s","kind":"COMPONENT","nodeType":"SERVICE","weight":10}""";

    private static final List<Malformed> MALFORMED = List.of(
            new Malformed("blank key",
                    "[{\"key\":\"  \",\"kind\":\"COMPONENT\",\"nodeType\":\"SERVICE\",\"weight\":10}]",
                    "[0]", "needs a key"),
            new Malformed("no kind",
                    "[{\"key\":\"no-kind\",\"weight\":10}]",
                    "no-kind", "needs a kind"),
            new Malformed("metric without a metric",
                    "[{\"key\":\"metric-less\",\"kind\":\"METRIC\",\"operator\":\"LTE\",\"threshold\":1,\"weight\":10}]",
                    "metric-less", "names no metric"),
            new Malformed("metric without an operator",
                    "[{\"key\":\"op-less\",\"kind\":\"METRIC\",\"metric\":\"p99_latency_ms\",\"weight\":10}]",
                    "op-less", "names no operator"),
            new Malformed("component without a node type",
                    "[{\"key\":\"component-less\",\"kind\":\"COMPONENT\",\"weight\":10}]",
                    "component-less", "names no nodeType"),
            new Malformed("redundancy without a node type",
                    "[{\"key\":\"redundancy-less\",\"kind\":\"REDUNDANCY\",\"threshold\":2,\"weight\":10}]",
                    "redundancy-less", "names no nodeType"),
            new Malformed("redundancy of zero",
                    "[{\"key\":\"redundancy-zero\",\"kind\":\"REDUNDANCY\",\"nodeType\":\"SERVICE\",\"threshold\":0,\"weight\":10}]",
                    "redundancy-zero", "redundancy threshold"),
            new Malformed("zero weight",
                    "[{\"key\":\"zero-weight\",\"kind\":\"COMPONENT\",\"nodeType\":\"SERVICE\",\"weight\":0}]",
                    "zero-weight", "positive weight"),
            new Malformed("negative weight",
                    "[{\"key\":\"negative-weight\",\"kind\":\"COMPONENT\",\"nodeType\":\"SERVICE\",\"weight\":-3}]",
                    "negative-weight", "positive weight"),
            new Malformed("null entry",
                    "[null]",
                    "entry 0", "null"),
            new Malformed("unknown kind",
                    "[{\"key\":\"bad-kind\",\"kind\":\"VIBES\",\"weight\":10}]",
                    "[0]", "VIBES"),
            new Malformed("unknown operator",
                    "[{\"key\":\"bad-op\",\"kind\":\"METRIC\",\"metric\":\"p99_latency_ms\",\"operator\":\"MAYBE\",\"weight\":10}]",
                    "[0]", "MAYBE"),
            new Malformed("not an array",
                    "{\"key\":\"a\"}",
                    null, "RubricCriterion[]"),
            new Malformed("truncated json",
                    "[{\"key\":",
                    null, "Unexpected end-of-input"),
            new Malformed("weight of the wrong JSON type",
                    "[{\"key\":\"str-weight\",\"kind\":\"COMPONENT\",\"nodeType\":\"SERVICE\",\"weight\":\"heavy\"}]",
                    "[0]", "heavy"),
            new Malformed("duplicate key",
                    "[" + COMPONENT.formatted("dup") + "," + COMPONENT.formatted("dup") + "]",
                    "dup", "Duplicate"));

    /**
     * Every malformed shape is refused, by an {@link IllegalArgumentException} that names
     * the entry.
     *
     * <p>This is the entry's criterion ("no malformed rubric is accepted") plus the part a
     * criterion alone cannot see: a refusal an operator cannot act on is half a refusal. A
     * catch-all message such as "invalid rubric: null" identifies neither the entry nor the
     * problem, and that is what the first measured run found for a null element.
     */
    @Test
    void everyMalformedRubricIsRefusedAndNamed() {
        List<String> accepted = new ArrayList<>();
        List<String> notNamed = new ArrayList<>();
        List<String> wrongFailure = new ArrayList<>();

        for (Malformed malformed : MALFORMED) {
            try {
                // The stored-rubric path is parseList, and validate is what a proposal
                // applies before storing: a duplicate key is only caught by the second.
                RubricCriterion.validate(RubricCriterion.parseList(malformed.json(), mapper));
                accepted.add(malformed.name());
            } catch (IllegalArgumentException e) {
                String message = String.valueOf(e.getMessage());
                if (!message.contains(malformed.fragment())
                        || (malformed.entry() != null && !message.contains(malformed.entry()))) {
                    notNamed.add(malformed.name() + " -> " + message);
                }
            } catch (RuntimeException e) {
                wrongFailure.add(malformed.name() + " -> " + e.getClass().getSimpleName());
            }
        }

        assertThat(accepted).as("malformed rubrics that were accepted").isEmpty();
        assertThat(wrongFailure).as("refused with something other than IllegalArgumentException")
                .isEmpty();
        assertThat(notNamed).as("refused without naming the entry").isEmpty();
        // A corpus that silently shrank would make the three empty lists above vacuous.
        assertThat(MALFORMED).hasSize(16);
    }

    /**
     * Every legal rubric survives storage, and validation is idempotent and order-preserving.
     *
     * <p>Generated across all four kinds, weights up to {@code Integer.MAX_VALUE}, negative
     * and fractional thresholds, missing titles (normalised to the key) and mixed-case node
     * types, so the round trip is exercised on the shapes the constructors accept rather
     * than on one hand-written example.
     */
    @Test
    void everyLegalRubricSurvivesTheRoundTrip() throws Exception {
        Random random = new Random(20261211);
        int criteria = 0;
        List<String> mismatches = new ArrayList<>();

        for (int trial = 0; trial < 250; trial++) {
            List<RubricCriterion> rubric = randomRubric(random, trial);
            criteria += rubric.size();
            String json = mapper.writeValueAsString(rubric);

            List<RubricCriterion> once = RubricCriterion.validate(
                    RubricCriterion.parseList(json, mapper));
            List<RubricCriterion> twice = RubricCriterion.validate(once);

            if (!once.equals(RubricCriterion.validate(rubric)) || !twice.equals(once)) {
                mismatches.add("trial " + trial + ": " + json);
            }
        }

        assertThat(mismatches).as("rubrics that changed across storage or revalidation").isEmpty();
        assertThat(criteria).as("criteria generated").isGreaterThanOrEqualTo(1_000);
    }

    /**
     * Kind and operator names are normalised, and an unknown one is refused with the value
     * and the accepted set -- the same contract as the JSON path, for the code that parses
     * a hand-written proposal.
     */
    @Test
    void kindAndOperatorParsingNormalisesAndNamesUnknownValues() {
        for (RubricCriterion.Kind kind : RubricCriterion.Kind.values()) {
            assertThat(RubricCriterion.parseKind(" " + kind.name().toLowerCase() + " "))
                    .isEqualTo(kind);
        }
        for (RubricCriterion.Operator operator : RubricCriterion.Operator.values()) {
            assertThat(RubricCriterion.parseOperator(" " + operator.name().toLowerCase() + " "))
                    .isEqualTo(operator);
        }
        assertThat(RubricCriterion.parseKind(null)).isNull();
        assertThat(RubricCriterion.parseOperator(null)).isNull();

        assertThatThrownBy(() -> RubricCriterion.parseKind("vibes"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("vibes")
                .hasMessageContaining("METRIC");
        assertThatThrownBy(() -> RubricCriterion.parseOperator("maybe"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("maybe")
                .hasMessageContaining("LTE");
    }

    /** Sorted once so a seeded trial picks the same metric in every JVM. */
    private static final List<String> METRICS =
            ProblemScorer.SUPPORTED_METRICS.stream().sorted().toList();

    private static List<RubricCriterion> randomRubric(Random random, int trial) {
        int size = 1 + random.nextInt(8);
        List<RubricCriterion> rubric = new ArrayList<>(size);
        RubricCriterion.Kind[] kinds = RubricCriterion.Kind.values();
        for (int i = 0; i < size; i++) {
            RubricCriterion.Kind kind = kinds[random.nextInt(kinds.length)];
            String key = "t" + trial + "-c" + i;
            String title = random.nextBoolean() ? null : "Criterion " + i;
            int weight = 1 + random.nextInt(Integer.MAX_VALUE - 1);
            double threshold = kind == RubricCriterion.Kind.REDUNDANCY
                    ? 1 + random.nextInt(5)
                    : switch (random.nextInt(3)) {
                        case 0 -> random.nextInt(1000);
                        case 1 -> -random.nextDouble(100);
                        default -> random.nextDouble(100);
                    };
            String metric = kind == RubricCriterion.Kind.METRIC
                    ? METRICS.get(random.nextInt(METRICS.size())) : null;
            RubricCriterion.Operator operator = kind == RubricCriterion.Kind.METRIC
                    ? RubricCriterion.Operator.values()[random.nextInt(3)] : null;
            String nodeType = kind == RubricCriterion.Kind.COMPONENT
                    || kind == RubricCriterion.Kind.REDUNDANCY
                    ? (random.nextBoolean() ? "service" : "CACHE") : null;
            rubric.add(new RubricCriterion(key, title, "why " + key, weight, kind,
                    metric, operator, threshold, nodeType, random.nextBoolean()));
        }
        return rubric;
    }
}
