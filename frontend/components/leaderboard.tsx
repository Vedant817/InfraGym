"use client";

import Link from "next/link";
import { useCallback } from "react";
import { api } from "@/lib/api";
import { useResource } from "@/lib/use-resource";
import { Empty, Failure, Loading } from "./resource-state";
import { useSession } from "./session-provider";

/**
 * The cross-problem leaderboard.
 *
 * Ranked by problems solved first and total score second, matching the server's
 * aggregate. A user with one perfect solve should not outrank someone who solved
 * ten problems just because the perfect one scored higher.
 */
export function Leaderboard() {
  const { authorization } = useSession();
  const resource = useResource(useCallback((signal: AbortSignal) => api.globalLeaderboard(authorization, signal), [authorization]));

  return <div className="page stack">
    <div className="section-heading">
      <div><p className="eyebrow">Standings</p><h1>Leaderboard</h1><p className="muted">Solved problems first, then the sum of best scores.</p></div>
      <div className="actions"><Link className="button-link" href="/problems">Browse problems</Link><button onClick={resource.reload} disabled={resource.loading}>Refresh</button></div>
    </div>
    <section className="panel" aria-labelledby="global-title">
      <h2 id="global-title">Global ranking</h2>
      {resource.loading && <Loading>Loading the leaderboard…</Loading>}
      {resource.error && <Failure error={resource.error} retry={resource.reload} />}
      {resource.data?.length === 0 && <Empty>No scored problem runs yet. Solve one and this fills in.</Empty>}
      {!!resource.data?.length && <div className="table-scroll"><table>
        <caption className="sr-only">Users ranked across every problem</caption>
        <thead><tr><th scope="col">#</th><th scope="col">User</th><th scope="col">Solved</th><th scope="col">Total score</th><th scope="col">Attempted</th><th scope="col">Runs</th></tr></thead>
        <tbody>{resource.data.map((row) => <tr key={row.userId}>
          <td className="numeric">{row.rank}</td>
          <td className="mono"><Link href={`/users/${encodeURIComponent(row.userId)}`}>{row.userId}</Link></td>
          <td className="numeric">{row.solved}</td>
          <td className="numeric">{row.totalScore}</td>
          <td className="numeric">{row.attempted}</td>
          <td className="numeric">{row.attempts}</td>
        </tr>)}</tbody>
      </table></div>}
      <p className="muted">Scores are the best run per problem.</p>
    </section>
  </div>;
}
