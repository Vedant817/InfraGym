"use client";
import { useEffect, useState } from "react";
// ".ts" on value imports, as lib/naming.ts does: the Node test runner resolves
// imports itself and has no bundler to guess the extension.
import { api, type ConditionalRead } from "./api.ts";
import type { SubmissionDetail } from "./contracts";
import { message, terminal } from "./format.ts";

export interface PollState { detail: SubmissionDetail | null; error: string; lastUpdated: string | null }

/**
 * What one poll changes on screen.
 *
 * A 304 is the common case while a run is in progress: the server says the
 * representation is unchanged. In that case the previous state object is
 * returned as-is, so React bails out and nothing re-renders -- the detail on
 * screen is already the current one. A previous error is cleared, because this
 * attempt succeeded, but the detail is never touched.
 */
export function applyPoll(state: PollState, read: ConditionalRead<SubmissionDetail>): PollState {
  if (!read.body) {
    return state.error ? { ...state, error: "" } : state;
  }
  return { detail: read.body, error: "", lastUpdated: new Date().toISOString() };
}

export function useSubmission(authorization: string, id: string) {
  const [state, setState] = useState<PollState>({ detail: null, error: "", lastUpdated: null });
  const [version, setVersion] = useState(0);
  useEffect(() => {
    const controller = new AbortController();
    let timer: ReturnType<typeof setTimeout> | undefined;
    let failures = 0;
    // Per-effect, not state: the tag is bookkeeping for the next request and a
    // new one must not re-render the page. A new effect (different run, credential
    // or a retry) starts without a tag, which is correct -- it may be another run.
    let etag: string | null = null;
    let status: string | null = null;
    async function poll() {
      try {
        const read = await api.submission(authorization, id, etag, AbortSignal.any([controller.signal, AbortSignal.timeout(35_000)]));
        if (controller.signal.aborted) return;
        failures = 0;
        if (read.etag) etag = read.etag;
        if (read.body) status = read.body.submission.status;
        setState((previous) => applyPoll(previous, read));
        // A 304 carries no status; the last one received still decides whether
        // the run is finished, so an unchanged poll of a live run keeps polling.
        if (!terminal(status ?? "")) timer = setTimeout(poll, 2_000);
      } catch (reason) {
        if (controller.signal.aborted) return;
        failures += 1;
        setState((previous) => ({ ...previous, error: message(reason) }));
        // Keep the last successful audit snapshot visible while retrying.
        timer = setTimeout(poll, Math.min(30_000, 2_000 * 2 ** Math.min(failures, 4)));
      }
    }
    void poll();
    return () => { controller.abort(); if (timer) clearTimeout(timer); };
  }, [authorization, id, version]);
  return { ...state, retry: () => setVersion((current) => current + 1) };
}
