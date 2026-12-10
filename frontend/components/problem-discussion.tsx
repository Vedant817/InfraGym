"use client";

import { useCallback, useState } from "react";
import { api } from "@/lib/api";
import { date, message } from "@/lib/format";
import { useResource } from "@/lib/use-resource";
import { Empty, Failure, Loading } from "./resource-state";
import { useSession } from "./session-provider";

/**
 * A problem's discussion: read everyone's posts, add your own.
 *
 * The author of a post is always the signed-in principal -- the form has no
 * author field, and the API takes it from the token.
 */
export function ProblemDiscussion({ problemId }: { problemId: string }) {
  const { authorization } = useSession();
  const load = useCallback((signal: AbortSignal) => api.discussion(authorization, problemId, signal), [authorization, problemId]);
  const resource = useResource(load);
  const [body, setBody] = useState("");
  const [error, setError] = useState("");
  const [pending, setPending] = useState(false);

  async function submit(event: React.FormEvent) {
    event.preventDefault();
    setPending(true); setError("");
    try {
      await api.postDiscussion(authorization, problemId, body);
      setBody("");
      resource.reload();
    } catch (reason) { setError(message(reason)); }
    finally { setPending(false); }
  }

  return <section className="panel stack" aria-labelledby="discussion-title">
    <div className="section-heading"><h2 id="discussion-title">Discussion</h2><span className="muted">{resource.data?.length ?? 0} post(s)</span></div>
    <form onSubmit={submit} className="stack">
      <label>Add to the discussion<textarea rows={3} value={body} onChange={(event) => setBody(event.target.value)} maxLength={10000} required disabled={pending} /></label>
      {error && <p className="notice error" role="alert">{error}</p>}
      <button className="primary" disabled={pending || body.trim() === ""}>{pending ? "Posting…" : "Post"}</button>
    </form>
    {resource.loading && <Loading>Loading the discussion…</Loading>}
    {resource.error && <Failure error={resource.error} retry={resource.reload} />}
    {resource.data?.length === 0 && <Empty>No posts yet. Start the discussion.</Empty>}
    {!!resource.data?.length && <ul className="findings">{resource.data.map((post) => <li key={post.id} className="finding">
      <div className="section-heading"><strong>{post.authorName ?? post.authorId}</strong><span className="muted">{date(post.createdAt)}</span></div>
      <p style={{ whiteSpace: "pre-wrap" }}>{post.body}</p>
    </li>)}</ul>}
  </section>;
}
