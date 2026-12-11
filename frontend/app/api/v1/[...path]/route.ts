import { allowedRoute } from "@/lib/proxy-policy";

/**
 * The only same-origin door to the API gateway.
 *
 * Keeps the credential out of the browser's view of the gateway URL and limits what
 * can be reached to the routes the application actually uses. Both Basic (service
 * accounts) and Bearer (signed-in users) are forwarded unchanged; the gateway is the
 * authority on whether either is valid.
 */
async function proxy(request: Request, context: { params: Promise<{ path: string[] }> }) {
  const { path } = await context.params;
  if (!allowedRoute(path, request.method)) return Response.json({ message: "Unsupported API route." }, { status: 404 });

  // Signing in and registering cannot require a session; they are how one is made.
  const publicAuthRoute = path.length === 2 && path[0] === "auth"
    && (path[1] === "login" || path[1] === "register") && request.method === "POST";
  const authorization = request.headers.get("authorization");
  const hasCredential = !!authorization
    && (authorization.startsWith("Basic ") || authorization.startsWith("Bearer "));
  if (!publicAuthRoute && !hasCredential) {
    return Response.json({ message: "Authentication is required." }, { status: 401 });
  }

  const origin = process.env.API_GATEWAY_URL ?? "http://localhost:8080";
  const url = new URL(`/api/v1/${path.map(encodeURIComponent).join("/")}`, origin);
  if (path[2] === "metrics") url.searchParams.set("metric", "latency_ms");
  try {
    const upstream = await fetch(url, {
      method: request.method,
      headers: {
        ...(authorization ? { Authorization: authorization } : {}),
        "Content-Type": "application/json", Accept: "application/json",
        ...(request.headers.has("if-match") ? { "If-Match": request.headers.get("if-match")! } : {}),
        // Revalidation for the polled reads: the browser sends the tag it holds,
        // and the design service decides whether the representation changed.
        ...(request.headers.has("if-none-match") ? { "If-None-Match": request.headers.get("if-none-match")! } : {}),
      },
      body: ["POST", "PUT", "PATCH"].includes(request.method) ? await request.text() : undefined,
      cache: "no-store", redirect: "error", signal: AbortSignal.any([request.signal, AbortSignal.timeout(30_000)]),
    });
    // 304 is bodiless by definition, and the Response constructor refuses a body
    // for it; Content-Type is meaningless without one. The ETag still goes back
    // so the client keeps its validator.
    const bodiless = upstream.status === 204 || upstream.status === 304;
    const headers: Record<string, string> = { "Cache-Control": "no-store" };
    if (!bodiless) headers["Content-Type"] = upstream.headers.get("content-type") ?? "application/json";
    if (upstream.headers.has("etag")) headers.ETag = upstream.headers.get("etag")!;
    return new Response(bodiless ? null : upstream.body, { status: upstream.status, headers });
  } catch {
    return Response.json({ message: "API gateway is unavailable. Check its connection and try again." }, { status: 502 });
  }
}
export { proxy as GET, proxy as POST, proxy as PUT, proxy as PATCH, proxy as DELETE };
