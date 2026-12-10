package com.archforge.contracts.event;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * A structured architectural evaluation. Produced by the AI evaluator on
 * {@code evaluation.results}, consumed by the design service for persistence and
 * the gateway for push delivery.
 *
 * <p>Every field here is typed. The previous implementation asked the model for
 * {@code SCORE: 82\nSTRENGTHS: a, b, c} and regex-parsed the reply, which silently
 * produced score 50 and empty lists whenever the model phrased anything
 * differently. The model is now constrained to emit JSON that maps onto these
 * types, so a malformed response fails loudly at the boundary instead of
 * degrading into plausible-looking fiction.
 *
 * <p>{@code degraded} is the escape hatch for when the LLM is unavailable. A
 * deterministic, metrics-only critique is still published — flagged as degraded
 * — because a user with a slow P99 deserves an answer now, not an error page.
 *
 * <p>{@code promptVersion} and {@code modelParameters} are provenance, not scoring
 * input: they say which prompt and which sampling settings produced this verdict, so a
 * score that changes between two runs of the same design can be attributed to a prompt or
 * parameter change instead of to luck. Both are nullable because messages published
 * before they existed carry neither, and a consumer must still accept those.
 *
 * <p>{@code narrativeSpread} is the model's own disagreement with itself, recorded rather
 * than averaged away. Null only when every sample that was attempted voted and they all
 * voted the same band (or no model ran); present whenever the bands differed or a sample did
 * not vote, so its presence alone is what the run page reads as "unstable". Its
 * {@code criteria} list is the same record per rubric criterion, so a disagreement names the
 * dimension it is on instead of collapsing into one band.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record ArchitectureEvaluationEvent(
        String eventId,
        String correlationId,
        String evaluationId,
        String simulationId,
        String submissionId,
        int overallScore,
        String verdict,
        String summary,
        List<Bottleneck> bottlenecks,
        List<Finding> findings,
        List<String> strengths,
        List<String> weaknesses,
        List<String> recommendations,
        List<KnowledgeReference> references,
        String model,
        long latencyMs,
        int promptTokens,
        int completionTokens,
        boolean degraded,
        String degradedReason,
        Instant evaluatedAt,
        String promptVersion,
        Map<String, Object> modelParameters,
        NarrativeSpread narrativeSpread) {

    @JsonIgnoreProperties(ignoreUnknown = true)
    public enum Severity {
        CRITICAL, HIGH, MEDIUM, LOW, INFO
    }

    /** The component limiting the architecture, with the measurement that proves it. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Bottleneck(
            String nodeId,
            String nodeType,
            String metric,
            double observedValue,
            double thresholdValue,
            String unit,
            String explanation) {
    }

    /** A single piece of feedback, always tied to evidence. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Finding(
            String id,
            Severity severity,
            String category,
            String title,
            String detail,
            String evidence,
            String recommendation,
            List<String> relatedNodeIds) {

        public Finding {
            if (severity == null) {
                severity = Severity.MEDIUM;
            }
            if (relatedNodeIds == null) {
                relatedNodeIds = List.of();
            }
        }
    }

    /** A retrieved knowledge-base document, recorded so the verdict is auditable. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record KnowledgeReference(
            String id,
            String kind,
            String title,
            double similarity,
            String snippet) {
    }

    /**
     * How far the model's own verdict moved between repeated samples.
     *
     * <p>The deterministic score cannot vary -- it is arithmetic over the same measurements --
     * but the narrative is a model output, and the same design can draw "needs work" once and
     * "at risk" the next time. Recording the spread turns that from an invisible inconsistency
     * into a fact beside the verdict: the majority is kept, and the disagreement is published
     * instead of being rounded into one authoritative number.
     *
     * <p>Present when the samples disagreed <em>or</em> when any attempted sample did not
     * vote. Unanimity among the survivors is not stability if the batch was partial: two
     * agreeing answers out of three attempts is a different fact from three agreeing ones,
     * and reporting the first as "no spread" would hide the missing third behind the
     * agreement of the other two.
     *
     * @param sampleCount      how many samples voted on at least one criterion; a sample that
     *                         returned none did not vote and is not counted here
     * @param keptVerdict      the overall band kept: the worst of the per-criterion majorities,
     *                         or the majority holistic band for a batch with no rubric votes
     * @param distinctVerdicts every band any sample gave to any criterion, once, ordered best
     *                         to worst -- so a minority band stays visible even when the
     *                         majority is unanimous
     * @param minVerdict       the best band any sample gave
     * @param maxVerdict       the worst band any sample gave
     * @param attemptedSamples how many samples were launched, whether or not they answered
     * @param failedSamples    how many did not vote: {@code attemptedSamples - sampleCount},
     *                         covering a call that errored, timed out or was cancelled, and
     *                         one that answered without a usable band
     * @param criteria         one entry per rubric criterion, in rubric order, with its
     *                         majority band and the disagreement around it; empty for a
     *                         spread published before the rubric existed, or for a batch
     *                         in the older holistic shape
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record NarrativeSpread(
            int sampleCount,
            String keptVerdict,
            List<String> distinctVerdicts,
            String minVerdict,
            String maxVerdict,
            int attemptedSamples,
            int failedSamples,
            List<CriterionSpread> criteria) {

        public NarrativeSpread {
            distinctVerdicts = distinctVerdicts == null ? List.of() : List.copyOf(distinctVerdicts);
            criteria = criteria == null ? List.of() : List.copyOf(criteria);
            // Messages published before the counts existed carry neither. Every sample that
            // voted was attempted, so the old five-field shape reads as a complete batch.
            if (attemptedSamples < sampleCount) {
                attemptedSamples = sampleCount;
            }
            if (failedSamples < 0) {
                failedSamples = 0;
            }
        }

        /** The seven-field shape from before per-criterion bands. */
        public NarrativeSpread(int sampleCount,
                               String keptVerdict,
                               List<String> distinctVerdicts,
                               String minVerdict,
                               String maxVerdict,
                               int attemptedSamples,
                               int failedSamples) {
            this(sampleCount, keptVerdict, distinctVerdicts, minVerdict, maxVerdict,
                    attemptedSamples, failedSamples, List.of());
        }

        /** The five-field shape from before the attempted/failed counts: a complete batch. */
        public NarrativeSpread(int sampleCount,
                               String keptVerdict,
                               List<String> distinctVerdicts,
                               String minVerdict,
                               String maxVerdict) {
            this(sampleCount, keptVerdict, distinctVerdicts, minVerdict, maxVerdict,
                    sampleCount, 0, List.of());
        }
    }

    /**
     * One rubric criterion across all samples.
     *
     * <p>The holistic spread says the judge disagreed; this says where. A criterion whose
     * samples split is the useful part of an unstable evaluation -- it names the dimension
     * the model cannot judge consistently, which is what a prompt or threshold change would
     * have to address, and it is the reason the overall band was derived from majorities
     * rather than from one draw.
     *
     * @param criterion     the rubric key, from the deterministic evaluator's own vocabulary
     * @param keptBand      the majority band for this criterion, ties to the worse one; null
     *                      when no sample gave a usable band
     * @param distinctBands every band seen for this criterion, once, ordered best to worst
     * @param sampleCount   how many samples voted on this criterion
     * @param failedSamples how many did not: {@code attemptedSamples - sampleCount}, so a
     *                      criterion every sample skipped is visibly unanswered rather
     *                      than silently agreed
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record CriterionSpread(
            String criterion,
            String keptBand,
            List<String> distinctBands,
            int sampleCount,
            int failedSamples) {

        public CriterionSpread {
            distinctBands = distinctBands == null ? List.of() : List.copyOf(distinctBands);
            if (sampleCount < 0) {
                sampleCount = 0;
            }
            if (failedSamples < 0) {
                failedSamples = 0;
            }
        }
    }

    public ArchitectureEvaluationEvent {
        if (overallScore < 0) {
            overallScore = 0;
        }
        if (overallScore > 100) {
            overallScore = 100;
        }
        if (bottlenecks == null) {
            bottlenecks = List.of();
        }
        if (findings == null) {
            findings = List.of();
        }
        if (strengths == null) {
            strengths = List.of();
        }
        if (weaknesses == null) {
            weaknesses = List.of();
        }
        if (recommendations == null) {
            recommendations = List.of();
        }
        if (references == null) {
            references = List.of();
        }
        if (evaluatedAt == null) {
            evaluatedAt = Instant.now();
        }
    }

    public List<Finding> findingsAtLeast(Severity threshold) {
        return findings.stream()
                .filter(f -> f.severity() != null && f.severity().ordinal() <= threshold.ordinal())
                .toList();
    }

    public static String[] allSeverityNames() {
        return Arrays.stream(Severity.values()).map(Enum::name).toArray(String[]::new);
    }
}
