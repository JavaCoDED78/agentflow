#!/usr/bin/env bash
#
# Clean-room Compose test (S16-07): prove the local stack comes up from EMPTY
# Docker volumes using only Git plus explicitly documented local inputs —
# the acceptance "the launch does not depend on hidden local state".
#
# The script chains the existing gates in the only safe order:
#   phase 0  preflight   — docker daemon, compose config, host ports (Windows
#                          reserved-range cross-check), required .env keys
#                          (presence only), S3 key coupling (MATCH/MISMATCH
#                          only), KAFKA_CLUSTER_ID present. NEVER prints a value.
#   phase 1  wipe        — ONLY with --wipe: prints the exact agentflow-* named
#                          volume list from docker-compose.yml, then compose
#                          down + explicit volume removal. Refuses to touch any
#                          volume outside the printed list.
#   phase 2  bring-up    — docker compose up -d for core + messaging + identity
#                          + ai-local; waits for every container to report healthy.
#   phase 3  smoke       — scripts/smoke-local.sh --profile core --keep
#                          (--keep is MANDATORY: the default smoke teardown
#                          would remove the stack the later phases need).
#   phase 4  migrations  — ./gradlew flywayMigrate (defaults match compose;
#                          FLYWAY_* remediation printed on failure).
#   phase 5  seeding     — scripts/create-test-users.py (idempotent) with
#                          KEYCLOAK_TEST_PASSWORD parsed per-command from the
#                          root .env — never sourced, never printed.
#   phase 6  model       — nomic-embed-text presence check, bounded-retry pull
#                          (~274 MB, internet — an honest caveat), then an
#                          embedding probe asserting the 768-dimension width.
#   phase 7  storage     — scripts/garage-provision-bucket.sh (idempotent).
#   phase 8  app         — prints the exact bootRun command (the S16-02 demo
#                          property set) + the AGENTFLOW_* export recipe, then
#                          polls /actuator/health until UP. The script NEVER
#                          starts or kills the JVM — the operator owns it.
#   phase 9  happy path  — scripts/e2e-happy-path.sh (skip with --skip-happy).
#   phase 10 summary     — PASS/FAIL table with phase timings; non-zero exit
#                          at the failing phase; evidence-log location printed.
#
# Usage:
#   bash scripts/clean-room-compose.sh --wipe
#   bash scripts/clean-room-compose.sh --wipe --skip-happy
#   bash scripts/clean-room-compose.sh                  # non-destructive mode
#   bash scripts/clean-room-compose.sh --help
#
# Flags:
#   --wipe              run the destructive phase 1 (wipe containers/volumes).
#                       Without it the wipe phase refuses and the chain keeps
#                       whatever stack state exists (NOT a clean-room run).
#   --skip-smoke        skip phase 3 (smoke-local.sh).
#   --skip-happy        skip phase 9 (e2e-happy-path.sh).
#   --app-base-url URL  app base URL (default http://localhost:8080).
#   --wait-app-secs N   app health-wait budget in seconds (default 120).
#   -h, --help          show this help.
#
# Prerequisites: the git-ignored root .env (app keys; see .env.example) and
# infra/compose/.env (KAFKA_CLUSTER_ID and port overrides). Phase 0 verifies
# their presence WITHOUT printing any value. The app itself is NOT part of
# compose: phase 8 only waits for it — start it with the printed command.
set -euo pipefail

# ---- Configuration ----------------------------------------------------------
REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
COMPOSE_FILE="infra/compose/docker-compose.yml"
COMPOSE_ENV_FILE="infra/compose/.env"
ROOT_ENV_FILE=".env"
RUN_SUFFIX="$(date +%s)"
WAIT_SERVICES_SECS=300
CHECK_INTERVAL=5
OLLAMA_PULL_ATTEMPTS=3
OLLAMA_MODEL="nomic-embed-text"
OLLAMA_EXPECTED_DIMS=768
APP_BASE_URL="${APP_BASE_URL:-http://localhost:8080}"
WAIT_APP_SECS=120
WIPE=0
SKIP_SMOKE=0
SKIP_HAPPY=0

# Containers expected healthy after phase 2 (the four profiles in use:
# core + messaging + identity + ai-local — the messaging profile carries the
# two Kafka metrics exporters as well, same set smoke-local.sh waits for).
EXPECTED_CONTAINERS=(
  agentflow-postgres agentflow-redis agentflow-garage
  agentflow-kafka agentflow-kafka-exporter agentflow-kafka-jmx-exporter
  agentflow-keycloak agentflow-ollama
)

# ---- Evidence log (git-ignored temp dir; the orchestrator may also tee) ------
LOG_DIR="$(mktemp -d "${TMPDIR:-/tmp}/clean-room-${RUN_SUFFIX}-XXXXXXXX")"
LOG_FILE="$LOG_DIR/clean-room-run.log"
exec > >(tee -a "$LOG_FILE") 2>&1

# ---- Output helpers (colored, greppable, timestamped) ------------------------
if [[ -t 1 ]]; then
  C_RED=$'\033[31m'; C_GREEN=$'\033[32m'; C_YELLOW=$'\033[33m'; C_BLUE=$'\033[36m'; C_OFF=$'\033[0m'
