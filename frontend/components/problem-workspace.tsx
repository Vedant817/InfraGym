"use client";

import Link from "next/link";
import { useRouter } from "next/navigation";
import { useCallback, useState } from "react";
import { api } from "@/lib/api";
import type { RubricCriterion } from "@/lib/contracts";
import { date, message } from "@/lib/format";
import { useResource } from "@/lib/use-resource";
import { Failure, Loading } from "./resource-state";
import { ProblemDiscussion } from "./problem-discussion";
import { useSession } from "./session-provider";

/**
 * Renders a problem statement.
 *
 * Deliberately a small, strict subset of Markdown (`#`/`##` headings, `-` lists and
 * paragraphs) rather than an HTML renderer: statements are written by contributors,
 * and the way an HTML renderer becomes an XSS hole is by being convenient. Anything
 * that is not one of the supported line shapes is shown as text.
 */
function Statement({ text }: { text: string }) {
  const blocks: React.ReactNode[] = [];
  let list: string[] = [];
  const flush = () => {
    if (list.length > 0) {
      blocks.push(<ul key={`ul-${blocks.length}`}>{list.map((item, index) => <li key={index}>{item}</li>)}</ul>);
      list = [];
    }
  };
  for (const rawLine of text.split(/\r?\n/)) {
    const line = rawLine.trimEnd();
    if (line.startsWith("- ")) {
      list.push(line.slice(2));
      continue;
    }
    flush();
    if (line.startsWith("# ")) blocks.push(<h2 key={blocks.length}>{line.slice(2)}</h2>);
    else if (line.startsWith("## ")) blocks.push(<h3 key={blocks.length}>{line.slice(3)}</h3>);
    else if (line.trim() !== "") blocks.push(<p key={blocks.length}>{line}</p>);
  }
  flush();
  return <div className="statement">{blocks}</div>;
}

function CriterionRow({ criterion }: { criterion: RubricCriterion }) {
  const expectation = criterion.kind === "METRIC"
    ? `${criterion.metric} ${criterion.operator === "LTE" ? "≤" : criterion.operator === "GTE" ? "≥" : "="} ${criterion.threshold}`
    : criterion.kind === "COMPONENT" ? `uses a ${criterion.nodeType?.toLowerCase()}`
    : criterion.kind === "REDUNDANCY" ? `at least ${criterion.threshold} × ${criterion.nodeType?.toLowerCase()}`
    : `evaluator score ≥ ${criterion.threshold}`;
  return <tr>
    <td><strong>{criterion.title}</strong>{criterion.description && <p className="muted">{criterion.description}</p>}</td>
    <td className="mono">{expectation}</td>
    <td className="numeric">{criterion.weight}</td>
    <td>{criterion.required ? <span className="badge warning">Required</span> : <span className="muted">Optional</span>}</td>
  </tr>;
}

