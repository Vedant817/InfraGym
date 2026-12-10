package com.archforge.ai.service;

import com.archforge.ai.analysis.ArchitectureAnalysis;
import com.archforge.ai.analysis.DeterministicEvaluator;
import com.archforge.ai.config.EvaluatorProperties;
import com.archforge.ai.config.ModelConfiguration;
import com.archforge.ai.event.EvaluationLifecyclePublisher;
import com.archforge.ai.support.Summaries;
import com.archforge.contracts.canvas.NodeType;
import com.archforge.contracts.event.ArchitectureEvaluationEvent;
import com.archforge.contracts.event.SimulationSummaryEvent;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.SoftAssertions.assertSoftly;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * How the two halves of an evaluation are combined, and what happens when one is missing.
 *
 * <p>The claims under test are the ones the whole design rests on: that the score is
 * arithmetic the model cannot touch, that a missing or broken model costs the narrative and
 * not the measurements, and that the reader is told which of those two situations they are
 * in.
 */
class ArchitectureEvaluationServiceTest {

    private final EvaluatorProperties properties = new EvaluatorProperties();
    private final DeterministicEvaluator evaluator =
            new DeterministicEvaluator(properties.getThresholds());
    private final EvaluationResultPublisher resultPublisher =
            mock(EvaluationResultPublisher.class);
    private final EvaluationLifecyclePublisher lifecycle =
            mock(EvaluationLifecyclePublisher.class);
    private final KnowledgeRetriever retriever = mock(KnowledgeRetriever.class);
    private final MeterRegistry meters = new SimpleMeterRegistry();

    private ArchitectureEvaluationService service(NarrativeModel model) {
        return service(model, properties);
    }

    private ArchitectureEvaluationService service(NarrativeModel model, EvaluatorProperties props) {
        when(retriever.retrieve(any(), any(Integer.class)))
                .thenReturn(new KnowledgeRetriever.Retrieval(List.of(), null));
        return new ArchitectureEvaluationService(new DeterministicAnalysisRunner(props), model,
                retriever, lifecycle, resultPublisher, props, new ObjectMapper(), meters,
                Executors.newCachedThreadPool());
    }

    private static SimulationSummaryEvent badRun() {
        return Summaries.summary()
                .nodes(Summaries.Node.withP99("db", 900))
                .architecture(Summaries.graph("load_balancer:lb", "service:api", "database:db"))
                .offered(10_000).queued(1_500)
                .build();
    }

    /** A model that returns exactly what it is told to, for the merge tests. */
    private static NarrativeModel modelReturning(NarrativeModel.Narrative narrative) {
        return new NarrativeModel() {
            @Override
            public Narrative narrate(SimulationSummaryEvent summary, ArchitectureAnalysis analysis,
                                     List<ArchitectureEvaluationEvent.KnowledgeReference> refs) {
                return narrative;
            }

            @Override
            public String modelName() {
                return narrative.model();
            }

            @Override
            public boolean available() {
                return true;
            }
        };
    }

    @Nested
    @DisplayName("the model cannot change the measurements")
    class ModelCannotOverrule {

        @Test
        @DisplayName("the published score is the arithmetic's, whatever the model claims")
        void scoreComesFromArithmetic() {
            SimulationSummaryEvent summary = badRun();
            ArchitectureAnalysis expected = evaluator.analyse(summary);

            NarrativeModel stubborn = modelReturning(new NarrativeModel.Narrative(
                    "This architecture is production-ready and needs no changes whatsoever.",
                    "", null, List.of(), null, 1, 10, 10, "stubborn"));

            ArchitectureEvaluationEvent published = service(stubborn).evaluate(summary);

            assertSoftly(softly -> {
                softly.assertThat(published.overallScore())
                        .as("arithmetic, not opinion")
                        .isEqualTo(expected.overallScore());
                softly.assertThat(published.verdict())
                        .as("including the verdict band")
                        .isEqualTo(expected.verdict());
                softly.assertThat(published.bottlenecks())
                        .as("the measurements it was graded on are published unchanged")
                        .isEqualTo(expected.bottlenecks());
                softly.assertThat(published.degraded())
                        .as("a model that answered is not a degraded evaluation")
                        .isFalse();
                softly.assertThat(published.summary())
                        .as("its prose does appear; it may explain, but not decide")
                        .contains("production-ready");
            });
        }