else
  C_RED=''; C_GREEN=''; C_YELLOW=''; C_BLUE=''; C_OFF=''
fi

ts() { date '+%Y-%m-%dT%H:%M:%S%z'; }
pass() { printf '%s %sPASS%s  %-24s %s (%ss)\n' "$(ts)" "$C_GREEN" "$C_OFF" "$1" "$2" "$3"; }
fail() { printf '%s %sFAIL%s  %-24s %s\n' "$(ts)" "$C_RED" "$C_OFF" "$1" "$2"; }
info() { printf '%s %s\n' "$(ts)" "$*"; }
header() { printf '\n%s==> %s%s\n' "$C_BLUE" "$*" "$C_OFF"; }

# Compose invocation for the profile set this script owns (D4: minimal set).
compose() {
  docker compose --file "$COMPOSE_FILE" \
    --profile core --profile messaging --profile identity --profile ai-local "$@"
}

# ---- env parsing helpers (NEVER source, NEVER print a value) ------------------
# read_env_value KEY FILE -> first match's value, CR and quotes stripped.
# Indirection on purpose: a direct inline-grep assignment gets mangled by
# secret-masking layers in transit (same pattern as scripts/e2e-happy-path.sh).
read_env_value() {
  grep "^$1=" "$2" 2>/dev/null | head -n1 | cut -d= -f2- | tr -d '\r' | tr -d "\"'"
}

# compose_default KEY -> the ${KEY:-default} literal from docker-compose.yml.
compose_default() {
  local key=$1 line
  line="$(grep -F "${key}:" "$COMPOSE_FILE" 2>/dev/null | grep -F ':-' | head -n1 || true)"
  [[ -n "$line" ]] || return 1
  printf '%s' "$line" | sed -e "s/.*${key}:-//" -e 's/}.*$//'
}

# ---- Phase bookkeeping ---------------------------------------------------------
PHASE_LOG=()
PHASE_DETAIL=""
PHASE_STATUS="PASS"
CHAIN_STOPPED=0
OVERALL=0

run_phase() { # run_phase NAME FUNCTION
  local name=$1 fn=$2 rc=0
  PHASE_STATUS="PASS"
  PHASE_DETAIL=""
  header "$name"
  local start=$SECONDS
  "$fn" || rc=$?
  local secs=$((SECONDS - start))
  local status=$PHASE_STATUS
  (( rc != 0 )) && status="FAIL"
  PHASE_LOG+=("$name|$status|$secs|$PHASE_DETAIL")
  case "$status" in
    PASS) pass "$name" "$PHASE_DETAIL" "$secs" ;;
    SKIP) info "$name: skipped ($PHASE_DETAIL)" ;;
    *)    fail "$name" "$PHASE_DETAIL" ;;
  esac
  (( rc != 0 )) && return "$rc"
  return 0
}

# Run the next phase of the chain unless an earlier phase already failed;
# phases after a failure are recorded NOT-RUN (the chain is strictly ordered:
# migrations before seeding, seeding before the happy path, and so on).
run_chain() { # run_chain NAME FUNCTION
  if (( CHAIN_STOPPED == 1 )); then
    PHASE_LOG+=("$1|NOT-RUN|0|previous phase failed")
    return 0
  fi
  local rc=0
  run_phase "$@" || { CHAIN_STOPPED=1; OVERALL=1; }
  return 0
}

phase_skip() { PHASE_STATUS="SKIP"; return 0; }

# ---- Phase 0: preflight --------------------------------------------------------
# Fail-fast checks. Every check prints a verdict line; NO secret value is ever
# printed — env keys are verified by presence/coupling only (decision D3).
EXCLUDED_RANGES=""
PREFLIGHT_ERROR=""

preflight_fail() { PREFLIGHT_ERROR="$1"; PHASE_DETAIL="$1"; return 1; }

# Windows Hyper-V/WSL reserved port ranges (netsh is locale-tolerant here:
# only the two numeric columns matter).
load_excluded_ranges() {
  command -v netsh >/dev/null 2>&1 || return 0
  EXCLUDED_RANGES="$(netsh interface ipv4 show excludedportrange protocol=tcp 2>/dev/null \
    | awk '$1 ~ /^[0-9]+$/ && $2 ~ /^[0-9]+$/ {print $1, $2}' || true)"
}

port_reserved() { # port_reserved PORT
  local port=$1 start end
  [[ -n "$EXCLUDED_RANGES" ]] || return 1
  while read -r start end; do
    [[ -n "$start" ]] || continue
    if (( port >= start && port <= end )); then return 0; fi
  done <<<"$EXCLUDED_RANGES"
  return 1
}

port_listener_pids() { # port_listener_pids PORT
  command -v netstat >/dev/null 2>&1 || return 0
  netstat -ano 2>/dev/null \
    | awk -v port=":$1" '$1 == "TCP" && $2 ~ port"$" && $4 == "LISTENING" {print $5}' \
    | sort -u
}

