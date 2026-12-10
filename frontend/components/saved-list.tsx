"use client";

import Link from "next/link";
import { useCallback, useState } from "react";
import { api } from "@/lib/api";
import { message } from "@/lib/format";
import { useResource } from "@/lib/use-resource";
import { Empty, Failure, Loading } from "./resource-state";
import { useSession } from "./session-provider";

/**
 * The caller's saved problems, with a way back out.
 *
 * A save control with no list is a write-only feature; this is the read half.
 * Only the caller's own list is reachable -- there is no route that takes a user.
 */
export function SavedList() {
  const { authorization } = useSession();
  const resource = useResource(useCallback((signal: AbortSignal) => api.savedProblems(authorization, signal), [authorization]));
  const [error, setError] = useState("");
  const [pending, setPending] = useState<string | null>(null);

  async function remove(problemId: string) {
    setPending(problemId); setError("");
    try {
      await api.unsaveProblem(authorization, problemId);
      resource.reload();
    } catch (reason) { setError(message(reason)); }
    finally { setPending(null); }
  }

  return <div className="page stack">
    <div className="section-heading">
      <div><p className="eyebrow">Practice</p><h1>My lists</h1><p className="muted">Problems you saved to solve later.</p></div>
      <div className="actions"><Link className="button-link" href="/problems">Browse problems</Link><button onClick={resource.reload} disabled={resource.loading}>Refresh</button></div>
    </div>
    {error && <p className="notice error" role="alert">{error}</p>}
    <section className="panel" aria-labelledby="saved-title">
      <h2 id="saved-title">Saved problems</h2>
      {resource.loading && <Loading>Loading your list…</Loading>}
      {resource.error && <Failure error={resource.error} retry={resource.reload} />}
      {resource.data?.length === 0 && <Empty>Nothing saved yet. Open a problem and use “Save to my list”.</Empty>}
      {!!resource.data?.length && <div className="table-scroll"><table>
        <caption className="sr-only">Your saved problems</caption>
        <thead><tr><th scope="col">Problem</th><th scope="col">Difficulty</th><th scope="col">Tags</th><th scope="col">Action</th></tr></thead>
        <tbody>{resource.data.map((problem) => <tr key={problem.id}>
          <td><Link href={`/problems/${encodeURIComponent(problem.slug)}`}>{problem.title}</Link></td>
          <td><span className={`badge difficulty-${problem.difficulty.toLowerCase()}`}>{problem.difficulty}</span></td>
          <td>{problem.tags.join(", ") || <span className="muted">none</span>}</td>
          <td><button onClick={() => remove(problem.id)} disabled={pending === problem.id}>{pending === problem.id ? "Removing…" : "Remove"}</button></td>
        </tr>)}</tbody>
      </table></div>}
    </section>
  </div>;
}