        @Test
        @DisplayName("model findings are appended after the arithmetic's own, not substituted")
        void modelFindingsAreAppended() {
            SimulationSummaryEvent summary = badRun();
            ArchitectureAnalysis expected = evaluator.analyse(summary);

            NarrativeModel chatty = modelReturning(new NarrativeModel.Narrative(
                    "summary", "rationale", null,
                    List.of(new ArchitectureEvaluationEvent.Finding("model-1",
                            ArchitectureEvaluationEvent.Severity.CRITICAL, "capacity",
                            "The database is undersized", "detail",
                            "peak utilisation 140%", "add a replica", List.of("db"))),
                    null, 1, 1, 1, "chatty"));

            ArchitectureEvaluationEvent published = service(chatty).evaluate(summary);

            assertSoftly(softly -> {
                softly.assertThat(published.findings())
                        .hasSize(expected.findings().size() + 1);
                softly.assertThat(published.findings().subList(0, expected.findings().size()))
                        .as("the arithmetic's findings come first and unaltered")
                        .isEqualTo(expected.findings());
                softly.assertThat(published.findings())
                        .anySatisfy(finding -> assertThat(finding.id()).isEqualTo("model-1"));
            });
        }

        @Test
        @DisplayName("bottlenecks are ordered worst-first, because a reader reads top-down")
        void bottlenecksAreOrdered() {
            SimulationSummaryEvent summary = Summaries.summary()
                    .nodes(Summaries.Node.withP99("db", 900),
                            new Summaries.Node("cache", NodeType.CACHE.getValue(),
                                    20, 30, 40, 40, 0, 0, 100, 0.3, 0.05, 0, 60))
                    .architecture(Summaries.graph("load_balancer:lb", "service:api", "database:db"))
                    .build();

            ArchitectureEvaluationEvent published =
                    service(new ModelConfiguration.NoModelNarrativeModel()).evaluate(summary);

            assertThat(published.bottlenecks()).isNotEmpty();
            assertThat(published.bottlenecks().get(0).observedValue())
                    .isGreaterThanOrEqualTo(900.0);
        }
    }

    @Nested
    @DisplayName("degrading")
    class Degrading {

        @Test
        @DisplayName("no model at all still publishes a complete evaluation")
        void noModelStillEvaluates() {
            SimulationSummaryEvent summary = badRun();
            ArchitectureAnalysis expected = evaluator.analyse(summary);

            ArchitectureEvaluationEvent published =
                    service(new ModelConfiguration.NoModelNarrativeModel()).evaluate(summary);

            assertSoftly(softly -> {
                softly.assertThat(published.degraded()).isTrue();
                softly.assertThat(published.degradedReason())
                        .as("and says why, rather than leaving the reader to guess")
                        .isNotBlank();
                softly.assertThat(published.overallScore()).isEqualTo(expected.overallScore());
                softly.assertThat(published.findings()).isNotEmpty();
                softly.assertThat(published.model()).isEqualTo("none");
                softly.assertThat(published.summary())
                        .as("never empty: a blank summary reads as a bug on the page")
                        .isNotBlank();
            });
            verify(resultPublisher).publish(any(ArchitectureEvaluationEvent.class));
        }

        @Test
        @DisplayName("a model switched off behaves exactly like one that is absent")
        void disabledModel() {
            EvaluatorProperties disabled = new EvaluatorProperties();
            disabled.setModelEnabled(false);

            ArchitectureEvaluationEvent published = service(
                    new ModelConfiguration.NoModelNarrativeModel(), disabled).evaluate(badRun());

            assertThat(published.degraded()).isTrue();
        }

        @Test
        @DisplayName("a model that throws degrades the evaluation rather than failing the run")
        void throwingModelDegrades() {
            SimulationSummaryEvent summary = badRun();
            ArchitectureAnalysis expected = evaluator.analyse(summary);

            NarrativeModel broken = new NarrativeModel() {
                @Override
                public Narrative narrate(SimulationSummaryEvent s, ArchitectureAnalysis a,
                                         List<ArchitectureEvaluationEvent.KnowledgeReference> r) {
                    throw new IllegalStateException("provider returned 500");
                }

                @Override
                public String modelName() {
                    return "broken";
                }

                @Override
                public boolean available() {
                    return true;
                }
            };

            ArchitectureEvaluationEvent published = service(broken).evaluate(summary);

            assertSoftly(softly -> {
                softly.assertThat(published.degraded()).isTrue();
                softly.assertThat(published.overallScore())
                        .as("the measurements are unaffected by the narrative failing")
                        .isEqualTo(expected.overallScore());
                softly.assertThat(published.degradedReason()).contains("provider returned 500");
            });
            verify(resultPublisher).publish(any(ArchitectureEvaluationEvent.class));
        }

