package com.archforge.contracts.event;

import com.archforge.contracts.json.ContractJson;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Additive evolution of the evaluation contract.
 *
 * <p>Producers and consumers are deployed separately, so a consumer built after
 * {@code promptVersion} and {@code modelParameters} existed still has to read every message
 * published before them. These tests are the proof of that claim rather than a comment
 * saying it: an old payload is deserialised with the new class, and the new fields are absent
 * rather than fatal.
 */
class ArchitectureEvaluationEventTest {

    private final ObjectMapper mapper = ContractJson.create();

    @Test
    void anEvaluationPublishedBeforeProvenanceStillDeserializes() throws Exception {
        String json = """
                {
                  "eventId": "event-1",
                  "correlationId": "correlation-1",
                  "evaluationId": "evaluation-1",
                  "simulationId": "simulation-1",
                  "submissionId": "submission-1",
                  "overallScore": 82,
                  "verdict": "sound",
                  "summary": "Measured result",
                  "model": "none",
                  "latencyMs": 12,
                  "promptTokens": 0,
                  "completionTokens": 0,
                  "degraded": true,
                  "degradedReason": "No model",
                  "evaluatedAt": "2026-01-01T00:00:00Z"
                }
                """;

        ArchitectureEvaluationEvent event =
                mapper.readValue(json, ArchitectureEvaluationEvent.class);

        assertThat(event.promptVersion()).isNull();
        assertThat(event.modelParameters()).isNull();
        assertThat(event.narrativeSpread()).isNull();
        assertThat(event.overallScore()).isEqualTo(82);
        assertThat(event.findings()).isEmpty();
        assertThat(event.evaluatedAt()).isEqualTo(Instant.parse("2026-01-01T00:00:00Z"));
    }

    @Test
    void provenanceRoundTripsThroughTheWireFormat() throws Exception {
        ArchitectureEvaluationEvent event = new ArchitectureEvaluationEvent(
                "event-1", "correlation-1", "evaluation-1", "simulation-1", "submission-1",
                82, "sound", "Measured result", List.of(), List.of(), List.of(), List.of(),
                List.of(), List.of(), "none", 12, 0, 0, true, "No model", Instant.now(),
                "7", Map.of("temperature", 0.0, "maxTokens", 512),
                new ArchitectureEvaluationEvent.NarrativeSpread(3, "needs work",
                        List.of("needs work", "at risk"), "needs work", "at risk", 4, 1));

        ArchitectureEvaluationEvent read =
                mapper.readValue(mapper.writeValueAsString(event),
                        ArchitectureEvaluationEvent.class);

        assertThat(read.promptVersion()).isEqualTo("7");
        assertThat(read.modelParameters())
                .containsEntry("temperature", 0.0)
                .containsEntry("maxTokens", 512);
        assertThat(read.narrativeSpread())
                .isEqualTo(event.narrativeSpread());
        assertThat(read.narrativeSpread().attemptedSamples()).isEqualTo(4);
        assertThat(read.narrativeSpread().failedSamples()).isEqualTo(1);
    }

    @Test
    void aSpreadFromBeforeTheCountsExistedReadsAsACompleteBatch() throws Exception {
        String json = """
                {
                  "sampleCount": 3,
                  "keptVerdict": "needs work",
                  "distinctVerdicts": ["needs work", "at risk"],
                  "minVerdict": "needs work",
                  "maxVerdict": "at risk"
                }
                """;

        ArchitectureEvaluationEvent.NarrativeSpread spread =
                mapper.readValue(json, ArchitectureEvaluationEvent.NarrativeSpread.class);

        assertThat(spread.attemptedSamples()).isEqualTo(3);
        assertThat(spread.failedSamples()).isZero();
        assertThat(spread.criteria()).isEmpty();
    }

    @Test
    void perCriterionSpreadRoundTripsThroughTheWireFormat() throws Exception {
        ArchitectureEvaluationEvent.NarrativeSpread spread =
                new ArchitectureEvaluationEvent.NarrativeSpread(
                        3, "needs work", List.of("sound", "needs work"), "sound", "needs work",
                        4, 1,
                        List.of(new ArchitectureEvaluationEvent.CriterionSpread(
                                "latency", "sound", List.of("sound", "needs work"), 3, 1)));

        ArchitectureEvaluationEvent.NarrativeSpread read = mapper.readValue(
                mapper.writeValueAsString(spread),
                ArchitectureEvaluationEvent.NarrativeSpread.class);

        assertThat(read).isEqualTo(spread);
        assertThat(read.criteria()).singleElement().satisfies(criterion -> {
            assertThat(criterion.criterion()).isEqualTo("latency");
            assertThat(criterion.keptBand()).isEqualTo("sound");
            assertThat(criterion.distinctBands()).containsExactly("sound", "needs work");
            assertThat(criterion.sampleCount()).isEqualTo(3);
            assertThat(criterion.failedSamples()).isEqualTo(1);
        });
    }

    @Test
    void aSpreadFromBeforeTheRubricExistedReadsAsNoCriteria() throws Exception {
        String json = """
                {
                  "sampleCount": 3,
                  "keptVerdict": "needs work",
                  "distinctVerdicts": ["needs work", "at risk"],
                  "minVerdict": "needs work",
                  "maxVerdict": "at risk",
                  "attemptedSamples": 4,
                  "failedSamples": 1
                }
                """;

        ArchitectureEvaluationEvent.NarrativeSpread spread =
                mapper.readValue(json, ArchitectureEvaluationEvent.NarrativeSpread.class);

        assertThat(spread.criteria()).isEmpty();
        assertThat(spread.attemptedSamples()).isEqualTo(4);
    }
}
