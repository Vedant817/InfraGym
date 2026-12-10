package com.archforge.ai.service;

import com.archforge.ai.analysis.ArchitectureAnalysis;
import com.archforge.ai.config.EvaluatorProperties;
import com.archforge.ai.event.EvaluationLifecyclePublisher;
import com.archforge.contracts.event.ArchitectureEvaluationEvent;
import com.archforge.contracts.event.SimulationSummaryEvent;
import com.archforge.messaging.KafkaTopics;
import com.archforge.contracts.event.EvaluationLifecycleEvent;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Turns a finished run into an evaluation.
 *
 * <p><b>The order of operations is the design.</b> The arithmetic runs first and is always
 * published. The model runs second, on a bounded budget, and can only <em>add</em> -- it can
 * contribute prose and findings the measurements did not already yield, and it can never
 * change the score, the verdict band, the bottlenecks, or anything the summary itself says.
 * If it fails, times out, or is not configured, the event is still published with
 * {@code degraded = true} and a reason.
 *
 * <p>That ordering is the difference between an evaluation and a paragraph. The previous
 * implementation had no deterministic half at all: the score was whatever string the model
 * emitted after {@code SCORE:} was found in a free-text response, and a response phrased
 * any other way produced a silent 50 with empty lists. There was nothing to degrade to.
 */
@Slf4j
@Service
public class ArchitectureEvaluationService {

    /** How long a publish may take before it is treated as failed. */
    static final int AWAIT_TIMEOUT_SECONDS = 15;

    /**
     * Runs the model off the listener thread.
     *
     * <p>The listener thread is shared by every evaluation this instance is handling. A model
     * that hangs would stop consuming every other run's summary, and the symptom would be a
     * batch of submissions quietly stuck at "evaluating".
     */
    private final ExecutorService modelExecutor;

    private final DeterministicAnalysisRunner analysisRunner;
    private final NarrativeModel narrativeModel;
    private final KnowledgeRetriever knowledgeRetriever;
    private final EvaluationLifecyclePublisher lifecyclePublisher;
    private final EvaluationResultPublisher resultPublisher;
    private final EvaluatorProperties properties;
    private final ObjectMapper objectMapper;
    private final MeterRegistry meterRegistry;

    public ArchitectureEvaluationService(DeterministicAnalysisRunner analysisRunner,
                                        NarrativeModel narrativeModel,
                                        KnowledgeRetriever knowledgeRetriever,
                                        EvaluationLifecyclePublisher lifecyclePublisher,
                                        EvaluationResultPublisher resultPublisher,
                                        EvaluatorProperties properties,
                                        ObjectMapper objectMapper,
                                        MeterRegistry meterRegistry,
                                        @Qualifier("evaluationModelExecutor")
                                        ExecutorService modelExecutor) {
        this.analysisRunner = analysisRunner;
        this.narrativeModel = narrativeModel;
        this.knowledgeRetriever = knowledgeRetriever;
        this.lifecyclePublisher = lifecyclePublisher;
        this.resultPublisher = resultPublisher;
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.meterRegistry = meterRegistry;
        this.modelExecutor = modelExecutor;
    }