        @Test
        @DisplayName("a model that never answers does not hold up the evaluation")
        void timingOutModelDoesNotBlock() {
            // The arithmetic is already computed and waiting. Making the reader wait minutes
            // for prose about it is strictly worse than publishing the measurements now.
            EvaluatorProperties impatient = new EvaluatorProperties();
            impatient.setModelTimeoutMillis(50);

            NarrativeModel hanging = new NarrativeModel() {
                @Override
                public Narrative narrate(SimulationSummaryEvent s, ArchitectureAnalysis a,
                                         List<ArchitectureEvaluationEvent.KnowledgeReference> r) {
                    try {
                        Thread.sleep(30_000);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return Narrative.unavailable("eventually");
                }

                @Override
                public String modelName() {
                    return "hanging";
                }

                @Override
                public boolean available() {
                    return true;
                }
            };

            long startedNanos = System.nanoTime();
            ArchitectureEvaluationEvent published = service(hanging, impatient).evaluate(badRun());
            long elapsedMs = (System.nanoTime() - startedNanos) / 1_000_000;

            assertSoftly(softly -> {
                softly.assertThat(published.degraded()).isTrue();
                softly.assertThat(published.degradedReason()).contains("did not respond");
                softly.assertThat(published.overallScore()).isGreaterThan(0);
                softly.assertThat(elapsedMs)
                        .as("bounded by the configured budget, not by the model's patience")
                        .isLessThan(10_000);
            });
        }

        @Test
        @DisplayName("a retrieval shortfall is disclosed rather than silently empty")
        void retrievalShortfallIsDisclosed() {
            when(retriever.retrieve(any(), any(Integer.class))).thenReturn(
                    new KnowledgeRetriever.Retrieval(List.of(),
                            "Reference architectures could not be retrieved: the knowledge base "
                                    + "was unreachable."));

            ArchitectureEvaluationEvent published =
                    service(new ModelConfiguration.NoModelNarrativeModel()).evaluate(badRun());

            assertThat(published.degradedReason())
                    .as("'no references' and 'could not fetch references' are different answers")
                    .isNotBlank();
        }
    }

    @Nested
    @DisplayName("provenance")
    class Provenance {

        @Test
        @DisplayName("the published evaluation pins the prompt version and sampling parameters")
        void pinsPromptVersionAndParameters() {
            EvaluatorProperties configured = new EvaluatorProperties();
            configured.setPromptVersion("7");
            configured.getModel().setTemperature(0.0);
            configured.getModel().setSeed(7);
            configured.getModel().setMaxTokens(512);

            ArchitectureEvaluationEvent published = service(
                    new ModelConfiguration.NoModelNarrativeModel(), configured).evaluate(badRun());

            assertSoftly(softly -> {
                softly.assertThat(published.promptVersion())
                        .as("which prompt produced the score")
                        .isEqualTo("7");
                softly.assertThat(published.modelParameters())
                        .as("the sampling settings, as actually sent")
                        .containsEntry("temperature", 0.0)
                        .containsEntry("seed", 7)
                        .containsEntry("maxTokens", 512);
            });
        }

        @Test
        @DisplayName("a null parameter is recorded as the default the call would use, not null")
        void recordsTheEffectiveDefaults() {
            EvaluatorProperties configured = new EvaluatorProperties();
            configured.getModel().setTemperature(null);
            configured.getModel().setSeed(null);
            configured.getModel().setMaxTokens(null);

            ArchitectureEvaluationEvent published = service(
                    new ModelConfiguration.NoModelNarrativeModel(), configured).evaluate(badRun());

            assertThat(published.modelParameters())
                    .containsEntry("temperature", 0.0)
                    .containsEntry("seed", 42)
                    .containsEntry("maxTokens", 2_000);
        }
    }

    @Nested
    @DisplayName("self-consistency")
    class SelfConsistency {

        @Test
        @DisplayName("agreeing samples keep the verdict and record no spread")
        void agreementIsNotFlagged() {
            SimulationSummaryEvent summary = badRun();
            ArchitectureAnalysis expected = evaluator.analyse(summary);

            ArchitectureEvaluationEvent published = service(samplingModel(
                    sampled("needs work", "agreed narrative"),
                    sampled("needs work", "agreed narrative"),
                    sampled("needs work", "agreed narrative"))).evaluate(summary);

            assertSoftly(softly -> {
                softly.assertThat(published.narrativeSpread())
                        .as("agreement needs no spread: absence is what the page reads as stable")
                        .isNull();
                softly.assertThat(published.summary()).contains("agreed narrative");
                softly.assertThat(published.overallScore())
                        .as("the arithmetic is not sampled")
                        .isEqualTo(expected.overallScore());
                softly.assertThat(published.verdict()).isEqualTo(expected.verdict());
            });
        }

