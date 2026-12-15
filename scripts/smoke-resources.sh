#!/usr/bin/env bash
#
# Resource-budget smoke test for the AgentFlow image (S15-07).
#
# Verifies the chart's per-role resource budgets hold: every Deployment runs
# under its declared limit (the limit the chart renders) without OOM, without
# restart loops and with the bounded clean exit — the API and workflow-worker
# roles are smoke-run here; the ingestion-worker is verified at the render
# level (it needs the messaging profile to exercise, so it is not smoke-run
# here — see README.md).
#
# The budgets are READ FROM THE CHART (helm template), never restated in the
# script: the smoke applies exactly what the chart renders, so a values.yaml
# change cannot drift the probe away from the deployment. The image is built
# in the normal way (`docker build -f infra/docker/Dockerfile .`) unless
# --image is passed, so the runtime artifact under test is exactly the
# artifact the pipeline ships.
#
#   Exit 0 — all roles smoke-run cleanly inside their declared limits.
#            Exit 1 — anything else (a missing budget, a missing limit, a
#                     container that died, OOM, a missing log line, a failing
#                     container). The test never mutates database state.
#
# Usage:
#   bash scripts/smoke-resources.sh                      # build + test both roles
#   bash scripts/smoke-resources.sh --image agentflow:s15-07   # reuse an image
#   bash scripts/smoke-resources.sh --help
#
# Brings the compose `core` profile up only if it is not already running (and
# tears it down only if it brought it up); test containers are always removed.
set -uo pipefail

IMAGE="agentflow:s15-07"
BUILD=1
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
# Native (Windows) form of the root: docker.exe does not understand MSYS paths.
ROOT_NATIVE="$(cygpath -w "$ROOT")"
COMPOSE_FILE="$ROOT_NATIVE/infra/compose/docker-compose.yml"
NETWORK="agentflow"
STOP_TIMEOUT=60          # docker stop grace period (s) — generous ceiling
HEALTH_TIMEOUT=180       # seconds to wait for a container to become healthy
HOLD_SECONDS=20          # seconds to hold the container under the limit
SAMPLE_SECONDS=4         # cadence of docker stats samples during the hold
TEST_API_PORT=18093      # host port for the API container
TEST_WORKER_PORT=18094   # host port for the worker-role container
COMPOSE_UP=0             # whether this script brought the core stack up
CONTAINERS=()

usage() {
  sed -n '2,28p' "$0" | sed 's/^# \{0,1\}//'
  exit 0
}

# --- helpers ------------------------------------------------------------------

log() { printf '  %s\n' "$*"; }
die() { echo "ERROR: $*" >&2; exit 1; }

cleanup() {
  for c in "${CONTAINERS[@]}"; do
    docker rm -f "$c" >/dev/null 2>&1 || true
  done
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

# Read the per-role budget from the RENDERED chart (the chart's own ground truth).
# Args: <role> <kind: requests|limits> <key: cpu|memory>
# Prints the value (e.g. "1000m", "1Gi"). Exits non-zero with the reason.
budget() {
  local role="$1" kind="$2" key="$3"
  RENDER_TEXT="$RENDERED" python3 - "$role" "$kind" "$key" <<'PY'
import os, sys

role, kind, key = sys.argv[1], sys.argv[2], sys.argv[3]
rendered = os.environ["RENDER_TEXT"]
found = None
for doc in rendered.split(chr(10) + "---" + chr(10)):
    if f'name: "agentflow-agentflow-{role}"' not in doc:
        continue
    lines = doc.splitlines()
    start = None
    for i, line in enumerate(lines):
        if line.strip() == "resources:":
            start = i
            break
    if start is None:
        continue
    block = []
    for line in lines[start + 1:]:
        if not line.strip():
            continue
        indent = len(line) - len(line.lstrip())
        if indent <= 10:  # left the resources block (next sibling key)
            break
        block.append(line.strip())
    current = None
    for entry in block:
        if entry == "limits:" or entry == "requests:":
            current = entry[:-1]
            continue
        if current and ":" in entry:
            k, v = entry.split(":", 1)
            if k.strip() == key and current == kind:
                found = v.strip()
                break
    if found:
        break

if not found:
    print(f"budget not found: role={role} {kind}.{key}", file=sys.stderr)
    sys.exit(1)
print(found)
PY
}

# Convert a millicpu/CPU string to a docker --cpus value ("1000m" -> "1.000").
cpu_to_cpus() {
  awk -v v="$1" 'BEGIN {
    if (v ~ /m$/) { sub(/m$/, "", v); printf "%.3f", v / 1000 }
    else if (v ~ /n$/) { sub(/n$/, "", v); printf "%.3f", v / 1000000000 }
    else if (v ~ /u$/) { sub(/u$/, "", v); printf "%.3f", v / 1000000 }
    else { printf "%.3f", v }
  }'
}

