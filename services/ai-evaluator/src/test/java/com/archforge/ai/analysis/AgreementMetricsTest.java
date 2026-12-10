package com.archforge.ai.analysis;

import com.archforge.ai.analysis.AgreementMetrics.Agreement;
import com.archforge.ai.analysis.AgreementMetrics.Band;
import com.archforge.ai.analysis.AgreementMetrics.Labelled;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;
import static org.assertj.core.api.SoftAssertions.assertSoftly;

/**
 * The agreement arithmetic, pinned to tables that can be worked out by hand.
 *
 * <p>Unlike a scoring weight, kappa has one correct answer given a table, so these tests
 * assert exact numbers with a tolerance for floating-point noise rather than identities.
 * The classic 2x2 table is the published example whose kappa is 0.4; the others are
 * constructed so the interesting part of the formula (Pe across several categories, the
 * 0/0 case) is exercised rather than merely reached.
 *
 * <p>No test pretends the judge has been validated against people. These check the
 * instrument; only real labels can check the judge.
 */
class AgreementMetricsTest {

    /**
     * Builds the two label lists together, so a test reads like the contingency table it
     * describes instead of two parallel lists that can drift out of alignment.
     */
    private static final class Pairs {
        private final List<String> judge = new ArrayList<>();
        private final List<String> human = new ArrayList<>();

        Pairs add(String judged, String reference, int count) {
            judge.addAll(Collections.nCopies(count, judged));
            human.addAll(Collections.nCopies(count, reference));
            return this;
        }
    }

    @Nested
    @DisplayName("known values")
    class KnownValues {

        @Test
        @DisplayName("the classic 2x2 table gives kappa 0.4")
        void classicTwoByTwo() {
            // yes/yes 20, yes/no 5, no/yes 10, no/no 15:
            // Po = 35/50 = 0.7, Pe = 0.5 * 0.6 + 0.5 * 0.4 = 0.5, kappa = 0.2/0.5 = 0.4.
            Pairs pairs = new Pairs()
                    .add("yes", "yes", 20)
                    .add("yes", "no", 5)
                    .add("no", "yes", 10)
                    .add("no", "no", 15);

            Agreement agreement = AgreementMetrics.agree(pairs.judge, pairs.human);

            assertSoftly(softly -> {
                softly.assertThat(agreement.items()).isEqualTo(50);
                softly.assertThat(agreement.exactAgreement()).isCloseTo(0.7, within(1e-12));
                softly.assertThat(agreement.observedAgreement()).isCloseTo(0.7, within(1e-12));
                softly.assertThat(agreement.expectedAgreement()).isCloseTo(0.5, within(1e-12));
                softly.assertThat(agreement.kappa()).isCloseTo(0.4, within(1e-12));
                softly.assertThat(agreement.interpretation()).isEqualTo("fair");
            });
        }

        @Test
        @DisplayName("identical labels give kappa 1, whatever the distribution")
        void perfectAgreement() {
            // Po = 1; Pe = (1/4)^2 + (1/4)^2 + (2/4)^2 = 0.375; kappa = 0.625/0.625 = 1.
            List<String> labels = List.of("pass", "fail", "needs work", "needs work");

            Agreement agreement = AgreementMetrics.agree(labels, labels);

            assertSoftly(softly -> {
                softly.assertThat(agreement.observedAgreement()).isEqualTo(1.0);
                softly.assertThat(agreement.expectedAgreement()).isCloseTo(0.375, within(1e-12));
                softly.assertThat(agreement.kappa()).isCloseTo(1.0, within(1e-12));
                softly.assertThat(agreement.interpretation()).isEqualTo("almost perfect");
            });
        }

        @Test
        @DisplayName("independent labels give kappa 0")
        void chanceAgreement() {
            // Judge and human each use a and b half the time, and agree on 2 of 4 items:
            // Po = 0.5, Pe = 0.5 * 0.5 + 0.5 * 0.5 = 0.5, kappa = 0.
            Agreement agreement = AgreementMetrics.agree(
                    List.of("a", "a", "b", "b"),
                    List.of("a", "b", "a", "b"));

            assertSoftly(softly -> {
                softly.assertThat(agreement.observedAgreement()).isEqualTo(0.5);
                softly.assertThat(agreement.expectedAgreement()).isEqualTo(0.5);
                softly.assertThat(agreement.kappa()).isEqualTo(0.0);
                // Zero is the bottom of the "slight" band, not a band of its own.
                softly.assertThat(agreement.interpretation()).isEqualTo("slight");
            });
        }