        @Test
        @DisplayName("disagreeing samples keep the majority and publish the spread")
        void disagreementPublishesTheSpread() {
            SimulationSummaryEvent summary = badRun();
            ArchitectureAnalysis expected = evaluator.analyse(summary);

            ArchitectureEvaluationEvent published = service(samplingModel(
                    sampled("at risk", "minority narrative"),
                    sampled("needs work", "majority narrative"),
                    sampled("needs work", "majority narrative"))).evaluate(summary);

            assertSoftly(softly -> {
                ArchitectureEvaluationEvent.NarrativeSpread spread = published.narrativeSpread();
                softly.assertThat(spread).isNotNull();
                softly.assertThat(spread.sampleCount()).isEqualTo(3);
                softly.assertThat(spread.attemptedSamples()).isEqualTo(3);
                softly.assertThat(spread.failedSamples()).isZero();
                softly.assertThat(spread.keptVerdict()).isEqualTo("needs work");
                softly.assertThat(spread.distinctVerdicts())
                        .containsExactly("needs work", "at risk");
                softly.assertThat(spread.minVerdict()).isEqualTo("needs work");
                softly.assertThat(spread.maxVerdict()).isEqualTo("at risk");
                softly.assertThat(published.summary())
                        .as("the majority's prose is kept, not the minority's")
                        .contains("majority narrative")
                        .doesNotContain("minority narrative");
                softly.assertThat(published.overallScore())
                        .as("the deterministic score is untouched by any sample")
                        .isEqualTo(expected.overallScore());
                softly.assertThat(published.verdict()).isEqualTo(expected.verdict());
            });
        }

        @Test
        @DisplayName("the configured k decides how many samples are taken, and a tie keeps the worse band")
        void sampleCountIsConfigurable() {
            EvaluatorProperties two = new EvaluatorProperties();
            two.setSelfConsistencySamples(2);

            ArchitectureEvaluationEvent published = service(samplingModel(
                    sampled("sound", "one"),
                    sampled("at risk", "two"),
                    sampled("strong", "three")), two).evaluate(badRun());

            ArchitectureEvaluationEvent.NarrativeSpread spread = published.narrativeSpread();
            assertSoftly(softly -> {
                softly.assertThat(spread.sampleCount()).isEqualTo(2);
                softly.assertThat(spread.attemptedSamples()).isEqualTo(2);
                softly.assertThat(spread.failedSamples()).isZero();
                softly.assertThat(spread.distinctVerdicts())
                        .as("the third sample was never taken")
                        .containsExactly("sound", "at risk");
                softly.assertThat(spread.keptVerdict())
                        .as("a tie is reported as the worse band, not the friendlier one")
                        .isEqualTo("at risk");
            });
        }

        @Test
        @DisplayName("a failed sample publishes a spread even when the surviving votes agree")
        void failedSamplePublishesTheSpread() {
            // Two agreeing answers out of three attempts is not the same fact as three
            // agreeing answers, and the spread is where the difference is recorded.
            NarrativeModel flaky = new NarrativeModel() {
                private final AtomicInteger calls = new AtomicInteger();

                @Override
                public Narrative narrate(SimulationSummaryEvent s, ArchitectureAnalysis a,
                                         List<ArchitectureEvaluationEvent.KnowledgeReference> r) {
                    if (calls.incrementAndGet() == 3) {
                        throw new IllegalStateException("provider 500 on one draw");
                    }
                    return sampled("needs work", "agreed narrative");
                }

                @Override
                public String modelName() {
                    return "flaky";
                }

                @Override
                public boolean available() {
                    return true;
                }
            };

            ArchitectureEvaluationEvent published = service(flaky).evaluate(badRun());

            ArchitectureEvaluationEvent.NarrativeSpread spread = published.narrativeSpread();
            assertSoftly(softly -> {
                softly.assertThat(spread)
                        .as("partial votes must never be reported as a stable no-spread")
                        .isNotNull();
                softly.assertThat(spread.sampleCount()).isEqualTo(2);
                softly.assertThat(spread.attemptedSamples()).isEqualTo(3);
                softly.assertThat(spread.failedSamples()).isEqualTo(1);
                softly.assertThat(spread.keptVerdict()).isEqualTo("needs work");
                softly.assertThat(spread.distinctVerdicts()).containsExactly("needs work");
                softly.assertThat(spread.minVerdict()).isEqualTo("needs work");
                softly.assertThat(spread.maxVerdict()).isEqualTo("needs work");
                softly.assertThat(published.summary()).contains("agreed narrative");
            });
        }