    /**
     * Evaluates one run and publishes the result.
     *
     * @return the published event, which is also what the caller should return rather than a
     *         partially-built intermediate
     */
    public ArchitectureEvaluationEvent evaluate(SimulationSummaryEvent summary) {
        String evaluationId = UUID.randomUUID().toString();
        long startedAt = System.nanoTime();
        lifecyclePublisher.started(summary, evaluationId);

        // Step 1: the arithmetic. Never fails on anything a model can fail on.
        ArchitectureAnalysis analysis = analysisRunner.analyse(summary);
        meterRegistry.counter("evaluator.analysis.score", "verdict", analysis.verdict())
                .increment(analysis.overallScore());

        // Step 2: references. Best-effort by construction, and its own shortfall is folded
        // into the caveats so "no references" and "could not reach references" stay
        // distinguishable on the published record.
        KnowledgeRetriever.Retrieval retrieval = knowledgeRetriever.retrieve(
                summary, properties.getRag().getTopK());
        if (retrieval.degraded()) {
            analysis = analysis.withCaveat(retrieval.note());
        }
        List<ArchitectureEvaluationEvent.KnowledgeReference> references = retrieval.references();

        // Step 3: the narrative, on a budget, contributing at most. Sampled k times so the
        // model's own disagreement is recorded rather than hidden behind one draw.
        SampledNarrative narrative = narrativeModel(properties.isModelEnabled()
                ? summary : null, analysis, references, startedAt);

        ArchitectureEvaluationEvent event = merge(summary, analysis, narrative.narrative(),
                narrative.spread(), references, evaluationId, System.nanoTime() - startedAt);

        resultPublisher.publish(event);
        lifecyclePublisher.completed(summary, evaluationId, event.degraded(),
                event.degradedReason());

        log.info("Evaluated simulation {} (submission {}): score {}/100, verdict {}, "
                        + "{} finding(s), {} bottleneck(s), {} reference(s), model {}, {} ms{}",
                summary.simulationId(), summary.submissionId(), event.overallScore(),
                event.verdict(), event.findings().size(), event.bottlenecks().size(),
                references.size(), event.model(), event.latencyMs(),
                event.degraded() ? " (degraded: " + event.degradedReason() + ")" : "");
        return event;
    }

