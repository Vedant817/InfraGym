"use client";

import Link from "next/link";
import { useRouter } from "next/navigation";
import { useEffect, useState, type FormEvent } from "react";
import { api } from "@/lib/api";
import type { ProblemDifficulty, ProblemProposalRequest, RubricCriterion, Topology } from "@/lib/contracts";
import { message } from "@/lib/format";
import { ScenarioField } from "./scenario-field";
import { useSession } from "./session-provider";

const DIFFICULTIES: ProblemDifficulty[] = ["EASY", "MEDIUM", "HARD", "EXPERT"];
const KINDS: RubricCriterion["kind"][] = ["COMPONENT", "METRIC", "REDUNDANCY", "EVALUATION"];
// Uppercase to match what the server stores and returns. The labels are lowercased
// for reading; a select whose values disagree with the state shows one thing and
// submits another.
const NODE_TYPES = ["CLIENT", "CDN", "LOAD_BALANCER", "GATEWAY", "AUTH", "SERVICE", "WORKER", "FUNCTION", "QUEUE", "DATABASE", "CACHE", "STORAGE", "MONITORING", "EXTERNAL"];
const METRICS = ["p99_latency_ms", "p95_latency_ms", "p50_latency_ms", "error_rate", "peak_error_rate", "utilization", "cache_hit_rate", "throughput_rps", "completion_rate", "offered_requests", "failed_requests", "queue_depth", "reconciles", "evaluation_score"];

function blankCriterion(index: number): RubricCriterion {
  return { key: `criterion-${index + 1}`, title: "", description: null, weight: 10, kind: "COMPONENT", metric: null, operator: null, threshold: 0, nodeType: "SERVICE", required: false };
}

/**
 * Propose or edit a problem.
 *
 * The form owns its own validation because the server's is the last line, not the
 * first: an author who submits an empty rubric should be told in the form, not by a
 * 400 after a round trip. The server re-checks everything regardless.
 */