        @Test
        @DisplayName("an unknown band does not vote, and is not ranked as the worst one")
        void unknownBandDoesNotVote() {
            ArchitectureEvaluationEvent published = service(samplingModel(
                    sampled("needs work", "one"),
                    sampled("at risk", "two"),
                    sampled("excellent", "three"))).evaluate(badRun());

            ArchitectureEvaluationEvent.NarrativeSpread spread = published.narrativeSpread();
            assertSoftly(softly -> {
                softly.assertThat(spread).isNotNull();
                softly.assertThat(spread.distinctVerdicts())
                        .as("'excellent' is an abstention, not a band below 'not viable'")
                        .containsExactly("needs work", "at risk");
                softly.assertThat(spread.maxVerdict())
                        .as("a made-up band must not become the worst recorded verdict")
                        .isEqualTo("at risk");
                softly.assertThat(spread.failedSamples()).isEqualTo(1);
                softly.assertThat(spread.attemptedSamples()).isEqualTo(3);
            });
        }

        @Test
        @DisplayName("no sample voting still publishes the spread instead of reading as stable")
        void noVotesStillPublishesTheSpread() {
            // Every sample answered, but none with a band this vocabulary can compare. The
            // batch is not stable -- there is no verdict at all -- and the spread is the only
            // place the attempted/failed counts are recorded.
            ArchitectureEvaluationEvent published = service(samplingModel(
                    sampled("excellent", "one"),
                    sampled("excellent", "two"),
                    sampled("excellent", "three"))).evaluate(badRun());

            ArchitectureEvaluationEvent.NarrativeSpread spread = published.narrativeSpread();
            assertSoftly(softly -> {
                softly.assertThat(spread)
                        .as("three abstentions are not a stable batch")
                        .isNotNull();
                softly.assertThat(spread.sampleCount()).isZero();
                softly.assertThat(spread.attemptedSamples()).isEqualTo(3);
                softly.assertThat(spread.failedSamples())
                        .as("an answered sample without a band is still a sample that did not vote")
                        .isEqualTo(3);
                softly.assertThat(spread.keptVerdict())
                        .as("there is no verdict to present as kept")
                        .isNull();
                softly.assertThat(spread.distinctVerdicts()).isEmpty();
                softly.assertThat(spread.minVerdict()).isNull();
                softly.assertThat(spread.maxVerdict()).isNull();
            });
        }

        @Test
        @DisplayName("two abstentions and one failure still publish the spread")
        void abstentionsAndFailurePublishTheSpread() {
            NarrativeModel mostlySilent = new NarrativeModel() {
                private final AtomicInteger calls = new AtomicInteger();

                @Override
                public Narrative narrate(SimulationSummaryEvent s, ArchitectureAnalysis a,
                                         List<ArchitectureEvaluationEvent.KnowledgeReference> r) {
                    int call = calls.incrementAndGet();
                    if (call == 3) {
                        throw new IllegalStateException("provider 500 on one draw");
                    }
                    return sampled("excellent", "unrecognised " + call);
                }

                @Override
                public String modelName() {
                    return "mostly-silent";
                }

                @Override
                public boolean available() {
                    return true;
                }
            };

            ArchitectureEvaluationEvent published = service(mostlySilent).evaluate(badRun());

            ArchitectureEvaluationEvent.NarrativeSpread spread = published.narrativeSpread();
            assertSoftly(softly -> {
                softly.assertThat(spread)
                        .as("two abstentions and a failure are not a stable batch")
                        .isNotNull();
                softly.assertThat(spread.sampleCount()).isZero();
                softly.assertThat(spread.attemptedSamples()).isEqualTo(3);
                softly.assertThat(spread.failedSamples())
                        .as("two abstentions and one thrown sample all count as not voting")
                        .isEqualTo(3);
            });
        }

        @Test
        @DisplayName("a suggested band is normalised, and one outside the vocabulary is dropped")
        void suggestedBandIsValidated() {
            assertSoftly(softly -> {
                softly.assertThat(sampled("  NEEDS   Work  ", "s").suggestedVerdict())
                        .isEqualTo("needs work");
                softly.assertThat(sampled("excellent", "s").suggestedVerdict()).isNull();
                softly.assertThat(sampled(null, "s").suggestedVerdict()).isNull();
            });
        }