export function ProblemWorkspace({ slug }: { slug: string }) {
  const { authorization, username } = useSession();
  const router = useRouter();
  const load = useCallback((signal: AbortSignal) => api.problem(authorization, slug, signal), [authorization, slug]);
  const resource = useResource(load);
  // The leaderboard endpoint answers 404 for a problem that is not published -- which is
  // right, an unpublished proposal is not a public resource -- so the request is skipped
  // rather than made and rendered as an error.
  const published = resource.data?.status === "PUBLISHED";
  const leaderboard = useResource(useCallback((signal: AbortSignal) => published
    ? api.problemLeaderboard(authorization, slug, signal)
    : Promise.resolve([]), [authorization, slug, published]));
  const [busy, setBusy] = useState<"start" | "review" | "submit-review" | null>(null);
  const [error, setError] = useState("");
  const [notes, setNotes] = useState("");
  const [saved, setSaved] = useState(false);
  const [saveError, setSaveError] = useState("");

  const problem = resource.data;

  async function startSolving() {
    if (!problem) return;
    setBusy("start"); setError("");
    try {
      const design = await api.create(authorization, {
        name: problem.title,
        description: `Solution for the problem “${problem.title}”.`,
        scenario: problem.scenario,
        topology: problem.starterTopology ?? { nodes: [], edges: [] },
      });
      router.push(`/designs/${encodeURIComponent(design.id)}?problem=${encodeURIComponent(problem.id)}`);
    } catch (reason) {
      setError(message(reason)); setBusy(null);
    }
  }

  async function saveToList() {
    if (!problem) return;
    setSaveError("");
    try {
      await api.saveProblem(authorization, problem.id);
      setSaved(true);
    } catch (reason) { setSaveError(message(reason)); }
  }

  async function submitForReview() {
    if (!problem) return;
    setBusy("submit-review"); setError("");
    try {
      await api.submitProblemForReview(authorization, problem.id);
      resource.reload();
    } catch (reason) { setError(message(reason)); }
    finally { setBusy(null); }
  }

  async function review(decision: "APPROVE" | "REJECT") {
    if (!problem) return;
    setBusy("review"); setError("");
    try {
      await api.reviewProblem(authorization, problem.id, decision, notes.trim());
      resource.reload();
    } catch (reason) { setError(message(reason)); }
    finally { setBusy(null); }
  }

  if (resource.loading) return <div className="page"><Loading>Loading problem…</Loading></div>;
  if (resource.error) return <div className="page stack"><Failure error={resource.error} retry={resource.reload} /><Link href="/problems">← All problems</Link></div>;
  if (!problem) return null;

  const isOwner = username != null && problem.authorId === username;
  return <div className="page stack">
    <div className="section-heading">
      <div>
        <Link href="/problems">← All problems</Link>
        <h1>{problem.title}</h1>
        <div className="tag-row">
          <span className={`badge difficulty-${problem.difficulty.toLowerCase()}`}>{problem.difficulty}</span>
          {problem.tags.map((tag) => <span className="tag" key={tag}>{tag}</span>)}
          <span className="badge">{problem.scenario}</span>
          {problem.status !== "PUBLISHED" && <span className="badge warning">{problem.status}</span>}
        </div>
      </div>
      <div className="actions">
        {problem.status === "PUBLISHED" && <button className="primary" onClick={startSolving} disabled={busy !== null}>{busy === "start" ? "Creating design…" : "Start solving"}</button>}
        {problem.status === "PUBLISHED" && <button onClick={saveToList} disabled={busy !== null || saved}>{saved ? "Saved to your list" : "Save to my list"}</button>}
        {(problem.status === "DRAFT" || problem.status === "REJECTED") && isOwner && <>
          <Link className="button-link" href={`/problems/new?edit=${encodeURIComponent(problem.id)}`}>Edit proposal</Link>
          <button onClick={submitForReview} disabled={busy !== null}>{busy === "submit-review" ? "Sending…" : "Submit for review"}</button>
        </>}
      </div>
    </div>

    {error && <p className="notice error" role="alert">{error}</p>}
    {saveError && <p className="notice error" role="alert">{saveError}</p>}
    {problem.reviewNotes && <div className="notice warning"><strong>Reviewer notes:</strong> {problem.reviewNotes}</div>}
    {problem.status === "PUBLISHED" && (problem.myBestScore != null || problem.mySolved) &&
      <p className="notice success">Your best score on this problem: <strong>{problem.myBestScore ?? "–"}</strong>{problem.mySolved ? " · solved" : ""}</p>}

    <div className="problem-layout">
      <section className="panel" aria-labelledby="brief-title">
        <h2 id="brief-title">The brief</h2>
        <Statement text={problem.statement} />
        {problem.timeLimitSeconds > 0 && <p className="muted">Suggested time: {Math.round(problem.timeLimitSeconds / 60)} minutes.</p>}
      </section>

      <div className="stack">
        <section className="panel" aria-labelledby="rubric-title">
          <h2 id="rubric-title">How a solution is scored</h2>
          <p className="muted">A run scores the weighted share of these checks that pass. A solution counts as solved at {problem.passingScore}/100 with every required check passing.</p>
          <div className="table-scroll"><table>
            <caption className="sr-only">Rubric criteria</caption>
            <thead><tr><th scope="col">Criterion</th><th scope="col">Expectation</th><th scope="col">Weight</th><th scope="col">Required</th></tr></thead>
            <tbody>{problem.rubric.map((criterion) => <CriterionRow key={criterion.key} criterion={criterion} />)}</tbody>
          </table></div>
        </section>

        <section className="panel" aria-labelledby="leaderboard-title">
          <div className="section-heading"><h2 id="leaderboard-title">Leaderboard</h2><span className="muted">{problem.solved} solved · {problem.attempts} runs</span></div>
          {!published && <p className="muted">The leaderboard opens when the problem is published.</p>}
          {published && leaderboard.loading && <Loading>Loading the leaderboard…</Loading>}
          {published && leaderboard.error && <Failure error={leaderboard.error} retry={leaderboard.reload} />}
          {published && leaderboard.data?.length === 0 && <p className="muted">No scored runs yet. Be the first.</p>}
          {published && !!leaderboard.data?.length && <div className="table-scroll"><table>
            <caption className="sr-only">Leaderboard for this problem</caption>
            <thead><tr><th scope="col">#</th><th scope="col">User</th><th scope="col">Best</th><th scope="col">Attempts</th><th scope="col">First solved</th></tr></thead>
            <tbody>{leaderboard.data.map((row) => <tr key={row.userId}>
              <td className="numeric">{row.rank}</td><td className="mono">{row.userId}</td>
              <td className="numeric">{row.bestScore}</td><td className="numeric">{row.attempts}</td>
              <td>{row.firstSolvedAt ? date(row.firstSolvedAt) : <span className="muted">not yet</span>}</td>
            </tr>)}</tbody>
          </table></div>}
        </section>

        {problem.status === "PUBLISHED" && <ProblemDiscussion problemId={problem.id} />}
        {problem.status === "IN_REVIEW" && <section className="panel" aria-labelledby="review-title">
          <h2 id="review-title">Review</h2>
          <p className="muted">Only an administrator can publish or reject. A non-admin attempt is refused by the API.</p>
          <label>Notes<textarea rows={3} value={notes} onChange={(event) => setNotes(event.target.value)} maxLength={2000} /></label>
          <div className="actions">
            <button className="primary" onClick={() => review("APPROVE")} disabled={busy !== null}>Approve and publish</button>
            <button className="danger" onClick={() => review("REJECT")} disabled={busy !== null}>Send back</button>
          </div>
        </section>}
      </div>
    </div>
  </div>;
}
