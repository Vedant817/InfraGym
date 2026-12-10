package com.archforge.ai.service;

import com.archforge.ai.analysis.ArchitectureAnalysis;
import com.archforge.contracts.event.ArchitectureEvaluationEvent;
import com.archforge.contracts.event.SimulationSummaryEvent;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The model's contribution to an evaluation.
 *
 * <p>An interface rather than a direct {@code ChatClient} dependency, for one reason: the
 * deterministic half of an evaluation is the half the reader is asked to trust, and it has to
 * be testable, and demonstrable, and demonstrable *without* a model. Keeping the model
 * behind a seam means every degraded-path behaviour -- no key configured, provider down,
 * request timed out, response unparseable -- is a unit test rather than something found in
 * production.
 */
public interface NarrativeModel {

    /**
     * The verdict bands a model may suggest, best to worst.
     *
     * <p>Shared with the service that orders samples: that order decides the spread's
     * {@code min} and {@code max}, so the vocabulary and its ranking have to be one
     * definition rather than two that can drift apart.
     */
    List<String> VERDICT_BANDS =
            List.of("strong", "sound", "needs work", "at risk", "not viable");

    /**
     * Normalises a suggested band, or returns null when it is not one of {@link #VERDICT_BANDS}.
     *
     * <p>An unrecognised band is an abstention, not a vote at the bottom of the scale. A model
     * that answers "excellent" has not said the design is the worst one; counting it as a
     * worst-ranked vote would both poison the majority and put a made-up band in the spread's
     * {@code max}. Dropping it leaves the sample recorded as one that did not vote, which is
     * what happened: the model gave an answer this vocabulary cannot compare.
     */
    static String normaliseVerdict(String suggestedVerdict) {
        if (suggestedVerdict == null || suggestedVerdict.isBlank()) {
            return null;
        }
        String normalised = suggestedVerdict.trim()
                .toLowerCase(java.util.Locale.ROOT)
                .replaceAll("\\s+", " ");
        return VERDICT_BANDS.contains(normalised) ? normalised : null;
    }

    /**
     * What the model said.
     *
     * @param summary the run
     * @param analysis what the arithmetic already established, which the model is shown and
     *                 must not contradict
     * @param references retrieved knowledge-base documents, possibly empty
     */
    Narrative narrate(SimulationSummaryEvent summary,
                      ArchitectureAnalysis analysis,
                      List<ArchitectureEvaluationEvent.KnowledgeReference> references);

    /** The model identifier, recorded on the published event so a verdict is attributable. */
    String modelName();

    /** Whether this implementation can be used at all right now. */
    boolean available();

    /**
     * One rubric criterion's band from one sample.
     *
     * <p>Validated on construction rather than at the call site, so every implementation of
     * this interface is held to the same vocabulary: the key is lower-cased and a band
     * outside {@link NarrativeModel#VERDICT_BANDS} becomes null. A null band is an
     * abstention <em>for this criterion only</em> -- the sample's other criteria still vote.
     * That distinction is the reason an unknown band is not simply dropped: dropping the
     * entry would look identical to the model never having been asked, and the spread could
     * no longer say which criterion went unanswered.
     *
     * @param key    a rubric key; an entry whose key is not in
     *               {@link ArchitectureAnalysis.Criterion} is removed by {@link Narrative}
     * @param band   one of {@link NarrativeModel#VERDICT_BANDS}, or null for an abstention
     * @param reason the model's evidence for the band, trimmed; empty when it gave none
     */
    record CriterionBand(String key, String band, String reason) {

        public CriterionBand {
            key = key == null ? "" : key.trim().toLowerCase(java.util.Locale.ROOT);
            band = normaliseVerdict(band);
            reason = reason == null ? "" : reason.trim();
        }
    }

    /**
     * The model's narrative contribution, already validated.
     *
     * <p>Never null. Every field is defaulted rather than optional, because the alternative
     * is a null check at every consumer.
     *
     * @param suggestedVerdict the band the model itself would assign overall, normalised to
     *                         lower case, or null when it did not commit to one or named a
     *                         band outside {@link NarrativeModel#VERDICT_BANDS}. With the
     *                         rubric it is normally null: the overall band is derived from
     *                         the per-criterion majorities, and this field is only read for
     *                         a sample that carries no criterion bands (a reply in the
     *                         pre-rubric shape). It never reaches the published verdict,
     *                         which stays the arithmetic's
     * @param additionalFindings findings the model raised that the arithmetic did not, and
     *                           which must each carry a measurement as evidence
     * @param criterionBands   one band per rubric criterion the model addressed, in reply
     *                         order, with keys outside the rubric removed and duplicate keys
     *                         collapsed to the first. Unknown bands are kept as abstentions
     */
    record Narrative(
            String summary,
            String verdictRationale,
            String suggestedVerdict,
            List<ArchitectureEvaluationEvent.Finding> additionalFindings,
            String questionForUser,
            List<CriterionBand> criterionBands,
            long latencyMs,
            int promptTokens,
            int completionTokens,
            String model) {

        public Narrative {
            summary = summary == null || summary.isBlank()
                    ? "" : summary.trim();
            verdictRationale = verdictRationale == null ? "" : verdictRationale.trim();
            suggestedVerdict = normaliseVerdict(suggestedVerdict);
            additionalFindings = additionalFindings == null
                    ? List.of() : List.copyOf(additionalFindings);
            questionForUser = questionForUser == null || questionForUser.isBlank()
                    ? null : questionForUser.trim();
            criterionBands = rubricOnly(criterionBands);
            model = model == null || model.isBlank() ? "unknown" : model;
        }

        /**
         * Keeps only what the rubric can compare.
         *
         * <p>An unknown key is dropped because there is no band ordering or rubric position
         * to place it in -- it is not a vote the aggregation could count, and inventing a
         * slot for it would put a criterion into the spread that the arithmetic never
         * defined. A duplicate key keeps its first entry: one sample gets one vote per
         * criterion, or a model repeating a line would outweigh the other samples.
         */
        private static List<CriterionBand> rubricOnly(List<CriterionBand> bands) {
            if (bands == null || bands.isEmpty()) {
                return List.of();
            }
            Map<String, CriterionBand> byKey = new LinkedHashMap<>();
            for (CriterionBand band : bands) {
                if (band != null && ArchitectureAnalysis.Criterion.keys().contains(band.key())) {
                    byKey.putIfAbsent(band.key(), band);
                }
            }
            return List.copyOf(byKey.values());
        }

        /**
         * The pre-rubric shape: a narrative with no per-criterion bands.
         *
         * <p>Kept because the holistic band is still a legitimate answer from a model that
         * does not follow the rubric, and discarding it would turn a usable reply into an
         * abstention for no measured reason.
         */
        public Narrative(String summary,
                         String verdictRationale,
                         String suggestedVerdict,
                         List<ArchitectureEvaluationEvent.Finding> additionalFindings,
                         String questionForUser,
                         long latencyMs,
                         int promptTokens,
                         int completionTokens,
                         String model) {
            this(summary, verdictRationale, suggestedVerdict, additionalFindings, questionForUser,
                    List.of(), latencyMs, promptTokens, completionTokens, model);
        }

        public static Narrative unavailable(String reason) {
            return new Narrative(reason, "", null, List.of(), null, 0, 0, 0, "none");
        }
    }
}