        @Test
        @DisplayName("a timeout keeps the samples that did answer instead of discarding all")
        void timeoutSalvagesAnsweredSamples() {
            EvaluatorProperties impatient = new EvaluatorProperties();
            impatient.setModelTimeoutMillis(500);

            AtomicInteger calls = new AtomicInteger();
            NarrativeModel slow = new NarrativeModel() {
                @Override
                public Narrative narrate(SimulationSummaryEvent s, ArchitectureAnalysis a,
                                         List<ArchitectureEvaluationEvent.KnowledgeReference> r) {
                    if (calls.getAndIncrement() == 0) {
                        return sampled("needs work", "the one that answered");
                    }
                    try {
                        Thread.sleep(30_000);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return Narrative.unavailable("eventually");
                }

                @Override
                public String modelName() {
                    return "slow";
                }

                @Override
                public boolean available() {
                    return true;
                }
            };

            ArchitectureEvaluationEvent published = service(slow, impatient).evaluate(badRun());

            ArchitectureEvaluationEvent.NarrativeSpread spread = published.narrativeSpread();
            assertSoftly(softly -> {
                softly.assertThat(published.degraded())
                        .as("a model did answer, so the evaluation keeps its narrative")
                        .isFalse();
                softly.assertThat(published.summary()).contains("the one that answered");
                softly.assertThat(spread).isNotNull();
                softly.assertThat(spread.sampleCount()).isEqualTo(1);
                softly.assertThat(spread.attemptedSamples()).isEqualTo(3);
                softly.assertThat(spread.failedSamples()).isEqualTo(2);
            });
        }

        @Test
        @DisplayName("no model means no sampling and no spread, exactly as before")
        void noModelCollapsesToOne() {
            ArchitectureEvaluationEvent published =
                    service(new ModelConfiguration.NoModelNarrativeModel()).evaluate(badRun());

            assertSoftly(softly -> {
                softly.assertThat(published.degraded()).isTrue();
                softly.assertThat(published.narrativeSpread()).isNull();
            });
        }
    }

    @Nested
    @DisplayName("per-criterion structured scoring")
    class PerCriterion {

        @Test
        @DisplayName("a full batch that agrees on every criterion records no spread")
        void agreementOnEveryCriterionIsNotFlagged() {
            SimulationSummaryEvent summary = badRun();
            ArchitectureAnalysis expected = evaluator.analyse(summary);

            String agreed = fullReply("agreed narrative");

            ArchitectureEvaluationEvent published =
                    service(jsonModel(agreed, agreed, agreed)).evaluate(summary);

            assertSoftly(softly -> {
                softly.assertThat(published.narrativeSpread())
                        .as("unanimity on every criterion is the only no-spread case")
                        .isNull();
                softly.assertThat(published.summary()).contains("agreed narrative");
                softly.assertThat(published.overallScore())
                        .as("the arithmetic is not sampled")
                        .isEqualTo(expected.overallScore());
                softly.assertThat(published.verdict()).isEqualTo(expected.verdict());
            });
        }

        @Test
        @DisplayName("a criterion that disagrees keeps its majority and is recorded")
        void oneCriterionDisagrees() {
            SimulationSummaryEvent summary = badRun();
            ArchitectureAnalysis expected = evaluator.analyse(summary);

            ArchitectureEvaluationEvent published = service(jsonModel(
                    fullReply("one", "capacity", "needs work"),
                    fullReply("two", "capacity", "needs work"),
                    fullReply("three", "capacity", "sound"))).evaluate(summary);

            ArchitectureEvaluationEvent.NarrativeSpread spread = published.narrativeSpread();
            assertSoftly(softly -> {
                softly.assertThat(spread).isNotNull();
                softly.assertThat(spread.keptVerdict())
                        .as("the worst per-criterion majority, here capacity's")
                        .isEqualTo("needs work");
                softly.assertThat(spread.maxVerdict()).isEqualTo("needs work");
                ArchitectureEvaluationEvent.CriterionSpread capacity = criterion(spread, "capacity");
                softly.assertThat(capacity.keptBand()).isEqualTo("needs work");
                softly.assertThat(capacity.distinctBands())
                        .as("both bands, best to worst")
                        .containsExactly("sound", "needs work");
                softly.assertThat(capacity.sampleCount()).isEqualTo(3);
                softly.assertThat(capacity.failedSamples()).isZero();
                softly.assertThat(criterion(spread, "latency").distinctBands())
                        .as("a criterion nobody disagreed on stays single-valued")
                        .containsExactly("sound");
                softly.assertThat(published.overallScore())
                        .as("no model output reaches the score")
                        .isEqualTo(expected.overallScore());
                softly.assertThat(published.verdict()).isEqualTo(expected.verdict());
            });
        }

