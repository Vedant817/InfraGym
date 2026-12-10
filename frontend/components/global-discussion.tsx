"use client";

import { useCallback, useState } from "react";
import { api } from "@/lib/api";
import { date, message } from "@/lib/format";
import { useResource } from "@/lib/use-resource";
import { Empty, Failure, Loading } from "./resource-state";
import { useSession } from "./session-provider";

/**
 * The global discussion: posts that are not tied to one problem.
 *
 * The author is always the signed-in principal; the form has no author field
 * and the API takes it from the token.
 */
export function GlobalDiscussion() {
  const { authorization } = useSession();
  const resource = useResource(useCallback((signal: AbortSignal) => api.globalDiscussion(authorization, signal), [authorization]));
  const [body, setBody] = useState("");
  const [error, setError] = useState("");
  const [pending, setPending] = useState(false);

  async function submit(event: React.FormEvent) {
    event.preventDefault();
    setPending(true); setError("");
    try {
      await api.postGlobalDiscussion(authorization, body);
      setBody("");
      resource.reload();
    } catch (reason) { setError(message(reason)); }
    finally { setPending(false); }
  }

  return <div className="page stack">
    <div className="section-heading">
      <div><p className="eyebrow">Community</p><h1>Discussions</h1><p className="muted">System design questions, war stories and feedback from everyone.</p></div>
      <button onClick={resource.reload} disabled={resource.loading}>Refresh</button>
    </div>
    <section className="panel stack" aria-labelledby="new-post-title">
      <h2 id="new-post-title">Start a discussion</h2>
      <form onSubmit={submit} className="stack">
        <label>Your post<textarea rows={4} value={body} onChange={(event) => setBody(event.target.value)} maxLength={10000} required disabled={pending} /></label>
        {error && <p className="notice error" role="alert">{error}</p>}
        <button className="primary" disabled={pending || body.trim() === ""}>{pending ? "Posting…" : "Post"}</button>
      </form>
    </section>
    <section className="panel" aria-labelledby="posts-title">
      <h2 id="posts-title">Latest posts</h2>
      {resource.loading && <Loading>Loading the discussion…</Loading>}
      {resource.error && <Failure error={resource.error} retry={resource.reload} />}
      {resource.data?.length === 0 && <Empty>No posts yet. Start the discussion.</Empty>}
      {!!resource.data?.length && <ul className="findings">{resource.data.map((post) => <li key={post.id} className="finding">
        <div className="section-heading"><strong>{post.authorName ?? post.authorId}</strong><span className="muted">{date(post.createdAt)}</span></div>
        <p style={{ whiteSpace: "pre-wrap" }}>{post.body}</p>
      </li>)}</ul>}
    </section>
  </div>;
}
