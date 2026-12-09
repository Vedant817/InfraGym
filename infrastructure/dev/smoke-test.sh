#!/usr/bin/env bash
# End-to-end smoke test against a running stack.
#
#   infrastructure/dev/smoke-test.sh          # health, auth, catalog, a design round trip
#   infrastructure/dev/smoke-test.sh --full   # also submit a design and wait for its verdict
#
# Uses the Basic service account from .env, so it needs no registered user. Exits
# non-zero on the first failed check, which is what CI wants.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$ROOT"

if [[ -f .env ]]; then
  set -a
  # shellcheck disable=SC1091
  source .env
  set +a
fi

: "${ARCHFORGE_SECURITY_USER:?set ARCHFORGE_SECURITY_USER}"
: "${ARCHFORGE_SECURITY_PASSWORD:?set ARCHFORGE_SECURITY_PASSWORD}"

BASE="${API_GATEWAY_URL:-http://localhost:8080}"
AUTH="$ARCHFORGE_SECURITY_USER:$ARCHFORGE_SECURITY_PASSWORD"
FULL=false
[[ "${1:-}" == "--full" ]] && FULL=true

step() { printf '%-55s' "$1"; }
ok() { echo "OK"; }
# Docker Desktop's Windows port proxy occasionally resets a brand-new connection
# under a burst of separate curl invocations. GETs are idempotent, so retrying is
# correct; writes deliberately do not go through this.
fetch() { curl -fsS --retry 3 --retry-all-errors "$@"; }

step "service health (${SMOKE_PORTS:-8080 8081 8082 8083 8084 8085 8086})"
for port in ${SMOKE_PORTS:-8080 8081 8082 8083 8084 8085 8086}; do
  healthy=false
  for _ in $(seq 1 10); do
    if fetch "http://localhost:$port/actuator/health" >/dev/null 2>&1; then healthy=true; break; fi
    sleep 2
  done
  $healthy || { echo "FAILED on :$port"; curl -s "http://localhost:$port/actuator/health" | head -c 400; echo; exit 1; }
done
ok

step "unauthenticated request is refused"
code=$(curl -s --retry 2 --retry-connrefused -o /dev/null -w '%{http_code}' "$BASE/api/v1/problems")
[[ "$code" == "401" ]] || { echo "FAILED (got $code)"; exit 1; }
ok

step "sign in with the service account"
token=$(curl -sS -X POST "$BASE/api/v1/auth/login" -H 'Content-Type: application/json' \
  -d "{\"username\":\"$ARCHFORGE_SECURITY_USER\",\"password\":\"$ARCHFORGE_SECURITY_PASSWORD\"}" \
  2>/dev/null \
  | python -c 'import json,sys; print(json.load(sys.stdin).get("token",""))' 2>/dev/null || true)
if [[ -n "$token" ]]; then
  HEADER="Authorization: Bearer $token"
else
  # Not a registered account: Basic is still a valid service credential.
  HEADER="Authorization: Basic $(printf '%s' "$AUTH" | base64 | tr -d '\n')"
fi
fetch -H "$HEADER" "$BASE/api/v1/problems" >/dev/null
ok

step "the catalog has published problems"
count=$(fetch -H "$HEADER" "$BASE/api/v1/problems" \
  | python -c 'import json,sys; print(len(json.load(sys.stdin)))')
[[ "$count" -ge 8 ]] || { echo "FAILED (only $count)"; exit 1; }
echo "OK ($count)"

step "the global leaderboard answers"
fetch -H "$HEADER" "$BASE/api/v1/leaderboard" >/dev/null
ok

step "create, read and delete a design"
design=$(curl -fsS -X POST "$BASE/api/v1/designs" -H "$HEADER" -H 'Content-Type: application/json' \
  -d '{"name":"smoke test","description":"","scenario":"normal","topology":{"nodes":[],"edges":[]}}')
design_id=$(printf '%s' "$design" | python -c 'import json,sys; print(json.load(sys.stdin)["id"])')
fetch -H "$HEADER" "$BASE/api/v1/designs/$design_id" >/dev/null
curl -fsS -X DELETE -H "$HEADER" "$BASE/api/v1/designs/$design_id" >/dev/null
ok

if $FULL; then
  step "submit a design and wait for the verdict"
  design=$(curl -fsS -X POST "$BASE/api/v1/designs" -H "$HEADER" -H 'Content-Type: application/json' \
    -d '{"name":"smoke run","scenario":"normal","topology":{"nodes":[{"id":"c","type":"client","position":{"x":0,"y":0},"data":{"label":"Client"}},{"id":"s","type":"service","position":{"x":200,"y":0},"data":{"label":"API"}},{"id":"d","type":"database","position":{"x":400,"y":0},"data":{"label":"DB"}}],"edges":[{"id":"e1","source":"c","target":"s"},{"id":"e2","source":"s","target":"d"}]}}')
  design_id=$(printf '%s' "$design" | python -c 'import json,sys; print(json.load(sys.stdin)["id"])')
  submission=$(curl -fsS -X POST "$BASE/api/v1/designs/$design_id/submissions" -H "$HEADER" \
    -H 'Content-Type: application/json' -d '{"scenario":"normal"}')
  submission_id=$(printf '%s' "$submission" | python -c 'import json,sys; print(json.load(sys.stdin)["id"])')
  status=""
  for _ in $(seq 1 60); do
    status=$(fetch -H "$HEADER" "$BASE/api/v1/submissions/$submission_id" \
      | python -c 'import json,sys; print(json.load(sys.stdin)["submission"]["status"])')
    case "$status" in completed|failed|rejected) break ;; esac
    sleep 3
  done
  curl -fsS -X DELETE -H "$HEADER" "$BASE/api/v1/designs/$design_id" >/dev/null
  [[ "$status" == "completed" ]] || { echo "FAILED (terminal status: $status)"; exit 1; }
  echo "OK ($status)"
fi

echo
echo "Smoke test passed against $BASE"
