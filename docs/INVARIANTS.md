# Invariants

Every implicit invariant the code relies on, with the evidence that holds it up.
A row is only "proven" when a test checks it over generated inputs or a real
dependency; "example" means one scenario is tested; "open" means nothing guards
it but the code's intention.

| # | Invariant | Where | Status |
| --- | --- | --- | --- |
| 1 | Whatever claims are issued are exactly what a verified token returns | `JwtCodecTest.everyGeneratedClaimSetRoundTrips` | **proven** (50 generated sets) |
| 2 | Flipping any single bit of any signature byte is rejected | `JwtCodecTest.everySingleByteTamperOfTheSignatureIsRejected` | **proven** (every byte) |
| 3 | A token signed with another secret, or expired, is rejected | `JwtCodecTest` (another secret; generated expiry offsets) | **proven** |
| 4 | The leaderboard fold never lowers a best score, always counts an attempt, and never moves the first-solve time | `LeaderboardEntryPropertyTest` | **proven** (3000 steps) |
| 5 | Concurrent compare-and-set writes to one canvas have exactly one winner and a final revision of 2 | `ConditionalTopologyWriteTest.concurrentConditionalWritesHaveExactlyOneWinner` | **proven** against real MongoDB |
| 6 | A submission's status never moves backwards and a terminal status is final | `SubmissionStatusPropertyTest` | **proven** (50 x 50 generated transitions) |
| 7 | A run reconciles when offered is within one request of served + failed + queued | `SimulationAccountingPropertyTest` | **proven** (100 generated totals) |
| 8 | An evaluation that arrives before the simulation summary cannot store a score computed from nothing | `ProblemProgressPersistenceTest.anEvaluationThatArrivesBeforeTheSummaryIsNotScored` | **proven** -- the evaluation-first order stores nothing, then scores once measurements exist |
| 9 | A stored session is a Bearer token and nothing else | `defects.test.mjs` (200 generated entries) | **proven** |
| 10 | A 401 clears the stored session only if it still holds the credential the failed request used | `api.test.mjs` (50 generated pairs) | **proven** |
| 11 | Reserved identities (Basic accounts, bootstrap admin) cannot be registered | `AuthServiceTest.reservedIdentitiesCannotBeClaimedByRegistration` (40 generated spellings) | **proven** |
| 12 | Rubric weight sums cannot overflow | `ProblemScorerTest.arbitrarilyLargeWeightsAlwaysProduceTheWeightedShare` | **proven** (50 generated weight pairs) |
| 13 | A published problem cannot be rewritten by a stale draft save | `ProblemEntityTest.aPublishedProblemCannotBeRewrittenByAStaleSave` guards the state; `findByIdForUpdate` makes the read current; `ProblemStateMachineBenchmarkTest` races save against publish and holds the lock | **proven** (25 transition pairs; 40 races per run, zero stale overwrites; mutation to `findById` fails the lock test) |
| 14 | One submission is scored at most once | `problem_results` primary key; `ProblemProgressPersistenceTest` | example |

The strongest case now proven is #13 (stale draft save versus publish) against the locked row.
The only remaining unproven row is #14 (a submission scored at most once), which has an example
test and a database primary key but no generated-input proof yet.
