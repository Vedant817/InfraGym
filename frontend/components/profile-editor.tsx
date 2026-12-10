"use client";

import { useCallback, useState, type FormEvent } from "react";
import { api } from "@/lib/api";
import type { AuthUser } from "@/lib/contracts";
import { message } from "@/lib/format";
import { useResource } from "@/lib/use-resource";
import { Failure, Loading } from "./resource-state";
import { useSession } from "./session-provider";

/**
 * Reads and edits the caller's bio and links.
 *
 * The editor is a child keyed on the loaded values rather than an effect that
 * copies them into state: an effect calling setState on every load is a cascading
 * render (and a lint error), while a keyed child simply remounts with the new
 * initial values after a save.
 */
export function ProfileEditor() {
  const { authorization } = useSession();
  const me = useResource(useCallback((signal: AbortSignal) => api.me(authorization, signal), [authorization]));

  if (me.loading) return <section className="panel"><Loading>Loading your profile…</Loading></section>;
  if (me.error) return <section className="panel"><Failure error={me.error} retry={me.reload} /></section>;

  const key = JSON.stringify([me.data?.bio ?? null, me.data?.links ?? []]);
  return <ProfileForm key={key} authorization={authorization} data={me.data} onSaved={me.reload} />;
}

function ProfileForm({ authorization, data, onSaved }: { authorization: string; data: AuthUser | null; onSaved: () => void }) {
  const [bio, setBio] = useState(data?.bio ?? "");
  const [links, setLinks] = useState((data?.links ?? []).map((link) => `${link.label ?? ""} | ${link.url}`).join("\n"));
  const [error, setError] = useState("");
  const [saved, setSaved] = useState(false);
  const [pending, setPending] = useState(false);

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
      onSaved();
    } catch (reason) { setError(message(reason)); }
    finally { setPending(false); }
  }

  return <section className="panel stack" aria-labelledby="profile-edit-title">
    <h2 id="profile-edit-title">About you</h2>
    {data?.bio ? <p style={{ whiteSpace: "pre-wrap" }}>{data.bio}</p> : <p className="muted">No bio yet.</p>}
    {!!data?.links?.length && <ul className="text-list">{data.links.map((link, index) => <li key={index}>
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