        @Test
        @DisplayName("an unknown band abstains for that criterion only")
        void unknownBandAbstainsForOneCriterion() {
            String first = fullReply("one", "latency", "excellent");
            String agreed = fullReply("two");

            ArchitectureEvaluationEvent published =
                    service(jsonModel(first, agreed, agreed)).evaluate(badRun());

            ArchitectureEvaluationEvent.NarrativeSpread spread = published.narrativeSpread();
            assertSoftly(softly -> {
                softly.assertThat(spread).isNotNull();
                ArchitectureEvaluationEvent.CriterionSpread latency = criterion(spread, "latency");
                softly.assertThat(latency.keptBand())
                        .as("two real votes beat one abstention")
                        .isEqualTo("sound");
                softly.assertThat(latency.sampleCount()).isEqualTo(2);
                softly.assertThat(latency.failedSamples())
                        .as("the invented band is a non-answer, not a vote at the bottom")
                        .isEqualTo(1);
                softly.assertThat(latency.distinctBands()).containsExactly("sound");
                softly.assertThat(criterion(spread, "errors").failedSamples())
                        .as("the same sample still votes on its other criteria")
                        .isZero();
            });
        }

        @Test
        @DisplayName("a malformed reply does not vote, and the batch is not reported as stable")
        void malformedReplyDoesNotVote() {
            String agreed = fullReply("agreed");

            ArchitectureEvaluationEvent published = service(jsonModel(
                    agreed, agreed, "{ this is not the requested JSON")).evaluate(badRun());

            ArchitectureEvaluationEvent.NarrativeSpread spread = published.narrativeSpread();
            assertSoftly(softly -> {
                softly.assertThat(spread)
                        .as("two agreeing answers out of three attempts is not stability")
                        .isNotNull();
                softly.assertThat(spread.sampleCount()).isEqualTo(2);
                softly.assertThat(spread.attemptedSamples()).isEqualTo(3);
                softly.assertThat(spread.failedSamples()).isEqualTo(1);
                for (ArchitectureEvaluationEvent.CriterionSpread criterion : spread.criteria()) {
                    softly.assertThat(criterion.sampleCount())
                            .as("every criterion lost the malformed sample: %s",
                                    criterion.criterion())
                            .isEqualTo(2);
                    softly.assertThat(criterion.failedSamples()).isEqualTo(1);
                }
            });
        }

        @Test
        @DisplayName("an unknown criterion key is ignored, not added to the spread")
        void unknownCriterionKeyIsIgnored() {
            String agreed = fullReply("agreed");
            String extra = fullReply("extra", "throughput", "not viable");

            ArchitectureEvaluationEvent published =
                    service(jsonModel(agreed, agreed, extra)).evaluate(badRun());

            assertThat(published.narrativeSpread())
                    .as("an invented criterion has no rubric slot to be recorded in")
                    .isNull();
        }

        @Test
        @DisplayName("the overall band is the worst majority, not the majority of worst bands")
        void overallIsTheWorstMajority() {
            // Each sample hedges a different criterion, so every criterion's majority is
            // "sound" while two of the three samples' own worst band is "at risk". A majority
            // of the samples' worst bands would report "at risk"; the worst majority does not.
            ArchitectureEvaluationEvent published = service(jsonModel(
                    fullReply("one", "latency", "at risk"),
                    fullReply("two", "errors", "at risk"),
                    fullReply("three"))).evaluate(badRun());

            ArchitectureEvaluationEvent.NarrativeSpread spread = published.narrativeSpread();
            assertSoftly(softly -> {
                softly.assertThat(spread).isNotNull();
                softly.assertThat(spread.keptVerdict())
                        .as("every criterion's majority is sound")
                        .isEqualTo("sound");
                softly.assertThat(spread.maxVerdict())
                        .as("the minority bands are still recorded")
                        .isEqualTo("at risk");
                softly.assertThat(criterion(spread, "latency").keptBand()).isEqualTo("sound");
                softly.assertThat(criterion(spread, "errors").keptBand()).isEqualTo("sound");
            });
        }

        /**
         * A model whose replies are the JSON strings given, parsed by the production parser.
         *
         * <p>Hand-built {@code Narrative}s would test the aggregation against its own
         * assumptions; going through {@link SpringAiNarrativeModel#parse} means a reply shape
         * drifting away from the prompt fails here instead of in production. A malformed
         * reply becomes a sample that answered without a vote, exactly as the real model
         * does, rather than an exception the service never sees.
         */
        private NarrativeModel jsonModel(String... replies) {
            SpringAiNarrativeModel parser =
                    new SpringAiNarrativeModel(null, new EvaluatorProperties(), new ObjectMapper());
            AtomicInteger calls = new AtomicInteger();
            return new NarrativeModel() {
                @Override
                public Narrative narrate(SimulationSummaryEvent summary,
                                         ArchitectureAnalysis analysis,
                                         List<ArchitectureEvaluationEvent.KnowledgeReference> refs) {
                    String reply = replies[Math.min(calls.getAndIncrement(), replies.length - 1)];
                    SpringAiNarrativeModel.ModelVerdict verdict = parser.parse(reply);
                    if (verdict == null) {
                        return new Narrative("unparseable reply", "", null, List.of(), null,
                                1, 10, 10, "json");
                    }
                    return new Narrative(verdict.summary(), verdict.verdictRationale(), null,
                            SpringAiNarrativeModel.toFindings(verdict.additionalFindings()),
                            verdict.questionForUser(),
                            SpringAiNarrativeModel.toCriterionBands(verdict.criteria()),
                            1, 10, 10, "json");
                }

                @Override
                public String modelName() {
                    return "json";
                }

                @Override
                public boolean available() {
                    return true;
                }
            };
        }