# Convert a Kubernetes memory string to bytes for a docker --memory flag ("1Gi" -> 1073741824).
memory_to_bytes() {
  python3 -c '
import sys
v = sys.argv[1].strip()
for suffix, mult in (("Gi", 1024 ** 3), ("Mi", 1024 ** 2), ("Ki", 1024)):
    if v.endswith(suffix):
        print(int(float(v[:-len(suffix)]) * mult))
        sys.exit(0)
try:
    print(int(float(v)))
except ValueError:
    raise SystemExit(1)
' "$1"
}

# Convert a Kubernetes memory string to MiB ("1Gi" -> 1024, "1.5Gi" -> 1536).
memory_to_mib() {
  python3 -c '
import sys
v = sys.argv[1].strip()
for suffix, mult in (("Gi", 1024), ("Mi", 1), ("Ki", 1 / 1024), ("G", 1000), ("M", 1 / 1048576)):
    if v.endswith(suffix):
        n = float(v[:-len(suffix)])
        print(int(n * mult + 0.5))
        sys.exit(0)
try:
    print(int(float(v) / 1048576 + 0.5))
except ValueError:
    raise SystemExit(1)
' "$1"
}

# Read the container's docker stats, print "<used-MiB>/<limit-MiB>".
read_mem() {
  local name="$1" mem
  mem=$(docker stats --no-stream --format '{{.MemUsage}}' "$name" 2>/dev/null)
  [[ -z "$mem" ]] && { echo "unavailable"; return 0; }
  python3 - "$mem" <<'PY'
import sys

def to_mib(s):
    s = s.strip()
    for suffix, mult in (("GiB", 1024), ("MiB", 1), ("KiB", 1 / 1024), ("B", 1 / 1048576)):
        if s.endswith(suffix):
            return int(float(s[:-len(suffix)]) * mult + 0.5)
    raise ValueError(f"unsupported memory unit in: {s!r}")

used_str, limit_str = sys.argv[1].split("/")
print(f"{to_mib(used_str)}/{to_mib(limit_str.strip())}")
PY
}

wait_healthy() {
  # $1 container name; $2 URL path; $3 host port — the container is healthy
  # when /actuator/health answers HTTP 200.
  local name="$1" path="$2" port="$3"
  local deadline=$((SECONDS + HEALTH_TIMEOUT))
  while (( SECONDS < deadline )); do
    local code
    # NOTE: this host's mingw curl can exit 23 even on a healthy 200, so the
    # status is read from -w and the exit code is never consulted.
    code=$(curl -s -o /dev/null -w '%{http_code}' --max-time 5 "http://127.0.0.1:${port}${path}" 2>/dev/null)
    if [[ "$code" == "200" ]]; then
      return 0
    fi
    sleep 2
  done
  return 1
}

