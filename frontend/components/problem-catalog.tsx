"use client";

import Link from "next/link";
import { useCallback, useEffect, useState } from "react";
import { api } from "@/lib/api";
import type { ProblemDifficulty, ProblemSummary } from "@/lib/contracts";
import { date } from "@/lib/format";
import { useResource } from "@/lib/use-resource";
import { Empty, Failure, Loading } from "./resource-state";
import { useSession } from "./session-provider";

const DIFFICULTIES: ProblemDifficulty[] = ["EASY", "MEDIUM", "HARD", "EXPERT"];

/**
 * The problem catalog.
 *
 * Filters are held in component state and passed to the server query rather than
 * filtering a full download in the browser: the catalog is the one list expected to
 * grow without bound, and a page that loads every problem to hide most of them is
 * the wrong shape from the first thousand.
 */
export function ProblemCatalog() {
  const { authorization } = useSession();
  const [difficulty, setDifficulty] = useState("");
  const [query, setQuery] = useState("");
  const [submittedQuery, setSubmittedQuery] = useState("");
  // Instant search: the list follows what is typed, debounced so a burst of
  // keystrokes is one request instead of one per character. The form still
  // submits immediately on Enter.
  useEffect(() => {
    const timer = setTimeout(() => setSubmittedQuery(query.trim()), 250);
    return () => clearTimeout(timer);
  }, [query]);
  const [mine, setMine] = useState(false);
  const [tag, setTag] = useState("");

  const load = useCallback((signal: AbortSignal) => api.problems(authorization, {
    difficulty: difficulty || undefined,
    q: submittedQuery || undefined,
    tag: tag || undefined,
    mine,
  }, signal), [authorization, difficulty, submittedQuery, tag, mine]);
  const resource = useResource(load);
  const stats = useResource(useCallback((signal: AbortSignal) => api.problemStats(authorization, signal), [authorization]));

  return <div className="page stack">
    <div className="section-heading">
      <div>
        <p className="eyebrow">Practice</p>
        <h1>System design problems</h1>
        <p className="muted">
          {stats.data ? `${stats.data.published} published · ${stats.data.inReview} in review · ${stats.data.draft} draft` : "Build an architecture, run it, and be scored against the brief."}
        </p>
      </div>
      <div className="actions">
        <Link className="button-link primary" href="/problems/new">Propose a problem</Link>
        <Link className="button-link" href="/leaderboard">Leaderboard</Link>
        <button onClick={resource.reload} disabled={resource.loading}>Refresh</button>
      </div>
    </div>

    <section className="panel" aria-labelledby="filters-title">
      <h2 id="filters-title">Filter</h2>
      <form className="filter-row" onSubmit={(event) => { event.preventDefault(); setSubmittedQuery(query.trim()); }}>
        <label>Search<input value={query} onChange={(event) => setQuery(event.target.value)} placeholder="Title or summary" maxLength={200} /></label>
        <label>Difficulty<select value={difficulty} onChange={(event) => setDifficulty(event.target.value)}>
          <option value="">Any</option>
          {DIFFICULTIES.map((value) => <option key={value} value={value}>{value}</option>)}
        </select></label>
        <label className="checkbox-label"><input type="checkbox" checked={mine} onChange={(event) => setMine(event.target.checked)} /> My proposals</label>
        {tag && <button type="button" className="tag" onClick={() => setTag("")}>tag: {tag} x</button>}
        <button type="submit">Apply</button>
      </form>
    </section>

    <section className="panel" aria-labelledby="problems-title">
      <h2 id="problems-title">{mine ? "My proposals" : "All problems"}</h2>
      {resource.loading && <Loading>Loading problems…</Loading>}
      {resource.error && <Failure error={resource.error} retry={resource.reload} />}
      {resource.data?.length === 0 && <Empty>{mine ? "You have not proposed a problem yet." : "No problems match these filters."}</Empty>}
      {!!resource.data?.length && <ul className="problem-list">
        {resource.data.map((problem) => <ProblemRow key={problem.id} problem={problem} onTag={setTag} />)}
      </ul>}
    </section>
  </div>;
}

function ProblemRow({ problem, onTag }: { problem: ProblemSummary; onTag: (tag: string) => void }) {
  return <li className="problem-row">
    <div className="problem-row-main">
      <Link className="problem-title" href={`/problems/${encodeURIComponent(problem.slug)}`}>{problem.title}</Link>
      {problem.summary && <p className="muted">{problem.summary}</p>}
      <div className="tag-row">
        {problem.tags.map((label) => <button type="button" className="tag" key={label} onClick={() => onTag(label)}>{label}</button>)}
      </div>
    </div>
    <div className="problem-row-meta">
      <span className={`badge difficulty-${problem.difficulty.toLowerCase()}`}>{problem.difficulty}</span>
      {problem.status !== "PUBLISHED" && <span className="badge warning">{problem.status}</span>}
      <span className="muted">{problem.solved} solved · {problem.attempts} runs</span>
      <span className="muted">Updated {date(problem.updatedAt)}</span>
    </div>
  </li>;
}