        @Test
        @DisplayName("three categories: Pe sums over every shared label")
        void threeCategories() {
            // Judge counts 4/3/3, human counts 3/4/3, 7 matches:
            // Po = 0.7, Pe = 0.4*0.3 + 0.3*0.4 + 0.3*0.3 = 0.33,
            // kappa = 0.37/0.67 = 0.552238...
            Agreement agreement = AgreementMetrics.agree(
                    List.of("A", "A", "A", "A", "B", "B", "B", "C", "C", "C"),
                    List.of("A", "A", "A", "B", "B", "B", "C", "C", "C", "B"));

            assertSoftly(softly -> {
                softly.assertThat(agreement.observedAgreement()).isCloseTo(0.7, within(1e-12));
                softly.assertThat(agreement.expectedAgreement()).isCloseTo(0.33, within(1e-12));
                softly.assertThat(agreement.kappa()).isCloseTo(37.0 / 67.0, within(1e-9));
                softly.assertThat(agreement.interpretation()).isEqualTo("moderate");
            });
        }

        @Test
        @DisplayName("worse than chance gives a negative kappa, reported as poor")
        void worseThanChance() {
            // Po = 0, Pe = 0.5, kappa = -1.
            Agreement agreement = AgreementMetrics.agree(
                    List.of("a", "b"),
                    List.of("b", "a"));

            assertSoftly(softly -> {
                softly.assertThat(agreement.kappa()).isCloseTo(-1.0, within(1e-12));
                softly.assertThat(agreement.interpretation()).isEqualTo("poor");
            });
        }
    }

    @Nested
    @DisplayName("undefined instead of NaN")
    class Guards {

        @Test
        @DisplayName("empty input is undefined, not a division by zero")
        void emptyInput() {
            Agreement agreement = AgreementMetrics.agree(List.of(), List.of());

            assertSoftly(softly -> {
                softly.assertThat(agreement.items()).isZero();
                softly.assertThat(agreement.defined()).isFalse();
                softly.assertThat(agreement.kappa()).isNull();
                softly.assertThat(agreement.kappaValue()).isEmpty();
                softly.assertThat(agreement.interpretation())
                        .startsWith("undefined")
                        .contains("no labelled items");
            });
        }

        @Test
        @DisplayName("Pe == 1 leaves kappa undefined and says why")
        void chanceAgreementOfOne() {
            // One shared label for every item: Pe = 1 and the formula is 0/0.
            Agreement agreement = AgreementMetrics.agree(
                    List.of("pass", "pass", "pass"),
                    List.of("pass", "pass", "pass"));

            assertSoftly(softly -> {
                softly.assertThat(agreement.items()).isEqualTo(3);
                softly.assertThat(agreement.observedAgreement()).isEqualTo(1.0);
                softly.assertThat(agreement.expectedAgreement()).isEqualTo(1.0);
                softly.assertThat(agreement.defined()).isFalse();
                softly.assertThat(agreement.kappa()).isNull();
                softly.assertThat(agreement.interpretation())
                        .startsWith("undefined")
                        .contains("chance agreement is 1.0");
            });
        }

        @Test
        @DisplayName("unpaired lists are undefined, and the sizes are named")
        void mismatchedLengths() {
            Agreement agreement = AgreementMetrics.agree(
                    List.of("pass", "fail"),
                    List.of("pass"));

            assertSoftly(softly -> {
                softly.assertThat(agreement.defined()).isFalse();
                softly.assertThat(agreement.kappa()).isNull();
                softly.assertThat(agreement.interpretation())
                        .contains("undefined", "2 judge", "1 human");
            });
        }

        @Test
        @DisplayName("a null list is a caller bug and is refused")
        void nullListIsRefused() {
            assertThatThrownBy(() -> AgreementMetrics.agree(null, List.of("pass")))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Both raters");
        }

        @Test
        @DisplayName("a null label is refused rather than counted as a category")
        void nullLabelIsRefused() {
            List<String> withNull = Arrays.asList("pass", null);

            assertThatThrownBy(() -> AgreementMetrics.agree(withNull, List.of("pass", "fail")))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("null");
        }

