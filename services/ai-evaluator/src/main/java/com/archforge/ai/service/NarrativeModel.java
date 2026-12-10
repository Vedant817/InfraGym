package com.archforge.ai.service;

import com.archforge.ai.analysis.ArchitectureAnalysis;
import com.archforge.contracts.event.ArchitectureEvaluationEvent;
import com.archforge.contracts.event.SimulationSummaryEvent;

import java.util.List;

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
     * The model's narrative contribution, already validated.
     *
     * <p>Never null. Every field is defaulted rather than optional, because the alternative
     * is a null check at every consumer.
     *
     * @param suggestedVerdict the band the model itself would assign, normalised to lower
     *                         case, or null when it did not commit to one or named a band
     *                         outside {@link NarrativeModel#VERDICT_BANDS}. It is the value
     *                         self-consistency compares across samples; it never reaches the
     *                         published verdict, which stays the arithmetic's
     * @param additionalFindings findings the model raised that the arithmetic did not, and
     *                           which must each carry a measurement as evidence
     */
    record Narrative(
            String summary,
            String verdictRationale,
            String suggestedVerdict,
            List<ArchitectureEvaluationEvent.Finding> additionalFindings,
            String questionForUser,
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
            model = model == null || model.isBlank() ? "unknown" : model;
        }

        public static Narrative unavailable(String reason) {
            return new Narrative(reason, "", null, List.of(), null, 0, 0, 0, "none");
        }
    }
}