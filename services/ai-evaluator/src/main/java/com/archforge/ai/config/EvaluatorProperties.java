package com.archforge.ai.config;

import com.archforge.ai.analysis.DeterministicEvaluator;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * How this service evaluates.
 *
 * <p>The previous implementation had its thresholds nowhere: it asked a model to "identify
 * the primary bottleneck" with no threshold to identify it against, which is a request for
 * an opinion. Every number the score depends on is here instead, with a default and a
 * reason, and the defaults are the ones the analysis documents.
 */
@Getter
@Setter
@ConfigurationProperties(prefix = "archforge.evaluator")
public class EvaluatorProperties {

    /** Kafka consumer group. Distinct from every other service's, or they steal records. */
    private String consumerGroup = "ai-evaluator-group";

    /** Whether the model is consulted at all. Off produces a metrics-only evaluation. */
    private boolean modelEnabled = true;

    /**
     * The version of the prompt this evaluation was produced with.
     *
     * <p>Pinned on every published evaluation and stored beside the score, so a score that
     * changes between two runs of the same design can be attributed to a prompt edit rather
     * than to luck. Bump it whenever {@link com.archforge.ai.prompt.EvaluationPrompt}
     * changes what the model is asked for: a prompt change that is not reflected here turns
     * the provenance into decoration.
     */
    private String promptVersion = "3";

    /**
     * How long the model may take before the deterministic evaluation is published instead.
     *
     * <p>Bounded on purpose. The deterministic half answers the question the user asked
     * within milliseconds of the run finishing; making them wait minutes for prose about it
     * is strictly worse than publishing the measurements and a short verdict now.
     */
    private long modelTimeoutMillis = 20_000;

    /**
     * How many times the model is asked the same question, for self-consistency.
     *
     * <p>A judge given the same design twice can say "needs work" and then "at risk". Sampling
     * it k times and requiring its own verdict to agree turns that from an invisible
     * inconsistency into a recorded spread: the majority is kept and the disagreement is
     * published, never averaged into one authoritative number. The samples run in parallel
     * under the single {@link #modelTimeoutMillis} budget, so k raises the cost of the call
     * but not the time a reader waits.
     *
     * <p>Three is the default because two samples can only tie, and a tie has no majority to
     * keep. When no model is configured there is nothing to sample and the service stays at
     * one call -- the evaluation is degraded exactly as it was before this existed.
     */
    private int selfConsistencySamples = 3;

    /** The sample count actually used: at least one, whatever the configuration says. */
    public int effectiveSelfConsistencySamples() {
        return Math.max(1, selfConsistencySamples);
    }

    private final DeterministicEvaluator.Thresholds thresholds = DeterministicEvaluator.Thresholds.defaults();

    private final Rag rag = new Rag();

    private final Model model = new Model();

    /**
     * Retrieval for the architecture reference library.
     *
     * <p>Disabled by default, and that is a considered choice rather than an unfinished
     * feature: an empty vector store returns nothing, so enabling it by default would add a
     * Postgres connection, a table and an embedding round trip per evaluation to produce an
     * empty list. It is a real capability for once the library has documents in it, and it
     * reports its own failure on the published event rather than hiding it.
     */
    @Getter
    @Setter
    public static class Rag {

        private boolean enabled = false;

        /** Documents retrieved per evaluation. */
        private int topK = 4;

        /** Below this similarity a document is noise and is dropped. */
        private double minSimilarity = 0.65;

        /** Hard ceiling on retrieval, so a slow index cannot hold up an evaluation. */
        private long timeoutMillis = 2_000;
    }

    @Getter
    @Setter
    public static class Model {

        /** Overrides the auto-configured model id. */
        private String name = "";

        /**
         * The decoding temperature sent with every sample.
         *
         * <p>Zero by default because a judge is asked to report the design, not to be
         * creative about it: at any positive temperature the same design can draw two
         * different bands, and the recorded spread then describes the sampling rather than
         * the model's uncertainty. Temperature 0 reduces that variance but does not remove
         * it -- batch shape and hardware can still move a token probability -- which is why
         * the seed and the self-consistency spread remain.
         */
        private Double temperature = 0.0;

        /**
         * The sampling seed sent where the provider accepts one.
         *
         * <p>Best-effort by nature: OpenAI-compatible APIs accept a seed but do not promise
         * a deterministic completion, and a provider may ignore it entirely. It is still
         * sent and recorded in the evaluation's provenance, because "the same decoding was
         * requested" is a fact a reader can check, while silently dropping it would make a
         * rerun look more reproducible than it is.
         */
        private Integer seed = 42;

        private Integer maxTokens = 2_000;

        /**
         * The temperature actually sent, so provenance cannot describe a call that never
         * happened: a null here is coalesced to the default at the call site, and reporting
         * the null would be a different value from the one the model saw.
         */
        public Double effectiveTemperature() {
            return temperature == null ? 0.0 : temperature;
        }

        /** The seed actually sent. Same reason as {@link #effectiveTemperature()}. */
        public Integer effectiveSeed() {
            return seed == null ? 42 : seed;
        }

        /** The max tokens actually sent. Same reason as {@link #effectiveTemperature()}. */
        public Integer effectiveMaxTokens() {
            return maxTokens == null ? 2_000 : maxTokens;
        }
    }
}