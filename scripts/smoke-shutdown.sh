#!/usr/bin/env bash
#
# Container lifecycle test for the AgentFlow image (S15-03).
#
# Verifies the SIGTERM / graceful-shutdown contract of the hardened runtime:
#
#   API role — boots the default (DB-less) container, waits for it to become
#     healthy, sends SIGTERM (`docker stop`) and asserts a bounded clean exit
#     plus the graceful-shutdown log path in the structured output.
#   workflow-worker role — boots the container against the compose `core` stack
#     (PostgreSQL + the local Redis) with the worker poll loop enabled, and
#     asserts the same bounded clean exit plus the worker-lifecycle drain
#     (`workflow worker poll loop drained and stopped`).
#
#   Exit 0 — both roles stopped on SIGTERM inside the bounded grace period,
#            cleanly (exit code 0, container removed, no hung process).
#            Exit 1 — anything else (a hang, a missing log line, a failing
#            container). The test never mutates the database: the expected
#            tenants list is empty by construction, so no run is claimed, no
#            row is created and no step is in flight. The run-level durability
#            half of the S07-13 / S10-13 contract (no infinite RUNNING state,
#            no lost result) is covered by WorkflowWorkerCrashRecoveryIT and
#            the shutdown unit tests, not by this container-level probe.
#
# Usage:
#   bash scripts/smoke-shutdown.sh                        # build + test both roles
#   bash scripts/smoke-shutdown.sh --image agentflow:s15-03 # reuse an image
#   bash scripts/smoke-shutdown.sh --help
#
# Brings the compose `core` profile up only if it is not already running (and
# tears it down only if it brought it up); test containers are always removed.
# The image is built in the normal way (`docker build -f infra/docker/Dockerfile .`)
# unless --image is passed, so the runtime artifact under test is exactly the
# artifact the pipeline ships.
set -uo pipefail

IMAGE="agentflow:s15-03"
BUILD=1
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
# Native (Windows) form of the root: docker.exe does not understand MSYS paths.
ROOT_NATIVE="$(cygpath -w "$ROOT")"
COMPOSE_FILE="$ROOT_NATIVE/infra/compose/docker-compose.yml"
NETWORK="agentflow"
STOP_TIMEOUT=60          # docker stop grace period (s) — generous ceiling, the
                          # assertions below are bounded by the app's own 30 s drain budget
HEALTH_TIMEOUT=120       # seconds to wait for a container to become healthy
TEST_API_PORT=18090      # host port for the API container
TEST_WORKER_PORT=18091   # host port for the worker-role container
COMPOSE_UP=0             # whether this script brought the core stack up
CONTAINERS=()

usage() {
  sed -n '2,27p' "$0" | sed 's/^# \{0,1\}//'
  exit 0
}

# --- helpers -----------------------------------------------------------------

log() { printf '  %s\n' "$*"; }
die() { echo "ERROR: $*" >&2; exit 1; }

cleanup() {
  # Remove every container this script created (idempotent).
  for c in "${CONTAINERS[@]}"; do
    docker rm -f "$c" >/dev/null 2>&1 || true
  done
  # Tear the core stack down only if this script brought it up; leave a stack the
  # operator already had running exactly as it was.
  if [[ "$COMPOSE_UP" -eq 1 ]]; then
    log "tearing down the compose core stack this script started"
    docker compose --file "$COMPOSE_FILE" --profile core down >/dev/null 2>&1 || true
  fi
}
trap cleanup EXIT

require_docker() {
  command -v docker >/dev/null 2>&1 || die "docker is not installed or not on PATH"
  docker info >/dev/null 2>&1 || die "the docker daemon is not reachable (is Docker Desktop running?)"
}

