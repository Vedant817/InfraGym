package com.archforge.design.web;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * What the frontend reads.
 *
 * <p>Records rather than entities, deliberately: an entity handed to Jackson serialises its
 * internals, and the moment a field is added to a row the API shape changes without anyone
 * deciding it should. A DTO is the API, and it can only change by being edited.
 *
 * <p>Every one of these is owner-scoped. There is no "get by id without a user" anywhere in
 * this package, so a missing ownership check cannot be forgotten at one call site.
 */
public final class Dtos {

    private Dtos() {
    }

    /**
     * One workload the simulator can execute.
     *
     * <p>The value is what a design and a submission store. The display name and
     * description are what a person chooses from. The list is {@code ScenarioType},
     * not a second catalog.
     */
    public record ScenarioOption(String value, String displayName, String description) {
    }

    /** A row in the design list. Cheap to build: no topology. */
    public record DesignSummary(
            UUID id,
            String name,
            String description,
            String scenario,
            int nodeCount,
            int edgeCount,
            long revision,
            java.time.Instant createdAt,
            java.time.Instant updatedAt) {
    }

    /** A design with its topology, for the canvas editor. */
    public record DesignDetail(
            UUID id,
            String name,
            String description,
            String scenario,
            long revision,
            Object topology,
            java.time.Instant createdAt,
            java.time.Instant updatedAt) {
    }

    /** A submission's current state. */
    public record SubmissionSummary(
            UUID id,
            UUID designId,
            UUID simulationId,
            UUID problemId,
            String status,
            String scenario,
            String scenarioNotes,
            java.time.Instant submittedAt,
            java.time.Instant completedAt,
            String currentStage,
            String currentMessage) {
    }

    /**
     * One stage a submission passed through.
     *
     * <p>{@code details} is the lifecycle event's structured payload, an empty map when
     * the producer sent none. It exists so a rejection can say <em>which</em> node was
     * refused and why: the compiler publishes {@code findings:[{field, code, message}]}
     * on a rejection, and without this the record carried only the prose
     * "Topology failed validation".
     */
    public record StageEvent(
            String stage,
            String status,
            String message,
            java.time.Instant occurredAt,
            java.time.Instant receivedAt,
            Map<String, Object> details) {
    }

    /** A submission with its history, for the progress view. */
    public record SubmissionDetail(
            SubmissionSummary submission,
            List<StageEvent> stages,
            SimulationSummary simulation,
            EvaluationView evaluation,
            ProblemDtos.ProblemResultView problemResult) {
    }

    /** The run's headline figures. */
    public record SimulationSummary(
            UUID id,
            String scenario,
            String status,
            long tickCount,
            long totalTicks,
            long tickMillis,
            boolean truncated,
            double offered,
            double served,
            double failed,
            double queued,
            double completionRate,
            boolean reconciles,
            List<String> warnings,
            java.time.Instant startedAt,
            java.time.Instant completedAt) {
    }

    /** One component's figures, worst P99 first. */
    public record NodeMetricView(
            String nodeId,
            String nodeType,
            boolean measured,
            long sampleCount,
            double p50Ms,
            double p95Ms,
            double p99Ms,
            double maxMs,
            double avgErrorRate,
            double peakErrorRate,
            double peakRps,
            double avgRps,
            double peakUtilization,
            double avgCacheHitRate,
            long peakQueueDepth,
            boolean saturated) {
    }

    /** The full measurement view: totals, every component, and each one's worst figure. */
    public record MeasurementView(
            SimulationSummary simulation,
            List<NodeMetricView> nodes,
            String worstNodeId,
            double worstP99Ms) {
    }

    /** The verdict, and whether it is the whole assessment. */
    public record EvaluationView(
            UUID id,
            int overallScore,
            String verdict,
            String summary,
            boolean degraded,
            String degradedReason,
            String model,
            String promptVersion,
            Map<String, Object> modelParameters,
            NarrativeSpreadView narrativeSpread,
            long latencyMs,
            String worstFinding,
            List<String> strengths,
            List<String> weaknesses,
            List<String> recommendations,
            List<BottleneckView> bottlenecks,
            List<FindingView> findings,
            List<String> references,
            List<String> warnings,
            java.time.Instant evaluatedAt) {
    }

    /**
     * How far the model's own verdict moved between samples.
     *
     * <p>Absent when the narrative was stable or no model ran. Its presence is the whole
     * signal the run page needs for an "unstable" badge, so it is a nullable field rather
     * than a flag plus optional detail that a caller could set inconsistently.
     *
     * <p>{@code sampleCount} counts only the samples that voted, so on its own it cannot
     * distinguish "three of three agreed" from "three of five agreed and two never
     * answered". {@code attemptedSamples} and {@code failedSamples} are what make that
     * second fact readable: a non-zero failure count means the batch was partial even
     * when every survivor agrees. A spread stored before the counts existed is reported
     * as a complete batch ({@code attemptedSamples == sampleCount}, {@code failedSamples
     * == 0}) rather than as unknown, because every sample that voted must have been
     * attempted -- the alternative would show old stable runs as if they had lost samples.
     *
     * <p>{@code criteria} is the same disagreement broken down by rubric criterion, one
     * entry per criterion that was voted on. It is never null: a spread stored before the
     * rubric existed has no criteria key at all, and that reads as an empty list -- "no
     * per-criterion detail was recorded" is a fact the page can render, while null would
     * be indistinguishable from the spread itself being absent, which is the signal for
     * "stable".
     */
    public record NarrativeSpreadView(
            int sampleCount,
            String keptVerdict,
            List<String> distinctVerdicts,
            String minVerdict,
            String maxVerdict,
            int attemptedSamples,
            int failedSamples,
            List<CriterionSpreadView> criteria) {

        public NarrativeSpreadView {
            distinctVerdicts = distinctVerdicts == null ? List.of() : List.copyOf(distinctVerdicts);
            criteria = criteria == null ? List.of() : List.copyOf(criteria);
        }
    }

    /**
     * One rubric criterion's part of the spread.
     *
     * <p>The holistic spread says the judge disagreed; this says where. {@code keptBand} is
     * the majority, ties to the worse band, and is null when no sample gave a usable band;
     * {@code sampleCount} and {@code failedSamples} are this criterion's own votes and
     * non-votes, so a criterion every sample skipped stays distinguishable from one every
     * sample agreed on.
     */
    public record CriterionSpreadView(
            String criterion,
            String keptBand,
            List<String> distinctBands,
            int sampleCount,
            int failedSamples) {

        public CriterionSpreadView {
            distinctBands = distinctBands == null ? List.of() : List.copyOf(distinctBands);
        }
    }

    /** The component limiting the run, with the measurement that proves it. */
    public record BottleneckView(
            String nodeId,
            String metric,
            double observedValue,
            String unit,
            double thresholdValue,
            String explanation) {
    }

    /** One finding, always with the evidence behind it. */
    public record FindingView(
            String nodeId,
            String severity,
            String category,
            String title,
            String detail,
            String evidence,
            String recommendation,
            List<String> relatedNodeIds) {
    }

    /** A request to create a design. */
    public record CreateDesignRequest(
            String name,
            String description,
            String scenario,
            com.archforge.contracts.canvas.Topology topology) {
    }

    /** A request to submit a design for simulation. */
    public record SubmitRequest(
            String scenario,
            String scenarioNotes,
            String sessionId,
            UUID problemId) {
    }

    /** A request to save a topology edit. */
    public record UpdateTopologyRequest(
            com.archforge.contracts.canvas.Topology topology) {
    }
}