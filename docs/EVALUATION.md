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