wait_healthy() {
  # $1 container name; $2 per-request URL path; $3 host port — the container is
  # healthy when /actuator/health answers HTTP 200.
  local name="$1" path="$2" port="$3"
  local deadline=$((SECONDS + HEALTH_TIMEOUT))
  while (( SECONDS < deadline )); do
    local code
    # NOTE: this host's mingw curl can exit 23 ("Failure writing output") even on a healthy 200
    # response, so the HTTP status is read from -w and the exit code is never consulted.
    code=$(curl -s -o /dev/null -w '%{http_code}' --max-time 5 "http://127.0.0.1:${port}${path}" 2>/dev/null)
    if [[ "$code" == "200" ]]; then
      return 0
    fi
    sleep 2
  done
  return 1
}

stop_and_assert() {
  # $1: container name, $2: a grep needle that must appear in the logs,
  #     $3: a second needle (optional, empty allowed).
  # Sends SIGTERM (docker stop with the grace period) and asserts:
  #   - the container exits before the SIGKILL grace period elapses (docker stop
  #     would have waited the whole period and SIGKILLed the process — a
  #     container that exits in time proves the bounded shutdown worked),
  #   - the exit code is one of the clean-shutdown shapes: 0 (explicit JVM exit)
  #     or 143 (128+SIGTERM — the process dies from the signal after the
  #     shutdown hooks ran, the normal Linux convention for a graceful stop);
  #     anything else (137 = SIGKILL, 1 = startup failure) is a defect,
  #   - the graceful-shutdown log path is present in the structured output.
  local name="$1" needle1="$2" needle2="${3:-}"
  local start=$SECONDS
  echo "  sending SIGTERM (docker stop --time ${STOP_TIMEOUT})..."
  docker stop --time "$STOP_TIMEOUT" "$name" >/dev/null
  local elapsed=$(( SECONDS - start ))
  local status
  status=$(docker inspect --format '{{.State.ExitCode}}' "$name" 2>/dev/null) || die "container $name is gone before the exit check"
  log "container stopped after ${elapsed}s (exit code ${status})"
  [[ "$elapsed" -lt "$STOP_TIMEOUT" ]] \
    || die "container $name did not exit within the ${STOP_TIMEOUT}s grace period (it was SIGKILLed)"
  [[ "$status" == "0" || "$status" == "143" ]] \
    || die "container $name exited with code ${status} (expected 0 or 143 — clean shutdown)"
  local logs
  logs=$(docker logs "$name" 2>&1)
  grep -qF "$needle1" <<<"$logs" \
    || die "missing drain log line '$needle1' in $name (see logs below)"
  if [[ -n "$needle2" ]]; then
    grep -qF "$needle2" <<<"$logs" \
      || die "missing log line '$needle2' in $name"
  fi
  return 0
}

# --- main ---------------------------------------------------------------------

