#!/usr/bin/env bash
# Start the whole ArchForge application tier on the host, against the compose
# infrastructure. Linux/macOS/Git Bash.
#
#   ./mvnw -DskipTests package          # build the jars first
#   docker compose up -d               # infrastructure
#   infrastructure/dev/start-services.sh
#
# Credentials are read from the environment (or .env, if present) and have no
# defaults: the services refuse to start without them.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$ROOT"

if [[ -f .env ]]; then
  set -a
  # shellcheck disable=SC1091
  source .env
  set +a
fi

: "${ARCHFORGE_SECURITY_USER:?set ARCHFORGE_SECURITY_USER (see .env.example)}"
: "${ARCHFORGE_SECURITY_PASSWORD:?set ARCHFORGE_SECURITY_PASSWORD}"
: "${DESIGN_ADMIN_USER:?set DESIGN_ADMIN_USER}"
: "${DESIGN_ADMIN_PASSWORD:?set DESIGN_ADMIN_PASSWORD}"
: "${OPERATOR_ADMIN_USER:?set OPERATOR_ADMIN_USER}"
: "${OPERATOR_ADMIN_PASSWORD:?set OPERATOR_ADMIN_PASSWORD}"
: "${COMPILE_USER:?set COMPILE_USER}"
: "${COMPILE_PASSWORD:?set COMPILE_PASSWORD}"

export ADMIN_USER="${ADMIN_USER:-$OPERATOR_ADMIN_USER}"
export ADMIN_PASSWORD="${ADMIN_PASSWORD:-$OPERATOR_ADMIN_PASSWORD}"

export KAFKA_BOOTSTRAP_SERVERS="${KAFKA_BOOTSTRAP_SERVERS:-localhost:19092}"
export SPRING_KAFKA_BOOTSTRAP_SERVERS="$KAFKA_BOOTSTRAP_SERVERS"
export ARCHFORGE_POSTGRES_URL="${ARCHFORGE_POSTGRES_URL:-jdbc:postgresql://localhost:15432/archforge}"
export ARCHFORGE_POSTGRES_USER="${ARCHFORGE_POSTGRES_USER:-archforge}"
export ARCHFORGE_POSTGRES_PASSWORD="${ARCHFORGE_POSTGRES_PASSWORD:-archforge}"
export ARCHFORGE_MONGO_URI="${ARCHFORGE_MONGO_URI:-mongodb://archforge:archforge@localhost:17017/archforge?authSource=admin}"
export ARCHFORGE_VALKEY_HOST="${ARCHFORGE_VALKEY_HOST:-localhost}"
export ARCHFORGE_VALKEY_PORT="${ARCHFORGE_VALKEY_PORT:-16379}"

mkdir -p .devlogs

# Pin the JVM timezone. The host's zone (Asia/Calcutta is a legacy alias) is sent
# as a startup parameter to Postgres, whose tzdata may not know it, and the
# connection is then refused with "invalid value for parameter TimeZone" before
# Flyway can run a single migration. UTC is also what every timestamp column is
# documented to hold.
export JAVA_TOOL_OPTIONS="${JAVA_TOOL_OPTIONS:-} -Duser.timezone=UTC"

jar_of() { echo "services/$1/target/$1.jar"; }

start() {
  local name="$1" port="$2"
  shift 2
  local jar; jar="$(jar_of "$name")"
  if [[ ! -f "$jar" ]]; then
    echo "Missing $jar -- run ./mvnw -DskipTests package first" >&2
    exit 1
  fi
  if [[ -f ".devlogs/$name.pid" ]] && kill -0 "$(cat ".devlogs/$name.pid")" 2>/dev/null; then
    echo "$name already running (pid $(cat ".devlogs/$name.pid"))"
    return
  fi
  # Each service gets its own environment. ARCHFORGE_SECURITY_ADMIN_USER is the
  # design service's administrator, and the gateway refuses to start if it can
  # see that variable at all: Spring's relaxed binding would map it onto the
  # gateway's own admin slot. Scoping is what keeps one credential out of the
  # other process.
  (
    export SERVER_PORT="$port"
    local assignment
    for assignment in "$@"; do export "$assignment"; done
    nohup java -jar "$jar" > ".devlogs/$name.out" 2>&1 &
    echo $! > ".devlogs/$name.pid"
    echo "started $name on :$port (pid $!)"
  )
}

wait_for() {
  local name="$1" port="$2" attempts="${3:-90}"
  for ((i = 1; i <= attempts; i++)); do
    if curl -fsS "http://localhost:$port/actuator/health" >/dev/null 2>&1; then
      echo "$name is up on :$port"
      return 0
    fi
    sleep 2
  done
  echo "$name did not become healthy on :$port; last log lines:" >&2
  tail -30 ".devlogs/$name.out" >&2
  return 1
}

# Order matters only for what depends on what: the gateway needs its downstream
# targets to exist, the design service needs its stores.
start graph-compiler 8081
start simulation-engine 8082
start telemetry-aggregator 8083
start ai-evaluator 8084
start canvas-session 8086
start design-service 8085 \
  "ARCHFORGE_SECURITY_ADMIN_USER=$DESIGN_ADMIN_USER" \
  "ARCHFORGE_SECURITY_ADMIN_PASSWORD=$DESIGN_ADMIN_PASSWORD"
start api-gateway 8080 \
  "ARCHFORGE_SECURITY_DESIGN_ADMIN_USER=$DESIGN_ADMIN_USER" \
  "ARCHFORGE_SECURITY_DESIGN_ADMIN_PASSWORD=$DESIGN_ADMIN_PASSWORD" \
  "ADMIN_USER=$OPERATOR_ADMIN_USER" \
  "ADMIN_PASSWORD=$OPERATOR_ADMIN_PASSWORD"

wait_for graph-compiler 8081
wait_for simulation-engine 8082
wait_for telemetry-aggregator 8083
wait_for ai-evaluator 8084
wait_for canvas-session 8086
wait_for design-service 8085
wait_for api-gateway 8080

echo
echo "API gateway:  http://localhost:8080"
echo "Frontend:     cd frontend && npm run dev"
echo "Stop all:     infrastructure/dev/stop-services.sh"
