package com.archforge.ai.analysis;

import com.archforge.ai.support.Summaries;
import com.archforge.ai.support.Summaries.Node;
import com.archforge.contracts.canvas.NodeType;
import com.archforge.contracts.event.SimulationSummaryEvent;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.stream.IntStream;

import static org.assertj.core.api.SoftAssertions.assertSoftly;

/**
 * The regression gate for the deterministic score (P1 of {@code docs/EVALUATION.md}).
 *
 * <p>The rest of {@link DeterministicEvaluatorTest} asserts identities and orderings so it can
 * survive a retuned weight. This class does the opposite on purpose: it pins the exact number
 * a handful of named summaries produce. A pinned number is not a proof the arithmetic is
 * right -- it is a tripwire for when it changes. A failure here means either a weight moved
 * without anyone revisiting the reference designs, or a refactor altered the score silently;
 * both deserve a human look before the number is updated, which is precisely what a purely
 * relational test cannot ask for.
 *
 * <p>The fixtures reuse {@link Summaries}, the same builder the unit tests use, so a golden
 * case states the situation it describes ({@code offered}, {@code failed}, {@code queued},
 * component figures) rather than an opaque serialised blob that drifts out of sync with the
 * contracts.
 */
class DeterministicEvaluatorGoldenSetTest {

    private final DeterministicEvaluator evaluator = new DeterministicEvaluator();

    @Nested
    @DisplayName("golden set")
    class GoldenSet {

        /**
         * One reference run and the score it must keep producing.
         *
         * <p>{@code tolerance} is carried even though every score is an {@code int} today and
         * exact equality is the strongest gate available: it makes "this case is allowed to
         * move by one" an explicit, reviewable decision rather than something a future author
         * has to loosen the assertion to express. All current entries are exact (0).
         */
        private record Golden(String name, SimulationSummaryEvent summary, int score, int tolerance) {
        }

        /**
         * A cache that failed and never came back.
         *
         * <p>Kept as a named fixture rather than inlined because the purity test below must
         * analyse the same summary three times, and a failure record is the part of the
         * summary most likely to be mutated by accident if analysis ever stopped being pure.
         */
        private SimulationSummaryEvent cacheFailureRun() {
            return Summaries.summary()
                    .node(new Node("cache", NodeType.CACHE.getValue(),
                            5, 8, 10, 12, 0, 0, 100, 0.3, 0.05, 0, 60))
                    .failure(new SimulationSummaryEvent.FailureRecord("cache",
                            NodeType.CACHE.getValue(), "node_down", 10, 30, false, -1,
                            List.of("api"), 900, 0.4))
                    .build();
        }

        /**
         * The reference designs, each chosen to pin a different part of the arithmetic.
         *
         * <p>Between them they cover: a clean baseline (100), the latency and saturation
         * weights together, the error weight, the recovery penalty for a failure that never
         * cleared, and the backlog floor that keeps "requests never served" ahead of the
         * structural notes.
         */
        private List<Golden> goldenSet() {
            return List.of(
                    new Golden("healthy design", Summaries.summary()
                            .nodes(Node.healthy("api", NodeType.SERVICE.getValue(), 20),
                                    Node.healthy("db", NodeType.DATABASE.getValue(), 40))
                            .offered(1000)
                            .build(),
                            100, 0),

                    new Golden("saturated database", Summaries.summary()
                            .node(new Node("db", NodeType.DATABASE.getValue(),
                                    300, 400, 450, 450, 0, 0, 200, 1.4, -1, 0, 60))
                            .build(),
                            65, 0),

                    new Golden("high-error run", Summaries.summary()
                            .node(new Node("db", NodeType.DATABASE.getValue(),
                                    100, 200, 250, 250, 0.002, 0.25, 100, 0.9, -1, 0, 60))
                            .build(),
                            70, 0),

                    new Golden("cache failure that never cleared", cacheFailureRun(), 80, 0),

                    new Golden("backlogged run", Summaries.summary()
                            .nodes(Node.healthy("api", NodeType.SERVICE.getValue(), 20),
                                    Node.healthy("db", NodeType.DATABASE.getValue(), 40))
                            .offered(17_260).queued(1_653)
                            .build(),
                            82, 0));
        }

        @Test
        @DisplayName("every reference design still produces its pinned score")
        void pinnedScoresHold() {
            assertSoftly(softly -> {
                for (Golden golden : goldenSet()) {
                    int actual = evaluator.analyse(golden.summary()).overallScore();
                    softly.assertThat(actual)
                            .as("golden '%s': expected %d +/- %d",
                                    golden.name(), golden.score(), golden.tolerance())
                            .isBetween(golden.score() - golden.tolerance(),
                                    golden.score() + golden.tolerance());
                }
            });
        }

        @Test
        @DisplayName("analysis is pure: three passes over one summary return one score")
        void analysisIsPure() {
            // The whole consistency argument rests on the score being a function of the
            // measured inputs. If two passes over the same immutable summary disagree, nothing
            // downstream -- golden set, stored evaluation, UI -- can be trusted, so this is
            // asserted independently of the pinned values above.
            assertSoftly(softly -> {
                for (Golden golden : goldenSet()) {
                    List<Integer> scores = IntStream.range(0, 3)
                            .map(ignored -> evaluator.analyse(golden.summary()).overallScore())
                            .boxed()
                            .toList();
                    softly.assertThat(scores)
                            .as("'%s' is a function of its summary, so re-running it cannot move",
                                    golden.name())
                            .containsOnly(scores.get(0));
                }
            });
        }
    }
}
