"use client";

import { useEffect, useState } from "react";
import { ApiError } from "./api.ts";
import { message } from "./format.ts";

export interface Resource<T> { data: T | null; loading: boolean; error: string }

/** Attempts after the first, for failures a retry can plausibly fix. */
const MAX_RETRIES = 2;

/**
 * Whether a failure is worth retrying.
 *
 * A dropped connection surfaces as a TypeError from fetch, and 502/503/504 is an
 * edge or a service that was starting. A 400 or a 404 will say the same thing
 * forever, so retrying it only delays the honest error.
 */
export function isTransientFailure(reason: unknown): boolean {
  if (reason instanceof TypeError) return true;
  return reason instanceof ApiError && [502, 503, 504].includes(reason.status);
}

/** Exponential backoff: 300 ms, then 900 ms. */
export function retryDelayMs(attempt: number): number {
  return 300 * 3 ** attempt;
}

/** A delay that ends early when the request is cancelled. */
function sleep(ms: number, signal: AbortSignal): Promise<void> {
  return new Promise((resolve) => {
    const timer = setTimeout(resolve, ms);
    signal.addEventListener("abort", () => { clearTimeout(timer); resolve(); }, { once: true });
  });
}

/**
 * Loads one resource, retrying transient failures before showing an error.
 *
 * The retry is what makes a flaky link usable: a reader on a train who loses one
 * connection should not have to press Refresh. It is bounded and only for
 * failures that can actually change, so a real 404 still appears immediately.
 */
export function useResource<T>(load: (signal: AbortSignal) => Promise<T>) {
  const [state, setState] = useState<Resource<T>>({ data: null, loading: true, error: "" });
  const [version, setVersion] = useState(0);
  useEffect(() => {
    const controller = new AbortController();
    void Promise.resolve().then(async () => {
      if (controller.signal.aborted) return;
      setState({ data: null, loading: true, error: "" });
      for (let attempt = 0; ; attempt++) {
        try {
          const data = await load(controller.signal);
          if (!controller.signal.aborted) setState({ data, loading: false, error: "" });
          return;
        } catch (reason) {
          if (controller.signal.aborted) return;
          if (attempt < MAX_RETRIES && isTransientFailure(reason)) {
            await sleep(retryDelayMs(attempt), controller.signal);
            if (controller.signal.aborted) return;
            continue;
          }
          setState({ data: null, loading: false, error: message(reason) });
          return;
        }
      }
    });
    return () => controller.abort();
  }, [load, version]);
  return { ...state, reload: () => setVersion((current) => current + 1) };
}
