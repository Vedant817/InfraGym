import type { AuthSession, AuthUser, ProfileLink, ProblemDiscussionPost, CatalogStats, CreateDesignRequest, DesignDetail, DesignSummary, Evaluation, GlobalLeaderboardRow, LatencyWindow, LeaderboardRow, Measurements, ProblemDetail, ProblemProposalRequest, ProblemSummary, Profile, SaveTopologyRequest, ScenarioOption, Submission, SubmissionDetail, SubmitRequest } from "./contracts";
import { endSession } from "./session-store.ts";

export class ApiError extends Error {
  public status: number;
  public storedRevision?: number;
  public reloadRequired: boolean;
  constructor(status: number, message: string, storedRevision?: number, reloadRequired = false) {
    super(message); this.status = status; this.name = "ApiError";
    this.storedRevision = storedRevision; this.reloadRequired = reloadRequired;
  }
}
/**
 * One request through the same-origin proxy, up to the response.
 *
 * Shared by `request` and `requestConditional` so the error taxonomy stays in one
 * place: a 401 that must end the session, and the not-ready 404 code that is not
 * an error about a missing run. A 304 is returned instead of thrown -- it is not
 * a failure, it is the answer a conditional read exists to receive, and only the
 * caller knows what "unchanged" means for its data.
 *
 * `authorization` is null only for the two public auth routes; every other call
 * passes the session's header. The header is omitted rather than set empty so the
 * gateway sees an unauthenticated request and answers 401, not a malformed one.
 */
async function send(authorization: string | null, path: string, options: RequestInit = {}): Promise<Response> {
  const response = await fetch(`/api/v1${path}`, {
    ...options, cache: "no-store",
    headers: {
      "Content-Type": "application/json",
      ...options.headers,
      ...(authorization ? { Authorization: authorization } : {}),
    },
  });
  if (response.status === 304) return response;
  if (!response.ok) {
    // An expired session must not leave the UI claiming to be signed in while every
    // request fails. Clearing it sends the provider back to the sign-in form.
    if (response.status === 401 && authorization?.startsWith("Bearer ")) {
      // Scoped to this exact credential: a slow request from an old session must not
      // sign out a user who has already signed in again.
      endSession(authorization);
    }
    let detail = "";
    let storedRevision: number | undefined;
    let reloadRequired = false;
    // Any string-valued `code` on an error body, so the not-ready case can be told
    // apart from a genuinely absent one without matching on prose.
    const bodyCodes = new Set<string>();
    try {
      const body: unknown = await response.json();
      if (body && typeof body === "object" && "message" in body && typeof body.message === "string") detail = body.message;
      else if (body && typeof body === "object" && "detail" in body && typeof body.detail === "string") detail = body.detail;
      if (body && typeof body === "object") {
        if ("storedRevision" in body && typeof body.storedRevision === "number") storedRevision = body.storedRevision;
        if ("reloadRequired" in body) reloadRequired = body.reloadRequired === true;
        if ("code" in body && typeof body.code === "string") bodyCodes.add(body.code);
      }
    } catch { /* HTTP status remains available when the server sends no JSON. */ }
    // 404 conflates two different things for the run endpoints: a run that has not
    // produced a simulation yet, and an id that does not exist or is not this
    // account's. The design service marks the first with an explicit not-ready code,
    // so the message says "not ready" instead of alarming the reader that their own
    // run has vanished.
    const notReady = response.status === 404 && bodyCodes.has("MEASUREMENTS_NOT_READY");
    const reason = response.status === 401 ? "Authentication failed. Sign out and check your credentials."
      : notReady ? "This run has not produced measurements yet. It will appear once the simulation reaches aggregation."
      : response.status === 404 ? "This resource was not found or is unavailable to your account."
      : response.status === 409 ? "The design changed on the server. Reload before saving again."
      : response.status === 428 ? "A revision is required to save. Reload the server version first."
      : `Request failed (${response.status}).`;
    throw new ApiError(response.status, detail ? `${reason} ${detail}` : reason, storedRevision, reloadRequired);
  }
  return response;
}

