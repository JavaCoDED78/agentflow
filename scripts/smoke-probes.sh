#!/usr/bin/env bash
#
# Probe-robustness smoke test for the AgentFlow image (S15-08).
#
# Verifies the orchestrator probes survive a short provider outage:
#
#   - the API container boots with Redis enabled and healthy;
#   - while Redis is DOWN, the startup/readiness/liveness probe paths stay 200, the container
#     stays up (it never exits, never restarts, never gets OOM-killed) and the bare aggregate
#     reports the outage (503 — the operator's "something is down" signal);
#   - when Redis comes back, the bare aggregate returns 200 again (recovery).
#
# The probe paths are READ FROM THE RENDERED CHART (helm template), never restated in the
# script: the smoke tests exactly the probes the deployment renders, so a values.yaml change
# cannot silently drift the probe away from the deployment. The chart is linted/rendered
# first — a chart that does not render fails the gate before the container is ever started.
#
#   Exit 0 — all assertions pass.
#            Exit 1 — anything else (a probe failure during the outage, a container that died,
#                     a missing aggregate outage signal, a missing recovery).
#
# Usage:
#   bash scripts/smoke-probes.sh                      # build + test
#   bash scripts/smoke-probes.sh --image agentflow:s15-08   # reuse an image
#   bash scripts/smoke-probes.sh --help
#
# Starts the compose redis service only if it is not already running (and tears it down
# only if it started it); the test container is always removed. Redis is stopped and restarted
# in place — the script never deletes the compose volume or data.
set -uo pipefail

IMAGE="agentflow:s15-08"
BUILD=1
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
# Native (Windows) form of the root: docker.exe does not understand MSYS paths.
ROOT_NATIVE="$(cygpath -w "$ROOT")"
COMPOSE_FILE="$ROOT_NATIVE/infra/compose/docker-compose.yml"
NETWORK="agentflow"
HEALTH_TIMEOUT=180          # seconds to wait for the container to become healthy
OUTAGE_SAMPLES=6            # samples taken during the Redis outage window
OUTAGE_SAMPLE_SECONDS=2
TEST_API_PORT=18095        # host port for the API container
COMPOSE_UP=0               # whether this script brought the core stack up
REDIS_RESTARTED=0          # whether the script stopped Redis and must restart it
CONTAINERS=()

usage() {
  sed -n '2,26p' "$0" | sed 's/^# \{0,1\}//'
  exit 0
}

# --- helpers ------------------------------------------------------------------

log() { printf '  %s\n' "$*"; }
die() { echo "ERROR: $*" >&2; exit 1; }

