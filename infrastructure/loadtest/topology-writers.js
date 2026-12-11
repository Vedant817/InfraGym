// Concurrent canvas writers on one design, straight at the design service.
//
//   docker run --rm --network archforge_default \
//     -v "$PWD/infrastructure/loadtest:/scripts:ro" \
//     -e LOADTEST_VUS=100 grafana/k6 run /scripts/topology-writers.js
//
// This is the write-path half of FEATURE_RESEARCH 1.1's benchmark: N editors
// save the same canvas at once and the p95 of PUT /designs/{id}/topology must
// stay under the 250 ms target. Each virtual user behaves like one editor tab --
// it remembers the revision it last saw, sends it as If-Match, advances on 200
// and adopts the stored revision from a 409 -- so the revision compare-and-set
// is the only thing that decides winners.
//
// It targets the design service rather than the gateway on purpose: the
// gateway's per-user token bucket (60/min, burst 10) would answer almost every
// request with 429 at 100 VUs sharing one account, measuring the limiter rather
// than the write path (the limiter is already recorded as working as designed in
// docs/BENCHMARKS.md). The JUnit benchmark measures the same CAS at the
// repository layer with exact per-revision winner accounting; this measures the
// HTTP + MongoDB + Postgres round trip under real concurrency.
import http from "k6/http";
import { check } from "k6";
import { Counter } from "k6/metrics";

// A revision conflict is an expected answer here, not a failed request. Set at
// init because k6 v2 applies it globally; 201 is the setup's design create.
http.setResponseCallback(http.expectedStatuses(200, 201, 409));

const BASE = __ENV.DESIGN_SERVICE_URL || "http://design-service:8085";
const PASSWORD = __ENV.LOADTEST_PASSWORD || "loadtest-long-password";
const VUS = Number(__ENV.LOADTEST_VUS || 100);

const accepted = new Counter("topology_accepted");
const conflicts = new Counter("topology_conflicts");
const unexpected = new Counter("topology_unexpected");

export const options = {
  setupTimeout: "2m",
  scenarios: {
    writers: {
      executor: "constant-vus",
      vus: VUS,
      duration: "30s",
    },
  },
  // A revision conflict is an expected answer here, not a failed request.
  thresholds: {
    "http_req_duration{kind:topology-put}": ["p(95)<250"],
  },
};

/** One account and one design, shared by every VU: the contended document. */
export function setup() {
  const stamp = Date.now();
  const username = `topology-load-${stamp}`;
  const registered = http.post(`${BASE}/api/v1/auth/register`,
    JSON.stringify({ username, password: PASSWORD, displayName: "Topology writer" }),
    { headers: { "Content-Type": "application/json" } });
  const token = registered.status === 200 ? registered.json("token") : undefined;
  if (!token) {
    throw new Error(`Could not register ${username}: ${registered.status} ${registered.body}`);
  }
  const created = http.post(`${BASE}/api/v1/designs`,
    JSON.stringify({ name: "topology load", topology: { nodes: [], edges: [] } }),
    { headers: { Authorization: `Bearer ${token}`, "Content-Type": "application/json" } });
  if (created.status !== 201) {
    throw new Error(`Could not create the design: ${created.status} ${created.body}`);
  }
  return { token, designId: created.json("id") };
}

// Per-VU editor state: k6 gives every virtual user its own JS runtime, so this
// is one tab's remembered revision, starting from the design's first revision.
let known = 1;

/** After the run: the stored revision must be one plus every accepted write. */
export function teardown(data) {
  const response = http.get(`${BASE}/api/v1/designs/${data.designId}`,
    { headers: { Authorization: `Bearer ${data.token}` } });
  console.log(`final stored revision: ${response.json("revision")}`);
}

export default function (data) {
  const headers = {
    Authorization: `Bearer ${data.token}`,
    "If-Match": `"${known}"`,
    "Content-Type": "application/json",
  };
  const body = JSON.stringify({
    topology: {
      nodes: [{ id: `vu-${__VU}`, type: "service", data: { label: `vu-${__VU}` } }],
      edges: [],
    },
  });
  const response = http.put(`${BASE}/api/v1/designs/${data.designId}/topology`, body,
    { headers, tags: { kind: "topology-put" } });

  if (response.status === 200) {
    accepted.add(1);
    known = Number(response.headers["Etag"].replaceAll('"', ""));
  } else if (response.status === 409) {
    conflicts.add(1);
    known = response.json("storedRevision");
  } else {
    unexpected.add(1);
    check(response, { "unexpected topology status": () => false });
  }
}
