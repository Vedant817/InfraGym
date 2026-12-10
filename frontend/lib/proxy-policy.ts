export function allowedRoute(parts: string[], method: string): boolean {
  const [resource, resourceId, child, nodeId, leaf] = parts;
  if (resource === "designs") {
    if (parts.length === 1) return method === "GET" || method === "POST";
    if (!resourceId) return false;
    if (parts.length === 2) return method === "GET" || method === "DELETE";
    return parts.length === 3 && ((child === "topology" && method === "PUT") || (child === "submissions" && method === "POST"));
  }
  if (resource === "problems") {
    if (parts.length === 1) return method === "GET" || method === "POST";
    if (!resourceId) return false;
    // Detail, edition of one's own draft, and the review workflow.
    if (parts.length === 2) return method === "GET" || method === "PUT";
    if (parts.length === 3) {
      if (child === "leaderboard") return method === "GET";
      if (child === "save") return method === "POST" || method === "DELETE";
      if (child === "discussion") return method === "GET" || method === "POST";
      if (child === "tags") return method === "POST";
      return method === "POST" && (child === "submit-review" || child === "review" || child === "archive");
    }
    return false;
  }
  if (resource === "discussions") {
    return parts.length === 1 && (method === "GET" || method === "POST");
  }
  if (resource === "leaderboard") {
    return parts.length === 1 && method === "GET";
  }
  if (resource === "profile") {
    return parts.length === 1 && method === "GET";
  }
  if (resource === "auth") {
    if (parts.length !== 2) return false;
    if (resourceId === "login" || resourceId === "register") return method === "POST";
    return resourceId === "me" && (method === "GET" || method === "PUT");
  }
  if (resource === "users") {
    return parts.length === 3 && !!resourceId && child === "profile" && method === "GET";
  }
  if (resource !== "submissions" || method !== "GET") return false;
  if (parts.length === 1) return true;
  if (!resourceId) return false;
  return parts.length === 2 || (parts.length === 3 && (child === "measurements" || child === "evaluation"))
    || (parts.length === 5 && child === "metrics" && !!nodeId && leaf === "series");
}