export function ProblemProposal({ editId }: { editId?: string }) {
  const { authorization } = useSession();
  const router = useRouter();
  const [title, setTitle] = useState("");
  const [summary, setSummary] = useState("");
  const [statement, setStatement] = useState("");
  const [difficulty, setDifficulty] = useState<ProblemDifficulty>("MEDIUM");
  const [tags, setTags] = useState("");
  const [scenario, setScenario] = useState("normal");
  const [starterJson, setStarterJson] = useState("");
  const [rubric, setRubric] = useState<RubricCriterion[]>([blankCriterion(0)]);
  const [passingScore, setPassingScore] = useState(70);
  const [timeLimitMinutes, setTimeLimitMinutes] = useState(30);
  const [submitForReview, setSubmitForReview] = useState(false);
  const [pending, setPending] = useState(false);
  const [error, setError] = useState("");
  const [loading, setLoading] = useState(!!editId);

  useEffect(() => {
    if (!editId) return;
    const controller = new AbortController();
    api.problem(authorization, editId, controller.signal)
      .then((problem) => {
        setTitle(problem.title); setSummary(problem.summary ?? ""); setStatement(problem.statement);
        setDifficulty(problem.difficulty); setTags(problem.tags.join(", ")); setScenario(problem.scenario);
        setStarterJson(problem.starterTopology ? JSON.stringify(problem.starterTopology, null, 2) : "");
        setRubric(problem.rubric.length > 0 ? problem.rubric : [blankCriterion(0)]);
        setPassingScore(problem.passingScore);
        setTimeLimitMinutes(Math.round(problem.timeLimitSeconds / 60));
        setLoading(false);
      })
      .catch((reason) => { if (!controller.signal.aborted) { setError(message(reason)); setLoading(false); } });
    return () => controller.abort();
  }, [authorization, editId]);

  function updateCriterion(index: number, patch: Partial<RubricCriterion>) {
    setRubric((current) => current.map((criterion, i) => i === index ? { ...criterion, ...patch } : criterion));
  }

  function validate(): string {
    if (title.trim() === "") return "A title is required.";
    if (statement.trim() === "") return "A statement is required.";
    if (rubric.length === 0) return "At least one rubric criterion is required.";
    const keys = new Set<string>();
    for (const criterion of rubric) {
      if (criterion.key.trim() === "") return "Every criterion needs a key.";
      if (!keys.add(criterion.key.trim())) return `Duplicate criterion key “${criterion.key}”.`;
      if (criterion.title.trim() === "") return `Criterion “${criterion.key}” needs a title.`;
      if (criterion.weight <= 0) return `Criterion “${criterion.key}” needs a positive weight.`;
      if (criterion.kind === "METRIC" && (!criterion.metric || !criterion.operator)) return `Criterion “${criterion.key}” needs a metric and an operator.`;
      if ((criterion.kind === "COMPONENT" || criterion.kind === "REDUNDANCY") && !criterion.nodeType) return `Criterion “${criterion.key}” needs a node type.`;
    }
    if (starterJson.trim() !== "") {
      try {
        const parsed = JSON.parse(starterJson) as { nodes?: unknown; edges?: unknown };
        if (!Array.isArray(parsed.nodes) || !Array.isArray(parsed.edges)) return "The starter topology needs nodes and edges arrays.";
      } catch { return "The starter topology is not valid JSON."; }
    }
    return "";
  }

  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const problem = validate();
    if (problem) { setError(problem); return; }
    setPending(true); setError("");
    try {
      const body: ProblemProposalRequest = {
        title: title.trim(),
        summary: summary.trim() || null,
        statement,
        difficulty,
        tags: tags.split(",").map((tag) => tag.trim()).filter(Boolean),
        scenario,
        starterTopology: starterJson.trim() === "" ? null : JSON.parse(starterJson) as Topology,
        rubric: rubric.map((criterion) => ({
          ...criterion,
          key: criterion.key.trim(),
          title: criterion.title.trim(),
          nodeType: criterion.nodeType ? criterion.nodeType.toUpperCase() : null,
        })),
        passingScore,
        timeLimitSeconds: Math.max(0, Math.round(timeLimitMinutes * 60)),
      };
      const saved = editId
        ? await api.updateProblem(authorization, editId, body)
        : await api.createProblem(authorization, body);
      if (submitForReview) await api.submitProblemForReview(authorization, saved.id);
      router.push(`/problems/${encodeURIComponent(saved.slug)}`);
    } catch (reason) {
      setError(message(reason)); setPending(false);
    }
  }

  if (loading) return <div className="page"><p>Loading proposal…</p></div>;

  return <div className="page stack">
    <div className="section-heading">
      <div><p className="eyebrow">Contribute</p><h1>{editId ? "Edit proposal" : "Propose a problem"}</h1>
        <p className="muted">Anyone can propose. An administrator reviews it before it appears in the catalog.</p></div>
      <Link href="/problems">← All problems</Link>
    </div>
    {error && <p className="notice error" role="alert">{error}</p>}
    <form className="stack" onSubmit={submit}>
      <section className="panel stack" aria-labelledby="basics-title">
        <h2 id="basics-title">Basics</h2>
        <label>Title<input value={title} onChange={(event) => setTitle(event.target.value)} required maxLength={200} disabled={pending} /></label>
        <label>Summary<input value={summary} onChange={(event) => setSummary(event.target.value)} maxLength={300} disabled={pending} placeholder="One line shown in the catalog" /></label>
        <div className="form-grid">
          <label>Difficulty<select value={difficulty} onChange={(event) => setDifficulty(event.target.value as ProblemDifficulty)} disabled={pending}>{DIFFICULTIES.map((value) => <option key={value} value={value}>{value}</option>)}</select></label>
          <ScenarioField name="scenario" defaultValue={scenario} onChange={setScenario} disabled={pending} />
          <label>Passing score<input type="number" min={0} max={100} value={passingScore} onChange={(event) => setPassingScore(Number(event.target.value))} disabled={pending} /></label>
          <label>Time limit (minutes)<input type="number" min={0} max={600} value={timeLimitMinutes} onChange={(event) => setTimeLimitMinutes(Number(event.target.value))} disabled={pending} /></label>
        </div>
        <label>Tags<input value={tags} onChange={(event) => setTags(event.target.value)} placeholder="caching, consistency, queues" disabled={pending} /></label>
      </section>

      <section className="panel stack" aria-labelledby="statement-title">
        <h2 id="statement-title">Statement</h2>
        <p className="muted">Plain text with <code>#</code>/<code>##</code> headings and <code>-</code> lists. It is rendered as text, never as HTML.</p>
        <label>Brief<textarea className="code-input" rows={14} value={statement} onChange={(event) => setStatement(event.target.value)} required disabled={pending} placeholder={"Design a ...\n\n## Functional requirements\n- ...\n\n## Non-functional requirements\n- ..."} /></label>
        <label>Starter topology (JSON, optional)<textarea className="code-input" rows={6} value={starterJson} onChange={(event) => setStarterJson(event.target.value)} disabled={pending} placeholder={'{ "nodes": [], "edges": [] }'} /></label>
      </section>

      <section className="panel stack" aria-labelledby="rubric-title">
        <div className="section-heading"><h2 id="rubric-title">Rubric</h2><button type="button" onClick={() => setRubric((current) => [...current, blankCriterion(current.length)])} disabled={pending}>Add criterion</button></div>
        {rubric.map((criterion, index) => <fieldset className="criterion" key={index}>
          <legend>Criterion {index + 1}</legend>
          <div className="form-grid">
            <label>Key<input value={criterion.key} onChange={(event) => updateCriterion(index, { key: event.target.value })} disabled={pending} /></label>
            <label>Title<input value={criterion.title} onChange={(event) => updateCriterion(index, { title: event.target.value })} disabled={pending} /></label>
            <label>Kind<select value={criterion.kind} onChange={(event) => {
              const kind = event.target.value as RubricCriterion["kind"];
              // The select shows a fallback for a null operator, so the state has to
              // take the same default or the form rejects what the author sees as set.
              updateCriterion(index, kind === "METRIC"
                ? { kind, operator: criterion.operator ?? "LTE", metric: criterion.metric ?? "p99_latency_ms" }
                : { kind });
            }} disabled={pending}>{KINDS.map((kind) => <option key={kind} value={kind}>{kind}</option>)}</select></label>
            <label>Weight<input type="number" min={1} max={100} value={criterion.weight} onChange={(event) => updateCriterion(index, { weight: Number(event.target.value) })} disabled={pending} /></label>
            {(criterion.kind === "COMPONENT" || criterion.kind === "REDUNDANCY") && <label>Node type<select value={criterion.nodeType ?? "SERVICE"} onChange={(event) => updateCriterion(index, { nodeType: event.target.value })} disabled={pending}>{NODE_TYPES.map((type) => <option key={type} value={type}>{type.toLowerCase()}</option>)}</select></label>}
            {criterion.kind === "METRIC" && <>
              <label>Metric<select value={criterion.metric ?? ""} onChange={(event) => updateCriterion(index, { metric: event.target.value })} disabled={pending}><option value="">Choose…</option>{METRICS.map((metric) => <option key={metric} value={metric}>{metric}</option>)}</select></label>
              <label>Operator<select value={criterion.operator ?? "LTE"} onChange={(event) => updateCriterion(index, { operator: event.target.value as RubricCriterion["operator"] })} disabled={pending}><option value="LTE">≤</option><option value="GTE">≥</option><option value="EQ">=</option></select></label>
            </>}
            {criterion.kind !== "COMPONENT" && <label>{criterion.kind === "REDUNDANCY" ? "Instances" : "Threshold"}<input type="number" step="any" value={criterion.threshold} onChange={(event) => updateCriterion(index, { threshold: Number(event.target.value) })} disabled={pending} /></label>}
            <label className="checkbox-label"><input type="checkbox" checked={criterion.required} onChange={(event) => updateCriterion(index, { required: event.target.checked })} disabled={pending} /> Required to pass</label>
          </div>
          <label>Description<input value={criterion.description ?? ""} onChange={(event) => updateCriterion(index, { description: event.target.value })} disabled={pending} /></label>
          <button type="button" className="danger" onClick={() => setRubric((current) => current.filter((_, i) => i !== index))} disabled={pending || rubric.length === 1}>Remove criterion</button>
        </fieldset>)}
      </section>

      <section className="panel">
        <label className="checkbox-label"><input type="checkbox" checked={submitForReview} onChange={(event) => setSubmitForReview(event.target.checked)} disabled={pending} /> Send it to review now</label>
        <div className="actions">
          <button className="primary" disabled={pending}>{pending ? "Saving…" : editId ? "Save proposal" : "Create proposal"}</button>
          <Link className="button-link" href="/problems">Cancel</Link>
        </div>
      </section>
    </form>
  </div>;
}
