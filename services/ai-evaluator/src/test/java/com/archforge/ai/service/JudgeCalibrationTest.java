package com.archforge.ai.service;

import com.archforge.ai.analysis.AgreementMetrics;
import com.archforge.ai.analysis.AgreementMetrics.Agreement;
import com.archforge.ai.analysis.ArchitectureAnalysis;
import com.archforge.ai.config.EvaluatorProperties;
import com.archforge.ai.event.EvaluationLifecyclePublisher;
import com.archforge.ai.support.Summaries;
import com.archforge.contracts.event.ArchitectureEvaluationEvent;
import com.archforge.contracts.event.SimulationSummaryEvent;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Calibrates the judge aggregation and the agreement arithmetic against answers that are
 * known in advance.
 *
 * <h2>Why a stub</h2>
 * No model API key is configured in this environment, so a live judge cannot be measured --
 * and a live judge would be the wrong instrument anyway: the question here is whether the
 * aggregation flags disagreement, keeps the majority and reports the right statistics,
 * which is a property of the code, not of any model. The stub is therefore a judge with a
 * stated error rate: 80% of samples repeat the design's true band, 20% flip to a
 * neighbouring band, and 5% fail outright, all from a fixed seed so the sweep is
 * reproducible draw for draw.
 *
 * <h2>What is asserted</h2>
 * For every batch of the {@link #DESIGNS} x {@link #REPEATS} sweep at k = 1, 3 and 5:
 * <ul>
 *   <li>a spread is published exactly when a sample disagreed or a sample failed -- the
 *       service's "unstable" condition is exactly the spread's presence, which is the only
 *       form in which it is published;</li>
 *   <li>the kept band is the majority, and a tie is the worse band;</li>
 *   <li>the spread's counts (attempted, failed, voted) and its distinct/min/max bands are
 *       what the recorded draws imply;</li>
 *   <li>a batch where every sample failed is degraded and publishes no spread: there is no
 *       verdict to call unstable.</li>
 * </ul>
 * The empirical repeat agreement is printed, not asserted against 90%: it is a property of
 * the stub's noise, and recording it is what shows what k buys. The matrix's 90% target can
 * only be read once a real judge's per-sample flip rate is measured against the same sweep.
 *
 * <h2>The agreement cross-check</h2>
 * {@link AgreementMetrics} is checked against contingency tables whose kappa is computed
 * independently here (from the table's marginals, a different code path from the utility's
 * per-label loop), requiring agreement to 1e-9. The quadratic-weighted variant -- which the
 * production utility does not implement yet -- is computed for the five ordinal bands with
 * weights {@code (i-j)^2/(K-1)^2}, so the matrix's "add weighted kappa" item has a measured
 * number to compare against when it is implemented.
 */
class JudgeCalibrationTest {

    /** The judge's vocabulary, best to worst -- the same list the service ranks. */
    private static final List<String> BANDS = NarrativeModel.VERDICT_BANDS;

    /** The band the synthetic design really deserves: middle, so both neighbours exist. */
    private static final int TRUE_BAND = BANDS.indexOf("sound");

    /**
     * How often the stub repeats the true band.
     *
     * <p>Deliberately noisy. A perfect judge would never disagree and the flagging rule
     * would never be exercised; 80/20 makes a split batch common enough that every branch is
     * measured thousands of times. It is not a claim about the real model's error rate.
     */
    private static final double TRUE_BAND_PROBABILITY = 0.80;

    /** How often a sample fails outright, so the partial-batch path is measured too. */
    private static final double FAILURE_PROBABILITY = 0.05;

    /** Fixed seed: a benchmark that moves between runs decides nothing. */
    private static final long SEED = 20261211L;

    /** Designs per k. Each design is five independent repeats of the whole k-sample batch. */
    private static final int DESIGNS = 200;

    /** Repeats per design, as the research matrix's benchmark plan specifies. */
    private static final int REPEATS = 5;

    /** The sample counts compared: one draw, the product default, and a wider batch. */
    private static final int[] SAMPLE_COUNTS = {1, 3, 5};

    /** One fixed run summary; the aggregation under test never reads it. */
    private static final SimulationSummaryEvent DESIGN = Summaries.summary()
            .nodes(Summaries.Node.withP99("db", 900))
            .architecture(Summaries.graph("load_balancer:lb", "service:api", "database:db"))
            .offered(10_000).queued(1_500)
            .build();

    @Test
    @DisplayName("every disagreement is flagged, the majority is kept, and agreement rises with k")
    void aggregationIsCalibratedAgainstAKnownJudge() {
        ExecutorService executor = Executors.newCachedThreadPool();
        Map<Integer, Double> repeatAgreementByK = new LinkedHashMap<>();
        try {
            System.out.printf(Locale.ROOT,
                    "%n judge aggregation -- stub: %.0f%% true band, %.0f%% neighbour, "
                            + "%.0f%% failure; %d designs x %d repeats%n",
                    TRUE_BAND_PROBABILITY * 100, (1 - TRUE_BAND_PROBABILITY) * 100,
                    FAILURE_PROBABILITY * 100, DESIGNS, REPEATS);
            System.out.printf(Locale.ROOT,
                    " %3s %8s %14s %10s %10s %6s%n",
                    "k", "batches", "repeat agree", "unstable", "kept=true", "ties");

            for (int k : SAMPLE_COUNTS) {
                StubJudge judge = new StubJudge(SEED + k);
                EvaluatorProperties properties = new EvaluatorProperties();
                properties.setSelfConsistencySamples(k);
                ArchitectureEvaluationService service = service(judge, properties, executor);

                int batches = 0;
                int unstable = 0;
                int agreeingDesigns = 0;
                int keptTrue = 0;
                int ties = 0;
                int disagreements = 0;
                int failedBatches = 0;

                for (int design = 0; design < DESIGNS; design++) {
                    List<String> keptBands = new ArrayList<>(REPEATS);
                    for (int repeat = 0; repeat < REPEATS; repeat++) {
                        judge.beginTrial();
                        ArchitectureEvaluationEvent published = service.evaluate(DESIGN);
                        Trial trial = verify(k, design, repeat, judge.draws(), published);

                        batches++;
                        if (trial.spread()) {
                            unstable++;
                        }
                        if (trial.tie()) {
                            ties++;
                        }
                        if (trial.disagreement()) {
                            disagreements++;
                        }
                        if (trial.anyFailure()) {
                            failedBatches++;
                        }
                        if (BANDS.get(TRUE_BAND).equals(trial.keptBand())) {
                            keptTrue++;
                        }
                        keptBands.add(trial.keptBand());
                    }
                    // A design "repeats" only when all five batches kept the same, non-null band.
                    if (keptBands.get(0) != null
                            && keptBands.stream().allMatch(keptBands.get(0)::equals)) {
                        agreeingDesigns++;
                    }
                }

                double repeatAgreement = (double) agreeingDesigns / DESIGNS;
                repeatAgreementByK.put(k, repeatAgreement);
                System.out.printf(Locale.ROOT,
                        " %3d %8d %14.3f %10.3f %10.3f %6d%n",
                        k, batches, repeatAgreement, (double) unstable / batches,
                        (double) keptTrue / batches, ties);

                // The sweep must exercise the branches it claims to measure, or the
                // assertions above are vacuous. k=1 has one draw per batch, so it can
                // never disagree with itself; a failure there leaves no votes at all.
                if (k > 1) {
                    assertThat(disagreements)
                            .as("k=%d: some batches must disagree for the majority rule to be tested", k)
                            .isPositive();
                    assertThat(ties)
                            .as("k=%d: a tie must actually occur, not just be implemented", k)
                            .isPositive();
                }
                assertThat(failedBatches)
                        .as("k=%d: some batches must contain a failed sample", k)
                        .isPositive();
            }
        } finally {
            executor.shutdownNow();
        }

        assertThat(repeatAgreementByK.get(5))
                .as("more samples must stabilise repeat agreement: %s", repeatAgreementByK)
                .isGreaterThan(repeatAgreementByK.get(1));
    }

    @Test
    @DisplayName("kappa matches independently computed tables; the 5-band quadratic-weighted value is printed")
    void agreementMatchesIndependentlyComputedKappa() {
        // The classic 2x2: yes/yes 20, yes/no 5, no/yes 10, no/no 15.
        // Po = 35/50 = 0.7; Pe = 0.5*0.6 + 0.5*0.4 = 0.5; kappa = 0.2/0.5 = 0.4.
        // The skewed 2x2: Po = 25/30; Pe = (10/30)(15/30) + (20/30)(15/30) = 0.5;
        // kappa = (5/6 - 1/2) / (1/2) = 2/3.
        // The 5-band table is symmetric with diagonals 8,10,10,10,8 and 2s beside them:
        // Po = 46/62 = 23/31, Pe = 788/3844 = 197/961, kappa = 129/191.
        List<Table> tables = List.of(
                new Table("2x2 classic", List.of("yes", "no"),
                        new int[][]{{20, 5}, {10, 15}}),
                new Table("2x2 skewed", List.of("yes", "no"),
                        new int[][]{{10, 0}, {5, 15}}),
                new Table("5-band ordinal", BANDS, new int[][]{
                        {8, 2, 0, 0, 0},
                        {2, 10, 2, 0, 0},
                        {0, 2, 10, 2, 0},
                        {0, 0, 2, 10, 2},
                        {0, 0, 0, 2, 8}}));

        System.out.printf(Locale.ROOT,
                "%n agreement tables -- observed = AgreementMetrics, expected = independent "
                        + "computation%n");
        System.out.printf(Locale.ROOT, " %-16s %5s %11s %11s %9s%n",
                "table", "n", "observed", "expected", "delta");

        for (Table table : tables) {
            double expected = kappa(table.counts());
            Agreement observed = AgreementMetrics.agree(table.judgeLabels(), table.humanLabels());

            assertThat(observed.kappa())
                    .as("%s: the utility must reproduce the table's kappa", table.name())
                    .isNotNull()
                    .isCloseTo(expected, within(1e-9));
            System.out.printf(Locale.ROOT, " %-16s %5d %11.6f %11.6f %9.1e%n",
                    table.name(), table.n(), observed.kappa(), expected,
                    Math.abs(observed.kappa() - expected));
        }

        Table fiveBand = tables.get(2);
        double unweighted = kappa(fiveBand.counts());
        double weighted = quadraticWeightedKappa(fiveBand.counts());
        // Independent path: same weights, but accumulated pair by pair over the labels
        // instead of from the contingency table's marginals.
        assertThat(weighted)
                .as("quadratic-weighted kappa from the table and from the label pairs")
                .isCloseTo(quadraticWeightedKappa(fiveBand.judgeLabels(), fiveBand.humanLabels()),
                        within(1e-9));
        // Hand-computed: only adjacent off-diagonals are populated (16 items at distance 1,
        // weight 1/16 -> observed weighted disagreement 1/62), and the expected squared
        // distance for the marginals is 2*Var = 13392/3844, so the weighted expectation is
        // 13392/(3844*16) = 837/3844 and kappa_w = 1 - (1/62)/(837/3844) = 25/27.
        assertThat(weighted)
                .as("hand-computed quadratic-weighted kappa for the 5-band table")
                .isCloseTo(25.0 / 27.0, within(1e-9));
        assertThat(weighted)
                .as("partial credit for a neighbouring band must raise kappa over the nominal one")
                .isGreaterThan(unweighted);

        // On two categories quadratic weighting is the unweighted coefficient: every
        // disagreement has weight 1.
        assertThat(quadraticWeightedKappa(tables.get(0).counts()))
                .as("two categories: weighting cannot change the coefficient")
                .isCloseTo(kappa(tables.get(0).counts()), within(1e-12));

        System.out.printf(Locale.ROOT,
                " 5-band quadratic-weighted kappa: %.6f (25/27; unweighted %.6f)%n",
                weighted, unweighted);
    }

    private ArchitectureEvaluationService service(NarrativeModel model,
                                                  EvaluatorProperties properties,
                                                  ExecutorService executor) {
        KnowledgeRetriever retriever = mock(KnowledgeRetriever.class);
        when(retriever.retrieve(any(), any(Integer.class)))
                .thenReturn(new KnowledgeRetriever.Retrieval(List.of(), null));
        return new ArchitectureEvaluationService(new DeterministicAnalysisRunner(properties), model,
                retriever, mock(EvaluationLifecyclePublisher.class),
                mock(EvaluationResultPublisher.class), properties, new ObjectMapper(),
                new SimpleMeterRegistry(), executor);
    }

    /** What one batch's recorded draws should have produced, checked against the event. */
    private record Trial(boolean spread, boolean tie, boolean disagreement,
                         boolean anyFailure, String keptBand) {
    }

    /**
     * Checks one published batch against the draws the stub made for it.
     *
     * <p>The expected values are derived from the draws alone -- no service code is
     * consulted -- so a change in the aggregation has to show up as a mismatch here, not as
     * a test that re-implements the bug it is checking.
     */
    private static Trial verify(int k, int design, int repeat, List<String> draws,
                                ArchitectureEvaluationEvent published) {
        String context = String.format(Locale.ROOT,
                "k=%d design=%d repeat=%d draws=%s", k, design, repeat, draws);
        Map<String, Long> votes = new LinkedHashMap<>();
        int failed = 0;
        for (String draw : draws) {
            if (draw == null) {
                failed++;
            } else {
                votes.merge(draw, 1L, Long::sum);
            }
        }
        String expected = majority(votes);
        boolean disagreement = votes.size() > 1;
        boolean anyFailure = failed > 0;
        ArchitectureEvaluationEvent.NarrativeSpread spread = published.narrativeSpread();

        if (votes.isEmpty()) {
            // Every sample failed: the service publishes an unavailable narrative, not a
            // spread. A spread would imply a verdict existed and was unstable.
            assertThat(spread).as(context + ": no vote to aggregate").isNull();
            assertThat(published.degraded()).as(context + ": all samples failed").isTrue();
            return new Trial(false, false, false, anyFailure, null);
        }

        assertThat(published.degraded())
                .as(context + ": at least one sample answered")
                .isFalse();
        if (disagreement || anyFailure) {
            assertThat(spread)
                    .as(context + ": every disagreement or failed sample must be flagged")
                    .isNotNull();
        } else {
            assertThat(spread)
                    .as(context + ": a unanimous full batch must not be flagged")
                    .isNull();
        }

        if (spread != null) {
            List<String> distinct = ordered(votes.keySet());
            assertThat(spread.keptVerdict())
                    .as(context + ": the majority is kept, a tie goes to the worse band")
                    .isEqualTo(expected);
            assertThat(spread.sampleCount())
                    .isEqualTo(votes.values().stream().mapToInt(Long::intValue).sum());
            assertThat(spread.attemptedSamples()).isEqualTo(k);
            assertThat(spread.failedSamples()).isEqualTo(failed);
            assertThat(spread.distinctVerdicts()).isEqualTo(distinct);
            assertThat(spread.minVerdict()).isEqualTo(distinct.get(0));
            assertThat(spread.maxVerdict()).isEqualTo(distinct.get(distinct.size() - 1));
            assertThat(spread.criteria())
                    .hasSize(ArchitectureAnalysis.Criterion.values().length);
            for (ArchitectureEvaluationEvent.CriterionSpread criterion : spread.criteria()) {
                assertThat(criterion.keptBand())
                        .as(context + ": %s keeps its majority", criterion.criterion())
                        .isEqualTo(expected);
                assertThat(criterion.sampleCount()).isEqualTo(spread.sampleCount());
                assertThat(criterion.failedSamples()).isEqualTo(failed);
                assertThat(criterion.distinctBands()).isEqualTo(distinct);
            }
        }
        return new Trial(spread != null, isTie(votes), disagreement, anyFailure, expected);
    }

    /** The most-voted band; a tie goes to the worse one, exactly as the service documents. */
    private static String majority(Map<String, Long> votes) {
        String majority = null;
        for (Map.Entry<String, Long> vote : votes.entrySet()) {
            if (majority == null
                    || vote.getValue() > votes.get(majority)
                    || (vote.getValue().equals(votes.get(majority))
                            && rank(vote.getKey()) > rank(majority))) {
                majority = vote.getKey();
            }
        }
        return majority;
    }

    /** Whether two or more bands share the highest vote count. */
    private static boolean isTie(Map<String, Long> votes) {
        if (votes.isEmpty()) {
            return false;
        }
        long most = Collections.max(votes.values());
        return votes.values().stream().filter(count -> count == most).count() > 1;
    }

    private static List<String> ordered(Collection<String> bands) {
        return bands.stream()
                .sorted(Comparator.comparingInt(JudgeCalibrationTest::rank))
                .toList();
    }

    /** Position in the band vocabulary, best first; anything unknown sorts last. */
    private static int rank(String band) {
        int index = BANDS.indexOf(band);
        return index < 0 ? BANDS.size() : index;
    }

    /**
     * A judge with a known error rate, seeded so the sweep is reproducible.
     *
     * <p>The samples run on the service's executor, so the draw is synchronized. Which
     * thread draws first does not matter: a majority and a tie rule are functions of the
     * multiset of draws, and the lock makes that multiset the same k RNG values whatever
     * the interleaving.
     */
    private static final class StubJudge implements NarrativeModel {

        private final Random random;
        private final List<String> draws = new ArrayList<>();

        StubJudge(long seed) {
            this.random = new Random(seed);
        }

        synchronized void beginTrial() {
            draws.clear();
        }

        synchronized List<String> draws() {
            // A failed draw is recorded as null, which List.copyOf refuses.
            return Collections.unmodifiableList(new ArrayList<>(draws));
        }

        @Override
        public Narrative narrate(SimulationSummaryEvent summary, ArchitectureAnalysis analysis,
                                 List<ArchitectureEvaluationEvent.KnowledgeReference> references) {
            String band = draw();
            // Every criterion, not just one: a sample that skips criteria is recorded as
            // having failed them, which would make every batch unstable for a reason that
            // has nothing to do with the band disagreement this test calibrates.
            List<CriterionBand> bands = new ArrayList<>();
            for (ArchitectureAnalysis.Criterion criterion : ArchitectureAnalysis.Criterion.values()) {
                bands.add(new CriterionBand(criterion.key(), band, "stub"));
            }
            return new Narrative("stub " + band, "", null, List.of(), null, bands,
                    1, 5, 5, "stub-judge");
        }

        /** One sample: a band, or a recorded failure. Never returns on a failure. */
        private synchronized String draw() {
            if (random.nextDouble() < FAILURE_PROBABILITY) {
                draws.add(null);
                throw new IllegalStateException("stub judge failed on this sample");
            }
            String band;
            if (random.nextDouble() < TRUE_BAND_PROBABILITY) {
                band = BANDS.get(TRUE_BAND);
            } else {
                band = BANDS.get(TRUE_BAND + (random.nextBoolean() ? 1 : -1));
            }
            draws.add(band);
            return band;
        }

        @Override
        public String modelName() {
            return "stub-judge";
        }

        @Override
        public boolean available() {
            return true;
        }
    }

    /** A synthetic contingency table: counts indexed [judge category][human category]. */
    private record Table(String name, List<String> categories, int[][] counts) {

        Table {
            for (int[] row : counts) {
                if (row.length != categories.size()) {
                    throw new IllegalArgumentException(name + ": every row needs one cell per category");
                }
            }
        }

        int n() {
            int n = 0;
            for (int[] row : counts) {
                for (int count : row) {
                    n += count;
                }
            }
            return n;
        }

        List<String> judgeLabels() {
            return labels(true);
        }

        List<String> humanLabels() {
            return labels(false);
        }

        private List<String> labels(boolean judge) {
            List<String> labels = new ArrayList<>(n());
            for (int i = 0; i < counts.length; i++) {
                for (int j = 0; j < counts[i].length; j++) {
                    labels.addAll(Collections.nCopies(counts[i][j],
                            categories.get(judge ? i : j)));
                }
            }
            return labels;
        }
    }

    /**
     * Unweighted Cohen's kappa straight from the contingency table's marginals.
     *
     * <p>{@code Po = trace/n}, {@code Pe = sum_c row_c * column_c / n^2}. Written from the
     * definition rather than by calling {@link AgreementMetrics}, so agreement between the
     * two is evidence and not a tautology.
     */
    private static double kappa(int[][] counts) {
        int n = 0;
        int diagonal = 0;
        for (int i = 0; i < counts.length; i++) {
            for (int j = 0; j < counts[i].length; j++) {
                n += counts[i][j];
                if (i == j) {
                    diagonal += counts[i][j];
                }
            }
        }
        double observed = (double) diagonal / n;
        double expected = 0;
        for (int i = 0; i < counts.length; i++) {
            expected += ((double) row(counts, i) / n) * ((double) column(counts, i) / n);
        }
        return (observed - expected) / (1 - expected);
    }

    /**
     * Quadratic-weighted kappa from the contingency table.
     *
     * <p>{@code w(i,j) = (i-j)^2/(K-1)^2}, so the worst possible miss is weight 1 and an
     * adjacent band is {@code 1/(K-1)^2}. {@code kappa_w = 1 - sum(w*O) / (sum(w*row*col)/n)}.
     */
    private static double quadraticWeightedKappa(int[][] counts) {
        int k = counts.length;
        int n = 0;
        double observed = 0;
        double expected = 0;
        for (int i = 0; i < k; i++) {
            for (int j = 0; j < k; j++) {
                n += counts[i][j];
                double weight = weight(i, j, k);
                observed += weight * counts[i][j];
                expected += weight * row(counts, i) * column(counts, j);
            }
        }
        return 1 - observed / (expected / n);
    }

    /** The same weighted kappa accumulated pair by pair rather than from the table. */
    private static double quadraticWeightedKappa(List<String> judge, List<String> human) {
        int k = BANDS.size();
        int n = judge.size();
        double observed = 0;
        Map<String, Integer> judgeCounts = new LinkedHashMap<>();
        Map<String, Integer> humanCounts = new LinkedHashMap<>();
        for (int item = 0; item < n; item++) {
            int judged = BANDS.indexOf(judge.get(item));
            int reference = BANDS.indexOf(human.get(item));
            observed += weight(judged, reference, k);
            judgeCounts.merge(judge.get(item), 1, Integer::sum);
            humanCounts.merge(human.get(item), 1, Integer::sum);
        }
        observed /= n;
        double expected = 0;
        for (Map.Entry<String, Integer> judged : judgeCounts.entrySet()) {
            for (Map.Entry<String, Integer> reference : humanCounts.entrySet()) {
                expected += ((double) judged.getValue() / n)
                        * ((double) reference.getValue() / n)
                        * weight(BANDS.indexOf(judged.getKey()),
                                BANDS.indexOf(reference.getKey()), k);
            }
        }
        return 1 - observed / expected;
    }

    private static double weight(int left, int right, int categories) {
        double distance = left - right;
        return distance * distance / ((categories - 1.0) * (categories - 1.0));
    }

    private static int row(int[][] counts, int i) {
        int sum = 0;
        for (int count : counts[i]) {
            sum += count;
        }
        return sum;
    }

    private static int column(int[][] counts, int j) {
        int sum = 0;
        for (int[] row : counts) {
            sum += row[j];
        }
        return sum;
    }
}