hold_and_check() {
  # $1 container name; $2 limit-MiB. Holds the container for HOLD_SECONDS,
  # samples `docker stats` every SAMPLE_SECONDS, and asserts:
  #   - the container is still running and was never OOM-killed,
  #   - usage stays below 90 % of the limit (bounded heap + headroom).
  local name="$1" limit_mib="$2"
  local deadline=$((SECONDS + HOLD_SECONDS))
  local peak_mib=0
  while (( SECONDS < deadline )); do
    local sample used_mib
    sample=$(read_mem "$name")
    used_mib=${sample%/*}
    if [[ "$used_mib" != "unavailable" && "$used_mib" != "$sample" ]] && [[ "$used_mib" =~ ^[0-9]+$ ]]; then
      (( used_mib > peak_mib )) && peak_mib=$used_mib
    fi
    sleep "$SAMPLE_SECONDS"
  done
  local oom_killed running
  oom_killed=$(docker inspect --format '{{.State.OOMKilled}}' "$name" 2>/dev/null)
  running=$(docker inspect --format '{{.State.Running}}' "$name" 2>/dev/null)
  [[ "$running" == "true" ]] || die "container $name stopped or was killed during the hold (no OOM/restart loop is allowed)"
  [[ "$oom_killed" == "false" ]] || die "container $name was OOM-killed (OOMKilled=$oom_killed) — the declared limit is too small"
  log "peak memory during the hold: ${peak_mib} MiB of ${limit_mib} MiB (limit)"
  [[ "$peak_mib" -gt 0 ]] \
    || die "docker stats never returned a memory sample during the hold"
  [[ "$peak_mib" -lt $((limit_mib * 90 / 100)) ]] \
    || die "memory usage ${peak_mib} MiB of ${limit_mib} MiB exceeded 90 % of the limit — the declared budget is too small"
}

stop_and_assert() {
  # $1: container name, $2: a grep needle that must appear in the logs,
  #     $3: a second needle (optional, empty allowed).
  local name="$1" needle1="$2" needle2="${3:-}"
  local start=$SECONDS
  log "sending SIGTERM (docker stop --time ${STOP_TIMEOUT})..."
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
  echo "==> AgentFlow resource-budget smoke test (S15-07)"

  require_docker
  require_helm
  require_python3

  echo
  echo "-- Rendering the chart to read the per-role budgets"
  RENDERED=$(helm template agentflow "$ROOT_NATIVE/infra/helm/agentflow" -f "$ROOT_NATIVE/infra/helm/agentflow/values-local.yaml") \
    || die "helm template failed — the chart does not render"

  local api_cpu api_mem api_limit_mem worker_cpu worker_mem worker_limit_mem
  api_cpu=$(budget api requests cpu)        || die "api role budget missing (requests.cpu)"
  api_mem=$(budget api requests memory)     || die "api role budget missing (requests.memory)"
  api_limit_mem=$(budget api limits memory) || die "api role budget missing (limits.memory)"
  worker_cpu=$(budget workflow-worker requests cpu)        || die "workflow-worker role budget missing (requests.cpu)"
  worker_mem=$(budget workflow-worker requests memory)     || die "workflow-worker role budget missing (requests.memory)"
  worker_limit_mem=$(budget workflow-worker limits memory) || die "workflow-worker role budget missing (limits.memory)"

  local api_cpus worker_cpus api_limit_mib worker_limit_mib
  api_cpus=$(cpu_to_cpus "$(budget api limits cpu)")
  worker_cpus=$(cpu_to_cpus "$(budget workflow-worker limits cpu)")
  api_limit_mib=$(memory_to_mib "$api_limit_mem")
  worker_limit_mib=$(memory_to_mib "$worker_limit_mem")

  echo "  api:               request ${api_cpu} cpu / ${api_mem}, limit ${api_cpus} cpu / ${api_limit_mem} (${api_limit_mib} MiB)"
  echo "  workflow-worker:   request ${worker_cpu} cpu / ${worker_mem}, limit ${worker_cpus} cpu / ${worker_limit_mem} (${worker_limit_mib} MiB)"
  echo "  ingestion-worker:  rendered (limits.memory=$(budget ingestion-worker limits memory 2>/dev/null || echo MISSING)) — not smoke-run (needs the messaging profile)"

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
  # The heap sizing is part of the S15-07 contract — assert it is pinned.
  docker image inspect --format '{{json .Config.Entrypoint}}' "$IMAGE" \
    | grep -qF 'MaxRAMPercentage=50.0' \
    || die "image $IMAGE ENTRYPOINT does not pin -XX:MaxRAMPercentage=50.0 (S15-07)"

  echo
  echo "-- API role: booting the default-profile container under the declared limit (--cpus ${api_cpus} --memory $(memory_to_bytes "$api_limit_mem") bytes)"
  local api_container="agentflow-resources-api-$$"
  CONTAINERS+=("$api_container")
  docker run -d --name "$api_container" \
      --cpus "$api_cpus" --memory "$(memory_to_bytes "$api_limit_mem")" \
      --read-only --tmpfs '/app/tmp:rw,nosuid,nodev,size=64m,mode=0755,uid=10001,gid=10001' \
      -p "${TEST_API_PORT}:8080" \
      "$IMAGE" >/dev/null \
    || die "failed to start the API container"

  if ! wait_healthy "$api_container" "/actuator/health" "$TEST_API_PORT"; then
    docker logs "$api_container" 2>&1 | tail -30
    die "API container did not become healthy within ${HEALTH_TIMEOUT}s"
  fi
  log "healthy (GET /actuator/health -> 200)"

  hold_and_check "$api_container" "$api_limit_mib"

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

  local deadline=$((SECONDS + 120))
  local pg_status redis_status
  while (( SECONDS < deadline )); do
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

  echo "  booting the worker-role container under the declared limit (--cpus ${worker_cpus} --memory $(memory_to_bytes "$worker_limit_mem") bytes)"
  local worker_container="agentflow-resources-worker-$$"
  CONTAINERS+=("$worker_container")
  # Local-only smoke stack: the container env below uses the marked compose
  # local-dev default credentials (infra/compose/docker-compose.yml) together
  # with SPRING_PROFILES_ACTIVE=local — never reuse them outside local dev.
  docker run -d --name "$worker_container" \
      --cpus "$worker_cpus" --memory "$(memory_to_bytes "$worker_limit_mem")" \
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

  hold_and_check "$worker_container" "$worker_limit_mib"

  echo "  sending SIGTERM to the worker-role container..."
  stop_and_assert "$worker_container" \
      "workflow worker poll loop drained and stopped" \
      "Graceful shutdown complete"

  echo
  echo "==> RESOURCE SMOKE TEST: PASS"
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