    /**
     * Asks the model for its contribution, or explains why there isn't one.
     *
     * <p>The timeout is the important part. The deterministic evaluation is already
     * computed and waiting; the prose is a bonus on top of it. Making a user wait minutes
     * for the bonus is strictly worse than publishing the measurements now and the commentary
     * never -- so the budget is enforced, not merely hoped for.
     *
     * <p>The k samples run in parallel under that one budget rather than one after another:
     * self-consistency is meant to make disagreement visible, not to multiply the time a
     * reader waits for prose. With no model there is nothing to sample, so the path stays
     * exactly as it was -- one unavailable narrative and a degraded evaluation.
     */
    private SampledNarrative narrativeModel(SimulationSummaryEvent summary,
                                            ArchitectureAnalysis analysis,
                                            List<ArchitectureEvaluationEvent.KnowledgeReference> references,
                                            long startedAtNanos) {
        if (!properties.isModelEnabled()) {
            meterRegistry.counter("evaluator.model.disabled").increment();
            return SampledNarrative.single(NarrativeModel.Narrative.unavailable(
                    "No narrative was generated: the model is disabled by configuration. The "
                            + "score, verdict and findings below are the complete arithmetic evaluation."));
        }
        if (!narrativeModel.available()) {
            meterRegistry.counter("evaluator.model.unavailable").increment();
            return SampledNarrative.single(NarrativeModel.Narrative.unavailable(
                    "No narrative was generated: no model is configured or reachable. The score, "
                            + "verdict and findings below are the complete arithmetic evaluation."));
        }

        int samples = properties.effectiveSelfConsistencySamples();
        List<CompletableFuture<NarrativeModel.Narrative>> futures = new ArrayList<>(samples);
        for (int sample = 0; sample < samples; sample++) {
            futures.add(CompletableFuture.supplyAsync(
                    () -> narrativeModel.narrate(summary, analysis, references), modelExecutor));
        }

        // Every sample that answered is kept, even when a later one fails: the batch is
        // evidence about the model, and throwing away the answered draws because one of them
        // did not come back would report less than was actually observed.
        List<NarrativeModel.Narrative> answered = new ArrayList<>(samples);
        long deadline = System.nanoTime()
                + TimeUnit.MILLISECONDS.toNanos(properties.getModelTimeoutMillis());
        boolean timedOut = false;
        boolean interrupted = false;
        String lastFailure = null;
        int next = 0;
        for (; next < futures.size(); next++) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) {
                timedOut = true;
                break;
            }
            try {
                answered.add(futures.get(next).get(remaining, TimeUnit.NANOSECONDS));
            } catch (ExecutionException e) {
                // One sample failing is not the model failing: the others may still answer,
                // and their agreement (or not) is the thing being measured.
                meterRegistry.counter("evaluator.model.failed").increment();
                lastFailure = e.getCause() == null ? e.getMessage() : e.getCause().getMessage();
                log.warn("Model sample {} failed: {}", next, lastFailure);
            } catch (TimeoutException e) {
                timedOut = true;
                break;
            } catch (InterruptedException e) {
                interrupted = true;
                Thread.currentThread().interrupt();
                break;
            }
        }

        if (timedOut || interrupted) {
            // The futures that already finished are still results; only the ones still
            // running are given up on. Salvage before cancelling, so a draw that completed
            // while the deadline was being checked is not thrown away by the cancel.
            for (int i = next; i < futures.size(); i++) {
                NarrativeModel.Narrative completed = completed(futures.get(i));
                if (completed != null) {
                    answered.add(completed);
                }
            }
            cancel(futures);
        }
        if (timedOut) {
            meterRegistry.counter("evaluator.model.timeout").increment();
            log.warn("Model did not answer {} of {} sample(s) within {} ms; publishing what it "
                            + "did answer", samples - answered.size(), samples,
                    properties.getModelTimeoutMillis());
        }
        if (interrupted) {
            meterRegistry.counter("evaluator.model.interrupted").increment();
        }

        if (answered.isEmpty()) {
            if (interrupted) {
                return SampledNarrative.single(NarrativeModel.Narrative.unavailable(
                        "No narrative was generated: the evaluation was interrupted."));
            }
            if (!timedOut && lastFailure != null) {
                return SampledNarrative.single(NarrativeModel.Narrative.unavailable(
                        "No narrative was generated: the model call failed (" + lastFailure
                                + "). The score, verdict and findings below are the complete "
                                + "arithmetic evaluation and are unaffected."));
            }
            return SampledNarrative.single(NarrativeModel.Narrative.unavailable(String.format(
                    Locale.ROOT,
                    "No narrative was generated: the model did not respond within %d ms. The "
                            + "score, verdict and findings below are the complete arithmetic "
                            + "evaluation and are unaffected.",
                    properties.getModelTimeoutMillis())));
        }

        if (answered.size() == samples) {
            meterRegistry.counter("evaluator.model.succeeded").increment();
        }
        return combine(answered, samples);
    }

    /** A future's value if it finished normally, or null if it failed or is still running. */
    private static NarrativeModel.Narrative completed(
            CompletableFuture<NarrativeModel.Narrative> future) {
        if (!future.isDone() || future.isCompletedExceptionally() || future.isCancelled()) {
            return null;
        }
        return future.getNow(null);
    }

    private static void cancel(List<CompletableFuture<NarrativeModel.Narrative>> futures) {
        for (CompletableFuture<NarrativeModel.Narrative> future : futures) {
            future.cancel(true);
        }
    }

    /**
     * The kept narrative and, when the samples disagreed, the spread that says so.
     *
     * <p>Paired rather than folded into {@link NarrativeModel.Narrative} because the spread is
     * something the service measured <em>about</em> the model, not something the model said
     * about the design -- and the model's contribution must stay a pure description of the run.
     */
    private record SampledNarrative(NarrativeModel.Narrative narrative,
                                    ArchitectureEvaluationEvent.NarrativeSpread spread) {

        static SampledNarrative single(NarrativeModel.Narrative narrative) {
            return new SampledNarrative(narrative, null);
        }
    }

    /**
     * Reduces the samples to one narrative, and records how far they disagreed.
     *
     * <p><b>What is aggregated.</b> Each sample answers per rubric criterion, so each
     * criterion is voted on separately: the band with the most votes wins and a tie goes to
     * the worse band, because a judge that cannot decide between "sound" and "needs work"
     * should not be reported as the friendlier one. The overall suggested band is then the
     * worst of those per-criterion majorities -- not the majority of each sample's own worst
     * band. The two are not the same: samples that each hedge a different criterion can agree
     * on nothing overall while every criterion still has a majority, and the per-criterion
     * result is the one that says which.
     *
     * <p><b>What is recorded.</b> A {@link ArchitectureEvaluationEvent.NarrativeSpread} is
     * published whenever any criterion saw more than one band or any sample failed to vote
     * on a criterion. A full batch that agrees on every criterion records nothing: absence
     * is what the run page reads as stable. Each criterion's entry carries its majority, the
     * distinct bands seen and its own voted/failed counts, so "two samples skipped latency"
     * stays distinguishable from "two samples called latency sound". A sample that returned
     * an unknown band abstains for that criterion only; a sample whose reply was malformed
     * abstains for all of them, which is what an unparseable answer is. When nothing voted
     * the spread is still recorded, with a null kept verdict and an empty distribution: it
     * is the only place the attempted and failed counts exist, and its presence is what the
     * run page reads as unstable (docs/EVALUATION.md #7 -- the spread itself is the flag).
     *
     * <p>A batch with no rubric votes at all -- a model that answered in the older holistic
     * shape -- is aggregated exactly as before, on its single suggested band, so replies
     * that predate the rubric did not get weaker. The answered prose is kept as-is;
     * {@code degraded} stays tied to the narrative actually being unavailable, not to the
     * model merely declining to commit to a band.
     *
     * <p>The arithmetic's score and verdict are not inputs here at all. This chooses prose
     * and records a spread; it has no way to change a measurement.
     */
    private static SampledNarrative combine(List<NarrativeModel.Narrative> samples,
                                            int attempted) {
        Map<String, Map<String, Long>> criterionVotes = new LinkedHashMap<>();
        for (ArchitectureAnalysis.Criterion criterion : ArchitectureAnalysis.Criterion.values()) {
            criterionVotes.put(criterion.key(), new LinkedHashMap<>());
        }

        Map<String, Long> overallVotes = new LinkedHashMap<>();
        int rubricAnswers = 0;
        int rubricVoters = 0;
        for (NarrativeModel.Narrative sample : samples) {
            if (!sample.criterionBands().isEmpty()) {
                rubricAnswers++;
            }
            boolean voted = false;
            for (NarrativeModel.CriterionBand band : sample.criterionBands()) {
                if (band.band() != null) {
                    criterionVotes.get(band.key()).merge(band.band(), 1L, Long::sum);
                    voted = true;
                }
            }
            if (voted) {
                rubricVoters++;
            }
            if (sample.suggestedVerdict() != null) {
                overallVotes.merge(sample.suggestedVerdict(), 1L, Long::sum);
            }
        }
        boolean rubricMode = rubricAnswers > 0;

        List<ArchitectureEvaluationEvent.CriterionSpread> criterionSpreads = new ArrayList<>();
        List<String> criterionMajorities = new ArrayList<>();
        Set<String> seen = new TreeSet<>(ArchitectureEvaluationService::byBand);
        for (Map.Entry<String, Map<String, Long>> entry : criterionVotes.entrySet()) {
            Map<String, Long> votes = entry.getValue();
            String majority = majority(votes);
            if (majority != null) {
                criterionMajorities.add(majority);
            }
            seen.addAll(votes.keySet());
            if (rubricMode) {
                int voted = votes.values().stream().mapToInt(Long::intValue).sum();
                criterionSpreads.add(new ArchitectureEvaluationEvent.CriterionSpread(
                        entry.getKey(),
                        majority,
                        votes.keySet().stream()
                                .sorted(ArchitectureEvaluationService::byBand)
                                .toList(),
                        voted,
                        attempted - voted));
            }
        }
        if (!rubricMode) {
            seen.addAll(overallVotes.keySet());
        }

        String derived = null;
        for (String band : criterionMajorities) {
            if (derived == null || byBand(band, derived) > 0) {
                derived = band;
            }
        }
        String keptVerdict = rubricMode ? derived : majority(overallVotes);

        int sampleCount = rubricMode
                ? rubricVoters
                : overallVotes.values().stream().mapToInt(Long::intValue).sum();
        int failed = attempted - sampleCount;

        boolean unstable = rubricMode
                ? criterionSpreads.stream().anyMatch(criterion ->
                        criterion.distinctBands().size() > 1 || criterion.failedSamples() > 0)
                : !(overallVotes.size() == 1 && failed == 0);

        NarrativeModel.Narrative kept = samples.get(0);
        if (keptVerdict != null) {
            for (NarrativeModel.Narrative sample : samples) {
                if (keptVerdict.equals(ownVerdict(sample))) {
                    kept = sample;
                    break;
                }
            }
        }
        NarrativeModel.Narrative narrative = totals(kept, samples);
        if (!unstable) {
            return new SampledNarrative(narrative, null);
        }

        List<String> distinct = List.copyOf(seen);
        return new SampledNarrative(narrative, new ArchitectureEvaluationEvent.NarrativeSpread(
                sampleCount,
                keptVerdict,
                distinct,
                distinct.isEmpty() ? null : distinct.get(0),
                distinct.isEmpty() ? null : distinct.get(distinct.size() - 1),
                attempted,
                failed,
                criterionSpreads));
    }

    /**
     * A sample's own overall band: its worst valid criterion band, or its holistic band for
     * a reply that carried no rubric entries.
     *
     * <p>Used only to decide whose prose to keep, never to decide the published band -- that
     * is the worst of the per-criterion majorities, which no single sample owns.
     */
    private static String ownVerdict(NarrativeModel.Narrative sample) {
        String worst = null;
        for (NarrativeModel.CriterionBand band : sample.criterionBands()) {
            if (band.band() != null && (worst == null || byBand(band.band(), worst) > 0)) {
                worst = band.band();
            }
        }
        return worst != null ? worst : sample.suggestedVerdict();
    }

    /** The most-voted band; a tie goes to the worse one. */
    private static String majority(Map<String, Long> votes) {
        String majority = null;
        for (Map.Entry<String, Long> vote : votes.entrySet()) {
            if (majority == null
                    || vote.getValue() > votes.get(majority)
                    || (vote.getValue().equals(votes.get(majority))
                            && byBand(vote.getKey(), majority) > 0)) {
                majority = vote.getKey();
            }
        }
        return majority;
    }

    /**
     * Orders two model bands best first.
     *
     * <p>Known bands follow {@link NarrativeModel#VERDICT_BANDS}; anything else sorts after
     * them, then alphabetically. Deterministic on purpose: the ordering decides the recorded
     * min and max, so an ordering that depended on hash order would give the same samples
     * different spread bounds on different runs.
     */
    private static int byBand(String left, String right) {
        int leftRank = bandRank(left);
        int rightRank = bandRank(right);
        return leftRank != rightRank ? Integer.compare(leftRank, rightRank)
                : left.compareTo(right);
    }

    private static int bandRank(String band) {
        int index = NarrativeModel.VERDICT_BANDS.indexOf(band);
        return index < 0 ? NarrativeModel.VERDICT_BANDS.size() : index;
    }

    /**
     * The kept prose with the cost of every sample attached.
     *
     * <p>Tokens are summed because every sample was a real call and the evaluation paid for
     * all of them; latency is the longest, because the samples ran in parallel and the wall
     * time is the slowest one's, not their sum. Reporting only the kept sample's tokens would
     * understate what producing this verdict cost by a factor of k.
     */
    private static NarrativeModel.Narrative totals(NarrativeModel.Narrative kept,
                                                   List<NarrativeModel.Narrative> samples) {
        int promptTokens = 0;
        int completionTokens = 0;
        long latencyMs = 0;
        for (NarrativeModel.Narrative sample : samples) {
            promptTokens += sample.promptTokens();
            completionTokens += sample.completionTokens();
            latencyMs = Math.max(latencyMs, sample.latencyMs());
        }
        return new NarrativeModel.Narrative(kept.summary(), kept.verdictRationale(),
                kept.suggestedVerdict(), kept.additionalFindings(), kept.questionForUser(),
                kept.criterionBands(), latencyMs, promptTokens, completionTokens, kept.model());
    }

    /**
     * Combines the two halves.
     *
     * <p>The merge is one-directional by construction: the arithmetic's score, verdict,
     * bottlenecks and findings are placed first and unconditionally, and the model's
     * contribution is appended. There is no code path on which the model can alter a
     * measurement-derived value, so "the model changed the score" is not a bug that can be
     * introduced later without being noticed here.
     */
    private ArchitectureEvaluationEvent merge(SimulationSummaryEvent summary,
                                              ArchitectureAnalysis analysis,
                                              NarrativeModel.Narrative narrative,
                                              ArchitectureEvaluationEvent.NarrativeSpread spread,
                                              List<ArchitectureEvaluationEvent.KnowledgeReference> references,
                                              String evaluationId,
                                              long elapsedNanos) {
        List<ArchitectureEvaluationEvent.Finding> findings = new ArrayList<>(analysis.findings());
        List<ArchitectureEvaluationEvent.Finding> rejected = new ArrayList<>();
        for (ArchitectureEvaluationEvent.Finding finding : narrative.additionalFindings()) {
            if (finding == null || finding.title() == null || finding.title().isBlank()) {
                rejected.add(finding);
                continue;
            }
            findings.add(finding);
        }
        boolean degraded = narrative.model() == null || "none".equals(narrative.model());

        List<String> summaryText = new ArrayList<>();
        if (!narrative.summary().isBlank()) {
            summaryText.add(narrative.summary());
        }
        if (!narrative.verdictRationale().isBlank()) {
            summaryText.add(narrative.verdictRationale());
        }
        if (summaryText.isEmpty()) {
            // Never publish an empty summary. A reader who gets nothing is worse off than one
            // who gets the arithmetic restated, and an empty string on the page reads as a bug.
            summaryText.add(String.format(Locale.ROOT,
                    "Scored %d/100 (%s) across %d component(s) over %d tick(s) under the %s "
                            + "scenario. %d finding(s) breached a measured threshold and %d "
                            + "measurement(s) argued for the design.",
                    analysis.overallScore(), analysis.verdict(), summary.nodeSummaries().size(),
                    summary.tickCount(), summary.scenario(), analysis.findings().size(),
                    analysis.strengths().size()));
        }

        return new ArchitectureEvaluationEvent(
                UUID.randomUUID().toString(),
                summary.correlationId(),
                evaluationId,
                summary.simulationId(),
                summary.submissionId(),
                analysis.overallScore(),
                analysis.verdict(),
                String.join(" ", summaryText),
                analysis.bottlenecks(),
                findings,
                analysis.strengths(),
                analysis.weaknesses(),
                analysis.recommendations(),
                references,
                narrative.model(),
                elapsedNanos / 1_000_000,
                narrative.promptTokens(),
                narrative.completionTokens(),
                degraded,
                degraded ? narrative.summary() : null,
                java.time.Instant.now(),
                properties.getPromptVersion(),
                modelParameters(),
                spread);
    }

    /**
     * The sampling settings this evaluation was produced with.
     *
     * <p>Read from the same effective values the model call uses, never from the raw
     * configuration: a null temperature is coalesced to a default at the call site, and
     * provenance that reported the null would describe a call that never happened. An
     * ordered map rather than a record, so a future parameter (a top-p) is added without
     * changing the contract's shape.
     */
    private Map<String, Object> modelParameters() {
        Map<String, Object> parameters = new LinkedHashMap<>();
        parameters.put("temperature", properties.getModel().effectiveTemperature());
        parameters.put("seed", properties.getModel().effectiveSeed());
        parameters.put("maxTokens", properties.getModel().effectiveMaxTokens());
        return parameters;
    }

    ObjectMapper objectMapper() {
        return objectMapper;
    }
}