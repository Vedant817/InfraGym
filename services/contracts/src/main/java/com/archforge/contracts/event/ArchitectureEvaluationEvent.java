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
 * than averaged away. Null whenever the model's verdict was stable (or no model ran), so its
 * presence alone is what the run page reads as "unstable".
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
     * <p>Only present when the samples disagreed. Agreement needs no spread, and an absent
     * value is what a reader (and the run page) treats as stable.
     *
     * @param sampleCount how many samples produced a verdict; a sample that returned none did
     *                    not vote and is not counted here
     * @param keptVerdict the majority value, whose narrative was kept
     * @param distinctVerdicts every value seen, once, ordered best to worst
     * @param minVerdict    the best band any sample gave
     * @param maxVerdict    the worst band any sample gave
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record NarrativeSpread(
            int sampleCount,
            String keptVerdict,
            List<String> distinctVerdicts,
            String minVerdict,
            String maxVerdict) {

        public NarrativeSpread {
            distinctVerdicts = distinctVerdicts == null ? List.of() : List.copyOf(distinctVerdicts);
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
