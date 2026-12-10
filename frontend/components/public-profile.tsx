"use client";

import Link from "next/link";
import { useCallback } from "react";
import { api } from "@/lib/api";
import { date } from "@/lib/format";
import { useResource } from "@/lib/use-resource";
import { Empty, Failure, Loading } from "./resource-state";
import { useSession } from "./session-provider";

/** Another user's standing and recent runs, read-only. */
export function PublicProfile({ username }: { username: string }) {
  const { authorization } = useSession();
  const resource = useResource(useCallback((signal: AbortSignal) => api.publicProfile(authorization, username, signal), [authorization, username]));
  return <div className="page stack">
    <div className="section-heading">
      <div><p className="eyebrow">Profile</p><h1>{username}</h1><p className="muted">Public standing and recent scored runs.</p></div>
      <div className="actions"><Link className="button-link" href="/leaderboard">Leaderboard</Link><button onClick={resource.reload} disabled={resource.loading}>Refresh</button></div>
    </div>
    {resource.loading && <Loading>Loading the profile…</Loading>}
    {resource.error && <Failure error={resource.error} retry={resource.reload} />}
    {resource.data && <>
      <section className="panel" aria-labelledby="public-totals"><h2 id="public-totals">Totals</h2>
        <dl className="run-stats">
          <div><dt>Problems solved</dt><dd>{resource.data.solved}</dd></div>
          <div><dt>Problems attempted</dt><dd>{resource.data.attempted}</dd></div>
          <div><dt>Total best score</dt><dd>{resource.data.totalScore}</dd></div>
          <div><dt>Current streak</dt><dd>{resource.data.currentStreak} day(s)</dd></div>
        </dl>
      </section>
      <section className="panel" aria-labelledby="public-best"><h2 id="public-best">Best score per problem</h2>
        {resource.data.best.length === 0 && <Empty>No scored problem runs yet.</Empty>}
        {resource.data.best.length > 0 && <div className="table-scroll"><table>
          <thead><tr><th scope="col">Problem</th><th scope="col">Best</th><th scope="col">Attempts</th></tr></thead>
          <tbody>{resource.data.best.map((row) => <tr key={row.problemId}>
            <td>{row.slug ? <Link href={`/problems/${encodeURIComponent(row.slug)}`}>{row.title ?? row.slug}</Link> : row.problemId}</td>
            <td className="numeric">{row.bestScore}</td><td className="numeric">{row.attempts}</td>
          </tr>)}</tbody>
        </table></div>}
      </section>
      <section className="panel" aria-labelledby="public-runs"><h2 id="public-runs">Recent runs</h2>
        {resource.data.recentRuns.length === 0 && <Empty>No runs yet.</Empty>}
        {resource.data.recentRuns.length > 0 && <div className="table-scroll"><table>
          <thead><tr><th scope="col">Problem</th><th scope="col">Score</th><th scope="col">Result</th><th scope="col">When</th></tr></thead>
          <tbody>{resource.data.recentRuns.map((run) => <tr key={run.submissionId}>
            <td>{run.slug ? <Link href={`/problems/${encodeURIComponent(run.slug)}`}>{run.title ?? run.slug}</Link> : run.problemId}</td>
            <td className="numeric">{run.totalScore}</td><td>{run.passed ? "solved" : "attempt"}</td><td>{date(run.createdAt)}</td>
          </tr>)}</tbody>
        </table></div>}
      </section>
    </>}
  </div>;
}