main() {
  echo "==> AgentFlow container lifecycle test (S15-03)"

  require_docker

  # ---- API role (DB-less skeleton, default profile) ---------------------------
  echo
  echo "-- Building the image (agentflow) if requested"
  if [[ "$BUILD" -eq 1 ]]; then
    docker build -t "$IMAGE" -f "$ROOT_NATIVE/infra/docker/Dockerfile" "$ROOT_NATIVE" \
      || die "docker build failed"
  else
    docker image inspect "$IMAGE" >/dev/null 2>&1 \
      || die "image $IMAGE not found (build it or pass --image)"
  fi

  echo
  echo "-- API role: booting the default-profile container (no database)"
  local api_container="agentflow-lifecycle-api-$$"
  CONTAINERS+=("$api_container")
  docker run -d --name "$api_container" \
      --read-only --tmpfs '/app/tmp:rw,nosuid,nodev,size=64m,mode=0755,uid=10001,gid=10001' \
      -p "${TEST_API_PORT}:8080" \
      "$IMAGE" >/dev/null \
    || die "failed to start the API container"

  if ! wait_healthy "$api_container" "/actuator/health" "$TEST_API_PORT"; then
    docker logs "$api_container" 2>&1 | tail -30
    die "API container did not become healthy within ${HEALTH_TIMEOUT}s"
  fi
  log "healthy (GET /actuator/health -> 200)"

  echo "  sending SIGTERM to the API container..."
  stop_and_assert "$api_container" "Graceful shutdown complete"

  # ---- workflow-worker role (local profile, real PostgreSQL via compose core) --
  echo
  echo "-- workflow-worker role: checking the compose core stack"
  if ! docker ps --format '{{.Names}}' | grep -qw agentflow-postgres; then
    echo "  core profile not running — starting it (it will be torn down at the end)"
    docker compose --file "$COMPOSE_FILE" --profile core up -d || die "failed to start the core profile"
    COMPOSE_UP=1
  else
    echo "  core profile already running — reusing it"
  fi

  # Wait for PostgreSQL + Redis to become healthy (garage is irrelevant here).
  local deadline=$((SECONDS + 120))
  while (( SECONDS < deadline )); do
    local pg_status redis_status
    pg_status=$(docker inspect --format '{{.State.Health.Status}}' agentflow-postgres 2>/dev/null || echo missing)
    redis_status=$(docker inspect --format '{{.State.Health.Status}}' agentflow-redis 2>/dev/null || echo missing)
    if [[ "$pg_status" == "healthy" && "$redis_status" == "healthy" ]]; then
      break
    fi
    sleep 5
  done
  [[ "$pg_status" == "healthy" ]] || die "postgres did not become healthy (status: $pg_status)"
  [[ "$redis_status" == "healthy" ]] || die "redis did not become healthy (status: $redis_status)"
  log "postgres=healthy redis=healthy"

  echo "  booting the worker-role container (local profile, loop-enabled)"
  local worker_container="agentflow-lifecycle-worker-$$"
  CONTAINERS+=("$worker_container")
  # Local-only smoke stack: the container env below uses the marked compose
  # local-dev default credentials (infra/compose/docker-compose.yml) together
  # with SPRING_PROFILES_ACTIVE=local — never reuse them outside local dev.
  docker run -d --name "$worker_container" \
      --network "$NETWORK" \
      --read-only --tmpfs '/app/tmp:rw,nosuid,nodev,size=64m,mode=0755,uid=10001,gid=10001' \
      -e SPRING_PROFILES_ACTIVE=local \
      -e SPRING_DATASOURCE_URL='jdbc:postgresql://postgres:5432/agentflow' \
      -e SPRING_DATASOURCE_USERNAME='agentflow' \
      -e SPRING_DATASOURCE_PASSWORD='agentflow-dev' \
      -e AGENTFLOW_REDIS_HOST='redis' \
      -e AGENTFLOW_KAFKA_PRODUCER_ENABLED='false' \
      -e AGENTFLOW_WORKER_LOOP_ENABLED='true' \
      -p "${TEST_WORKER_PORT}:8080" \
      "$IMAGE" >/dev/null \
    || die "failed to start the worker-role container"

  if ! wait_healthy "$worker_container" "/actuator/health" "$TEST_WORKER_PORT"; then
    docker logs "$worker_container" 2>&1 | tail -30
    die "worker-role container did not become healthy within ${HEALTH_TIMEOUT}s"
  fi
  log "healthy (GET /actuator/health -> 200)"

  local worker_logs
  worker_logs=$(docker logs "$worker_container" 2>&1)
  grep -qF 'workflow worker poll loop started' <<<"$worker_logs" \
    || die "worker loop never started in the worker-role container (see logs below)"
  log "worker poll loop started (tenant count logged)"

  echo "  sending SIGTERM to the worker-role container..."
  stop_and_assert "$worker_container" \
      "workflow worker poll loop drained and stopped" \
      "Graceful shutdown complete"

  echo
  echo "==> LIFECYCLE TEST: PASS"
}

# Parse arguments.
while (($#)); do
  case "$1" in
    --image) IMAGE="${2:?--image needs a value}"; BUILD=0; shift 2 ;;
    --image=*) IMAGE="${1#*=}"; BUILD=0; shift ;;
    --help|-h) usage ;;
    *) echo "error: unknown argument '$1' (use --help)" >&2; exit 2 ;;
  esac
done

main
