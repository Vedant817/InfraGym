// Load profile for the saved-list paths: list, save, double-save, unsave.
//
//   k6 run infrastructure/loadtest/saved-lists.js
//
// One account per virtual user, as in api.js: the list is owner-scoped and the
// gateway rate-limits per user, so a shared account would measure the limiter
// and one user's growing list instead of 150 independent ones.
//
// The double-save is deliberate: two concurrent saves of the same problem are
// exactly the race the composite key has to absorb -- it used to surface as a
// duplicate-key 500 from a check-then-insert. The script asserts the list still
// shows the problem once and that neither save failed, so a regression fails
// the run instead of being hidden as a duplicate row.
import http from "k6/http";
import { check, sleep } from "k6";
import { Rate } from "k6/metrics";

const BASE = __ENV.BASE_URL || "http://localhost:8080";
const PASSWORD = __ENV.LOADTEST_PASSWORD || "loadtest-long-password";
const VUS = Number(__ENV.LOADTEST_VUS || 20);

// 1 means a list showed the same problem twice; the threshold requires 0.
const duplicateRows = new Rate("saved_duplicate_rows");

export const options = {
  // Registering one account per virtual user is VUS BCrypt hashes in setup.
  setupTimeout: "5m",
  scenarios: {
    saved: {
      executor: "ramping-vus",
      startVUs: 0,
      stages: [
        { duration: "10s", target: VUS },
        { duration: "40s", target: VUS },
        { duration: "10s", target: 0 },
      ],
      gracefulRampDown: "5s",
    },
  },
  thresholds: {
    http_req_failed: ["rate<0.01"],
    "http_req_duration{kind:saved-list}": ["p(95)<250", "p(99)<600"],
    "http_req_duration{kind:save}": ["p(95)<250", "p(99)<600"],
    "http_req_duration{kind:unsave}": ["p(95)<250", "p(99)<600"],
    saved_duplicate_rows: ["rate==0"],
  },
};

/** One account per virtual user, created once before the load starts. */
export function setup() {
  const stamp = Date.now();
  const sessions = [];
  for (let i = 1; i <= VUS; i++) {
    const username = `loadtest-saved-${stamp}-${i}`;
    const registered = http.post(`${BASE}/api/v1/auth/register`,
      JSON.stringify({ username, password: PASSWORD, displayName: `Saved ${i}` }),
      { headers: { "Content-Type": "application/json" }, tags: { kind: "setup" } });
    let token = registered.status === 200 ? registered.json("token") : undefined;
    if (!token) {
      const login = http.post(`${BASE}/api/v1/auth/login`,
        JSON.stringify({ username, password: PASSWORD }),
        { headers: { "Content-Type": "application/json" }, tags: { kind: "setup" } });
      token = login.status === 200 ? login.json("token") : undefined;
    }
    if (!token) {
      throw new Error(`Could not create or sign in load-test account ${username}`);
    }
    sessions.push({ username, token });
  }
  // The catalog is seeded and public; the first session reads the ids to save.
  const catalog = http.get(`${BASE}/api/v1/problems`,
    { headers: { Authorization: `Bearer ${sessions[0].token}` }, tags: { kind: "setup" } });
  if (catalog.status !== 200) {
    throw new Error(`Catalog unavailable in setup: ${catalog.status}`);
  }
  const problemIds = catalog.json().map((problem) => problem.id);
  return { sessions, problemIds };
}

export default function (data) {
  const session = data.sessions[(__VU - 1) % data.sessions.length];
  const headers = { Authorization: `Bearer ${session.token}`, Accept: "application/json" };
  // Each VU rotates over the catalog so the saves spread across rows instead
  // of all hitting one problem's foreign key.
  const problemId = data.problemIds[(__VU + __ITER) % data.problemIds.length];

  const list = http.get(`${BASE}/api/v1/problems/saved`,
    { headers, tags: { kind: "saved-list" } });
  check(list, { "saved list is served": (r) => r.status === 200 });

  // Two saves of the same problem at once: one insert wins, the other must be
  // absorbed by the primary key rather than failing or duplicating the row.
  const doubled = http.batch([
    ["POST", `${BASE}/api/v1/problems/${problemId}/save`,
      null, { headers, tags: { kind: "save" } }],
    ["POST", `${BASE}/api/v1/problems/${problemId}/save`,
      null, { headers, tags: { kind: "save" } }],
  ]);
  check(doubled, {
    "both concurrent saves are accepted": (responses) =>
      responses.every((r) => r.status === 204),
  });

  const after = http.get(`${BASE}/api/v1/problems/saved`,
    { headers, tags: { kind: "saved-list" } });
  check(after, { "saved list is served after save": (r) => r.status === 200 });
  if (after.status === 200) {
    const occurrences = after.json().filter((problem) => problem.id === problemId).length;
    duplicateRows.add(occurrences > 1);
    check(occurrences, { "the problem appears exactly once": (n) => n === 1 });
  }

  const removed = http.del(`${BASE}/api/v1/problems/${problemId}/save`,
    null, { headers, tags: { kind: "unsave" } });
  check(removed, { "unsave is accepted": (r) => r.status === 204 });

  // Five requests per iteration at six seconds is ~50 requests/minute per
  // user, under the gateway's 60/minute budget.
  sleep(6);
}