        @Test
        @DisplayName("bounds follow Landis & Koch")
        void bands() {
            assertSoftly(softly -> {
                softly.assertThat(Band.of(-0.01)).isEqualTo(Band.POOR);
                softly.assertThat(Band.of(0.0)).isEqualTo(Band.SLIGHT);
                softly.assertThat(Band.of(0.20)).isEqualTo(Band.SLIGHT);
                softly.assertThat(Band.of(0.21)).isEqualTo(Band.FAIR);
                softly.assertThat(Band.of(0.40)).isEqualTo(Band.FAIR);
                softly.assertThat(Band.of(0.41)).isEqualTo(Band.MODERATE);
                softly.assertThat(Band.of(0.60)).isEqualTo(Band.MODERATE);
                softly.assertThat(Band.of(0.61)).isEqualTo(Band.SUBSTANTIAL);
                softly.assertThat(Band.of(0.80)).isEqualTo(Band.SUBSTANTIAL);
                softly.assertThat(Band.of(0.81)).isEqualTo(Band.ALMOST_PERFECT);
                softly.assertThat(Band.of(1.0)).isEqualTo(Band.ALMOST_PERFECT);
            });
        }

        @Test
        @DisplayName("a non-finite kappa has no band")
        void nonFiniteKappaIsRefused() {
            assertThatThrownBy(() -> Band.of(Double.NaN))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Nested
    @DisplayName("labels file")
    class Csv {

        @TempDir
        Path tempDir;

        @Test
        @DisplayName("header, BOM, comments, blank lines and quoted cells are handled")
        void readsTheFileAnOperatorWouldWrite() throws IOException {
            Path file = tempDir.resolve("labels.csv");
            Files.writeString(file, "\uFEFFsubmissionId,judgeLabel,humanLabel\n"
                    + "sub-1,pass,pass\n"
                    + "sub-2,\"needs work\",fail\n"
                    + "\n"
                    + "# labels from the first review round\n"
                    + "sub-3,fail,\"fail, but slow\"\n");

            List<Labelled> labelled = AgreementMetrics.readCsv(file);

            assertThat(labelled).containsExactly(
                    new Labelled("sub-1", "pass", "pass"),
                    new Labelled("sub-2", "needs work", "fail"),
                    new Labelled("sub-3", "fail", "fail, but slow"));
        }

        @Test
        @DisplayName("the header is optional")
        void headerIsOptional() throws IOException {
            Path file = tempDir.resolve("labels.csv");
            Files.writeString(file, "sub-1,pass,pass\n");

            assertThat(AgreementMetrics.readCsv(file))
                    .containsExactly(new Labelled("sub-1", "pass", "pass"));
        }

        @Test
        @DisplayName("a parsed file feeds the metric unchanged")
        void parsedFileFeedsTheMetric() throws IOException {
            Path file = tempDir.resolve("labels.csv");
            Files.writeString(file, """
                    submissionId,judgeLabel,humanLabel
                    sub-1,pass,pass
                    sub-2,pass,fail
                    sub-3,fail,pass
                    sub-4,fail,fail
                    """);

            List<Labelled> labelled = AgreementMetrics.readCsv(file);
            Agreement agreement = AgreementMetrics.agree(
                    labelled.stream().map(Labelled::judgeLabel).toList(),
                    labelled.stream().map(Labelled::humanLabel).toList());

            assertThat(agreement.kappa()).isCloseTo(0.0, within(1e-12));
        }

        @Test
        @DisplayName("a row with the wrong number of columns fails with its line number")
        void malformedRowIsRefused() throws IOException {
            Path file = tempDir.resolve("labels.csv");
            Files.writeString(file, "submissionId,judgeLabel,humanLabel\nsub-1,pass\n");

            assertThatThrownBy(() -> AgreementMetrics.readCsv(file))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("line 2")
                    .hasMessageContaining("2 column");
        }

        @Test
        @DisplayName("an unterminated quote is refused rather than swallowing the rest of the file")
        void unterminatedQuoteIsRefused() throws IOException {
            Path file = tempDir.resolve("labels.csv");
            Files.writeString(file, "sub-1,\"pass,pass\n");

            assertThatThrownBy(() -> AgreementMetrics.readCsv(file))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("unterminated");
        }

        @Test
        @DisplayName("a missing label is refused rather than becoming an empty category")
        void blankLabelIsRefused() throws IOException {
            Path file = tempDir.resolve("labels.csv");
            Files.writeString(file, "sub-1,,pass\n");

            assertThatThrownBy(() -> AgreementMetrics.readCsv(file))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("judgeLabel is missing");
        }

        @Test
        @DisplayName("a header-only file reads as no items")
        void headerOnlyFileIsEmpty() throws IOException {
            Path file = tempDir.resolve("labels.csv");
            Files.writeString(file, "submissionId,judgeLabel,humanLabel\n");

            assertThat(AgreementMetrics.readCsv(file)).isEmpty();
        }
    }
}
