// Load profile for the read paths a browsing user actually hits.
//
//   k6 run infrastructure/loadtest/api.js
//
// Every virtual user gets its own account. The gateway rate-limits per user, so one
// shared account would measure the limiter rather than the platform -- and the
// point of this run is to find out whether the catalog and leaderboard stay fast
// with many independent readers.
//
// Thresholds are deliberately stricter than a human notices: if p95 is under
// 250 ms under this load there is room before a user ever sees a slow page.
import http from "k6/http";
import { check, sleep } from "k6";

const BASE = __ENV.BASE_URL || "http://localhost:8080";
const PASSWORD = __ENV.LOADTEST_PASSWORD || "loadtest-long-password";
const VUS = Number(__ENV.LOADTEST_VUS || 20);

export const options = {
  // Registering one account per virtual user is 100 BCrypt hashes in setup.
  setupTimeout: "5m",
  scenarios: {
    readers: {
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
    "http_req_duration{kind:catalog}": ["p(95)<250", "p(99)<600"],
    "http_req_duration{kind:problem}": ["p(95)<250", "p(99)<600"],
    "http_req_duration{kind:leaderboard}": ["p(95)<250", "p(99)<600"],
  },
};

/** One account per virtual user, created once before the load starts. */
export function setup() {
  const stamp = Date.now();
  const sessions = [];
  for (let i = 1; i <= VUS; i++) {
    const username = `loadtest-${stamp}-${i}`;
    const registered = http.post(`${BASE}/api/v1/auth/register`,
      JSON.stringify({ username, password: PASSWORD, displayName: `Load ${i}` }),
      { headers: { "Content-Type": "application/json" }, tags: { kind: "setup" } });
    let token = registered.status === 200 ? registered.json("token") : undefined;
    if (!token) {
      // The account may already exist from an earlier run with the same stamp.
      const login = http.post(`${BASE}/api/v1/auth/login`,
        JSON.stringify({ username, password: PASSWORD }),
        { headers: { "Content-Type": "application/json" }, tags: { kind: "setup" } });
      token = login.status === 200 ? login.json("token") : undefined;
    }
    if (!token) {
      // A session without a token would make every virtual user fail with 401 and
      // blame the thresholds; abort with the real reason instead.
      throw new Error(`Could not create or sign in load-test account ${username}`);
    }
    sessions.push({ username, token });
  }
  return { sessions };
}

export default function (data) {
  const session = data.sessions[(__VU - 1) % data.sessions.length];
  const headers = { Authorization: `Bearer ${session.token}`, Accept: "application/json" };

  const catalog = http.get(`${BASE}/api/v1/problems`, { headers, tags: { kind: "catalog" } });
  check(catalog, { "catalog is served": (r) => r.status === 200 });
  const problems = catalog.status === 200 ? catalog.json() : [];
  const problem = problems.length ? problems[Math.floor(Math.random() * problems.length)] : null;

  if (problem) {
    const detail = http.get(`${BASE}/api/v1/problems/${problem.slug}`,
      { headers, tags: { kind: "problem" } });
    check(detail, { "problem is served": (r) => r.status === 200 });

    const board = http.get(`${BASE}/api/v1/problems/${problem.slug}/leaderboard`,
      { headers, tags: { kind: "leaderboard" } });
    check(board, { "problem leaderboard is served": (r) => r.status === 200 });
  }

  const global = http.get(`${BASE}/api/v1/leaderboard`, { headers, tags: { kind: "leaderboard" } });
  check(global, { "global leaderboard is served": (r) => r.status === 200 });

  // Four requests per iteration: at 5 seconds that is ~48 requests/minute per
  // user, under the gateway's 60/minute budget.
  sleep(5);
}