/** The body of a read, and the validator to send back on the next one. */
export interface ConditionalRead<T> { body: T | null; etag: string | null }

export async function request<T>(authorization: string | null, path: string, options: RequestInit = {}): Promise<T> {
  const response = await send(authorization, path, options);
  if (response.status === 204 || response.status === 304) return undefined as T;
  return await response.json() as T;
}

/**
 * A conditional read: the last ETag goes back as `If-None-Match`.
 *
 * `body` is null exactly when the server answered 304, meaning the caller's copy
 * is still current; the returned `etag` is then the one that was sent. Any other
 * answer carries a body and, when the server provides one, a fresh validator.
 * The proxy is what forwards the header and the 304 -- this function only has to
 * keep the tag and ask again.
 */
export async function requestConditional<T>(authorization: string, path: string,
  etag: string | null, signal?: AbortSignal): Promise<ConditionalRead<T>> {
  const response = await send(authorization, path, {
    signal,
    headers: etag ? { "If-None-Match": etag } : {},
  });
  const next = response.headers.get("etag");
  if (response.status === 304) return { body: null, etag: etag ?? next };
  if (response.status === 204) return { body: undefined as T, etag: next };
  return { body: await response.json() as T, etag: next };
}
const id = encodeURIComponent;
export const api = {
  // The only calls made without a session: they are how a session is obtained.
  login: (username: string, password: string) => request<AuthSession>(null, "/auth/login", { method: "POST", body: JSON.stringify({ username, password }) }),
  register: (username: string, password: string, displayName: string) => request<AuthSession>(null, "/auth/register", { method: "POST", body: JSON.stringify({ username, password, displayName: displayName || null }) }),
  me: (auth: string, signal?: AbortSignal) => request<AuthUser>(auth, "/auth/me", { signal }),
  updateProfile: (auth: string, bio: string, links: ProfileLink[]) => request<AuthUser>(auth, "/auth/me", { method: "PUT", body: JSON.stringify({ bio, links }) }),
  scenarios: (auth: string, signal?: AbortSignal) => request<ScenarioOption[]>(auth, "/designs/scenarios", { signal }),
  designs: (auth: string, signal?: AbortSignal) => request<DesignSummary[]>(auth, "/designs", { signal }),
  design: (auth: string, designId: string, signal?: AbortSignal) => request<DesignDetail>(auth, `/designs/${id(designId)}`, { signal }),
  create: (auth: string, body: CreateDesignRequest) => request<DesignDetail>(auth, "/designs", { method: "POST", body: JSON.stringify(body) }),
  save: (auth: string, designId: string, body: SaveTopologyRequest) => request<DesignDetail>(auth, `/designs/${id(designId)}/topology`, {
    method: "PUT", headers: { "If-Match": `"${body.expectedRevision}"` }, body: JSON.stringify({ topology: body.topology }),
  }),
  remove: (auth: string, designId: string) => request<void>(auth, `/designs/${id(designId)}`, { method: "DELETE" }),
  submit: (auth: string, designId: string, body: SubmitRequest) => request<Submission>(auth, `/designs/${id(designId)}/submissions`, { method: "POST", body: JSON.stringify(body) }),
  submissions: (auth: string, signal?: AbortSignal) => request<Submission[]>(auth, "/submissions", { signal }),
  // Conditional, unlike the other reads: the run page polls this one every 2 s and
  // an unchanged run must cost a 304, not the whole detail payload. Pass the last
  // ETag to revalidate; `body` is null when nothing changed.
  submission: (auth: string, submissionId: string, etag: string | null = null, signal?: AbortSignal) =>
    requestConditional<SubmissionDetail>(auth, `/submissions/${id(submissionId)}`, etag, signal),
  measurements: (auth: string, submissionId: string, signal?: AbortSignal) => request<Measurements>(auth, `/submissions/${id(submissionId)}/measurements`, { signal }),
  evaluation: (auth: string, submissionId: string, signal?: AbortSignal) => request<Evaluation>(auth, `/submissions/${id(submissionId)}/evaluation`, { signal }),
  series: (auth: string, submissionId: string, nodeId: string, signal?: AbortSignal) => request<LatencyWindow[]>(auth, `/submissions/${id(submissionId)}/metrics/${id(nodeId)}/series?metric=latency_ms`, { signal }),
  problems: (auth: string, query: { mine?: boolean; difficulty?: string; tag?: string; q?: string; status?: string } = {}, signal?: AbortSignal) => {
    const params = new URLSearchParams();
    if (query.mine) params.set("mine", "true");
    if (query.difficulty) params.set("difficulty", query.difficulty);
    if (query.tag) params.set("tag", query.tag);
    if (query.q) params.set("q", query.q);
    if (query.status) params.set("status", query.status);
    const suffix = params.toString() ? `?${params.toString()}` : "";
    return request<ProblemSummary[]>(auth, `/problems${suffix}`, { signal });
  },
  problemStats: (auth: string, signal?: AbortSignal) => request<CatalogStats>(auth, "/problems/stats", { signal }),
  problem: (auth: string, slugOrId: string, signal?: AbortSignal) => request<ProblemDetail>(auth, `/problems/${id(slugOrId)}`, { signal }),
  createProblem: (auth: string, body: ProblemProposalRequest) => request<ProblemDetail>(auth, "/problems", { method: "POST", body: JSON.stringify(body) }),
  updateProblem: (auth: string, problemId: string, body: ProblemProposalRequest) => request<ProblemDetail>(auth, `/problems/${id(problemId)}`, { method: "PUT", body: JSON.stringify(body) }),
  submitProblemForReview: (auth: string, problemId: string) => request<ProblemDetail>(auth, `/problems/${id(problemId)}/submit-review`, { method: "POST" }),
  reviewProblem: (auth: string, problemId: string, decision: "APPROVE" | "REJECT", notes: string) => request<ProblemDetail>(auth, `/problems/${id(problemId)}/review`, { method: "POST", body: JSON.stringify({ decision, notes }) }),
  archiveProblem: (auth: string, problemId: string) => request<ProblemDetail>(auth, `/problems/${id(problemId)}/archive`, { method: "POST" }),
  problemLeaderboard: (auth: string, slugOrId: string, signal?: AbortSignal) => request<LeaderboardRow[]>(auth, `/problems/${id(slugOrId)}/leaderboard`, { signal }),
  globalLeaderboard: (auth: string, signal?: AbortSignal) => request<GlobalLeaderboardRow[]>(auth, "/leaderboard", { signal }),
  profile: (auth: string, signal?: AbortSignal) => request<Profile>(auth, "/profile", { signal }),
  publicProfile: (auth: string, username: string, signal?: AbortSignal) => request<Profile>(auth, `/users/${id(username)}/profile`, { signal }),
  globalDiscussion: (auth: string, signal?: AbortSignal) => request<ProblemDiscussionPost[]>(auth, "/discussions", { signal }),
  postGlobalDiscussion: (auth: string, body: string) => request<ProblemDiscussionPost>(auth, "/discussions", { method: "POST", body: JSON.stringify({ body }) }),
  discussion: (auth: string, problemId: string, signal?: AbortSignal) => request<ProblemDiscussionPost[]>(auth, `/problems/${id(problemId)}/discussion`, { signal }),
  postDiscussion: (auth: string, problemId: string, body: string) => request<ProblemDiscussionPost>(auth, `/problems/${id(problemId)}/discussion`, { method: "POST", body: JSON.stringify({ body }) }),
  savedProblems: (auth: string, signal?: AbortSignal) => request<ProblemSummary[]>(auth, "/problems/saved", { signal }),
  saveProblem: (auth: string, problemId: string) => request<void>(auth, `/problems/${id(problemId)}/save`, { method: "POST" }),
  unsaveProblem: (auth: string, problemId: string) => request<void>(auth, `/problems/${id(problemId)}/save`, { method: "DELETE" }),
};
