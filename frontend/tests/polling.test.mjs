// The run page's polling client: an answer of "unchanged" must cost nothing on screen.
import assert from "node:assert/strict";
import test from "node:test";

import { applyPoll } from "../lib/use-submission.ts";

const detail = {
  submission: { id: "s1", status: "simulating" },
  stages: [], simulation: null, evaluation: null, problemResult: null,
};

test("a 304 keeps the exact state object, so React re-renders nothing", () => {
  const state = { detail, error: "", lastUpdated: "2026-01-01T00:00:00.000Z" };
  // Identity, not deep equality: the hook passes this to setState, and React bails
  // out only when the returned object is the one it already has.
  assert.equal(applyPoll(state, { body: null, etag: '"v1"' }), state);
});

test("a 304 clears a previous error but leaves the detail and its timestamp alone", () => {
  const state = { detail, error: "Request failed (502).", lastUpdated: "t" };
  const next = applyPoll(state, { body: null, etag: '"v1"' });
  assert.notEqual(next, state);
  assert.equal(next.error, "");
  assert.equal(next.detail, detail);
  assert.equal(next.lastUpdated, "t");
});

test("a 200 replaces the detail and clears the error", () => {
  const state = { detail: null, error: "Request failed (502).", lastUpdated: null };
  const fresh = { ...detail, submission: { ...detail.submission, status: "completed" } };
  const next = applyPoll(state, { body: fresh, etag: '"v2"' });
  assert.equal(next.detail, fresh);
  assert.equal(next.error, "");
  assert.ok(next.lastUpdated);
});
