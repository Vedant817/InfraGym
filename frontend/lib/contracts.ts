export type JsonValue = string | number | boolean | null | JsonValue[] | { [key: string]: JsonValue };
export type JsonObject = { [key: string]: JsonValue };
/**
 * A canvas node exactly as the design service stores it.
 *
 * `label` is deliberately absent. The wire contract keeps it at `data.label`
 * (`NodeData.label` on the server), and a top-level `label` is silently discarded
 * on save because the deserialisation target ignores unknown properties. Declaring
 * it here is what let the whole editor render `undefined` as every node name; use
 * {@link nodeLabel} from `lib/topology` to read a display name instead.
 */
export interface CanvasNode {
  id: string;
  type: string;
  data: JsonObject;
  position: { x: number; y: number };
}
export interface CanvasEdge {
  id: string;
  source: string;
  target: string;
  label?: string;
  data?: JsonObject;
  [key: string]: JsonValue | undefined;
}
export interface Topology { nodes: CanvasNode[]; edges: CanvasEdge[] }
export interface DesignSummary {
  id: string;
  name: string;
  description: string | null;
  scenario: string;
  nodeCount: number;
  edgeCount: number;
  revision: number;
  createdAt: string;
  updatedAt: string;
}
export interface DesignDetail extends Omit<DesignSummary, "nodeCount" | "edgeCount"> { topology: Topology }
export interface ScenarioOption { value: string; displayName: string; description: string }
export interface CreateDesignRequest { name: string; description: string; scenario: string; topology: Topology }
export interface SaveTopologyRequest { topology: Topology; expectedRevision: number }
export interface SubmitRequest { scenario: string; scenarioNotes: string; sessionId: string; problemId?: string | null }
/**
 * A submission status as the design service reports it.
 *
 * `rejected` is present because the compiler marks a topology it refuses
 * `REJECTED` and the service stores it; leaving it out of the union meant the run
 * page could not treat it as terminal and kept polling a run that will never move.
 */
export type SubmissionStatus =
  | "received" | "validating" | "rejected" | "compiling" | "compiled"
  | "simulating" | "aggregating" | "evaluating" | "completed" | "failed";
export interface Submission {
  id: string;
  designId: string;
  simulationId: string | null;
  problemId: string | null;
  status: SubmissionStatus;
  scenario: string;
  submittedAt: string;
  completedAt?: string | null;
  currentStage: string | null;
  currentMessage: string | null;
}
/**
 * One stage a submission passed through.
 *
 * `details` is the lifecycle event's structured payload, absent when the producer
 * sent none. The compiler puts per-finding attribution here
 * (`findings: [{ field, code, message }]`) on a rejection, which is the only place
 * the user can learn *which* node was refused and why.
 */
export interface StageEvent {
  stage: string;
  status: string;
  message: string | null;
  occurredAt: string;
  receivedAt: string;
  details?: JsonObject;
}

/** One blocking validation finding, attributed to the node or field that caused it. */
export interface ValidationFinding {
  field?: string | null;
  code?: string | null;
  message: string;
}
export interface SubmissionDetail {
  submission: Submission;
  stages: StageEvent[];
  simulation: JsonObject | null;
  evaluation: Evaluation | null;
  problemResult: ProblemResult | null;
}
export interface SimulationMeasurement {
  id: string;
  scenario: string;
  status: string;
  tickCount: number;
  totalTicks: number;
  tickMillis: number;
  truncated: boolean;
  offered: number;
  served: number;
  failed: number;
  queued: number;
  completionRate: number | null;
  reconciles: boolean;
  warnings: string[];
  startedAt: string | null;
  completedAt: string | null;
}
export interface NodeMeasurement {
  nodeId: string;
  nodeType: string;
  measured: boolean;
  sampleCount: number;
  p50Ms: number | null;
  p95Ms: number | null;
  p99Ms: number | null;
  maxMs: number | null;
  avgErrorRate: number | null;
  peakErrorRate: number | null;
  peakRps: number | null;
  avgRps: number | null;
  peakUtilization: number | null;
  avgCacheHitRate: number | null;
  peakQueueDepth: number | null;
  saturated: boolean;
}
export interface Measurements { simulation: SimulationMeasurement; nodes: NodeMeasurement[]; worstNodeId: string | null; worstP99Ms: number | null }

/**
 * A node measurement carrying the component's display name.
 *
 * Measurements report only `nodeId`, and every node this editor creates has a UUID
 * id, so a results table keyed on the id alone shows a hex string where a name
 * belongs. `label` is resolved from the submitted topology; `null` means it could
 * not be resolved and the reader falls back to the id rather than a guess.
 */
export interface NamedNodeMeasurement extends NodeMeasurement { label: string | null }

/**
 * A bottleneck or finding whose component has been resolved to a display name.
 * `label` is null when the id is unknown to the topology, in which case the id is
 * still shown — the evaluator also reports a pseudo-node ("architecture") that was
 * never drawn, and giving it a real component's name would be a lie.
 */
export interface NamedBottleneck extends Bottleneck { label: string | null }
export interface NamedFinding extends Finding { label: string | null; relatedLabels: (string | null)[] }
export interface LatencyWindow {
  windowStartTick: number;
  windowEndTick: number;
  sampleCount: number;
  p50: number | null;
  p95: number | null;
  p99: number | null;
  max: number | null;
  unit: string;
}
export interface Bottleneck { nodeId: string; metric: string; observedValue: number; unit: string; thresholdValue: number; explanation: string }
export interface Finding { nodeId: string; severity: string; category: string; title: string; detail: string; evidence: JsonValue; recommendation: string; relatedNodeIds: string[] }
/**
 * How far the model's own verdict moved between repeated samples.
 *
 * Only present when the samples disagreed: the majority band is kept, and the distinct
 * values and their best/worst ends are recorded instead of being averaged into one
 * authoritative number. `minVerdict`/`maxVerdict` are the best and worst bands seen.
 */
