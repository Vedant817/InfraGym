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
| 2 | Structured output: one score per rubric criterion, each with its evidence | Decomposed judgements agree far more than one holistic number | evaluator prompt + response schema |
| 3 | Temperature 0 and a fixed seed where the provider supports it | Removes the sampling difference between identical runs | evaluator configuration |
| 4 | Self-consistency for anything the model decides: sample k=3, require agreement, report the spread | Disagreement becomes visible instead of averaged away | evaluator service |
| 5 | Golden set: reference designs with expected scores and tolerances, run as a regression gate | Catches drift when a prompt or model changes | new `services/ai-evaluator/src/test/resources/golden/` + a test |
| 6 | Agreement metrics against human labels (exact agreement, Cohen's kappa) | Says whether the judge agrees with people, not just with itself | evaluation report |
| 7 | Store the spread and flag unstable evaluations | A 50/60 split is shown as unstable, not rounded to one number | `evaluations.warnings` |
| 8 | Anchor the scale: labelled examples per score band and a calibration check against human labels | A 60 means something fixed instead of drifting with the model | golden set + evaluation report |

## Plan

- **P0** this document.
- **P1** golden set + regression test: a handful of stored telemetry inputs with
  the deterministic score each must produce, and a tolerance gate.
- **P2** prompt/model/parameter versioning stored with every evaluation.
- **P3** per-criterion structured output and self-consistency with a recorded
  spread.
- **P4** agreement metrics and an unstable-verdict flag in the UI.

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

P0-P4 are implemented: the plan (this document), the golden set (`4315e14`),
pinned provenance (`7a23801`), self-consistency with a recorded spread
(`1ccaad7`) and inter-rater agreement metrics (`370ee62`). The deterministic
score cannot vary by construction; what remains is labelled human data to check
the judge against -- none was invented.