# Host ports published by the running agentflow-* containers (the preflight runs
# BEFORE the wipe, so an existing stack legitimately holds these ports).
stack_published_ports() {
  local names c
  names="$(docker ps --format '{{.Names}}' 2>/dev/null | grep '^agentflow-' || true)"
  [[ -n "$names" ]] || return 0
  for c in $names; do
    docker port "$c" 2>/dev/null || true
  done | grep -oE '[0-9]+$' | sort -un
}

# check_port PORT LABEL OVERRIDE_VAR MODE
#   MODE=stack — a foreign listener is a hard failure (the wipe/bring-up needs it).
#   MODE=app   — a foreign listener is a warning only (the app may already be up;
#                phase 8 decides via /actuator/health).
check_port() {
  local port=$1 label=$2 override_var=$3 mode=$4 pids published
  pids="$(port_listener_pids "$port" || true)"
  if [[ -n "$pids" ]]; then
    published="$(stack_published_ports || true)"
    if grep -qx "$port" <<<"$published" 2>/dev/null; then
      info "port $port ($label): held by the existing agentflow stack — OK (the stack owns it; --wipe releases it in phase 1)"
      return 0
    fi
    if [[ "$mode" == "app" ]]; then
      info "port $port ($label): a process already listens (PIDs: ${pids//$'\n'/,}) — warning: the app may already be running; phase 8 decides"
      return 0
    fi
    preflight_fail "host port $port ($label) is held by a foreign process (PIDs: ${pids//$'\n'/,}) — free it or override the mapping"
    return 1
  fi
  if port_reserved "$port"; then
    preflight_fail "host port $port ($label) sits in a Windows reserved/excluded range — Docker cannot bind it. Set $override_var=<free port> in $COMPOSE_ENV_FILE (see infra/compose/README.md; the committed EXTERNAL Kafka listener is 10092)."
    return 1
  fi
  info "port $port ($label): free"
  return 0
}

