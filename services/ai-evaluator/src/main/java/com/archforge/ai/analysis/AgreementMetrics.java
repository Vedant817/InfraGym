package com.archforge.ai.analysis;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.OptionalDouble;

/**
 * How far a judge agrees with people, corrected for the agreement it would get by chance.
 *
 * <p><b>Why chance correction.</b> Raw agreement flatters a judge whenever one label
 * dominates. If 90% of submissions are labelled "pass" by both sides, a judge that always
 * says "pass" agrees 90% of the time while distinguishing nothing. Cohen's kappa (1960)
 * asks the question raw agreement cannot: how much more often do the two raters agree than
 * two independent raters drawing from the same label distributions would?
 *
 * <pre>
 *   Po    = items where judge and human agree / items
 *   Pe    = sum over labels c of P(judge = c) * P(human = c)
 *   kappa = (Po - Pe) / (1 - Pe)
 * </pre>
 *
 * <p>Kappa is 1 for perfect agreement, 0 for agreement indistinguishable from chance, and
 * negative when the raters agree <em>less</em> than chance predicts. It is undefined when
 * {@code Pe = 1}, which happens only when every item carries one shared label: there is no
 * chance left to correct for and the formula is 0/0. That case, an empty input and unpaired
 * lists return an {@link Agreement} with a null kappa and a written reason rather than
 * {@code NaN}, because a NaN propagated into a report reads as a number that failed, while
 * "undefined" reads as a question the data cannot answer.
 *
 * <p><b>Ordinal labels, nominal coefficient.</b> The labels are ordered (a band scale), but
 * the coefficient implemented here is unweighted: adjacent bands count as a disagreement
 * exactly like distant ones. Weighted kappa would give partial credit for near misses and
 * hide the failure this metric exists to catch -- a judge that is consistently one band
 * off. If near misses ever matter, add a weighted variant beside this one rather than
 * quietly changing what this number means.
 *
 * <p><b>No human labels exist in this repository yet.</b> This utility is written against
 * the file an operator will produce when they do ({@link #readCsv}) and is tested only on
 * hand-computed tables; nothing here claims the judge has been validated against people.
 *
 * <p>Practice #6 in {@code docs/EVALUATION.md}.
 */
public final class AgreementMetrics {

    private AgreementMetrics() {
    }

    /**
     * The agreement between a judge and a human on the same items, in the same order.
     *
     * <p>Items are paired by position, so the two lists must describe the same submissions
     * in the same order. Labels are compared as exact categories; see the class note on why
     * this is the unweighted coefficient even though the labels are ordinal.
     *
     * <p>A length mismatch is reported as an undefined result rather than thrown: it is a
     * property of the data an operator can see and fix, and the result says which two sizes
     * disagreed. A null list or a null label is thrown, because that is a caller's bug, not
     * a property of the labels.
     *
     * @param judge the model's labels, one per item
     * @param human the human labels, in the same item order
     * @return the metrics, with a null kappa when the input cannot define one
     */
    public static Agreement agree(List<String> judge, List<String> human) {
        if (judge == null || human == null) {
            throw new IllegalArgumentException(
                    "Both raters are required: an agreement with nobody to agree with is not a "
                            + "measurement.");
        }
        if (judge.size() != human.size()) {
            return Agreement.undefined(0, 0, 0, 0, String.format(Locale.ROOT,
                    "%d judge label(s) against %d human label(s): items must be paired",
                    judge.size(), human.size()));
        }
        int items = judge.size();
        if (items == 0) {
            return Agreement.undefined(0, 0, 0, 0, "no labelled items");
        }

        Map<String, Integer> judgeCounts = new HashMap<>();
        Map<String, Integer> humanCounts = new HashMap<>();
        int matches = 0;
        for (int i = 0; i < items; i++) {
            String judged = requireLabel(judge.get(i), "judge", i);
            String reference = requireLabel(human.get(i), "human", i);
            judgeCounts.merge(judged, 1, Integer::sum);
            humanCounts.merge(reference, 1, Integer::sum);
            if (judged.equals(reference)) {
                matches++;
            }
        }

        double observed = (double) matches / items;
        double expected = 0;
        for (Map.Entry<String, Integer> entry : judgeCounts.entrySet()) {
            Integer humanCount = humanCounts.get(entry.getKey());
            if (humanCount != null) {
                expected += ((double) entry.getValue() / items) * ((double) humanCount / items);
            }
        }

        // Pe reaches 1 only when both raters put every item in one shared category, and then
        // there is no denominator left: 1 - Pe == 0. Returning NaN would be arithmetically
        // honest but useless downstream, so the result says in words why there is no number.
        if (expected >= 1.0) {
            return Agreement.undefined(items, observed, observed, expected,
                    "chance agreement is 1.0 -- every item carries the same label for both "
                            + "raters, so kappa has no denominator");
        }

        double kappa = (observed - expected) / (1.0 - expected);
        return new Agreement(items, observed, observed, expected, kappa, Band.of(kappa).label());
    }

