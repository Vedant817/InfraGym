"use client";

import { useCallback, useEffect, useState, type FormEvent } from "react";
import { api } from "@/lib/api";
import { message } from "@/lib/format";
import { useResource } from "@/lib/use-resource";
import { Failure, Loading } from "./resource-state";
import { useSession } from "./session-provider";

/**
 * Reads and edits the caller's bio and links.
 *
 * Links are edited as one line each ("label | https://..."). The server is the
 * authority on what is valid; this only turns the text into the wire shape.
 */
export function ProfileEditor() {
  const { authorization } = useSession();
  const me = useResource(useCallback((signal: AbortSignal) => api.me(authorization, signal), [authorization]));
  const [bio, setBio] = useState("");
  const [links, setLinks] = useState("");
  const [error, setError] = useState("");
  const [saved, setSaved] = useState(false);
  const [pending, setPending] = useState(false);

  useEffect(() => {
    if (!me.data) return;
    setBio(me.data.bio ?? "");
    setLinks((me.data.links ?? []).map((link) => `${link.label ?? ""} | ${link.url}`).join("\n"));
  }, [me.data]);

  async function save(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    setPending(true); setError(""); setSaved(false);
    try {
      const parsed = links.split("\n").map((line) => line.trim()).filter(Boolean).map((line) => {
        const [label, ...rest] = line.split("|");
        return rest.length
          ? { label: label.trim(), url: rest.join("|").trim() }
          : { label: null, url: label.trim() };
      });
      await api.updateProfile(authorization, bio, parsed);
      setSaved(true);
      me.reload();
    } catch (reason) { setError(message(reason)); }
    finally { setPending(false); }
  }

  if (me.loading) return <section className="panel"><Loading>Loading your profile…</Loading></section>;
  if (me.error) return <section className="panel"><Failure error={me.error} retry={me.reload} /></section>;

  return <section className="panel stack" aria-labelledby="profile-edit-title">
    <h2 id="profile-edit-title">About you</h2>
    {me.data?.bio ? <p style={{ whiteSpace: "pre-wrap" }}>{me.data.bio}</p> : <p className="muted">No bio yet.</p>}
    {!!me.data?.links?.length && <ul className="text-list">{me.data.links.map((link, index) => <li key={index}>
      <a href={link.url} target="_blank" rel="noreferrer noopener">{link.label || link.url}</a>
    </li>)}</ul>}
    <form onSubmit={save} className="stack">
      <label>Bio<textarea rows={3} value={bio} onChange={(event) => setBio(event.target.value)} maxLength={5000} disabled={pending} /></label>
      <label>Links, one per line as <code>label | https://…</code>
        <textarea rows={3} value={links} onChange={(event) => setLinks(event.target.value)} disabled={pending} placeholder="Portfolio | https://example.com" />
      </label>
      {error && <p className="notice error" role="alert">{error}</p>}
      {saved && <p className="notice success" role="status">Profile saved.</p>}
      <button className="primary" disabled={pending}>{pending ? "Saving…" : "Save profile"}</button>
    </form>
  </section>;
}