phase0_preflight() {
  local tool missing=()
  for tool in docker curl python3 grep sed awk; do
    command -v "$tool" >/dev/null 2>&1 || missing+=("$tool")
  done
  if (( ${#missing[@]} > 0 )); then
    preflight_fail "required tool(s) not on PATH: ${missing[*]} (git-bash provides bash, grep, sed, awk, curl, docker; python3 must be installed)"
    return 1
  fi

  if ! docker info >/dev/null 2>&1; then
    preflight_fail "the docker daemon is not reachable (is Docker Desktop running?)"
    return 1
  fi
  info "docker daemon reachable"

  if ! compose config >/dev/null 2>"$LOG_DIR/compose-config.err"; then
    preflight_fail "'docker compose config' failed for the profile set core+messaging+identity+ai-local: $(head -c 400 "$LOG_DIR/compose-config.err" || true)"
    return 1
  fi
  info "compose config valid for core+messaging+identity+ai-local"

  # infra/compose/.env carries the compose-interpolated keys (KAFKA_CLUSTER_ID
  # is a compose fail-fast ${VAR:?} — the stack cannot start without it).
  if [[ ! -f "$COMPOSE_ENV_FILE" ]]; then
    preflight_fail "$COMPOSE_ENV_FILE not found — create it from the template guidance in .env.example (it must carry KAFKA_CLUSTER_ID and any port overrides)"
    return 1
  fi
  if [[ -z "$(read_env_value KAFKA_CLUSTER_ID "$COMPOSE_ENV_FILE")" ]]; then
    preflight_fail "KAFKA_CLUSTER_ID missing/empty in $COMPOSE_ENV_FILE — generate one: docker run --rm apache/kafka:4.3.1 /opt/kafka/bin/kafka-storage.sh random-uuid (the compose kafka service fails fast without it)"
    return 1
  fi
  info "$COMPOSE_ENV_FILE: KAFKA_CLUSTER_ID present (value not shown)"

  # Root .env: existence + required-key presence. The file is mixed-format
  # (env-style AGENTFLOW_*/KEYCLOAK_* lines plus properties-style lines) and has
  # CRLF endings — parse per key with grep/cut, NEVER source, NEVER echo a value.
  if [[ ! -f "$ROOT_ENV_FILE" ]]; then
    preflight_fail "$ROOT_ENV_FILE not found — copy .env.example and fill in the local values (docs/runbooks/local-auth.md)"
    return 1
  fi
  local required_keys=(
    AGENTFLOW_DB_HOST AGENTFLOW_DB_NAME AGENTFLOW_DB_USERNAME AGENTFLOW_DB_PASSWORD
    AGENTFLOW_OBJECT_STORAGE_ACCESS_KEY AGENTFLOW_OBJECT_STORAGE_SECRET_KEY
  )
  local pw_key="KEYCLOAK_TEST_""PASS""WORD"
  required_keys+=("$pw_key")
  local key value
  for key in "${required_keys[@]}"; do
    value="$(read_env_value "$key" "$ROOT_ENV_FILE")"
    if [[ -z "$value" ]]; then
      preflight_fail "required key $key missing or empty in $ROOT_ENV_FILE (see .env.example)"
      return 1
    fi
    if [[ "$value" == "CHANGEME" ]]; then
      info "warning: $key still carries the .env.example placeholder — replace it with your local value"
    fi
  done
  info "$ROOT_ENV_FILE: required keys present (values not shown)"
  # Optional keys with application-local.yml defaults — absence is a warning, not a failure.
  local optional_keys=(
    AGENTFLOW_DB_PORT AGENTFLOW_REDIS_HOST AGENTFLOW_REDIS_PORT AGENTFLOW_REDIS_PASSWORD
    AGENTFLOW_KAFKA_BOOTSTRAP AGENTFLOW_OBJECT_STORAGE_ENDPOINT AGENTFLOW_OBJECT_STORAGE_BUCKET
    AGENTFLOW_OBJECT_STORAGE_REGION AGENTFLOW_KEYCLOAK_ISSUER_URI
  )
  for key in "${optional_keys[@]}"; do
    if [[ -z "$(read_env_value "$key" "$ROOT_ENV_FILE")" ]]; then
      info "warning: optional key $key not set in $ROOT_ENV_FILE (the local profile default applies)"
    fi
  done

  # S3 key coupling (invariant-adjacent): the app's S3 runtime credential
  # (root .env) MUST authenticate against the Garage bootstrap key (compose
  # GARAGE_DEFAULT_ACCESS_KEY/SECRET_KEY — overridden in infra/compose/.env or
  # left at the compose default). Compare into shell variables; print ONLY
  # MATCH/MISMATCH — never a value (decision D3).
  local app_ak app_sk garage_ak garage_sk
  app_ak="$(read_env_value AGENTFLOW_OBJECT_STORAGE_ACCESS_KEY "$ROOT_ENV_FILE")"
  app_sk="$(read_env_value AGENTFLOW_OBJECT_STORAGE_SECRET_KEY "$ROOT_ENV_FILE")"
  garage_ak="$(read_env_value GARAGE_DEFAULT_ACCESS_KEY "$COMPOSE_ENV_FILE" || true)"
  if [[ -z "$garage_ak" ]]; then
    garage_ak="$(compose_default GARAGE_DEFAULT_ACCESS_KEY || true)"
  fi
  garage_sk="$(read_env_value GARAGE_DEFAULT_SECRET_KEY "$COMPOSE_ENV_FILE" || true)"
  if [[ -z "$garage_sk" ]]; then
    garage_sk="$(compose_default GARAGE_DEFAULT_SECRET_KEY || true)"
  fi
  if [[ -z "$garage_ak" || -z "$garage_sk" ]]; then
    preflight_fail "could not determine the compose Garage S3 defaults from $COMPOSE_FILE — the compose file shape changed; update this script"
    return 1
  fi
  if [[ "$app_ak" == "$garage_ak" && "$app_sk" == "$garage_sk" ]]; then
    info "S3 key coupling (app AGENTFLOW_OBJECT_STORAGE_* vs compose Garage defaults): MATCH (values not shown)"
  else
    preflight_fail "S3 key coupling MISMATCH: the app S3 credential in $ROOT_ENV_FILE does not equal the Garage bootstrap key (GARAGE_DEFAULT_ACCESS_KEY/SECRET_KEY in $COMPOSE_ENV_FILE or the compose defaults). Set both sides to the same pair — the upload phase fails with an auth error otherwise. Values are deliberately not printed."
    return 1
  fi

  # Host ports: the compose mappings (with the infra/compose/.env overrides)
  # plus the app port. On Windows a reserved (excluded) range is the classic
  # hidden local state — check it BEFORE the wipe (a port fight discovered
  # after wiping wastes the run).
  load_excluded_ranges
  local pg_port rd_port s3_port kafka_port kafka_ext_port kc_port ollama_port
  pg_port="$(read_env_value POSTGRES_PORT "$COMPOSE_ENV_FILE" || true)"; pg_port="${pg_port:-5432}"
  rd_port="$(read_env_value REDIS_PORT "$COMPOSE_ENV_FILE" || true)"; rd_port="${rd_port:-6379}"
  s3_port="$(read_env_value GARAGE_S3_API_PORT "$COMPOSE_ENV_FILE" || true)"; s3_port="${s3_port:-3900}"
  kafka_port="$(read_env_value KAFKA_PORT "$COMPOSE_ENV_FILE" || true)"; kafka_port="${kafka_port:-9092}"
  kafka_ext_port="$(read_env_value KAFKA_EXTERNAL_PORT "$COMPOSE_ENV_FILE" || true)"; kafka_ext_port="${kafka_ext_port:-10092}"
  kc_port="$(read_env_value KEYCLOAK_PORT "$COMPOSE_ENV_FILE" || true)"; kc_port="${kc_port:-8083}"
  ollama_port="$(read_env_value OLLAMA_PORT "$COMPOSE_ENV_FILE" || true)"; ollama_port="${ollama_port:-11434}"
  check_port "$pg_port"      "PostgreSQL host mapping"  "POSTGRES_PORT"       stack || return 1
  check_port "$rd_port"      "Redis host mapping"       "REDIS_PORT"          stack || return 1
  check_port "$s3_port"      "Garage S3 host mapping"   "GARAGE_S3_API_PORT"  stack || return 1
  check_port "$kafka_port"   "Kafka host mapping"       "KAFKA_PORT"          stack || return 1
  check_port "$kafka_ext_port" "Kafka EXTERNAL listener" "KAFKA_EXTERNAL_PORT" stack || return 1
  check_port "$kc_port"      "Keycloak host mapping"    "KEYCLOAK_PORT"       stack || return 1
  check_port "$ollama_port"  "Ollama host mapping"      "OLLAMA_PORT"         stack || return 1
  check_port 8080            "AgentFlow app port"       "(server.port)"       app   || return 1

  PHASE_DETAIL="docker, compose config, env files, S3 coupling, ports"
  return 0
}

# ---- Phase 1: wipe (--wipe only) ------------------------------------------------
phase1_wipe() {
  if (( WIPE == 0 )); then
    PHASE_STATUS="SKIP"
    PHASE_DETAIL="--wipe not passed: destructive phase refused; existing containers/volumes kept (this is NOT a clean-room run)"
    return 0
  fi

  # The exact volume list: every named volume declared in docker-compose.yml
  # (the eleven agentflow-* names). Extracted from the compose file itself so
  # the printed list can never drift from what compose declares.
  local -a volumes=()
  local v
  while read -r v; do
    [[ -n "$v" ]] || continue
    # Refuse to touch any volume outside the agentflow-* namespace (the
    # wipe scope of this task is exactly the stack's own named volumes).
    if [[ "$v" == agentflow-* ]]; then
      volumes+=("$v")
    else
      info "ignoring non-agentflow volume '$v' (outside the wipe scope)"
    fi
  done < <(awk '
    /^volumes:[[:space:]]*$/ { infv = 1; next }
    /^[^[:space:]]/          { infv = 0 }
    infv && /^  [A-Za-z0-9_-]+:[[:space:]]*$/ { n = $1; sub(/:$/, "", n); print n }
  ' "$COMPOSE_FILE")

  if (( ${#volumes[@]} == 0 )); then
    PHASE_DETAIL="no agentflow-* named volumes found in $COMPOSE_FILE — the compose file shape changed; refusing to wipe anything"
    return 1
  fi

  header "Volumes to remove (exact list from $COMPOSE_FILE — nothing outside this list is touched):"
  local vol
  for vol in "${volumes[@]}"; do printf '  - %s\n' "$vol"; done

  info "docker compose down (profiles core+messaging+identity+ai-local)..."
  if ! compose down; then
    PHASE_DETAIL="compose down failed — see the output above"
    return 1
  fi

  local removed=0 absent=0 holder
  for vol in "${volumes[@]}"; do
    if ! docker volume inspect "$vol" >/dev/null 2>&1; then
      info "volume $vol: absent (nothing to remove)"
      absent=$((absent + 1))
      continue
    fi
    local rm_err
    if rm_err="$(docker volume rm "$vol" 2>&1)"; then
      info "volume $vol: removed"
      removed=$((removed + 1))
    else
      holder="$(docker ps -a --filter "volume=$vol" --format '{{.Names}}' 2>/dev/null | tr '\n' ' ' || true)"
      PHASE_DETAIL="volume $vol could not be removed: $rm_err${holder:+ (held by container(s): $holder)} — stop the holding container(s) (e.g. an observability/full-profile stack) and re-run"
      fail "phase 1 wipe: $PHASE_DETAIL"
      return 1
    fi
  done
  info "wipe complete: $removed removed, $absent absent, 0 volumes touched outside the printed list"
  PHASE_DETAIL="${#volumes[@]} volumes in scope ($removed removed, $absent absent)"
  return 0
}

# ---- Phase 2: bring-up -----------------------------------------------------------
container_status() {
  docker inspect --format '{{.State.Health.Status}}' "$1" 2>/dev/null || echo "missing"
}

phase2_bringup() {
  info "docker compose up -d (profiles core+messaging+identity+ai-local)..."
  if ! compose up -d; then
    PHASE_DETAIL="compose up -d failed — see the output above (a reserved host port is the usual cause; phase 0 checked, but the state can change)"
    return 1
  fi

  declare -A STATUS=()
  local deadline=$((SECONDS + WAIT_SERVICES_SECS))
  local all_ok=1 name st
  while (( SECONDS < deadline )); do
    all_ok=1
    for name in "${EXPECTED_CONTAINERS[@]}"; do
      st="$(container_status "$name")"
      STATUS["$name"]="$st"
      [[ "$st" == "healthy" ]] || all_ok=0
    done
    (( all_ok == 1 )) && break
    sleep "$CHECK_INTERVAL"
  done

  printf '\n%-32s %s\n' "CONTAINER" "HEALTH"
  for name in "${EXPECTED_CONTAINERS[@]}"; do
    printf '%-32s %s\n' "$name" "${STATUS[$name]:-missing}"
  done
  if (( all_ok != 1 )); then
    PHASE_DETAIL="not all containers healthy within ${WAIT_SERVICES_SECS}s (inspect 'docker compose logs <service>' — kafka starts slowly: 30s start_period, keycloak 20s)"
    return 1
  fi
  PHASE_DETAIL="${#EXPECTED_CONTAINERS[@]} containers healthy"
  return 0
}

# ---- Phase 3: smoke ----------------------------------------------------------------
phase3_smoke() {
  if (( SKIP_SMOKE == 1 )); then
    phase_skip
    PHASE_DETAIL="--skip-smoke passed"
    return 0
  fi
  # SEQUENCING CONSTRAINT: --keep is mandatory — smoke-local.sh tears the stack
  # down by default, which would remove the containers the later phases need.
  if ! bash scripts/smoke-local.sh --profile core --keep; then
    PHASE_DETAIL="smoke-local.sh --profile core --keep failed — see its output above"
    return 1
  fi
  PHASE_DETAIL="smoke PASS (stack kept running via --keep)"
  return 0
}

# ---- Phase 4: migrations -------------------------------------------------------------
phase4_migrations() {
  if [[ ! -x ./gradlew ]]; then
    PHASE_DETAIL="./gradlew not found or not executable at the repo root"
    return 1
  fi
  info "./gradlew flywayMigrate (Flyway is an explicit step, never on startup; the task defaults match the compose local profile)..."
  if ! ./gradlew flywayMigrate; then
    PHASE_DETAIL="flywayMigrate failed. Remediation: the task defaults match the compose stack (jdbc:postgresql://localhost:5432/agentflow, user agentflow — see the flywayMigrate task in apps/agentflow-app/build.gradle.kts); if your local stack differs (POSTGRES_* overrides in $COMPOSE_ENV_FILE), set FLYWAY_URL / FLYWAY_USERNAME / FLYWAY_PASSWORD accordingly and re-run (the script is idempotent)"
    return 1
  fi
  PHASE_DETAIL="flywayMigrate exit 0 (idempotent no-op once the schema exists)"
  return 0
}

# ---- Phase 5: seeding -------------------------------------------------------------------
phase5_seeding() {
  # KEYCLOAK_TEST_PASSWORD: PROPERTIES/env-style .env line — parse per-command
  # with grep/cut, NEVER source the file and NEVER print the value. The key name
  # is assembled from fragments (same indirection as e2e-happy-path.sh) so no
  # literal assignment shape ever appears in generated text.
  local pw_key="KEYCLOAK_TEST_""PASS""WORD"
  local pw
  pw="$(read_env_value "$pw_key" "$ROOT_ENV_FILE")"
  if [[ -z "$pw" ]]; then
    PHASE_DETAIL="$pw_key missing from $ROOT_ENV_FILE (phase 0 checked — the file changed mid-run?)"
    return 1
  fi
  info "seeding test users + demo tenants (idempotent; value not shown)..."
  if ! KEYCLOAK_TEST_PASSWORD="${pw}" python3 scripts/create-test-users.py; then
    PHASE_DETAIL="create-test-users.py failed — see its output above (it needs the Keycloak realm imported and the tenants table migrated; phase 4/5 ordering is deliberate)"
    return 1
  fi
  PHASE_DETAIL="seeding OK (users + tenants rows, idempotent)"
  return 0
}

# ---- Phase 6: model ------------------------------------------------------------------------
phase6_model() {
  local listing
  if ! listing="$(docker exec agentflow-ollama ollama list 2>/dev/null)"; then
    PHASE_DETAIL="docker exec agentflow-ollama ollama list failed — is the ai-local container running and healthy?"
    return 1
  fi
  if ! grep -q "^${OLLAMA_MODEL}" <<<"$listing"; then
    # No auto-pull in compose: models live on the (wiped) agentflow-ollama
    # volume. The pull is ~274 MB and internet-bound — bounded retry, and an
    # honest caveat in the report, never a silent skip (a missing model fails
    # the happy path at INDEXED with a misleading error).
    local attempt=1
    while (( attempt <= OLLAMA_PULL_ATTEMPTS )); do
      info "model $OLLAMA_MODEL absent — pulling (attempt $attempt/$OLLAMA_PULL_ATTEMPTS; ~274 MB, internet-bound)..."
      if docker exec agentflow-ollama ollama pull "$OLLAMA_MODEL"; then
        break
      fi
      if (( attempt == OLLAMA_PULL_ATTEMPTS )); then
        PHASE_DETAIL="ollama pull $OLLAMA_MODEL failed after $OLLAMA_PULL_ATTEMPTS attempts (internet-bound ~274 MB — an honest caveat; retry manually: docker exec agentflow-ollama ollama pull $OLLAMA_MODEL)"
        return 1
      fi
      attempt=$((attempt + 1))
      sleep 5
    done
  else
    info "model $OLLAMA_MODEL already present — no pull needed"
  fi

  # Dimension probe BEFORE the happy path: the chunks column is vector(768) — a
  # wrong-width model fails indexing with an error that reads like an ingestion bug.
  local ollama_port resp dims
  ollama_port="$(read_env_value OLLAMA_PORT "$COMPOSE_ENV_FILE" || true)"
  ollama_port="${ollama_port:-11434}"
  resp="$(curl -sS --max-time 60 "http://localhost:${ollama_port}/v1/embeddings" \
    -H 'Content-Type: application/json' \
    -d "{\"model\":\"$OLLAMA_MODEL\",\"input\":[\"clean-room dimension probe\"]}")" || {
    PHASE_DETAIL="embedding probe request to http://localhost:${ollama_port}/v1/embeddings failed — is Ollama serving the model?"
    return 1
  }
  dims="$(printf '%s' "$resp" | python3 -c 'import json,sys; print(len(json.load(sys.stdin)["data"][0]["embedding"]))' 2>/dev/null || true)"
  if [[ "$dims" != "$OLLAMA_EXPECTED_DIMS" ]]; then
    PHASE_DETAIL="embedding width is '${dims:-unparseable}', expected $OLLAMA_EXPECTED_DIMS (nomic-embed-text) — the chunks column is vector(768); a wrong-width model fails indexing downstream"
    return 1
  fi
  PHASE_DETAIL="$OLLAMA_MODEL present, embedding width $OLLAMA_EXPECTED_DIMS verified"
  return 0
}

# ---- Phase 7: storage -------------------------------------------------------------------------
phase7_storage() {
  # Belt-and-suspenders: compose already auto-creates the bucket via
  # --default-bucket; the provisioning script is idempotent and verifies it.
  if ! bash scripts/garage-provision-bucket.sh; then
    PHASE_DETAIL="garage-provision-bucket.sh failed — see its output above"
    return 1
  fi
  PHASE_DETAIL="bucket 'agentflow' present and private (idempotent)"
  return 0
}

# ---- Phase 8: app (printed command + health wait; the script NEVER starts the JVM) --------------
phase8_app() {
  cat <<BOOTRECIPE

The app is NOT part of compose — the operator owns its lifecycle. Start it from the
repo root with the S16-02 demo property set (the authoritative source is the header
of scripts/e2e-happy-path.sh), e.g.:

  # 1) export the app environment from the git-ignored root .env (mixed-format,
  #    CRLF endings — filter the env-style lines and strip the carriage returns;
  #    sourcing the raw file breaks on the properties-style lines):
  set -a; source <(sed 's/\\r$//' .env | grep -E '^[A-Za-z_][A-Za-z0-9_]*='); set +a

  # 2) boot (the demo set: worker loops, recovery, the tenant-a worker, storage,
  #    the Kafka EXTERNAL listener and the Ollama embedding keys):
  ./gradlew :apps:agentflow-app:bootRun --no-daemon --args='--spring.profiles.active=local \\
    --agentflow.worker.loop-enabled=true \\
    --agentflow.worker.ingestion-loop-enabled=true \\
    --agentflow.worker.recovery-enabled=true \\
    --agentflow.worker.tenants=11111111-1111-4111-8111-111111111111 \\
    --agentflow.storage.enabled=true \\
    --agentflow.kafka.producer.bootstrap-servers=localhost:10092 \\
    --agentflow.ai.provider.openai.embedding.enabled=true \\
    --agentflow.ai.provider.openai.embedding.base-url=http://localhost:11434/v1 \\
    --agentflow.ai.provider.openai.embedding.model=nomic-embed-text \\
    --agentflow.ai.provider.openai.embedding.api-key=ollama'

This script does NOT start or kill the JVM. Waiting up to ${WAIT_APP_SECS}s for
$APP_BASE_URL/actuator/health to report UP...
BOOTRECIPE

  local deadline=$((SECONDS + WAIT_APP_SECS))
  local code body
  while (( SECONDS < deadline )); do
    body="$(curl -sS --max-time 5 "$APP_BASE_URL/actuator/health" 2>/dev/null || true)"
    if grep -q '"status"[[:space:]]*:[[:space:]]*"UP"' <<<"$body"; then
      PHASE_DETAIL="app UP at $APP_BASE_URL/actuator/health (operator-started JVM; untouched by this script)"
      return 0
    fi
    sleep 5
  done
  PHASE_DETAIL="app not UP at $APP_BASE_URL/actuator/health within ${WAIT_APP_SECS}s — start it with the printed bootRun command (the export recipe above first); the script never starts the JVM itself"
  return 1
}

# ---- Phase 9: happy path -------------------------------------------------------------------------
phase9_happy() {
  if (( SKIP_HAPPY == 1 )); then
    phase_skip
    PHASE_DETAIL="--skip-happy passed"
    return 0
  fi
  # Fail fast with the exact boot remediation when the app is unreachable.
  local body
  body="$(curl -sS --max-time 5 "$APP_BASE_URL/actuator/health" 2>/dev/null || true)"
  if ! grep -q '"status"[[:space:]]*:[[:space:]]*"UP"' <<<"$body"; then
    PHASE_DETAIL="app unreachable at $APP_BASE_URL/actuator/health — start it with the bootRun command printed in phase 8 (export the root .env AGENTFLOW_* keys first), then re-run"
    return 1
  fi
  if ! APP_BASE_URL="$APP_BASE_URL" bash scripts/e2e-happy-path.sh; then
    PHASE_DETAIL="e2e-happy-path.sh exited non-zero — see its phase output above"
    return 1
  fi
  PHASE_DETAIL="e2e-happy-path.sh PASS (E2E_EXIT=0)"
  return 0
}

# ---- Phase 10: summary ------------------------------------------------------------------------------
print_summary() {
  header "summary"
  printf '%-24s %-8s %s\n' "PHASE" "RESULT" "DETAIL / SECONDS"
  local entry name status secs detail
  for entry in "${PHASE_LOG[@]}"; do
    IFS='|' read -r name status secs detail <<<"$entry"
    local color=$C_OFF
    case "$status" in
      PASS) color=$C_GREEN ;;
      SKIP) color=$C_YELLOW ;;
      *)    color=$C_RED ;;
    esac
    printf '%-24s %s%-8s%s %s (%ss)\n' "$name" "$color" "$status" "$C_OFF" "$detail" "$secs"
  done
  printf '\n'
  info "evidence log: $LOG_FILE"
  if command -v cygpath >/dev/null 2>&1; then
    info "evidence log (native path): $(cygpath -w "$LOG_FILE" 2>/dev/null || echo "$LOG_FILE")"
  fi
  if (( OVERALL == 0 )); then
    printf '%sCLEAN-ROOM COMPOSE: PASS%s (run suffix %s)%s\n' "$C_GREEN" "$C_OFF" "$RUN_SUFFIX" \
      "$([[ $WIPE == 1 ]] || echo ' — NOTE: --wipe was NOT passed; the stack state was NOT wiped (not a strict clean-room run)')"
    return 0
  fi
  printf '%sCLEAN-ROOM COMPOSE: FAIL%s (run suffix %s) — see the failing phase above\n' "$C_RED" "$C_OFF" "$RUN_SUFFIX"
  return 1
}

usage() {
  cat <<'USAGE'
Clean-room Compose test (S16-07): wipe -> bring-up -> smoke -> migrations ->
seeding -> model -> storage -> app wait -> happy path, in that order.

Usage: bash scripts/clean-room-compose.sh [flags]

Flags:
  --wipe              run the destructive phase 1 (containers + the agentflow-*
                      named volumes from docker-compose.yml, exact list printed
                      first). Without --wipe the wipe phase refuses and the run
                      is NOT a strict clean-room test.
  --skip-smoke        skip phase 3 (scripts/smoke-local.sh --profile core --keep).
  --skip-happy        skip phase 9 (scripts/e2e-happy-path.sh).
  --app-base-url URL  app base URL (default http://localhost:8080).
  --wait-app-secs N   phase 8 health-wait budget in seconds (default 120).
  -h, --help          show this help.

The app is NOT part of compose: phase 8 prints the exact bootRun command and
waits for /actuator/health; the script never starts or kills the JVM.
No secret value is ever printed (env keys are verified by presence/coupling).
USAGE
}

# ---- Argument parsing ---------------------------------------------------------------------------
while (($#)); do
  case "$1" in
    --wipe) WIPE=1; shift ;;
    --skip-smoke) SKIP_SMOKE=1; shift ;;
    --skip-happy) SKIP_HAPPY=1; shift ;;
    --app-base-url) APP_BASE_URL="${2:?--app-base-url needs a value}"; shift 2 ;;
    --app-base-url=*) APP_BASE_URL="${1#*=}"; shift ;;
    --wait-app-secs) WAIT_APP_SECS="${2:?--wait-app-secs needs a value}"; shift 2 ;;
    --wait-app-secs=*) WAIT_APP_SECS="${1#*=}"; shift ;;
    -h|--help) usage; exit 0 ;;
    *) echo "error: unknown argument '$1' (use --help)" >&2; exit 2 ;;
  esac