    /**
     * Reads the labels an agreement run needs from a CSV of
     * {@code submissionId,judgeLabel,humanLabel}.
     *
     * <p>Deliberately forgiving about the shape of the file and strict about its content: a
     * header row is optional, blank lines and {@code #} comments are skipped, cells may be
     * double-quoted (so a label can contain a comma), and a leading UTF-8 BOM is ignored.
     * Every data row must have exactly three non-blank cells, because a silently dropped
     * column would turn into a wrong agreement rather than an error.
     *
     * @param path the CSV file
     * @return one {@link Labelled} per data row, in file order
     * @throws IOException if the file cannot be read
     */
    public static List<Labelled> readCsv(Path path) throws IOException {
        if (path == null) {
            throw new IllegalArgumentException("A labels file is required to read labels from.");
        }
        List<String> lines = Files.readAllLines(path, StandardCharsets.UTF_8);
        List<Labelled> labelled = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            int lineNumber = i + 1;
            String line = lines.get(i);
            if (i == 0 && line.startsWith("\uFEFF")) {
                line = line.substring(1);
            }
            if (line.isBlank() || line.stripLeading().startsWith("#")) {
                continue;
            }
            List<String> cells = cells(line);
            if (isHeader(cells)) {
                continue;
            }
            if (cells.size() != 3) {
                throw new IllegalArgumentException(String.format(Locale.ROOT,
                        "%s line %d: expected submissionId,judgeLabel,humanLabel but found "
                                + "%d column(s)",
                        path, lineNumber, cells.size()));
            }
            labelled.add(new Labelled(cells.get(0), cells.get(1), cells.get(2)));
        }
        return labelled;
    }

    /**
     * Runs the agreement over one CSV file and prints the summary and every disagreement.
     *
     * <p>No web endpoint on purpose: agreement is an operator's check on the judge, run when
     * labels exist, not something the scoring pipeline calls on every submission.
     *
     * <pre>
     *   java -cp ... com.archforge.ai.analysis.AgreementMetrics labels.csv
     * </pre>
     */
    public static void main(String[] args) {
        if (args.length != 1) {
            System.err.println("usage: AgreementMetrics <labels.csv>");
            System.err.println("  rows: submissionId,judgeLabel,humanLabel");
            System.exit(2);
            return;
        }
        try {
            List<Labelled> labelled = readCsv(Path.of(args[0]));
            Agreement agreement = agree(
                    labelled.stream().map(Labelled::judgeLabel).toList(),
                    labelled.stream().map(Labelled::humanLabel).toList());
            System.out.print(report(agreement, labelled));
        } catch (IOException | IllegalArgumentException e) {
            System.err.println("agreement: " + e.getMessage());
            System.exit(1);
        }
    }

    /**
     * The Landis &amp; Koch (1977) reading of a kappa value.
     *
     * <p>These bands are a convention, not a measurement: kappa 0.60 and 0.61 are the same
     * evidence with different names. They are here so a report says "substantial" instead
     * of leaving an operator to remember what 0.7 means.
     *
     * <p>{@link #POOR} is not in the five-band summary usually quoted, but a negative kappa
     * is worse than chance and calling it "slight" would describe the opposite of what it is.
     */
    public enum Band {
        /** Below zero: the raters disagree more than independent raters would. */
        POOR("poor"),
        /** 0.00 to 0.20. */
        SLIGHT("slight"),
        /** Above 0.20 to 0.40. */
        FAIR("fair"),
        /** Above 0.40 to 0.60. */
        MODERATE("moderate"),
        /** Above 0.60 to 0.80. */
        SUBSTANTIAL("substantial"),
        /** Above 0.80 to 1.00. */
        ALMOST_PERFECT("almost perfect");

        private final String label;

        Band(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }

        /** The band a defined kappa falls in. */
        public static Band of(double kappa) {
            if (!Double.isFinite(kappa)) {
                throw new IllegalArgumentException("kappa must be finite, was " + kappa);
            }
            if (kappa < 0) {
                return POOR;
            }
            if (kappa <= 0.20) {
                return SLIGHT;
            }
            if (kappa <= 0.40) {
                return FAIR;
            }
            if (kappa <= 0.60) {
                return MODERATE;
            }
            if (kappa <= 0.80) {
                return SUBSTANTIAL;
            }
            return ALMOST_PERFECT;
        }
    }

    /**
     * One agreement measurement.
     *
     * <p>{@code exactAgreement} and {@code observedAgreement} are the same number for two
     * raters -- the share of items whose labels match -- and both are kept because they play
     * different roles: the first is what a report quotes, the second is the {@code Po} term
     * in the kappa formula, and a reader checking the arithmetic should find the symbol they
     * expect.
     *
     * <p>{@code kappa} is null exactly when the coefficient is undefined; {@link #defined()}
     * says so and {@link #kappaValue()} turns it into an {@link OptionalDouble} for callers
     * that would otherwise write their own null check.
     *
     * @param items             paired items compared
     * @param exactAgreement    matching items / items, 0 when there is nothing to compare
     * @param observedAgreement Po in the formula above
     * @param expectedAgreement Pe in the formula above
     * @param kappa             the coefficient, or null when undefined
     * @param interpretation    a band name, or "undefined -- reason"
     */
    public record Agreement(
            int items,
            double exactAgreement,
            double observedAgreement,
            double expectedAgreement,
            Double kappa,
            String interpretation) {

        public Agreement {
            if (items < 0) {
                throw new IllegalArgumentException("items cannot be negative, was " + items);
            }
            if (kappa != null && !Double.isFinite(kappa)) {
                throw new IllegalArgumentException("kappa must be finite or absent, was " + kappa);
            }
            if (interpretation == null || interpretation.isBlank()) {
                throw new IllegalArgumentException("an agreement result must say how to read it");
            }
        }

        /** Whether kappa exists for this input. */
        public boolean defined() {
            return kappa != null;
        }

        /** Kappa as an optional, for callers that would otherwise null-check it themselves. */
        public OptionalDouble kappaValue() {
            return kappa == null ? OptionalDouble.empty() : OptionalDouble.of(kappa);
        }

        static Agreement undefined(int items, double exactAgreement, double observedAgreement,
                                    double expectedAgreement, String reason) {
            return new Agreement(items, exactAgreement, observedAgreement, expectedAgreement,
                    null, "undefined -- " + reason);
        }
    }

    /**
     * One row of the labels file: the submission, the judge's band and the human's band.
     *
     * <p>Blank cells are refused rather than trimmed to empty labels: an empty label would
     * be its own category, and two missing labels would then count as agreement.
     */
    public record Labelled(String submissionId, String judgeLabel, String humanLabel) {

        public Labelled {
            if (submissionId == null || submissionId.isBlank()) {
                throw new IllegalArgumentException("submissionId is required on every label row");
            }
            if (judgeLabel == null || judgeLabel.isBlank()) {
                throw new IllegalArgumentException(
                        "judgeLabel is missing for submission '" + submissionId + "'");
            }
            if (humanLabel == null || humanLabel.isBlank()) {
                throw new IllegalArgumentException(
                        "humanLabel is missing for submission '" + submissionId + "'");
            }
        }
    }

    private static String requireLabel(String label, String rater, int index) {
        if (label == null) {
            throw new IllegalArgumentException(String.format(Locale.ROOT,
                    "The %s label at item %d is null. A missing label is not a category -- "
                            + "counting it as one would make two missing labels agree.",
                    rater, index));
        }
        return label;
    }

    private static boolean isHeader(List<String> cells) {
        String first = cells.get(0);
        return first.equalsIgnoreCase("submissionId") || first.equalsIgnoreCase("submission_id");
    }

    /**
     * Splits one CSV line, honouring double-quoted cells and doubled quotes inside them.
     *
     * <p>Small on purpose: this reads a label export, not arbitrary CSV. A full RFC 4180
     * parser would be more machinery than the file can exercise, but the two things a label
     * can realistically contain -- a comma and a quote -- are handled.
     */
    private static List<String> cells(String line) {
        List<String> cells = new ArrayList<>();
        StringBuilder cell = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (quoted) {
                if (c != '"') {
                    cell.append(c);
                } else if (i + 1 < line.length() && line.charAt(i + 1) == '"') {
                    cell.append('"');
                    i++;
                } else {
                    quoted = false;
                }
            } else if (c == '"') {
                quoted = true;
            } else if (c == ',') {
                cells.add(cell.toString().trim());
                cell.setLength(0);
            } else {
                cell.append(c);
            }
        }
        if (quoted) {
            throw new IllegalArgumentException("unterminated quoted cell in: " + line);
        }
        cells.add(cell.toString().trim());
        return cells;
    }

    private static String report(Agreement agreement, List<Labelled> labelled) {
        StringBuilder out = new StringBuilder();
        out.append(String.format(Locale.ROOT, "items: %d%n", agreement.items()));
        out.append(String.format(Locale.ROOT, "exact agreement: %.4f (%.1f%%)%n",
                agreement.exactAgreement(), agreement.exactAgreement() * 100));
        out.append(String.format(Locale.ROOT, "observed agreement (Po): %.4f%n",
                agreement.observedAgreement()));
        out.append(String.format(Locale.ROOT, "expected agreement (Pe): %.4f%n",
                agreement.expectedAgreement()));
        out.append(agreement.defined()
                ? String.format(Locale.ROOT, "Cohen's kappa: %.4f%n", agreement.kappa())
                : "Cohen's kappa: undefined\n");
        out.append("interpretation: ").append(agreement.interpretation()).append('\n');

        List<Labelled> disagreements = labelled.stream()
                .filter(item -> !item.judgeLabel().equals(item.humanLabel()))
                .toList();
        if (!disagreements.isEmpty()) {
            out.append(String.format(Locale.ROOT, "disagreements: %d%n", disagreements.size()));
            for (Labelled item : disagreements) {
                out.append(String.format(Locale.ROOT, "  %s: judge=%s human=%s%n",
                        item.submissionId(), item.judgeLabel(), item.humanLabel()));
            }
        }
        return out.toString();
    }
}
