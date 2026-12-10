# Making the evaluation consistent

The problem: the same submitted design can score 50 one run and 60 the next.
A number that moves without the design moving is not a measurement.

## Where the variance can come from

1. The model's sampling (temperature, unstated prompt changes, context order).
2. A holistic score asked for in one shot, where each criterion is weighed
   implicitly and differently every time.
3. No fixed reference: nothing says what a 50 or a 60 means.
4. No memory of what the last run said, so drift is invisible.

## What this codebase already does

`DeterministicEvaluator` computes the score arithmetically from the simulation
telemetry: latency, error rate, saturation, completion, backlog, accounting.
The model is used for narrative only and cannot overrule the arithmetic --
there are tests named for that (`ArchitectureEvaluationServiceTest.ModelCannotOverrule`).
That is the strongest consistency measure available: a score that is a
function of measured inputs cannot vary between runs.

## Practices to add, in order

| # | Practice | Why it removes variance | Where it lands |
| --- | --- | --- | --- |
| 1 | Pin the model, prompt version and parameters in the stored evaluation | An unexplained 50-vs-60 is usually a different prompt or model, not luck | `evaluations.model` already exists; add `prompt_version` |
| 2 | Structured output: one score per rubric criterion, each with its evidence | Decomposed judgements agree far more than one holistic number | evaluator prompt + typed JSON reply + `NarrativeSpread.criteria` -- one band per deterministic criterion, majority across samples |
| 3 | Temperature 0 and a fixed seed where the provider supports it | Removes the sampling difference between identical runs | evaluator configuration -- temperature only, no seed |
| 4 | Self-consistency for anything the model decides: sample k=3, require agreement, report the spread | Disagreement becomes visible instead of averaged away | evaluator service |
| 5 | Golden set: reference designs with expected scores and tolerances, run as a regression gate | Catches drift when a prompt or model changes | `DeterministicEvaluatorGoldenSetTest`, fixtures built inline with `Summaries` |
| 6 | Agreement metrics against human labels (exact agreement, Cohen's kappa) | Says whether the judge agrees with people, not just with itself | `AgreementMetrics` utility + CLI; no report wired, no human labels yet |
| 7 | Store the spread and flag unstable evaluations | A 50/60 split is shown as unstable, not rounded to one number | `evaluations.warnings` |
| 8 | Anchor the scale: labelled examples per score band and a calibration check against human labels | A 60 means something fixed instead of drifting with the model | golden set + evaluation report |

## Plan

- **P0** done: this document.
- **P1** done: golden set + regression test -- a handful of telemetry inputs with
  the deterministic score each must produce, and a tolerance gate.
- **P2** done, partial: prompt/model/parameter versioning stored with every
  evaluation. The prompt version is a manually bumped string, not a hash of the
  prompt; the model is stored as `"configured model"` when none is named; there is
  no seed and no model snapshot pin.
- **P3** partial: per-criterion typed output and self-consistency with a recorded
  spread are implemented; temperature is still 0.2 by default and no seed is sent.
- **P4** partial: agreement metrics exist as an unwired CLI and there are no human
  labels; the unstable flag is the UI reading the spread's presence.

P1 is the highest value first: it is a test, it runs without a model, and it
turns "the score changed" into a failing build.

## Research notes

Grounding for the practices above. Each note gives the technique, what it buys
and the failure it prevents; the number is the practice it supports. "(new)"
means the practice was not in the original list and is now #8 in the ranking.

- **#4 self-consistency.** Wang et al. (2022) sample several reasoning paths and
  keep the answer that survives the marginal vote instead of trusting one greedy
  path. For a judge the same move turns a score into a distribution: two samples
  at 60 and one at 50 is a spread to report, not noise to average away. It
  prevents a single lucky draw from being recorded as the score.
- **#2 rubric decomposition.** G-Eval (Liu et al., 2023) scores a text criterion
  by criterion with explicit reasoning steps and agrees with human raters more
  closely than a holistic prompt. Zheng et al. (2023) show why: judges carry
  position, verbosity and self-enhancement biases, which one number hides and
  per-criterion evidence exposes. It prevents a longer answer from winning on
  length alone.
- **#3 temperature 0 is not determinism.** Temperature and seed remove sampling
  variance, but inference can still differ across batch shapes and hardware;
  Thinking Machines Lab (2025, verify) documents this. Treat temperature 0 as the
  cheapest variance reduction and measure repeat-run agreement instead of
  assuming it. It prevents one temp-0 run from being treated as canonical.
- **#1 pin the judge.** A stored model snapshot, prompt hash, decoding parameters
  and judge code revision make a score reproducible and a delta attributable.
  This is ordinary ML configuration hygiene (Sculley et al., 2015): an unpinned
  judge changes silently when a provider retires a model alias. It prevents "the
  design got worse" from meaning "the model got swapped".
- **#5 golden set as a regression gate.** For the deterministic score the oracle
  is exact: stored telemetry in, expected arithmetic out. For the narrative,
  metamorphic testing (Chen et al., 1998) asserts relations that must hold -- the
  same design reworded scores the same within tolerance, strictly worse telemetry
  does not score better -- rather than one exact text, the frame the oracle
  problem survey (Barr et al., 2015) recommends when the expected output is
  unknown. It prevents silent judge drift and overfitting to a handful of golden
  scores.
- **#6 agreement with people, chance-corrected.** Raw agreement flatters a judge
  when most scores sit in one band. Cohen's kappa (1960) subtracts the agreement
  expected by chance, and Krippendorff's alpha extends the same idea to ordinal
  or multiple raters (verify exact scope). It prevents "90% agreement" from being
  reported when most of that was luck.
- **#7 report uncertainty, not just the point.** Measurement practice treats a
  result as a value plus an uncertainty (GUM, JCGM 100:2008). Storing the spread
  and flagging unstable evaluations is that rule applied to scores: 55 +/- 5 is
  honest, 55 is not. It prevents a 50/60 split from being rounded into one
  authoritative number.
- **#8 (new) calibration and anchoring.** The scale needs fixed reference points:
  labelled example designs showing what a 50 and a 60 look like, plus a
  calibration curve (Guo et al., 2017) checking whether designs scored 60 satisfy
  the human bar about 60% of the time. It prevents drift with no reference and
  turns the number into something a reader can interpret, not only compare.

## Sources

- Wang et al., *Self-Consistency Improves Chain of Thought Reasoning in Language
  Models*, 2022 (ICLR 2023).
- Zheng et al., *Judging LLM-as-a-Judge with MT-Bench and Chatbot Arena*, 2023
  (NeurIPS 2023 Datasets and Benchmarks).
- Liu et al., *G-Eval: NLG Evaluation using GPT-4 with Better Human Alignment*,
  2023.
- Cohen, *A coefficient of agreement for nominal scales*, 1960.
- Krippendorff, *Content Analysis: An Introduction to Its Methodology*, 1970
  (Krippendorff's alpha; verify edition).
- Chen, Cheung and Yiu, *Metamorphic Testing: A New Approach for Generating Next
  Test Cases*, 1998.
- Barr et al., *The Oracle Problem in Software Testing: A Survey*, IEEE TSE, 2015.
- Guo et al., *On Calibration of Modern Neural Networks*, 2017.
- Sculley et al., *Hidden Technical Debt in Machine Learning Systems*, 2015.
- JCGM 100:2008, *Guide to the Expression of Uncertainty in Measurement*.
- Thinking Machines Lab, *Defeating Nondeterminism in LLM Inference*, 2025
  (verify authors).

## Status

Where each practice stands today. "Partial" names the gap instead of implying
the practice is finished.

- **Deterministic score: done.** `DeterministicEvaluator` is arithmetic over the
  summary; the model cannot overrule it, and a golden set pins its numbers.
- **#1 pin the judge: done, partial.** Every evaluation stores `promptVersion`
  and `modelParameters` (temperature and maxTokens). The prompt version is a
  manually bumped configuration value (`EvaluatorProperties.promptVersion`), not
  a hash of the prompt; there is no seed and no model snapshot; and
  `SpringAiNarrativeModel.modelName()` records the literal `"configured model"`
  when no model name is configured, so the stored model is not always a real id.
- **#2 structured output: done in the evaluator, partial on presentation.** The
  reply is typed JSON and now carries one band per rubric criterion, not one
  holistic band. The rubric is `ArchitectureAnalysis.Criterion` -- the eight
  dimensions the deterministic evaluator scores (latency, errors, capacity,
  backlog, queueing, resilience, structure, observability) -- so the model and the
  arithmetic name the same things. Each entry has a `reason`, and validation is
  part of the type: an unknown key is dropped, an unknown band is an abstention
  for that criterion only, and a malformed reply votes on nothing. The k samples
  are aggregated per criterion (majority, ties to the worse band) and the overall
  suggested band is the worst of those majorities; `NarrativeSpread.criteria`
  records each criterion's majority, distinct bands and voted/failed counts. The
  gaps: these are bands, not numeric per-criterion scores (the one number stays
  the arithmetic's), the reasons are not persisted, and the design-service's
  `NarrativeSpreadView` does not expose the new `criteria` field yet.
- **#3 temperature 0 and a seed: not implemented.** The default temperature is
  0.2 (`EvaluatorProperties.Model.temperature`) and no seed is sent; the call
  sets temperature and max tokens only. Low temperature reduces sampling
  variance, it does not remove it.
- **#4 self-consistency: done.** k=3 by default, sampled in parallel under one
  timeout, majority kept, ties to the worse band. A spread is recorded whenever
  the bands differed *or* a sample did not vote, and it carries attempted and
  failed sample counts so a partial batch is never reported as stable.
- **#5 golden set: done, with inline fixtures.** The cases live in
  `DeterministicEvaluatorGoldenSetTest` as `Summaries` builders, not in a
  `src/test/resources/golden/` directory. Each case pins an exact score with a
  tolerance field (all 0 today), and a purity test re-analyses each summary.
- **#6 agreement metrics: partial.** `AgreementMetrics` computes exact agreement
  and Cohen's kappa and reads an operator-supplied CSV. It is a standalone CLI
  (`AgreementMetrics.main`) that nothing in the service calls, and no human
  labels exist in the repository, so the judge has not been checked against
  people.
- **#7 store the spread, flag instability: done.** The spread is persisted with
  the evaluation and exposed by the API view; the run page reads its presence as
  the unstable badge. There is no separate warning row for instability -- the
  spread itself is the flag.
- **#8 anchor and calibrate: not implemented.** There are no labelled examples
  per band and no calibration curve.

So P0 and P1 are complete, and P2-P4 are partial in the ways above. The
deterministic score cannot vary by construction; what remains is labelled human
data to check the judge against -- none was invented.

## Update (after `c853483` and `4019b0d`)

- #2 per-criterion structured scoring is implemented, and the per-criterion spread is now exposed by the design service (`NarrativeSpreadView.criteria`).
- #3 decoding is pinned: temperature defaults to 0 and a fixed seed (42) is sent where the provider supports it; both are configurable and recorded in the provenance. OpenAI-compatible providers accept the seed but do not guarantee determinism.
- #6 kappa remains a utility waiting for human-labelled data, which does not exist yet.