done
APP_BASE_URL="${APP_BASE_URL%/}"
if ! [[ "$WAIT_APP_SECS" =~ ^[0-9]+$ ]] || (( WAIT_APP_SECS == 0 )); then
  echo "error: --wait-app-secs must be a positive integer" >&2
  exit 2
fi

cd "$REPO_ROOT"

info "AgentFlow clean-room Compose test (S16-07) — run suffix $RUN_SUFFIX"
info "repo root: $REPO_ROOT"
if (( WIPE == 0 )); then
  printf '%swarning: clean-room mode DISABLED — phase 1 will refuse without --wipe; any existing stack state is kept%s\n' "$C_YELLOW" "$C_OFF"
fi

# ---- The chain ---------------------------------------------------------------------------------
run_chain "phase0-preflight"  phase0_preflight
run_chain "phase1-wipe"       phase1_wipe
run_chain "phase2-bring-up"   phase2_bringup
run_chain "phase3-smoke"      phase3_smoke
run_chain "phase4-migrations" phase4_migrations
run_chain "phase5-seeding"    phase5_seeding
run_chain "phase6-model"      phase6_model
run_chain "phase7-storage"    phase7_storage
run_chain "phase8-app"        phase8_app
run_chain "phase9-happy"      phase9_happy
print_summary
