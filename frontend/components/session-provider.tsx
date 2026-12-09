"use client";

import { createContext, useCallback, useContext, useState, useSyncExternalStore, type FormEvent, type ReactNode } from "react";
import { api } from "@/lib/api";
import { message } from "@/lib/format";
import {
  endSession, notifySessionChanged, parseSession, readRaw, serverSessionSnapshot,
  subscribeSession, writeRaw, type StoredSession,
} from "@/lib/session-store";

interface Session extends StoredSession { signOut: () => void }
const SessionContext = createContext<Session | null>(null);

export function useSession(): Session {
  const session = useContext(SessionContext);
  if (!session) throw new Error("An authenticated session is required.");
  return session;
}

export function SessionProvider({ children }: { children: ReactNode }) {
  // useSyncExternalStore rather than an effect that calls setState: storage is an
  // external system, this subscribes to it, and the server snapshot keeps the first
  // client render in agreement with the server-rendered HTML. An effect would render
  // the sign-in form first and then swap to the workspace, which is both a hydration
  // hazard and a flash of the wrong page for every refresh.
  const raw = useSyncExternalStore(subscribeSession, readRaw, serverSessionSnapshot);
  const credentials = parseSession(raw);
  const [error, setError] = useState("");
  const [pending, setPending] = useState(false);
  const [registering, setRegistering] = useState(false);

  const persist = useCallback((next: StoredSession | null) => {
    writeRaw(next ? JSON.stringify(next) : "");
    notifySessionChanged();
  }, []);

  const signOut = useCallback(() => {
    persist(null);
    endSession();
  }, [persist]);

  async function signIn(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const form = event.currentTarget;
    const data = new FormData(form);
    const username = String(data.get("username") ?? "").trim();
    const password = String(data.get("password") ?? "");
    const displayName = String(data.get("displayName") ?? "").trim();
    setPending(true); setError("");
    try {
      // The token is obtained from the server before anything is stored, so a wrong
      // password never persists and a reload cannot restore a session that cannot
      // authenticate. The password itself is never stored.
      const session = registering
        ? await api.register(username, password, displayName)
        : await api.login(username, password);
      form.reset();
      persist({ authorization: `Bearer ${session.token}`, username: session.user.username });
    } catch (reason) { setError(message(reason)); }
    finally { setPending(false); }
  }

  if (!credentials) return (
    <section className="sign-in panel" aria-labelledby="sign-in-title">
      <p className="eyebrow">ArchForge / engineering workspace</p>
      <h1 id="sign-in-title">{registering ? "Create your account" : "Open your design workspace"}</h1>
      <p>{registering
        ? "An account keeps your designs, runs and scores together."
        : "Sign in to edit topologies, solve problems and inspect simulation runs."}</p>
      <form onSubmit={signIn} className="stack">
        <label>Username<input name="username" autoComplete="username" required minLength={3} maxLength={32} pattern="[A-Za-z0-9][A-Za-z0-9_\-]{2,31}" title="3-32 letters, digits, underscores or dashes" disabled={pending} /></label>
        {registering && <label>Display name (optional)<input name="displayName" autoComplete="nickname" maxLength={128} disabled={pending} /></label>}
        <label>Password<input name="password" type="password" autoComplete={registering ? "new-password" : "current-password"} required minLength={registering ? 10 : undefined} disabled={pending} /></label>
        {registering && <p className="muted">At least 10 characters. Length matters more than symbols.</p>}
        {error && <p className="notice error" role="alert">{error}</p>}
        <button className="primary" disabled={pending}>
          {pending ? (registering ? "Creating…" : "Signing in…") : (registering ? "Create account" : "Sign in")}
        </button>
      </form>
      <button className="text-button" onClick={() => { setRegistering((current) => !current); setError(""); }} disabled={pending}>
        {registering ? "I already have an account" : "No account? Create one"}
      </button>
      <p className="muted">Your session is a short-lived signed token kept in this tab&apos;s session storage, so a refresh or a deep link keeps you signed in. Closing the tab ends the session.</p>
    </section>
  );
  return <SessionContext.Provider value={{ ...credentials, signOut }}>
    <div className="account-bar"><span>Account: <strong>{credentials.username}</strong></span><button data-leave-workspace onClick={signOut}>Sign out</button></div>
    {children}
  </SessionContext.Provider>;
}