export interface NarrativeSpread {
  sampleCount: number;
  keptVerdict: string | null;
  distinctVerdicts: string[];
  minVerdict: string | null;
  maxVerdict: string | null;
}
export interface Evaluation {
  id: string;
  overallScore: number;
  verdict: string;
  summary: string | null;
  degraded: boolean;
  degradedReason: string | null;
  model: string | null;
  /** Absent or null means the model's verdict was stable (or no model ran). */
  narrativeSpread?: NarrativeSpread | null;
  latencyMs: number | null;
  worstFinding: JsonValue;
  strengths: string[];
  weaknesses: string[];
  recommendations: string[];
  bottlenecks: Bottleneck[];
  findings: Finding[];
  references: JsonValue[];
  warnings: string[];
  evaluatedAt: string;
}

/** Where a problem is in its life. Mirrors ProblemStatus on the design service. */
export type ProblemStatus = "DRAFT" | "IN_REVIEW" | "PUBLISHED" | "REJECTED" | "ARCHIVED";
export type ProblemDifficulty = "EASY" | "MEDIUM" | "HARD" | "EXPERT";

/**
 * One line of a problem's rubric.
 *
 * `kind` decides what the scorer reads: a METRIC compares an aggregate of the run
 * with `threshold`, a COMPONENT requires a node of `nodeType`, a REDUNDANCY requires
 * at least `threshold` of them, and an EVALUATION compares the evaluator's score.
 */
export interface RubricCriterion {
  key: string;
  title: string;
  description: string | null;
  weight: number;
  kind: "METRIC" | "COMPONENT" | "REDUNDANCY" | "EVALUATION";
  metric: string | null;
  operator: "LTE" | "GTE" | "EQ" | null;
  threshold: number;
  nodeType: string | null;
  required: boolean;
}

/** What one criterion observed on a run. `observed` is null when it could not be measured. */
export interface RubricOutcome {
  key: string;
  title: string;
  weight: number;
  passed: boolean;
  observed: number | null;
  expected: number | null;
  detail: string;
}

export interface ProblemSummary {
  id: string;
  slug: string;
  title: string;
  summary: string | null;
  difficulty: ProblemDifficulty;
  tags: string[];
  scenario: string;
  status: ProblemStatus;
  authorId: string;
  authorName: string | null;
  publishedAt: string | null;
  updatedAt: string;
  attempts: number;
  solved: number;
}

export interface ProblemDetail extends ProblemSummary {
  statement: string;
  starterTopology: Topology | null;
  rubric: RubricCriterion[];
  passingScore: number;
  timeLimitSeconds: number;
  reviewNotes: string | null;
  createdAt: string;
  /** Absent until the user has a scored run on this problem. */
  myBestScore?: number | null;
  mySolved: boolean;
}

export interface ProblemResult {
  submissionId: string;
  problemId: string;
  totalScore: number;
  maxScore: number;
  passed: boolean;
  criteria: RubricOutcome[];
  createdAt: string;
}

export interface LeaderboardRow {
  rank: number;
  userId: string;
  bestScore: number;
  attempts: number;
  firstSolvedAt: string | null;
  updatedAt: string;
}

export interface GlobalLeaderboardRow {
  rank: number;
  userId: string;
  totalScore: number;
  solved: number;
  attempted: number;
  attempts: number;
}

export interface CatalogStats { published: number; inReview: number; draft: number }

/** One link on a profile. */
export interface ProfileLink { label: string | null; url: string }

/** The signed-in account, as the design service reports it. */
export interface AuthUser {
  username: string;
  displayName: string | null;
  role: string;
  bio?: string | null;
  links?: ProfileLink[];
}

/** A user's standing on one problem. */
export interface ProfileBest {
  problemId: string;
  slug: string | null;
  title: string | null;
  difficulty: string | null;
  bestScore: number;
  attempts: number;
  firstSolvedAt: string | null;
}

/** One scored run in a user's history. */
export interface ProfileRun {
  submissionId: string;
  problemId: string;
  slug: string | null;
  title: string | null;
  totalScore: number;
  passed: boolean;
  createdAt: string;
}

/** Everything the profile page shows about the signed-in user. */
export interface Profile {
  username: string;
  solved: number;
  attempted: number;
  totalScore: number;
  runs: number;
  best: ProfileBest[];
  recentRuns: ProfileRun[];
  /** Solved streak in days, from the days with a scored run. */
  currentStreak: number;
  longestStreak: number;
  activeDays: number;
  /** ISO dates of active days, oldest first. */
  activeDayDates?: string[];
}

/** A token session. `token` is sent as `Authorization: Bearer <token>`. */
export interface AuthSession { token: string; tokenType: string; expiresAt: string; user: AuthUser }

/** What a contributor sends to create or rewrite a problem. */
export interface ProblemProposalRequest {
  title: string;
  slug?: string | null;
  summary?: string | null;
  statement: string;
  difficulty: ProblemDifficulty;
  tags: string[];
  scenario: string;
  starterTopology?: Topology | null;
  rubric: RubricCriterion[];
  passingScore: number;
  timeLimitSeconds: number;
}

/** One post in a problem's discussion. */
export interface ProblemDiscussionPost {
  id: string;
  authorId: string;
  authorName: string | null;
  body: string;
  createdAt: string;
}
