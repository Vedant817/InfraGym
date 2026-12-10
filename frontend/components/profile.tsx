"use client";

import Link from "next/link";
import { useCallback } from "react";
import { api } from "@/lib/api";
import { date } from "@/lib/format";
import { useResource } from "@/lib/use-resource";
import { Empty, Failure, Loading } from "./resource-state";
import { ProfileEditor } from "./profile-editor";
import { StreakCalendar } from "./streak-calendar";
import { useSession } from "./session-provider";

/**
 * The signed-in user's own progress.
 *
 * Own profile only: the API has no route to someone else's, so there is nothing
 * here that could leak another account's runs by changing an id.
 */
export function Profile() {
  const { authorization, username } = useSession();
  const resource = useResource(useCallback((signal: AbortSignal) => api.profile(authorization, signal), [authorization]));

  return <div className="page stack">
    <div className="section-heading">
      <div><p className="eyebrow">Progress</p><h1>Profile</h1><p className="muted">Signed in as <strong>{username}</strong>.</p></div>
      <div className="actions"><Link className="button-link" href="/problems">Browse problems</Link><Link className="button-link" href="/leaderboard">Leaderboard</Link><button onClick={resource.reload} disabled={resource.loading}>Refresh</button></div>
    </div>
    {resource.loading && <Loading>Loading your progress…</Loading>}
    {resource.error && <Failure error={resource.error} retry={resource.reload} />}
    {resource.data && <>
      <section className="panel" aria-labelledby="totals-title">
        <h2 id="totals-title">Totals</h2>
        <dl className="run-stats">
          <div><dt>Problems solved</dt><dd>{resource.data.solved}</dd></div>
          <div><dt>Problems attempted</dt><dd>{resource.data.attempted}</dd></div>
          <div><dt>Total best score</dt><dd>{resource.data.totalScore}</dd></div>
          <div><dt>Scored runs</dt><dd>{resource.data.runs}</dd></div>
          <div><dt>Current streak</dt><dd>{resource.data.currentStreak} day(s)</dd></div>
          <div><dt>Longest streak</dt><dd>{resource.data.longestStreak} day(s)</dd></div>
          <div><dt>Active days</dt><dd>{resource.data.activeDays}</dd></div>
        </dl>
      </section>

      <ProfileEditor />
      <StreakCalendar dates={resource.data.activeDayDates ?? []} />
      <section className="panel" aria-labelledby="best-title">
        <h2 id="best-title">Best score per problem</h2>
        {resource.data.best.length === 0 && <Empty>No scored problem runs yet. Solve one and this fills in.</Empty>}
        {resource.data.best.length > 0 && <div className="table-scroll"><table>
          <caption className="sr-only">Your best score on each problem</caption>
          <thead><tr><th scope="col">Problem</th><th scope="col">Difficulty</th><th scope="col">Best</th><th scope="col">Attempts</th><th scope="col">First solved</th></tr></thead>
          <tbody>{resource.data.best.map((row) => <tr key={row.problemId}>
            <td>{row.slug ? <Link href={`/problems/${encodeURIComponent(row.slug)}`}>{row.title ?? row.slug}</Link> : row.problemId}</td>
            <td>{row.difficulty ?? "unknown"}</td>
            <td className="numeric">{row.bestScore}</td>
            <td className="numeric">{row.attempts}</td>
            <td>{row.firstSolvedAt ? date(row.firstSolvedAt) : <span className="muted">not yet</span>}</td>
          </tr>)}</tbody>
        </table></div>}
      </section>

      <section className="panel" aria-labelledby="recent-title">
        <h2 id="recent-title">Recent scored runs</h2>
        {resource.data.recentRuns.length === 0 && <Empty>No runs yet.</Empty>}
        {resource.data.recentRuns.length > 0 && <div className="table-scroll"><table>
          <caption className="sr-only">Your latest scored runs</caption>
          <thead><tr><th scope="col">Problem</th><th scope="col">Score</th><th scope="col">Result</th><th scope="col">When</th><th scope="col">Run</th></tr></thead>
          <tbody>{resource.data.recentRuns.map((run) => <tr key={run.submissionId}>
            <td>{run.slug ? <Link href={`/problems/${encodeURIComponent(run.slug)}`}>{run.title ?? run.slug}</Link> : run.problemId}</td>
            <td className="numeric">{run.totalScore}</td>
            <td><span className={`badge ${run.passed ? "success" : "warning"}`}>{run.passed ? "solved" : "attempt"}</span></td>
            <td>{date(run.createdAt)}</td>
            <td><Link href={`/submissions/${encodeURIComponent(run.submissionId)}`}>Inspect</Link></td>
          </tr>)}</tbody>
        </table></div>}
      </section>
    </>}
  </div>;
}
