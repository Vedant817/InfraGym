/**
 * Where the session survives to.
 *
 * `sessionStorage`, chosen deliberately over the two alternatives.
 *
 * Memory only means a refresh or a deep link logs the user out with no way back.
 * `localStorage` would survive too, but it persists indefinitely and is shared by every
 * tab of the origin, so a session would outlive the browsing session by weeks.
 * `sessionStorage` is scoped to the tab and dies with it.
 *
 * What is stored is a short-lived signed Bearer token, not the user's password. It is
 * still readable by any JavaScript on the origin (an XSS, a hostile extension, a
 * compromised dependency), which is why it expires and why the server never treats it
 * as more than one session. An `HttpOnly` cookie would be strictly better against
 * script; that needs the proxy to own a server-side session, and until it does this is
 * the narrowest place a token can live and still be attached to requests.
 *
 * The entry is validated rather than trusted: a truncated write, a tampered value or an
 * entry from the Basic-auth era yields the sign-in form instead of a request with a
 * broken header.
 */

export const SESSION_KEY = "archforge.session";

export interface StoredSession { authorization: string; username: string }

const EMPTY = "";
const BEARER = "Bearer ";

/** The stored session, or null when there is nothing usable to restore. */
export function parseSession(raw: string | null | undefined): StoredSession | null {
  if (!raw) return null;
  let parsed: unknown;
  try { parsed = JSON.parse(raw); } catch { return null; }
  if (!parsed || typeof parsed !== "object") return null;
  const { authorization, username } = parsed as Partial<StoredSession>;
  if (typeof authorization !== "string" || !authorization.startsWith(BEARER)) return null;
  if (authorization.length <= BEARER.length) return null;
  if (typeof username !== "string" || !username) return null;
  return { authorization, username };
}

function storageOrNull(): Storage | null {
  try {
    // Access throws rather than returning null in browsers that block storage, and
    // there is no window at all during a server render.
    return typeof window === "undefined" ? null : window.sessionStorage;
  } catch {
    return null;
  }
}

/** Reads the raw entry. The raw string, not the parsed object, so snapshots are stable. */
export function readRaw(storage: Storage | null = storageOrNull()): string {
  if (!storage) return EMPTY;
  try { return storage.getItem(SESSION_KEY) ?? EMPTY; } catch { return EMPTY; }
}

/** Writes or clears the entry. A blocked or full store throws and is swallowed. */
export function writeRaw(raw: string, storage: Storage | null = storageOrNull()): void {
  if (!storage) return;
  try {
    if (raw) storage.setItem(SESSION_KEY, raw);
    else storage.removeItem(SESSION_KEY);
  } catch {
    // Persistence is best-effort. The caller keeps the session in memory either way,
    // so a blocked store costs persistence, not the working session.
  }
}

const listeners = new Set<() => void>();

/**
 * Notifies subscribers that the stored session changed.
 *
 * Needed because a storage write is not a React state update. Without it a
 * `useSyncExternalStore` reader keeps the pre-write snapshot and the UI does not
 * follow sign-in. Fires only in this document: a session is per-tab, and another tab
 * of the same origin is a separate session by construction.
 */
export function notifySessionChanged(): void {
  for (const listener of listeners) listener();
}

/**
 * Drops the stored session.
 *
 * Called on sign-out and on a 401 for a request that carried a Bearer token: an
 * expired token is otherwise a dead end, where every page keeps failing while the
 * UI still claims to be signed in. The provider re-renders from the same store.
 *
 * With {@code expectedAuthorization}, the entry is cleared only if it still holds
 * that exact credential. A slow request from an old session must not sign out a
 * user who has already signed in again.
 */
export function endSession(expectedAuthorization?: string): void {
  if (expectedAuthorization) {
    const stored = parseSession(readRaw());
    if (!stored || stored.authorization !== expectedAuthorization) return;
  }
  writeRaw("");
  notifySessionChanged();
}

export function subscribeSession(listener: () => void): () => void {
  listeners.add(listener);
  return () => { listeners.delete(listener); };
}

/**
 * The server snapshot.
 *
 * Empty, because a server render has no session and must not claim one: the first
 * client render has to agree with it or hydration mismatches, and a signed-in user
 * would otherwise be shown the sign-in form for a frame.
 */
export function serverSessionSnapshot(): string {
  return EMPTY;
}
