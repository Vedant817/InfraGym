#!/usr/bin/env node
/**
 * Frontend loading benchmark: LCP and duplicate in-flight requests per page.
 *
 * Drives headless Chrome over CDP with Node's built-in WebSocket (Node >= 22),
 * with no dependencies. For each page it records the navigation timings
 * (domContentLoaded, load), the last Largest Contentful Paint entry, and every
 * URL that was requested a second time while the first request was still
 * pending. Console warnings are captured too, so a library warning can be tied
 * to the page that produced it.
 *
 * Usage (credentials are the same account the UI signs in with):
 *
 *   FRONTEND_URL=http://localhost:3000 \
 *   ARCHFORGE_USER=... ARCHFORGE_PASSWORD=... \
 *   node infrastructure/loadtest/frontend-lcp.mjs
 *
 * Optional: CHROME_PATH, RUNS (default 3), PAGES (comma separated),
 * OUT (file for the full JSON).
 */
import { spawn } from "node:child_process";
import { mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";

const BASE = (process.env.FRONTEND_URL ?? "http://localhost:3000").replace(/\/$/, "");
const USER = process.env.ARCHFORGE_USER;
const PASSWORD = process.env.ARCHFORGE_PASSWORD;
const RUNS = Number(process.env.RUNS ?? 3);
const PAGES = (process.env.PAGES ?? "/,/problems,/problems/url-shortener,/profile")
  .split(",").map((page) => page.trim()).filter(Boolean)
  // MSYS/Git Bash rewrites a bare "/problems" argument into a Windows path; a
  // page name without its leading slash is accepted and normalised here.
  .map((page) => (page.startsWith("/") ? page : `/${page}`));
const CHROME = process.env.CHROME_PATH ?? "C:/Program Files/Google/Chrome/Application/chrome.exe";
const SESSION_KEY = "archforge.session";
if (!USER || !PASSWORD) {
  console.error("ARCHFORGE_USER and ARCHFORGE_PASSWORD are required.");
  process.exit(2);
}

/** Minimal CDP client: request/response by id, events by method. */
class Cdp {
  constructor(socket) {
    this.socket = socket;
    this.nextId = 1;
    this.pending = new Map();
    this.listeners = new Map();
    socket.addEventListener("message", (event) => this.dispatch(JSON.parse(event.data)));
  }
  send(method, params = {}) {
    const id = this.nextId++;
    if (process.env.CDP_TRACE) console.error(`cdp send ${id} ${method} ${JSON.stringify(params).slice(0, 160)}`);
    this.socket.send(JSON.stringify({ id, method, params }));
    return new Promise((resolve, reject) => this.pending.set(id, { resolve, reject, method }));
  }
  on(method, handler) {
    if (!this.listeners.has(method)) this.listeners.set(method, []);
    this.listeners.get(method).push(handler);
  }
  dispatch(message) {
    if (message.id && this.pending.has(message.id)) {
      const { resolve, reject, method } = this.pending.get(message.id);
      this.pending.delete(message.id);
      if (message.error) reject(new Error(`${method}: ${message.error.message}`));
      else resolve(message.result);
      return;
    }
    for (const handler of this.listeners.get(message.method) ?? []) handler(message.params);
    if (process.env.CDP_TRACE) console.error(`cdp event ${message.method}`);
  }
}

function connect(url) {
  return new Promise((resolve, reject) => {
    const socket = new WebSocket(url);
    const timer = setTimeout(() => reject(new Error(`WebSocket did not open in 10 s: ${url}`)), 10_000);
    socket.addEventListener("open", () => { clearTimeout(timer); resolve(new Cdp(socket)); }, { once: true });
    socket.addEventListener("error", (event) => { clearTimeout(timer); reject(new Error(`WebSocket failed: ${url} ${event.message ?? ""}`)); }, { once: true });
  });
}

/**
 * Resolves when the event fires, or after the timeout.
 *
 * A page's load event can wait on a subresource that the local stack is slow to
 * finish; the benchmark records the navigation timing it got and moves on rather
 * than hanging the whole run on one request.
 */
function onceEvent(cdp, method, timeoutMs = 15_000) {
  return new Promise((resolve) => {
    const timer = setTimeout(() => { console.error(`  (no ${method} after ${timeoutMs} ms, continuing)`); resolve(false); }, timeoutMs);
    cdp.on(method, () => { clearTimeout(timer); resolve(true); });
  });
}

async function launchChrome() {
  const profile = mkdtempSync(join(tmpdir(), "archforge-lcp-"));
  const args = [
    "--headless", "--disable-gpu", "--no-first-run", "--no-default-browser-check",
    "--force-device-scale-factor=1", "--window-size=1440,900",
    "--remote-debugging-port=0", `--user-data-dir=${profile}`,
    "about:blank",
  ];
  const child = spawn(CHROME, args, { stdio: ["ignore", "ignore", "pipe"] });
  const wsUrl = await new Promise((resolve, reject) => {
    let buffered = "";
    const timer = setTimeout(() => reject(new Error("Chrome did not print a DevTools endpoint in 20 s")), 20_000);
    child.stderr.on("data", (chunk) => {
      buffered += chunk.toString();
      const match = buffered.match(/DevTools listening on (ws:\/\/\S+)/);
      if (match) { clearTimeout(timer); resolve(match[1]); }
    });
    child.on("exit", (code) => { clearTimeout(timer); reject(new Error(`Chrome exited early (${code})`)); });
  });
  return { child, profile, wsUrl };
}

/**
 * The page target's own WebSocket.
 *
 * Driving the browser-level session (Target.createTarget then a flattened attach)
 * made the renderer report Inspector.targetCrashed on the first HTTP navigation in
 * this Chrome, so the benchmark connects to the page target directly -- the same
 * connection `--dump-dom` uses, one command/event stream with no session routing.
 */
async function pageSocket(browserWsUrl) {
  const { host } = new URL(browserWsUrl);
  const response = await fetch(`http://${host}/json/list`);
  const targets = await response.json();
  const page = targets.find((target) => target.type === "page");
  if (!page) throw new Error("Chrome has no page target");
  return page.webSocketDebuggerUrl;
}


const LCP_OBSERVER = `
  window.__lcp = [];
  try {
    new PerformanceObserver((list) => {
      for (const entry of list.getEntries()) {
        window.__lcp.push({
          startTime: entry.startTime, size: entry.size, url: entry.url || null,
          element: entry.element ? entry.element.tagName + (entry.element.id ? "#" + entry.element.id : "") : null,
          text: entry.element && entry.element.textContent ? entry.element.textContent.trim().slice(0, 80) : null,
        });
      }
    }).observe({ type: "largest-contentful-paint", buffered: true });
  } catch (reason) { window.__lcpError = String(reason); }
`;

/** Runs one navigation and returns its metrics, duplicate URLs and console lines. */
async function measurePage(cdp, path) {
  const inflight = new Map(); // url -> requestId
  const duplicates = [];     // same URL requested while the first was pending
  const repeats = [];        // same URL requested again after the first finished
  const finished = new Set();
  const consoleLines = [];

  cdp.on("Network.requestWillBeSent", (params) => {
    if (params.redirectResponse) {
      for (const [url, id] of inflight) if (id === params.requestId) inflight.delete(url);
      return;
    }
    const url = params.request.url;
    if (!url.startsWith("http")) return;
    const initiator = params.initiator?.stack?.callFrames?.[0];
    const source = initiator ? `${initiator.functionName || "(anonymous)"} ${initiator.url}:${initiator.lineNumber}` : params.initiator?.type ?? "";
    if (inflight.has(url)) duplicates.push({ url, initiator: source });
    else if (finished.has(url)) repeats.push({ url, initiator: source });
    inflight.set(url, params.requestId);
  });
  const done = (params) => {
    for (const [url, id] of inflight) {
      if (id === params.requestId) { inflight.delete(url); finished.add(url); }
    }
  };
  cdp.on("Network.loadingFinished", done);
  cdp.on("Network.loadingFailed", done);
  cdp.on("Runtime.consoleAPICalled", (params) => {
    if (!["warning", "error", "assert"].includes(params.type)) return;
    const text = params.args.map((arg) => arg.value ?? arg.description ?? "").join(" ").trim();
    if (text) consoleLines.push(`${params.type}: ${text.slice(0, 300)}`);
  });

  const loaded = onceEvent(cdp, "Page.loadEventFired");
  const started = Date.now();
  const url = `${BASE}${path}`;
  if (!/^https?:\/\//.test(url)) throw new Error(`refusing to navigate to ${JSON.stringify(url)}`);
  await cdp.send("Page.navigate", { url });
  const loadFired = await loaded;
  console.error(`  ${path} loaded in ${Date.now() - started} ms`);

  // Let late fetches and the paint they trigger settle: wait until the network
  // has been quiet for 400 ms (or 8 s), then one more 400 ms for the LCP entry.
  let lastActivity = Date.now();
  const activity = () => { lastActivity = Date.now(); };
  cdp.on("Network.requestWillBeSent", activity);
  cdp.on("Network.loadingFinished", activity);
  while (Date.now() - lastActivity < 400 && Date.now() - started < 15_000) await new Promise((r) => setTimeout(r, 100));
  await new Promise((r) => setTimeout(r, 400));

  const evaluated = await cdp.send("Runtime.evaluate", {
    returnByValue: true,
    expression: `(() => {
      const nav = performance.getEntriesByType("navigation")[0];
      const lcp = (window.__lcp || []).slice(-1)[0] || null;
      return {
        domContentLoaded: nav ? Math.round(nav.domContentLoadedEventEnd) : null,
        load: nav ? Math.round(nav.loadEventEnd) : null,
        lcp: lcp ? Math.round(lcp.startTime) : null,
        lcpElement: lcp && lcp.element, lcpText: lcp && lcp.text,
        resources: performance.getEntriesByType("resource").length,
      };
    })()`,
  });
  const metrics = evaluated.result.value;
  const origin = new URL(BASE).origin;
  const sameOrigin = (url) => { try { return new URL(url).origin === origin; } catch { return false; } };
  return {
    page: path,
    ...metrics,
    loadFired,
    duplicates: duplicates.filter((entry) => sameOrigin(entry.url)),
    duplicatesAll: duplicates,
    repeats: repeats.filter((entry) => sameOrigin(entry.url)),
    console: [...new Set(consoleLines)],
  };
}

async function main() {
  console.error(`launching ${CHROME}`);
  const { child, profile, wsUrl } = await launchChrome();
  console.error(`Chrome at ${wsUrl}`);
  let results = [];
  try {
    const browser = await connect(wsUrl);
    console.error("connected");
    const page = await connect(await pageSocket(wsUrl));
    console.error("page connected");
    await page.send("Page.enable");
    await page.send("Network.enable");
    await page.send("Runtime.enable");
    await page.send("Page.addScriptToEvaluateOnNewDocument", { source: LCP_OBSERVER });
    console.error("domains enabled");

    // Sign in through the same proxy the app uses, then store the session the
    // way session-store.ts does (JSON under archforge.session): token + username.
    // DOMContentLoaded, not load: the sign-in gate needs no subresource to
    // finish before the login fetch can run.
    const loaded = onceEvent(page, "Page.domContentEventFired", 10_000);
    console.error(`navigating to ${BASE}/ for the login fetch`);
    await page.send("Page.navigate", { url: `${BASE}/` });
    await loaded;
    const where = await page.send("Runtime.evaluate", { expression: "location.href", returnByValue: true });
    if (where.result.value !== `${BASE}/`) throw new Error(`expected ${BASE}/, browser is at ${where.result.value}`);
    console.error(`at ${where.result.value}, waiting 500 ms for hydration`);
    await new Promise((resolve) => setTimeout(resolve, 500));
    const login = await page.send("Runtime.evaluate", {
      awaitPromise: true, returnByValue: true,
      expression: `(async () => {
        let last = "no attempt";
        for (let attempt = 1; attempt <= 3; attempt++) {
          try {
            const response = await fetch("/api/v1/auth/login", {
              method: "POST", headers: { "Content-Type": "application/json" },
              body: JSON.stringify({ username: ${JSON.stringify(USER)}, password: ${JSON.stringify(PASSWORD)} }),
              signal: AbortSignal.timeout(15000),
            });
            if (response.ok) {
              const session = await response.json();
              sessionStorage.setItem(${JSON.stringify(SESSION_KEY)}, JSON.stringify({
                authorization: "Bearer " + session.token, username: session.user.username,
              }));
              return { ok: true, username: session.user.username, attempt };
            }
            last = "HTTP " + response.status;
          } catch (reason) { last = String(reason); }
          await new Promise((resolve) => setTimeout(resolve, 500));
        }
        return { ok: false, status: last };
      })()`,
    }, undefined);
    if (login.exceptionDetails) {
      throw new Error(`login fetch failed: ${login.exceptionDetails.exception?.description ?? login.exceptionDetails.text}`);
    }
    const loginResult = login.result.value;
    if (!loginResult.ok) throw new Error(`Login failed with HTTP ${loginResult.status}`);
    console.error(`signed in as ${loginResult.username}`);

    for (let run = 1; run <= RUNS; run++) {
      for (const path of PAGES) {
        // Cold-ish per run: cached documents would hide a first-load request.
        await page.send("Network.clearBrowserCache");
        // The local Docker port proxy occasionally stalls one request for
        // seconds (docs/BENCHMARKS.md 2), which leaves loadEventEnd at 0; a
        // fresh navigation is retried once rather than recording that as LCP.
        let result;
        for (let attempt = 1; attempt <= 2; attempt++) {
          result = await measurePage(page, path);
          result.attempts = attempt;
          if (result.loadFired) break;
          console.error(`  retrying ${path}: load event did not fire`);
        }
        result.run = run;
        results.push(result);
        console.error(`${path} run ${run}: lcp ${result.lcp} ms, dcl ${result.domContentLoaded} ms, load ${result.load} ms, duplicates ${result.duplicates.length}`);
      }
    }
  } finally {
    child.kill();
    try { rmSync(profile, { recursive: true, force: true }); } catch { /* Chrome may still hold a file. */ }
  }
  const summary = PAGES.map((page) => {
    const rows = results.filter((row) => row.page === page);
    const values = (key) => rows.map((row) => row[key]).filter((value) => value != null).sort((a, b) => a - b);
    const median = (list) => list.length ? list[Math.floor(list.length / 2)] : null;
    return {
      page,
      lcpMedian: median(values("lcp")), lcpAll: values("lcp"),
      dclMedian: median(values("domContentLoaded")), loadMedian: median(values("load")),
      duplicateRuns: rows.filter((row) => row.duplicates.length > 0).length,
      duplicates: rows.flatMap((row) => row.duplicates.map((entry) => entry.url)),
    };
  });
  const output = { base: BASE, runs: RUNS, summary, results };
  if (process.env.OUT) writeFileSync(process.env.OUT, JSON.stringify(output, null, 2));
  console.log(JSON.stringify(summary, null, 2));
}

main().catch((reason) => { console.error(reason.stack ?? String(reason)); process.exit(1); });