cleanup() {
  for c in "${CONTAINERS[@]}"; do
    docker rm -f "$c" >/dev/null 2>&1 || true
  done
  # Redis is stopped in place during the outage — always bring it back.
  if [[ "$REDIS_RESTARTED" -eq 1 ]]; then
    log "restarting the redis container this script stopped (cleanup)"
    docker start agentflow-redis >/dev/null 2>&1 || true
  fi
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

require_helm() {
  command -v helm >/dev/null 2>&1 || die "helm is not installed or not on PATH"
}

require_python3() {
  command -v python3 >/dev/null 2>&1 \
    || die "python3 is not installed or not on PATH (the rendered chart is parsed with it)"
}

# Read a probe path ("startup"|"readiness"|"liveness") from the RENDERED chart.
# Args: <probe-kind>. Prints the path (e.g. "/actuator/health/liveness").
probe_path() {
  local kind="$1"
  RENDER_TEXT="$RENDERED" python3 - "$kind" <<'PY'
import os, re, sys

kind = sys.argv[1]
rendered = os.environ["RENDER_TEXT"]
# Match the first occurrence of the named probe's httpGet path (all three roles render
# the same probes; the first Deployment is ground truth).
m = re.search(
    rf'(?ms)^(\s*){kind}Probe:\n(\s*)httpGet:\n(\s*)path: "([^"]+)"',
    rendered)
if not m:
    print(f"probe path not found in rendered chart: {kind}", file=sys.stderr)
    sys.exit(1)
print(m.group(4))
PY
}

# Read the container's health status through the host-mapped port.
# NOTE: this host's curl can exit 23 even on a healthy 200, so the status is read from
# -w and the exit code is never consulted. The max time defaults to 5s (fast probe paths);
# the bare aggregate takes the full redis command-timeout (5s) during an outage, so it is
# given a generous max time and its slowness is expected, never fatal.
probe_status() {
  local port="$1" path="$2" max="${3:-5}"
  curl -s -o /dev/null -w '%{http_code}' --max-time "$max" "http://127.0.0.1:${port}${path}" 2>/dev/null
}

wait_healthy() {
  # $1 host port; $2 probe path — the container is healthy when the startup path answers 200.
  local port="$1" path="$2"
  local deadline=$((SECONDS + HEALTH_TIMEOUT))
  while (( SECONDS < deadline )); do
    local code
    code=$(probe_status "$port" "$path")
    if [[ "$code" == "200" ]]; then
      return 0
    fi
    sleep 2
  done
  return 1
}

container_running() {
  docker inspect --format '{{.State.Running}}' "$1" 2>/dev/null
}

# --- main ---------------------------------------------------------------------

main() {
  echo "==> AgentFlow probe-robustness smoke test (S15-08)"

  require_docker
  require_helm
  require_python3

  echo
  echo "-- Rendering the chart to read the probe paths"
  RENDERED=$(helm template agentflow "$ROOT_NATIVE/infra/helm/agentflow" -f "$ROOT_NATIVE/infra/helm/agentflow/values-local.yaml") \
    || die "helm template failed — the chart does not render"

  local startup_path readiness_path liveness_path
  startup_path=$(probe_path startup) || die "startup probe path missing from the rendered chart"
  readiness_path=$(probe_path readiness) || die "readiness probe path missing from the rendered chart"
  liveness_path=$(probe_path liveness) || die "liveness probe path missing from the rendered chart"

  # The S15-08 design constraint: startup proves the app is up and listening. It must hit the
  # same process-level group as the liveness probe — never the aggregate /actuator/health,
  # which would fail on a transient provider outage.
  if [[ "$startup_path" != "$liveness_path" ]]; then
    die "startup probe path ${startup_path} differs from the liveness probe path ${liveness_path} — startup must prove the app is up (process-level), never the aggregate"
  fi
  log "startup=${startup_path}  readiness=${readiness_path}  liveness=${liveness_path}"

  # ---- image ─────────────────────────────────────────────────────────────────
  echo
  echo "-- Building the image (agentflow) if requested"
  if [[ "$BUILD" -eq 1 ]]; then
    docker build -t "$IMAGE" -f "$ROOT_NATIVE/infra/docker/Dockerfile" "$ROOT_NATIVE" \
      || die "docker build failed"
  else
    docker image inspect "$IMAGE" >/dev/null 2>&1 \
      || die "image $IMAGE not found (build it or pass --image)"
  fi

  # ---- Redis (the outage provider) ───────────────────────────────────────────
  echo
  echo "-- Checking the compose core stack (redis only — the API container does not need the DB)"
  if ! docker ps --format '{{.Names}}' | grep -qw agentflow-redis; then
    echo "  redis not running — starting the core profile (it will be torn down at the end)"
    docker compose --file "$COMPOSE_FILE" --profile core up -d redis || die "failed to start the redis service"
    COMPOSE_UP=1
  else
    echo "  redis already running — reusing it"
  fi

  local deadline=$((SECONDS + 120))
  local redis_status
  while (( SECONDS < deadline )); do
    redis_status=$(docker inspect --format '{{.State.Health.Status}}' agentflow-redis 2>/dev/null || echo missing)
    if [[ "$redis_status" == "healthy" ]]; then
      break
    fi
    sleep 5
  done
  [[ "$redis_status" == "healthy" ]] || die "redis did not become healthy (status: $redis_status)"
  log "redis=healthy"

  # ---- boot the API container ────────────────────────────────────────────────
  echo
  echo "-- Booting the API container (default profile, Redis enabled, on the agentflow network)"
  local api_container="agentflow-probes-api-$$"
  CONTAINERS+=("$api_container")
  docker run -d --name "$api_container" \
      --network "$NETWORK" \
      --read-only --tmpfs '/app/tmp:rw,nosuid,nodev,size=64m,mode=0755,uid=10001,gid=10001' \
      -e AGENTFLOW_REDIS_ENABLED='true' \
      -e AGENTFLOW_REDIS_HOST='redis' \
      -e AGENTFLOW_REDIS_PORT='6379' \
      -p "${TEST_API_PORT}:8080" \
      "$IMAGE" >/dev/null \
    || die "failed to start the API container"

  if ! wait_healthy "$TEST_API_PORT" "$startup_path"; then
    docker logs "$api_container" 2>&1 | tail -30
    die "API container did not become healthy within ${HEALTH_TIMEOUT}s"
  fi
  log "healthy (startup path ${startup_path} -> 200)"

  local code
  code=$(probe_status "$TEST_API_PORT" "$startup_path")
  [[ "$code" == "200" ]] || die "startup probe path ${startup_path} returned ${code} (not 200)"
  code=$(probe_status "$TEST_API_PORT" "$readiness_path")
  [[ "$code" == "200" ]] || die "readiness probe path ${readiness_path} returned ${code} (not 200)"
  code=$(probe_status "$TEST_API_PORT" "$liveness_path")
  [[ "$code" == "200" ]] || die "liveness probe path ${liveness_path} returned ${code} (not 200)"
  code=$(probe_status "$TEST_API_PORT" "/actuator/health" 15)
  [[ "$code" == "200" ]] || die "bare /actuator/health returned ${code} (expected 200 with Redis healthy)"
  log "probes and aggregate all 200 with Redis healthy"

  # ---- simulate the outage: stop Redis ──────────────────────────────────────
  echo
  echo "-- Simulating the short Redis outage (docker stop agentflow-redis)"
  docker stop agentflow-redis >/dev/null || die "failed to stop the redis container"
  REDIS_RESTARTED=1

  for (( i = 1; i <= OUTAGE_SAMPLES; i++ )); do
    local startup_code readiness_code liveness_code aggregate_code
    startup_code=$(probe_status "$TEST_API_PORT" "$startup_path")
    readiness_code=$(probe_status "$TEST_API_PORT" "$readiness_path")
    liveness_code=$(probe_status "$TEST_API_PORT" "$liveness_path")
    aggregate_code=$(probe_status "$TEST_API_PORT" "/actuator/health" 15)

    [[ "$startup_code" == "200" ]] \
      || die "startup probe path returned ${startup_code} during the outage (sample ${i}/${OUTAGE_SAMPLES}) — a provider outage must never fail the probe"
    [[ "$readiness_code" == "200" ]] \
      || die "readiness probe path returned ${readiness_code} during the outage (sample ${i}/${OUTAGE_SAMPLES}) — a provider outage must never fail the probe"
    [[ "$liveness_code" == "200" ]] \
      || die "liveness probe path returned ${liveness_code} during the outage (sample ${i}/${OUTAGE_SAMPLES}) — a provider outage must never fail the probe"
    [[ "$aggregate_code" == "503" ]] \
      || die "bare /actuator/health returned ${aggregate_code} during the outage (expected 503 — the outage signal for operators)"

    local running
    running=$(container_running "$api_container")
    [[ "$running" == "true" ]] \
      || die "API container exited during the outage (sample ${i}) — a provider outage must never crash the pod"

    log "outage sample ${i}/${OUTAGE_SAMPLES}: startup=200 readiness=200 liveness=200 aggregate=503 container=up"
    sleep "$OUTAGE_SAMPLE_SECONDS"
  done

  # ---- recovery: Redis back up ────────────────────────────────────────────────
  echo
  echo "-- Restarting redis and waiting for recovery"
  docker start agentflow-redis >/dev/null || die "failed to restart the redis container"
  REDIS_RESTARTED=0  # the container is back up — the trap must not double-start it

  local recovery_deadline=$((SECONDS + HEALTH_TIMEOUT))
  local recovered=0
  while (( SECONDS < recovery_deadline )); do
    code=$(probe_status "$TEST_API_PORT" "/actuator/health" 15)
    if [[ "$code" == "200" ]]; then
      recovered=1
      break
    fi
    sleep 2
  done
  [[ "$recovered" -eq 1 ]] || die "bare /actuator/health did not return 200 within ${HEALTH_TIMEOUT}s after Redis recovered"
  log "aggregate 200 again (recovery)"

  echo
  echo "==> PROBE ROBUSTNESS SMOKE TEST: PASS"
}

while (($#)); do
  case "$1" in
    --image) IMAGE="${2:?--image needs a value}"; BUILD=0; shift 2 ;;
    --image=*) IMAGE="${1#*=}"; BUILD=0; shift ;;
    --help|-h) usage ;;
    *) echo "error: unknown argument '$1' (use --help)" >&2; exit 2 ;;
  esac
done

main