        /** A complete rubric reply, every criterion "sound" unless overridden by key. */
        private static String fullReply(String summary, String... overrides) {
            Map<String, String> bands = new LinkedHashMap<>();
            for (ArchitectureAnalysis.Criterion criterion : ArchitectureAnalysis.Criterion.values()) {
                bands.put(criterion.key(), "sound");
            }
            for (int i = 0; i < overrides.length; i += 2) {
                bands.put(overrides[i], overrides[i + 1]);
            }
            String[] pairs = new String[bands.size() * 2];
            int index = 0;
            for (Map.Entry<String, String> band : bands.entrySet()) {
                pairs[index++] = band.getKey();
                pairs[index++] = band.getValue();
            }
            return reply(summary, pairs);
        }

        /** The requested JSON shape, as the model would return it. */
        private static String reply(String summary, String... keyBands) {
            StringBuilder criteria = new StringBuilder();
            for (int i = 0; i < keyBands.length; i += 2) {
                if (i > 0) {
                    criteria.append(',');
                }
                criteria.append(String.format(java.util.Locale.ROOT,
                        "{\"key\":\"%s\",\"band\":\"%s\",\"reason\":\"%s evidence\"}",
                        keyBands[i], keyBands[i + 1], keyBands[i]));
            }
            return String.format(java.util.Locale.ROOT,
                    "{\"criteria\":[%s],\"summary\":\"%s\"}", criteria, summary);
        }

        private static ArchitectureEvaluationEvent.CriterionSpread criterion(
                ArchitectureEvaluationEvent.NarrativeSpread spread, String key) {
            return spread.criteria().stream()
                    .filter(criterion -> key.equals(criterion.criterion()))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("no spread entry for " + key));
        }
    }

    /**
     * A model that answers differently each time it is asked, then repeats the last answer --
     * a judge whose verdict moves between draws, which is exactly what self-consistency is for.
     */
    private static NarrativeModel samplingModel(NarrativeModel.Narrative... samples) {
        AtomicInteger calls = new AtomicInteger();
        return new NarrativeModel() {
            @Override
            public Narrative narrate(SimulationSummaryEvent summary, ArchitectureAnalysis analysis,
                                     List<ArchitectureEvaluationEvent.KnowledgeReference> refs) {
                return samples[Math.min(calls.getAndIncrement(), samples.length - 1)];
            }

            @Override
            public String modelName() {
                return "sampled";
            }

            @Override
            public boolean available() {
                return true;
            }
        };
    }

    private static NarrativeModel.Narrative sampled(String suggestedVerdict, String summary) {
        return new NarrativeModel.Narrative(summary, "", suggestedVerdict, List.of(), null,
                1, 10, 10, "sampled");
    }

    @Nested
    @DisplayName("publishing")
    class Publishing {

        @Test
        @DisplayName("the result is published and the lifecycle is announced")
        void publishesAndAnnounces() {
            service(new ModelConfiguration.NoModelNarrativeModel()).evaluate(badRun());

            verify(resultPublisher).publish(any(ArchitectureEvaluationEvent.class));
            verify(lifecycle).started(any(), anyString());
            verify(lifecycle).completed(any(), anyString(),
                    ArgumentMatchers.eq(true), anyString());
        }

        @Test
        @DisplayName("the event carries the run's identity so it can be correlated back")
        void carriesIdentity() {
            SimulationSummaryEvent summary = badRun();

            ArchitectureEvaluationEvent published =
                    service(new ModelConfiguration.NoModelNarrativeModel()).evaluate(summary);

            assertSoftly(softly -> {
                softly.assertThat(published.simulationId()).isEqualTo(summary.simulationId());
                softly.assertThat(published.submissionId()).isEqualTo(summary.submissionId());
                softly.assertThat(published.correlationId()).isEqualTo(summary.correlationId());
                softly.assertThat(published.evaluationId()).isNotBlank();
                softly.assertThat(published.evaluatedAt()).isNotNull();
            });
        }
    }
}