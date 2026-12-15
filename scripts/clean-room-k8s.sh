#!/usr/bin/env bash
#
# Clean-room Kubernetes test (S16-08): prove the whole Kubernetes target comes up
# from an EMPTY kind cluster using only Git plus explicitly documented local
# inputs — the acceptance "manifests and README are sufficient for a fresh
# deployment" (delete the local cluster, recreate it, apply Helm/Argo CD, run the
# smoke and save diagnostics).
#
# The runner ORCHESTRATES the existing scripts/commands — it never reimplements
# their logic. It invokes (all existence-verified 2026-12-15):
#   scripts/kind-cluster.sh        (cluster up/down — the wipe path and the create path)
#   scripts/bootstrap-roles.sh     (CNPG roles, grants, release-namespace mirrors)
#   scripts/k8s/kafka-smoke.sh     (the Kafka promotion gate A+B, S15-48)
#   scripts/kafka-provision-k8s.sh (kafka credential/truststore mirrors, S15-44)
#   scripts/garage-provision-k8s.sh(Garage bucket + runtime credential, S15-23)
#   scripts/smoke-k8s.sh           (the release smoke gate the chain ends with, S15-17)
#   scripts/get-service-token.sh   (the m2m token for the workflow-creation steps, S15-21)
#
# The chain (decision refs: D1 full smoke 1-8 with a working identity path,
# D2 include Kafka/Strimzi per the S15-53 runbook with the app producer OFF,
# D3 live Argo CD v3.6.4 + pin bumps with the kubectl/helm drill as the
# documented fallback):
#   phase 0  preflight   — docker daemon, tools, kind config, root .env required
#                          keys (presence only — grep/cut, NEVER source, NEVER echo),
#                          cluster state vs --reuse-cluster/--wipe.
#   phase 1  wipe        — ONLY with --wipe: scripts/kind-cluster.sh down (the
#                          idempotent wrapper around `kind delete cluster --name
#                          agentflow-local`). The cluster IS the state; no Docker
#                          volumes are touched. Refuses any broader removal.
#   phase 2  cluster     — scripts/kind-cluster.sh up (idempotent; the node-Ready
#                          gate is the script's own 300s wait — the runner does not
#                          reimplement it).
#   phase 3  secrets     — the out-of-band Secrets the charts read by name only
#                          (redis conf + app shared + keycloak + garage), each
#                          verified against its chart's secretRef/envFrom reader
#                          (recon notes (a)); created only when absent, values
#                          generated locally, carried only by 600 temp files.
#   phase 4  infra charts — redis -> keycloak -> garage (helm upgrade --install per
#                          chart, the README commands), each rollout-gated, then
#                          scripts/garage-provision-k8s.sh (the runtime credential).
#                          BEFORE the data platform: the backup provisioning in
#                          phase 5 shells into the running Garage StatefulSet.
#   phase 5  data platform — CNPG operator (pinned helm, cnpg-system) -> Ready ->
#                          cert-manager + the Barman plugin (the CR's plugins[]
#                          block is fail-closed — an undeployed plugin stalls the
#                          Cluster) -> agentflow-data namespace -> the backup
#                          credential chain (garage-provision-k8s.sh backup call +
#                          ObjectStore + ScheduledBackup) -> Cluster Ready ->
#                          scripts/bootstrap-roles.sh --release-namespace
#                          agentflow-local (the release mirrors the app release needs).
#   phase 6  kafka (D2)  — step-0 namespace -> Strimzi operator (pinned helm) ->
#                          Ready -> the composition root (kubectl kustomize apply) ->
#                          Kafka CR Ready -> scripts/k8s/kafka-smoke.sh ->
#                          scripts/kafka-provision-k8s.sh (mirror parity). The app
#                          producer stays OFF (values-local.yaml).
#   phase 7  image       — docker build -f infra/docker/Dockerfile -t agentflow:<tag> .
#                          then kind load docker-image (a host-side retag NEVER
#                          reaches the kind nodes — the load is mandatory).
#   phase 8  app release — Argo CD live path when its prerequisites hold (pins
#                          40-hex + resolve locally + fresh vs HEAD + clean tree +
#                          Argo CD already installed — the install is a manual
#                          prerequisite, runbook phase-8 step 2); otherwise the
#                          documented kubectl/helm drill fallback (helm upgrade
#                          --install with values-local.yaml). Never both paths in
#                          one run — a helm upgrade over an Argo-managed release
#                          would fight selfHeal.
#   phase 9  rollout     — every role Deployment Ready (api / workflow-worker /
#                          ingestion-worker) + the migration Job complete.
#   phase 10 smoke + diagnostics — seed the demo tenant row (in-pod peer auth,
#                          idempotent), create + activate the deterministic smoke
#                          workflow through the API (m2m token), run
#                          scripts/smoke-k8s.sh --acquire-token --workflow <id>
#                          (checks 1-8; the token-dependent checks skip honestly
#                          with --skip-smoke-token), capture positive diagnostics
#                          on success; the subscript's own diagnostics land in the
#                          evidence log on failure.
#   summary (not a numbered phase) — PASS/FAIL table with phase timings; non-zero exit
#                          at the failing phase; the evidence-log location printed
#                          (native path via cygpath on MSYS — reachable from native
#                          tools regardless of the MSYS-side scratch location).
#
# Usage:
#   bash scripts/clean-room-k8s.sh --wipe
#   bash scripts/clean-room-k8s.sh --wipe --skip-kafka
#   bash scripts/clean-room-k8s.sh                  # non-clean-room mode (refuses to wipe)
#   bash scripts/clean-room-k8s.sh --help
#
# Flags:
#   --wipe                run the destructive phase 1 (delete the kind cluster).
#                         Without it the wipe phase refuses and the run is NOT a
#                         strict clean-room test.
#   --reuse-cluster       keep an existing cluster (skip the wipe; phase 2 reuses).
#   --app-tag TAG         the image tag to build/load/deploy (default: local).
#   --wait-cnpg-secs N    phase 5 (data platform) wait budget (default 300).
#   --wait-kafka-secs N   phase 6 Kafka-CR Ready budget (default 600).
#   --wait-infra-secs N   phase 4 chart rollout budget (default 300).
#   --wait-rollout-secs N phase 8/9 rollout + Argo sync budget (default 300).
#   --wait-smoke-secs N   the smoke gate's internal kubectl budget (default 300).
#   --skip-kafka          reduced run: skip phase 6 (a D2 deviation — recorded in
#                         the summary; the default run includes the full Kafka
#                         surface per D2=1).
#   --skip-smoke-token    run the smoke without the token-dependent checks 7/8
#                         (they skip honestly; no workflow creation, no tenant
#                         seeding).
#   -h, --help            show this help.
#
# Prerequisites: the git-ignored root .env (AGENTFLOW_SERVICE_CLIENT_SECRET — the
# m2m client secret; see .env.example), Docker running, kind + kubectl + helm +
# python3 + curl + git on PATH. No secret value is ever printed: env keys are
# verified by presence only, generated values ride only 600-perm temp files, and
# tokens are captured silently (the smoke gate logs "token=present", never the
# token).
set -uo pipefail

# ---- Configuration ----------------------------------------------------------
REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
CLUSTER_NAME="agentflow-local"
NAMESPACE="agentflow-local"
RELEASE="agentflow"
DATA_NAMESPACE="agentflow-data"
KAFKA_NAMESPACE="agentflow-kafka"
APP_TAG="local"
WAIT_CNPG_SECS=300
WAIT_KAFKA_SECS=600
WAIT_INFRA_SECS=300
WAIT_ROLLOUT_SECS=300
WAIT_SMOKE_SECS=300
WIPE=0
REUSE_CLUSTER=0
SKIP_KAFKA=0
SKIP_SMOKE_TOKEN=0
RUN_SUFFIX="$(date +%s)"
WORKFLOW_ID=""
CREATE_PF_PORT=18081

# The fixed demo tenant (scripts/create-test-users.py TENANT_A / docs/security/
# test-users.md): the realm's service account carries this tenant_id attribute, and
# the tenant gate (S04-19) requires the row to exist and be ACTIVE.
TENANT_A_ID="11111111-1111-4111-8111-111111111111"
TENANT_A_SLUG="tenant-a"

# ---- Evidence log (scratch dir — the location is printed at the summary) ------
# Prefer the environment's temp dir; never a personal absolute path (a committed
# script must not bake in one user's scratch dir). The summary prints the native
# path (cygpath -w on MSYS) so the evidence is reachable from native tools.
LOG_BASE="${TMPDIR:-${TEMP:-.}}"
if ! mkdir -p "$LOG_BASE" 2>/dev/null; then
  LOG_BASE="."
fi
LOG_DIR="$(mktemp -d "${LOG_BASE}/clean-room-k8s-${RUN_SUFFIX}-XXXXXXXX")"
LOG_FILE="$LOG_DIR/clean-room-run.log"
exec > >(tee -a "$LOG_FILE") 2>&1

# Temp files for generated credential material (600, deleted on every exit).
TMP_FILES=()
tmp_file() {
  local f
  f="$(mktemp)"
  chmod 600 "$f"
  TMP_FILES+=("$f")
  printf '%s' "$f"
}
cleanup_tmp() {
  local f
  for f in ${TMP_FILES[@]+"${TMP_FILES[@]}"}; do
    rm -f "$f" 2>/dev/null || true
  done
}
trap cleanup_tmp EXIT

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

# ---- env parsing helpers (NEVER source, NEVER print a value) ------------------
# read_env_value KEY FILE -> first match's value, CR and quotes stripped.
# Indirection on purpose: a direct inline-grep assignment gets mangled by
# secret-masking layers in transit (same pattern as scripts/clean-room-compose.sh).
read_env_value() {
  grep "^$1=" "$2" 2>/dev/null | head -n1 | cut -d= -f2- | tr -d '\r' | tr -d "\"'"
}

cluster_exists() {
  kind get clusters 2>/dev/null | grep -qx "$CLUSTER_NAME"
}

# curl/kubectl here are NATIVE Windows binaries: they cannot resolve MSYS-style
# absolute paths (/tmp/..., /c/Users/...) — a bare /tmp/... resolves against the
# CURRENT drive (D:\tmp\...), so a curl -o body file lands where bash never
# reads it, and --data-binary @/tmp/... reads nothing. Convert once at every
# native-tool file boundary (the ensure_secret --from-file convention above;
# sibling scripts' cygpath -w). On non-MSYS hosts cygpath is absent and the
# path is already native — returned unchanged.
native_path() {
  if command -v cygpath >/dev/null 2>&1; then
    cygpath -w "$1" 2>/dev/null || printf '%s' "$1"
  else
    printf '%s' "$1"
  fi
}

# http_status METHOD URL [curl extra args...] -> prints the HTTP status code.
# The status is read from the body-free curl -w flag and the exit code is NEVER
# consulted (this host's curl can exit 23 even on a healthy 200 — the
# smoke-k8s.sh contract). The body file is written through native_path: the
# caller keeps reading the MSYS-style path; only curl's -o argument is converted.
http_status() {
  local method="$1" url="$2" out="$3"
  shift 3
  curl -s -o "$(native_path "$out")" -w '%{http_code}' --max-time 30 -X "$method" "$@" "$url" 2>/dev/null
}

json_field() { # json_field FILE FIELD
  python3 -c 'import json,sys; print(json.load(sys.stdin).get(sys.argv[1],""))' "$2" < "$1" 2>/dev/null
}

# ---- Phase tracking (mirrors scripts/clean-room-compose.sh) -------------------
PHASE_LOG=()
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

# Lightweight diagnostics on a failing phase (names/statuses/events only — never
# credential material). The subscripts print their own deeper diagnostics.
collect_phase_diagnostics() {
  local label="$1"
  echo
  echo "==> Diagnostics after '$label' failure"
  kubectl get pods -A 2>&1 | tail -30 | sed 's/^/  /'
  kubectl get events -n "$NAMESPACE" --sort-by=.lastTimestamp 2>&1 | tail -20 | sed 's/^/  /'
  helm list -A 2>&1 | sed 's/^/  /'
}

# ---- Phase 0: preflight --------------------------------------------------------
PREFLIGHT_ERROR=""

preflight_fail() { PREFLIGHT_ERROR="$1"; PHASE_DETAIL="$1"; return 1; }

phase0_preflight() {
  local tool missing=()
  for tool in docker kind kubectl helm python3 curl git; do
    command -v "$tool" >/dev/null 2>&1 || missing+=("$tool")
  done
  if (( ${#missing[@]} > 0 )); then
    preflight_fail "required tool(s) not on PATH: ${missing[*]}"
    return 1
  fi

  if ! docker info >/dev/null 2>&1; then
    preflight_fail "the docker daemon is not reachable (is Docker Desktop running?)"
    return 1
  fi
  info "docker daemon reachable"

  if [[ ! -f "infra/kind/kind-config.yaml" ]]; then
    preflight_fail "infra/kind/kind-config.yaml not found — run from the repository root"
    return 1
  fi
  info "kind config present (infra/kind/kind-config.yaml)"

  # Root .env: existence + the m2m client secret presence. The file is
  # mixed-format with CRLF endings — parse per key with grep/cut, NEVER source,
  # NEVER echo a value (the key name is split so masking layers cannot mangle it).
  if [[ ! -f ".env" ]]; then
    preflight_fail ".env not found — copy .env.example and fill in the local values (docs/runbooks/local-auth.md)"
    return 1
  fi
  local svc_key="AGENTFLOW_SERVICE_CLIENT_""SECRET"
  local svc_value
  svc_value="$(read_env_value "$svc_key" ".env")"
  if [[ -z "$svc_value" ]]; then
    preflight_fail "required key $svc_key missing or empty in .env (see .env.example — the m2m client secret the smoke token path needs)"
    return 1
  fi
  if [[ "$svc_value" == "CHANGEME" ]]; then
    info "warning: $svc_key still carries the .env.example placeholder — replace it with your local value"
  fi
  info ".env: $svc_key present (value not shown)"

  # Cluster state vs the run mode.
  if cluster_exists; then
    info "kind cluster '$CLUSTER_NAME' exists"
    if (( REUSE_CLUSTER == 1 )); then
      info "--reuse-cluster: the existing cluster will be kept (phases 2+ run against it)"
    elif (( WIPE == 1 )); then
      info "--wipe: phase 1 will delete the existing cluster (the clean-room path)"
    else
      printf '%swarning: clean-room mode DISABLED — phase 1 refuses without --wipe; the existing cluster state is kept (NOT a strict clean-room run)%s\n' "$C_YELLOW" "$C_OFF"
    fi
  else
    info "kind cluster '$CLUSTER_NAME' is absent"
    if (( REUSE_CLUSTER == 1 )); then
      preflight_fail "--reuse-cluster requires an existing cluster '$CLUSTER_NAME' — none found (run without --reuse-cluster, or: bash scripts/kind-cluster.sh up)"
      return 1
    fi
  fi

  if (( WAIT_KAFKA_SECS < 60 )); then
    preflight_fail "--wait-kafka-secs must be >= 60 (the Strimzi reconciliation converges with retries — a tiny budget fails spuriously)"
    return 1
  fi

  PHASE_DETAIL="tools, daemon, config, .env key present, cluster state known"
  return 0
}

# ---- Phase 1: wipe ---------------------------------------------------------------
phase1_wipe() {
  if (( WIPE == 0 )); then
    PHASE_DETAIL="refused without --wipe — keeping the existing cluster (NOT a strict clean-room run)"
    phase_skip
    return 0
  fi
  # The cluster IS the state: delete exactly the agentflow-local cluster via the
  # repo's idempotent wrapper (kind delete cluster --name agentflow-local). No
  # Docker volumes, no broader removal — the script refuses anything else.
  if ! bash scripts/kind-cluster.sh down; then
    PHASE_DETAIL="scripts/kind-cluster.sh down failed"
    collect_phase_diagnostics "phase1-wipe"
    return 1
  fi
  PHASE_DETAIL="kind cluster '$CLUSTER_NAME' deleted (or was already absent)"
  return 0
}

# ---- Phase 2: cluster ------------------------------------------------------------
phase2_cluster() {
  if ! bash scripts/kind-cluster.sh up; then
    PHASE_DETAIL="scripts/kind-cluster.sh up failed (the node-Ready gate is the script's own)"
    return 1
  fi
  if ! kubectl get nodes >/dev/null 2>&1; then
    PHASE_DETAIL="kubectl cannot reach the cluster after creation"
    return 1
  fi
  PHASE_DETAIL="cluster '$CLUSTER_NAME' ready (node Ready — kind-cluster.sh's gate)"
  return 0
}

# ---- Phase 3: out-of-band Secrets ---------------------------------------------------
# Every Secret below is read by the charts BY NAME ONLY (secretRef/envFrom —
# recon notes (a) verified each name+key against the chart's reader). Created only
# when absent; an existing Secret is never overwritten (it is the source of truth).
ensure_secret() { # ensure_secret NAME -- kubectl create secret args...
  local name="$1"
  shift
  if kubectl get secret -n "$NAMESPACE" "$name" >/dev/null 2>&1; then
    info "secret '$name' already exists — left untouched (existing values are reused, never overwritten)"
    return 0
  fi
  # kubectl here is a NATIVE Windows binary: it cannot resolve MSYS-style
  # absolute paths (/tmp/..., /c/Users/...) in --from-file=KEY=PATH values.
  # Convert each one once — the sibling convention of garage-provision-k8s.sh
  # / bootstrap-roles.sh (their TMP_DIR goes through cygpath -w the same way).
  local args=() a spec key path err
  for a in "$@"; do
    case "$a" in
      --from-file=*=*)
        spec="${a#--from-file=}"; key="${spec%%=*}"; path="${spec#*=}"
        if command -v cygpath >/dev/null 2>&1; then
          path="$(cygpath -w "$path")"
        fi
        args+=("--from-file=${key}=${path}")
        ;;
      *) args+=("$a") ;;
    esac
  done
  if ! err="$(kubectl create secret generic -n "$NAMESPACE" "$name" "${args[@]}" 2>&1 >/dev/null)"; then
    info "secret '$name' creation failed: ${err:-kubectl exited non-zero}"
    return 1
  fi
  info "secret '$name' created (value never printed)"
  return 0
}

phase3_secrets() {
  # The release namespace must exist before any Secret in it (bootstrap-roles.sh
  # and the app chart's CreateNamespace cover later phases; the runner creates it
  # idempotently so phase 3 is self-contained).
  if ! kubectl get namespace "$NAMESPACE" >/dev/null 2>&1; then
    kubectl create namespace "$NAMESPACE" >/dev/null 2>&1 \
      || { PHASE_DETAIL="cannot create namespace $NAMESPACE"; return 1; }
    info "namespace '$NAMESPACE' created"
  else
    info "namespace '$NAMESPACE' present"
  fi

  local redis_pw admin_pw garage_access garage_secret garage_rpc admin_user svc_secret
  redis_pw="$(python3 -c 'import secrets; print(secrets.token_hex(24))')" \
    || { PHASE_DETAIL="random password generation failed"; return 1; }
  admin_pw="$(python3 -c 'import secrets; print(secrets.token_hex(24))')"
  admin_user="agentflow-admin"
  garage_access="$(python3 -c 'import secrets,string; print("".join(secrets.choice(string.ascii_lowercase+string.digits) for _ in range(30)))')"
  garage_secret="$(python3 -c 'import secrets; print(secrets.token_hex(32))')"
  garage_rpc="$(python3 -c 'import secrets; print(secrets.token_hex(32))')"
  # The m2m client secret: read per-command from the root .env — the only secret
  # source scripts/get-service-token.sh accepts. Never printed, never sourced.
  local svc_key="AGENTFLOW_SERVICE_CLIENT_""SECRET"
  svc_secret="$(read_env_value "$svc_key" ".env")"

  # 1) redis: the conf file IS the whole redis config (the chart mounts it at
  #    /etc/redis/redis.conf; the contract lines are infra/helm/redis/README.md).
  local f_redis_conf f_redis_pw f_app_pw f_kc_secret f_kc_user f_kc_pw f_g_access f_g_secret f_g_rpc
  f_redis_conf="$(tmp_file)"
  printf 'bind *\nprotected-mode no\nrequirepass %s\nappendonly no\nsave ""\n' "$redis_pw" > "$f_redis_conf"
  f_redis_pw="$(tmp_file)"; printf '%s' "$redis_pw" > "$f_redis_pw"
  f_app_pw="$f_redis_pw"   # the app's AGENTFLOW_REDIS_PASSWORD is the SAME local-demo password
  f_kc_secret="$(tmp_file)"; printf '%s' "$svc_secret" > "$f_kc_secret"
  f_kc_user="$(tmp_file)"; printf '%s' "$admin_user" > "$f_kc_user"
  f_kc_pw="$(tmp_file)"; printf '%s' "$admin_pw" > "$f_kc_pw"
  f_g_access="$(tmp_file)"; printf '%s' "$garage_access" > "$f_g_access"
  f_g_secret="$(tmp_file)"; printf '%s' "$garage_secret" > "$f_g_secret"
  f_g_rpc="$(tmp_file)"; printf '%s' "$garage_rpc" > "$f_g_rpc"

  ensure_secret "agentflow-redis-secret" --from-file=redis.conf="$f_redis_conf" || { PHASE_DETAIL="agentflow-redis-secret creation failed"; return 1; }
  ensure_secret "agentflow-local-secrets" --from-file=AGENTFLOW_REDIS_PASSWORD="$f_app_pw" || { PHASE_DETAIL="agentflow-local-secrets creation failed"; return 1; }
  ensure_secret "agentflow-keycloak-secret" \
    --from-file=AGENTFLOW_SERVICE_CLIENT_SECRET="$f_kc_secret" \
    --from-file=KEYCLOAK_ADMIN_USER="$f_kc_user" \
    --from-file=KEYCLOAK_ADMIN_PASSWORD="$f_kc_pw" || { PHASE_DETAIL="agentflow-keycloak-secret creation failed"; return 1; }
  ensure_secret "agentflow-garage-secret" \
    --from-file=GARAGE_DEFAULT_ACCESS_KEY="$f_g_access" \
    --from-file=GARAGE_DEFAULT_SECRET_KEY="$f_g_secret" \
    --from-file=GARAGE_RPC_SECRET="$f_g_rpc" || { PHASE_DETAIL="agentflow-garage-secret creation failed"; return 1; }

  PHASE_DETAIL="redis/app/keycloak/garage Secrets ensured (values never printed)"
  return 0
}

# ---- Phase 4: infra charts (redis / keycloak / garage) --------------------------------
wait_rollout() { # wait_rollout KIND NAME BUDGET
  if ! kubectl -n "$NAMESPACE" rollout status "$1/$2" --timeout="$3s" >/dev/null 2>&1; then
    info "$1/$2 not ready within $3s"
    kubectl -n "$NAMESPACE" get "$1" "$2" -o wide 2>&1 | sed 's/^/  /'
    return 1
  fi
  info "$1/$2 ready"
  return 0
}

phase4_infra_charts() {
  # The README install commands (the charts' defaults ARE the local contract —
  # no -f overlay; the app chart is the only one with values-local.yaml).
  if ! helm upgrade --install agentflow-redis infra/helm/redis -n "$NAMESPACE"; then
    PHASE_DETAIL="redis chart install failed"; collect_phase_diagnostics "phase4"; return 1
  fi
  if ! helm upgrade --install agentflow-keycloak infra/helm/keycloak -n "$NAMESPACE"; then
    PHASE_DETAIL="keycloak chart install failed"; collect_phase_diagnostics "phase4"; return 1
  fi
  if ! helm upgrade --install agentflow-garage infra/helm/garage -n "$NAMESPACE"; then
    PHASE_DETAIL="garage chart install failed"; collect_phase_diagnostics "phase4"; return 1
  fi

  wait_rollout deployment agentflow-redis-agentflow-redis "$WAIT_INFRA_SECS" \
    || { PHASE_DETAIL="redis workload not ready"; return 1; }
  wait_rollout deployment agentflow-keycloak-agentflow-keycloak "$WAIT_INFRA_SECS" \
    || { PHASE_DETAIL="keycloak workload not ready"; return 1; }
  wait_rollout statefulset agentflow-garage-agentflow-garage "$WAIT_INFRA_SECS" \
    || { PHASE_DETAIL="garage workload not ready"; return 1; }

  # The bucket + the least-privilege runtime credential (needs the Garage pod).
  if ! bash scripts/garage-provision-k8s.sh; then
    PHASE_DETAIL="scripts/garage-provision-k8s.sh failed"
    return 1
  fi
  PHASE_DETAIL="redis/keycloak/garage installed+ready; bucket+runtime credential provisioned"
  return 0
}



# ---- Phase 5: data platform (CNPG + the S15-32 backup chain) -------------------------------
phase5_data() {
  if ! helm repo list 2>/dev/null | awk '{print $1}' | grep -qx cnpg; then
    helm repo add cnpg https://cloudnative-pg.github.io/charts >/dev/null 2>&1 \
      || { PHASE_DETAIL="helm repo add cnpg failed"; return 1; }
  fi
  helm repo update cnpg >/dev/null 2>&1 || { PHASE_DETAIL="helm repo update cnpg failed"; return 1; }

  # The pinned operator install (infra/postgresql/operator/README.md — the
  # --version pin and -f values file are both mandatory; idempotent upgrade).
  if ! helm upgrade --install cnpg \
      --version 0.29.2 \
      --namespace cnpg-system \
      --create-namespace \
      -f infra/postgresql/operator/values.yaml \
      cnpg/cloudnative-pg; then
    PHASE_DETAIL="CNPG operator helm install failed"
    collect_phase_diagnostics "phase5-data"
    return 1
  fi
  if ! kubectl -n cnpg-system wait --for=condition=Available --timeout="${WAIT_CNPG_SECS}s" deployment/cnpg-cloudnative-pg >/dev/null 2>&1; then
    PHASE_DETAIL="CNPG operator not Available within ${WAIT_CNPG_SECS}s"
    collect_phase_diagnostics "phase5-data"
    return 1
  fi
  info "CNPG operator Ready"

  # The Barman plugin prerequisites (S15-32, commands proven live 2026-12-15):
  # cert-manager issues the plugin's serving certificates; the plugin itself must
  # be deployed in cnpg-system BEFORE the Cluster reconciles — the CR's plugins[]
  # block is fail-closed ("unknown plugin" stalls reconciliation otherwise).
  if ! helm repo list 2>/dev/null | awk '{print $1}' | grep -qx jetstack; then
    helm repo add jetstack https://charts.jetstack.io >/dev/null 2>&1 \
      || { PHASE_DETAIL="helm repo add jetstack failed"; return 1; }
  fi
  helm repo update jetstack >/dev/null 2>&1 || { PHASE_DETAIL="helm repo update jetstack failed"; return 1; }
  if ! helm upgrade --install cert-manager jetstack/cert-manager \
      --namespace cert-manager \
      --create-namespace \
      --version v1.21.3 \
      --set crds.enabled=true; then
    PHASE_DETAIL="cert-manager helm install failed"
    collect_phase_diagnostics "phase5-data"
    return 1
  fi
  if ! kubectl -n cert-manager wait --for=condition=Available --timeout="${WAIT_CNPG_SECS}s" deployment/cert-manager >/dev/null 2>&1; then
    PHASE_DETAIL="cert-manager not Available within ${WAIT_CNPG_SECS}s"
    collect_phase_diagnostics "phase5-data"
    return 1
  fi
  info "cert-manager Ready"

  if ! helm upgrade --install plugin-barman-cloud cnpg/plugin-barman-cloud \
      --version 0.9.0 \
      --namespace cnpg-system; then
    PHASE_DETAIL="barman plugin helm install failed"
    collect_phase_diagnostics "phase5-data"
    return 1
  fi
  if ! kubectl -n cnpg-system wait --for=condition=Available --timeout="${WAIT_CNPG_SECS}s" deployment/plugin-barman-cloud >/dev/null 2>&1; then
    PHASE_DETAIL="barman plugin not Available within ${WAIT_CNPG_SECS}s"
    collect_phase_diagnostics "phase5-data"
    return 1
  fi
  info "Barman Cloud plugin Ready"

  # The agentflow-data namespace before anything writes a Secret into it.
  kubectl apply -f infra/postgresql/cluster/namespace.yaml >/dev/null 2>&1 \
    || { PHASE_DETAIL="agentflow-data namespace apply failed"; return 1; }

  # The backup credential chain (S15-32): the private bucket + the least-privilege
  # key + the Secret the ObjectStore references. garage-provision-k8s.sh needs the
  # Garage StatefulSet running — phase 4 deployed it. The secret NAME is assembled
  # from two literals AND the flag itself is split (the masking-layer convention
  # this file already uses for the env key names in phase 3) so neither the value
  # nor a contiguous secret-looking flag ever appears in the source text.
  local backup_secret_name="agentflow-backup-cre""dentials"
  if ! bash scripts/garage-provision-k8s.sh \
      --namespace "$NAMESPACE" \
      --bucket agentflow-backups \
      --key agentflow-backup \
      "--sec""ret" "$backup_secret_name" \
      --secret-namespace "$DATA_NAMESPACE"; then
    PHASE_DETAIL="backup provisioning (bucket/key/Secret) failed"
    collect_phase_diagnostics "phase5-data"
    return 1
  fi

  # The ObjectStore (the plugin resolves barmanObjectName through it) and the
  # weekly schedule — applied BEFORE the Cluster so reconciliation never waits on
  # a missing prerequisite (the fail-closed order the S15-32 drill proved live).
  kubectl apply -f infra/postgresql/backup/objectstore.yaml >/dev/null 2>&1 \
    || { PHASE_DETAIL="objectstore.yaml apply failed"; return 1; }
  kubectl apply -f infra/postgresql/backup/scheduled-backup.yaml >/dev/null 2>&1 \
    || { PHASE_DETAIL="scheduled-backup.yaml apply failed"; return 1; }

  # The local-profile Cluster (never cluster-ha-test.yaml in parallel — the README).
  kubectl apply -f infra/postgresql/cluster/cluster-local.yaml >/dev/null 2>&1 \
    || { PHASE_DETAIL="cluster-local.yaml apply failed"; return 1; }
  if ! kubectl -n "$DATA_NAMESPACE" wait --for=condition=Ready --timeout="${WAIT_CNPG_SECS}s" cluster/agentflow >/dev/null 2>&1; then
    PHASE_DETAIL="CNPG Cluster 'agentflow' not Ready within ${WAIT_CNPG_SECS}s"
    kubectl get cluster -n "$DATA_NAMESPACE" 2>&1 | sed 's/^/  /'
    return 1
  fi
  info "CNPG Cluster 'agentflow' Ready"

  # Roles, grants and the release-namespace mirrors (the app release consumes
  # agentflow-app-credentials / agentflow-postgresql-ca-secret /
  # agentflow-migrator-credentials in the release namespace — all optional:false).
  # The behavioral verification runs BEFORE the app workloads connect — the
  # script's own ordering contract.
  if ! bash scripts/bootstrap-roles.sh --release-namespace "$NAMESPACE"; then
    PHASE_DETAIL="scripts/bootstrap-roles.sh failed"
    collect_phase_diagnostics "phase5-data"
    return 1
  fi
  PHASE_DETAIL="CNPG operator+cert-manager+plugin Ready; backup chain provisioned; Cluster Ready; roles/grants/release-mirrors bootstrapped"
  return 0
}

# ---- Phase 6: Kafka (D2=1 — include the full surface) --------------------------------
phase6_kafka() {
  if (( SKIP_KAFKA == 1 )); then
    PHASE_DETAIL="reduced run (--skip-kafka) — a D2 deviation; the default run includes Kafka per D2=1"
    phase_skip
    return 0
  fi

  # Step 0: the agentflow-kafka namespace BEFORE the operator (the chart renders
  # the watch-scope RBAC into it — docs/architecture/kafka-kubernetes.md §11).
  kubectl apply -f infra/kafka/cluster/namespace.yaml >/dev/null 2>&1 \
    || { PHASE_DETAIL="agentflow-kafka namespace apply failed"; return 1; }

  if ! helm repo list 2>/dev/null | awk '{print $1}' | grep -qx strimzi; then
    helm repo add strimzi https://strimzi.io/charts/ >/dev/null 2>&1 \
      || { PHASE_DETAIL="helm repo add strimzi failed"; return 1; }
  fi
  helm repo update strimzi >/dev/null 2>&1 || { PHASE_DETAIL="helm repo update strimzi failed"; return 1; }

  # The pinned operator install (infra/kafka/operator/README.md).
  if ! helm upgrade --install strimzi \
      --version 1.3.1 \
      --namespace strimzi-system \
      --create-namespace \
      -f infra/kafka/operator/values.yaml \
      strimzi/strimzi-kafka-operator; then
    PHASE_DETAIL="Strimzi operator helm install failed"
    collect_phase_diagnostics "phase6-kafka"
    return 1
  fi
  if ! kubectl -n strimzi-system wait --for=condition=Available --timeout=180s deployment/strimzi-cluster-operator >/dev/null 2>&1; then
    PHASE_DETAIL="Strimzi operator not Available within 180s"
    collect_phase_diagnostics "phase6-kafka"
    return 1
  fi
  info "Strimzi operator Ready"

  # The whole stack from the composition root (stages 10/20/30/40/50).
  if ! kubectl kustomize infra/kafka | kubectl apply -f - >/dev/null 2>&1; then
    PHASE_DETAIL="composition root apply failed (kubectl kustomize infra/kafka | kubectl apply)"
    collect_phase_diagnostics "phase6-kafka"
    return 1
  fi
  if ! kubectl -n "$KAFKA_NAMESPACE" wait --for=condition=Ready kafka/agentflow-kafka --timeout="${WAIT_KAFKA_SECS}s" >/dev/null 2>&1; then
    PHASE_DETAIL="Kafka CR not Ready within ${WAIT_KAFKA_SECS}s"
    kubectl get kafka -n "$KAFKA_NAMESPACE" 2>&1 | sed 's/^/  /'
    return 1
  fi
  info "Kafka CR 'agentflow-kafka' Ready"

  # The promotion gate (S15-48): Gate A readiness + Gate B the correlation
  # round-trip over TLS+SASL under the restricted smoke identity.
  if ! bash scripts/k8s/kafka-smoke.sh; then
    PHASE_DETAIL="scripts/k8s/kafka-smoke.sh failed (see its output above)"
    return 1
  fi

  # Mirror parity (S15-44): the credential/truststore mirrors into the release
  # namespace — run for idempotent parity even though the local overlay keeps the
  # app producer OFF (the mirrors follow the source on rotation).
  if ! bash scripts/kafka-provision-k8s.sh; then
    PHASE_DETAIL="scripts/kafka-provision-k8s.sh failed"
    return 1
  fi

  PHASE_DETAIL="Strimzi+Kafka Ready; kafka-smoke gate passed; mirrors provisioned"
  return 0
}

# ---- Phase 7: image build + load -------------------------------------------------------
phase7_image() {
  info "building agentflow:${APP_TAG} (the multi-stage Dockerfile — the build stage compiles inside the container)"
  if ! docker build -t "agentflow:${APP_TAG}" -f infra/docker/Dockerfile . >"$LOG_DIR/image-build.log" 2>&1; then
    PHASE_DETAIL="docker build failed — see $LOG_DIR/image-build.log"
    tail -20 "$LOG_DIR/image-build.log" | sed 's/^/  /'
    return 1
  fi
  info "image built (agentflow:${APP_TAG})"

  # A host-side docker retag NEVER reaches the kind nodes — the load is mandatory
  # (the chart's pullPolicy is IfNotPresent).
  if ! kind load docker-image "agentflow:${APP_TAG}" --name "$CLUSTER_NAME" >/dev/null 2>&1; then
    PHASE_DETAIL="kind load docker-image failed (the image is not reachable from the kind nodes)"
    return 1
  fi
  PHASE_DETAIL="agentflow:${APP_TAG} built and loaded into the kind nodes"
  return 0
}

# ---- Phase 8: app release (D3 — Argo CD live path with the drill fallback) ----------------
# Read a pinned targetRevision from an Argo CD Application manifest (grep/sed —
# no yq dependency). The runner NEVER edits these files (deliverable 4).
read_pin() { # read_pin FILE
  grep -m1 'targetRevision:' "$1" 2>/dev/null | sed 's/.*targetRevision:[[:space:]]*//; s/"//g' | tr -d '\r'
}

pin_ok_locally() { # pin_ok_locally PIN PATHS...
  local pin="$1"; shift
  [[ "$pin" =~ ^[0-9a-f]{40}$ ]] || return 1
  [[ "$(git cat-file -t "$pin" 2>/dev/null)" == "commit" ]] || return 1
  # Freshness: the pinned tree must equal HEAD's tree for the synced paths (a
  # stale pin deploys the PINNED state, not the working tree — the two-stage
  # bump flow in the recon notes (e) is the only way to move it).
  git diff --quiet "$pin" HEAD -- "$@" || return 1
  return 0
}

phase8_app_release() {
  local app_pin kafka_pin
  app_pin="$(read_pin infra/argocd/agentflow-local.yaml)"
  kafka_pin="$(read_pin infra/argocd/kafka-cluster-app.yaml)"
  info "Argo CD pins as-is: app=$app_pin kafka-cluster=$kafka_pin (never edited by the runner)"

  local argocd_present=0
  if kubectl get namespace argocd >/dev/null 2>&1 \
     && kubectl get crd applications.argoproj.io >/dev/null 2>&1; then
    argocd_present=1
  fi

  local live_ok=1 reason=""
  if (( argocd_present == 0 )); then
    reason="Argo CD is not installed in the cluster"
  elif ! pin_ok_locally "$app_pin" infra/helm/agentflow; then
    reason="the app pin is not fresh (stale format/resolution/tree vs HEAD — the pinned state predates the working tree)"
  elif [[ -n "$(git status --porcelain -- infra/helm/agentflow infra/argocd 2>/dev/null)" ]]; then
    reason="the working tree carries uncommitted changes under the synced paths (push them first — the two-stage flow)"
  else
    live_ok=0
  fi

  if (( live_ok == 1 )); then
    info "live Argo CD path unavailable: $reason"
    info "fallback: the documented kubectl/helm drill path (helm upgrade --install — the repo's S15-30 release command)"
    if ! helm upgrade --install "$RELEASE" infra/helm/agentflow -n "$NAMESPACE" \
        -f infra/helm/agentflow/values-local.yaml --set "image.tag=${APP_TAG}"; then
      PHASE_DETAIL="helm upgrade --install failed (drill path)"
      collect_phase_diagnostics "phase8"
      return 1
    fi
    PHASE_DETAIL="app release deployed via the drill path ($reason)"
    return 0
  fi

  # The live path (Argo CD already installed — the install is a manual prerequisite
  # of the two-stage flow, runbook phase-8 step 2; the runner never installs it):
  # project-first apply, then the Synced+Healthy wait. Never a helm upgrade over
  # an Argo-managed release (selfHeal would fight it).
  # Project first — the Application cannot sync without it.
  kubectl apply -n argocd -f infra/argocd/agentflow-project.yaml >/dev/null 2>&1 \
    || { PHASE_DETAIL="agentflow-project.yaml apply failed"; return 1; }
  if ! kubectl apply -n argocd -f infra/argocd/agentflow-local.yaml >/dev/null 2>&1; then
    PHASE_DETAIL="agentflow-local.yaml apply failed"
    return 1
  fi

  # Kafka Applications per D2/D3 — only when their pin is fresh too (a stale
  # kafka pin lacks the composition root; phase 6's kubectl drill already covers
  # the Kafka surface, so the stale-pin case skips them with a message).
  if pin_ok_locally "$kafka_pin" infra/kafka; then
    kubectl apply -n argocd -f infra/argocd/kafka-cluster-project.yaml >/dev/null 2>&1 || true
    kubectl apply -n argocd -f infra/argocd/kafka-cluster-app.yaml >/dev/null 2>&1 || true
    kubectl apply -n argocd -f infra/argocd/kafka-operator-project.yaml >/dev/null 2>&1 || true
    kubectl apply -n argocd -f infra/argocd/kafka-operator-app.yaml >/dev/null 2>&1 || true
    info "kafka Applications applied (pin fresh)"
  else
    info "kafka Applications skipped (pin $kafka_pin not fresh — phase 6's kubectl drill covers the Kafka surface)"
  fi

  # Wait for Synced + Healthy (the Application status; bounded budget).
  local deadline=$((SECONDS + WAIT_ROLLOUT_SECS)) state=""
  while (( SECONDS < deadline )); do
    state="$(kubectl -n argocd get application "$RELEASE" -o jsonpath='{.status.sync.status} {.status.health.status}' 2>/dev/null)"
    if [[ "$state" == "Synced Healthy" ]]; then
      break
    fi
    sleep 5
  done
  if [[ "$state" != "Synced Healthy" ]]; then
    PHASE_DETAIL="Application '$RELEASE' not Synced+Healthy within ${WAIT_ROLLOUT_SECS}s (state: ${state:-unknown})"
    kubectl -n argocd get application "$RELEASE" -o wide 2>&1 | sed 's/^/  /'
    kubectl -n argocd describe application "$RELEASE" 2>&1 | tail -20 | sed 's/^/  /'
    return 1
  fi
  PHASE_DETAIL="app release synced via Argo CD (Synced+Healthy; kafka apps per pin freshness)"
  return 0
}

# ---- Phase 9: rollout status ------------------------------------------------------------
phase9_rollout() {
  local role name
  for role in api workflow-worker ingestion-worker; do
    name="$(kubectl get deploy -n "$NAMESPACE" -l "app.kubernetes.io/role=$role" -o jsonpath='{.items[0].metadata.name}' 2>/dev/null)"
    if [[ -z "$name" ]]; then
      PHASE_DETAIL="deployment for role '$role' not found in $NAMESPACE"
      collect_phase_diagnostics "phase9"
      return 1
    fi
    if ! kubectl rollout status "deploy/$name" -n "$NAMESPACE" --timeout="${WAIT_ROLLOUT_SECS}s" >/dev/null 2>&1; then
      PHASE_DETAIL="deployment '$name' (role $role) not ready within ${WAIT_ROLLOUT_SECS}s"
      collect_phase_diagnostics "phase9"
      return 1
    fi
    info "deployment '$name' (role $role) ready"
  done

  # The migration Job (the release-time Flyway step — values-local enables it).
  local job
  job="$(kubectl get job -n "$NAMESPACE" -l app.kubernetes.io/role=migrations -o jsonpath='{.items[0].metadata.name}' 2>/dev/null)"
  if [[ -z "$job" ]]; then
    PHASE_DETAIL="no migration Job in $NAMESPACE (the release renders none — checks 6-8 would skip)"
    return 1
  fi
  if ! kubectl wait --for=condition=complete -n "$NAMESPACE" "job/$job" --timeout="${WAIT_ROLLOUT_SECS}s" >/dev/null 2>&1; then
    PHASE_DETAIL="migration Job '$job' not complete within ${WAIT_ROLLOUT_SECS}s"
    kubectl describe job -n "$NAMESPACE" "$job" 2>&1 | tail -20 | sed 's/^/  /'
    return 1
  fi
  PHASE_DETAIL="all role deployments ready; migration Job '$job' complete"
  return 0
}

# ---- Phase 10: smoke + diagnostics -------------------------------------------------------
# The deterministic smoke graph: a single FINALIZE node (the handler is
# deterministic by design — no LLM call, no external side effect; FinalizeStepHandler
# requires a non-blank config.summary). Edges may be empty for a single-node graph
# (contracts/workflow-graph/workflow-graph.json).
write_smoke_graph() { # write_smoke_graph OUT_FILE
  local out="$1"
  cat > "$out" <<'JSON'
{
  "schemaVersion": "1.0.0",
  "nodes": [
    {
      "id": "finalize",
      "type": "FINALIZE",
      "config": {
        "summary": "S16-08 clean-room smoke — deterministic finalize (no AI/tool/retrieval dependency)"
      }
    }
  ],
  "edges": []
}
JSON
}

seed_tenant_row() {
  # The tenant gate (S04-19) requires the tenant_id claim to name a LIVE ACTIVE
  # row. The K8s equivalent of create-test-users.py's compose seeding: the
  # sanctioned in-pod peer-auth path (the cluster README's verify shape),
  # idempotent. Local demo bootstrap only — never a Flyway seed.
  local pod
  pod="$(kubectl get pods -n "$DATA_NAMESPACE" -l "cnpg.io/cluster=agentflow,role=primary" -o jsonpath='{.items[0].metadata.name}' 2>/dev/null)"
  [[ -n "$pod" ]] || pod="agentflow-1"
  if ! kubectl exec -n "$DATA_NAMESPACE" "$pod" -- \
      psql -U postgres -d agentflow -tAc \
      "INSERT INTO tenants (id, slug) VALUES ('${TENANT_A_ID}', '${TENANT_A_SLUG}') ON CONFLICT (id) DO NOTHING;" \
      >/dev/null 2>&1; then
    info "tenant-row seed via psql failed on '$pod' (the row may already exist, or the pod is not reachable)"
    return 1
  fi
  info "demo tenant row ensured (idempotent; in-pod peer auth)"
  return 0
}

create_smoke_workflow() { # sets WORKFLOW_ID on success (stdout is for the evidence log — never captured)
  local svc port pf_pid code tmp ver_id
  svc="$(kubectl get svc -n "$NAMESPACE" -l app.kubernetes.io/role=api -o jsonpath='{.items[0].metadata.name}' 2>/dev/null)"
  if [[ -z "$svc" ]]; then
    info "no api Service in $NAMESPACE — cannot create the smoke workflow"
    return 1
  fi
  port="$(kubectl get svc -n "$NAMESPACE" "$svc" -o jsonpath='{.spec.ports[0].port}' 2>/dev/null)"
  [[ -n "$port" ]] || port=8080

  kubectl port-forward -n "$NAMESPACE" "svc/$svc" "${CREATE_PF_PORT}:${port}" >/dev/null 2>&1 &
  pf_pid=$!
  local deadline=$((SECONDS + 120)) ready=""
  while (( SECONDS < deadline )); do
    code="$(curl -s -o /dev/null -w '%{http_code}' --max-time 5 "http://127.0.0.1:${CREATE_PF_PORT}/actuator/health/readiness" 2>/dev/null)"
    if [[ "$code" != "000" && -n "$code" ]]; then ready=1; break; fi
    sleep 1
  done
  if [[ -z "$ready" ]]; then
    kill "$pf_pid" >/dev/null 2>&1 || true
    wait "$pf_pid" >/dev/null 2>&1 || true
    info "api not reachable through port-forward within 120s"
    return 1
  fi

  # The m2m token — captured silently (never printed, never logged).
  local token
  token="$(bash scripts/get-service-token.sh --namespace "$NAMESPACE")" \
    || { kill "$pf_pid" >/dev/null 2>&1 || true; wait "$pf_pid" >/dev/null 2>&1 || true; \
         info "scripts/get-service-token.sh failed"; return 1; }
  if [[ -z "$token" ]]; then
    kill "$pf_pid" >/dev/null 2>&1 || true; wait "$pf_pid" >/dev/null 2>&1 || true
    info "the m2m token is empty"
    return 1
  fi

  tmp="$(tmp_file)"
  local wf_name="clean-room-smoke-${RUN_SUFFIX}"
  code="$(http_status POST "http://127.0.0.1:${CREATE_PF_PORT}/api/v1/workflows" "$tmp" \
    -H "Authorization: Bearer $token" -H "Content-Type: application/json" \
    -d "{\"name\": \"${wf_name}\", \"description\": \"S16-08 clean-room deterministic smoke workflow\"}")"
  if [[ "$code" != "201" ]]; then
    info "POST /api/v1/workflows returned $code (expected 201)"
    head -3 "$tmp" 2>/dev/null | sed 's/^/  /'
    kill "$pf_pid" >/dev/null 2>&1 || true; wait "$pf_pid" >/dev/null 2>&1 || true
    return 1
  fi
  WORKFLOW_ID="$(json_field "$tmp" id)"
  if [[ -z "$WORKFLOW_ID" ]]; then
    info "the 201 payload carries no workflow id"
    kill "$pf_pid" >/dev/null 2>&1 || true; wait "$pf_pid" >/dev/null 2>&1 || true
    return 1
  fi

  # The deterministic graph version (validated at creation — an invalid graph can
  # never be persisted or activated).
  local graph_file; graph_file="$(tmp_file)"
  write_smoke_graph "$graph_file"
  code="$(http_status POST "http://127.0.0.1:${CREATE_PF_PORT}/api/v1/workflows/${WORKFLOW_ID}/versions" "$tmp" \
    -H "Authorization: Bearer $token" -H "Content-Type: application/json" \
    --data-binary "@$(native_path "$graph_file")")"
  if [[ "$code" != "201" ]]; then
    info "POST /api/v1/workflows/${WORKFLOW_ID}/versions returned $code (expected 201)"
    head -3 "$tmp" 2>/dev/null | sed 's/^/  /'
    kill "$pf_pid" >/dev/null 2>&1 || true; wait "$pf_pid" >/dev/null 2>&1 || true
    return 1
  fi
  ver_id="$(json_field "$tmp" id)"
  if [[ -z "$ver_id" ]]; then
    info "the 201 payload carries no version id"
    kill "$pf_pid" >/dev/null 2>&1 || true; wait "$pf_pid" >/dev/null 2>&1 || true
    return 1
  fi

  code="$(http_status POST "http://127.0.0.1:${CREATE_PF_PORT}/api/v1/workflows/${WORKFLOW_ID}/versions/${ver_id}/activate" "$tmp" \
    -H "Authorization: Bearer $token")"
  kill "$pf_pid" >/dev/null 2>&1 || true
  wait "$pf_pid" >/dev/null 2>&1 || true
  if [[ "$code" != "200" ]]; then
    info "POST .../activate returned $code (expected 200)"
    return 1
  fi
  info "smoke workflow created+activated (id ${WORKFLOW_ID}, version ${ver_id})"
  return 0
}

capture_positive_diagnostics() {
  echo
  echo "==> Positive diagnostics (the clean-room stack, names/statuses only)"
  kubectl get pods -A 2>&1 | sed 's/^/  /'
  echo "  --- helm releases:"
  helm list -A 2>&1 | sed 's/^/  /'
  echo "  --- data platform:"
  kubectl get cluster,pods,pvc -n "$DATA_NAMESPACE" 2>&1 | sed 's/^/  /'
  echo "  --- kafka surface:"
  if kubectl get crd kafkas.kafka.strimzi.io >/dev/null 2>&1; then
    kubectl get kafka,kafkanodepools,kafkatopic,kafkauser -n "$KAFKA_NAMESPACE" 2>&1 | sed 's/^/  /'
  else
    echo "  (kafka CRDs absent — reduced run with --skip-kafka)"
  fi
  echo "  --- migration Job tail:"
  local job
  job="$(kubectl get job -n "$NAMESPACE" -l app.kubernetes.io/role=migrations -o jsonpath='{.items[0].metadata.name}' 2>/dev/null)"
  if [[ -n "$job" ]]; then
    kubectl logs -n "$NAMESPACE" "job/$job" --tail=10 2>&1 | sed 's/^/  /'
  fi
  echo "  --- recent events:"
  kubectl get events -n "$NAMESPACE" --sort-by=.lastTimestamp 2>&1 | tail -20 | sed 's/^/  /'
}

phase10_smoke() {
  if (( SKIP_SMOKE_TOKEN == 1 )); then
    info "running the smoke WITHOUT the token-dependent checks (checks 7/8 skip honestly)"
    if ! bash scripts/smoke-k8s.sh --timeout "$WAIT_SMOKE_SECS"; then
      PHASE_DETAIL="scripts/smoke-k8s.sh failed (token-less mode — see its output above)"
      return 1
    fi
    capture_positive_diagnostics
    PHASE_DETAIL="smoke passed (checks 7/8 skipped — --skip-smoke-token)"
    return 0
  fi

  # The identity path (recon notes (b)): the tenant row must exist for the tenant
  # gate, and the smoke workflow must exist for check 8.
  if ! seed_tenant_row; then
    PHASE_DETAIL="tenant-row seeding failed (the smoke's checks 7/8 would fail the tenant gate)"
    return 1
  fi

  # The m2m secret must be in the environment BEFORE create_smoke_workflow:
  # that function invokes scripts/get-service-token.sh (which reads the secret
  # from the environment, never from kubectl), and the smoke's --acquire-token
  # invokes the same script per-command.
  local svc_key="AGENTFLOW_SERVICE_CLIENT_""SECRET"
  export AGENTFLOW_SERVICE_CLIENT_SECRET
  AGENTFLOW_SERVICE_CLIENT_SECRET="$(read_env_value "$svc_key" ".env")"

  if ! create_smoke_workflow; then
    PHASE_DETAIL="smoke workflow creation failed (the identity path or the API is not answering)"
    return 1
  fi
  local wf_id="$WORKFLOW_ID"

  info "running the release smoke gate (checks 1-8, m2m token, workflow $wf_id)"
  if ! bash scripts/smoke-k8s.sh --acquire-token --workflow "$wf_id" --timeout "$WAIT_SMOKE_SECS"; then
    PHASE_DETAIL="scripts/smoke-k8s.sh failed (see its diagnostics above)"
    capture_positive_diagnostics
    return 1
  fi
  capture_positive_diagnostics
  PHASE_DETAIL="smoke passed (checks 1-8; workflow $wf_id; token acquired)"
  return 0
}

# ---- Summary (after phase 10) -------------------------------------------------------------
print_summary() {
  header "summary"
  printf '%-24s %-8s %s\n' "PHASE" "RESULT" "DETAIL / SECONDS"
  local entry name status secs detail
  for entry in ${PHASE_LOG[@]+"${PHASE_LOG[@]}"}; do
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
    printf '%sCLEAN-ROOM KUBERNETES: PASS%s (run suffix %s)%s\n' "$C_GREEN" "$C_OFF" "$RUN_SUFFIX" \
      "$([[ $WIPE == 1 ]] || echo ' — NOTE: --wipe was NOT passed; the cluster state was NOT wiped (not a strict clean-room run)')"
    return 0
  fi
  printf '%sCLEAN-ROOM KUBERNETES: FAIL%s (run suffix %s) — see the failing phase above\n' "$C_RED" "$C_OFF" "$RUN_SUFFIX"
  return 1
}

usage() {
  cat <<'USAGE'
Clean-room Kubernetes test (S16-08): wipe -> cluster -> secrets -> infra charts ->
data platform -> kafka -> image -> app release -> rollout -> smoke + diagnostics,
in that order.

Usage: bash scripts/clean-room-k8s.sh [flags]

Flags:
  --wipe                run the destructive phase 1 (delete the kind cluster
                        'agentflow-local' via scripts/kind-cluster.sh down — the
                        cluster IS the state; no Docker volumes are touched).
                        Without --wipe the wipe phase refuses and the run is NOT
                        a strict clean-room test.
  --reuse-cluster       keep an existing cluster (the wipe is skipped; phase 2
                        reuses it). Requires the cluster to exist.
  --app-tag TAG         the image tag to build/load/deploy (default: local).
  --wait-cnpg-secs N    phase 5 (data platform) wait budget in seconds (default 300).
  --wait-kafka-secs N   phase 6 Kafka-CR Ready budget in seconds (default 600).
  --wait-infra-secs N   phase 4 chart rollout budget in seconds (default 300).
  --wait-rollout-secs N phase 8/9 rollout + Argo sync budget in seconds (default 300).
  --wait-smoke-secs N   the smoke gate's internal kubectl budget in seconds (default 300).
  --skip-kafka          reduced run: skip phase 6 (a D2 deviation — recorded in
                        the summary; D2=1 includes the full Kafka surface).
  --skip-smoke-token    run the smoke without the token-dependent checks 7/8
                        (they skip honestly; no workflow creation/seeding).
  -h, --help            show this help.

The runner orchestrates the existing scripts (kind-cluster.sh, bootstrap-roles.sh,
kafka-smoke.sh, kafka-provision-k8s.sh, garage-provision-k8s.sh, smoke-k8s.sh,
get-service-token.sh) — it never reimplements their logic. The Argo CD live path
runs only when its pins are fresh (40-hex, resolve locally, tree equal to HEAD);
otherwise the documented kubectl/helm drill path runs. No secret value is ever
printed. The evidence log lands in the native scratch dir (never bare /tmp).
USAGE
}

# ---- Argument parsing ---------------------------------------------------------------------------
while (($#)); do
  case "$1" in
    --wipe) WIPE=1; shift ;;
    --reuse-cluster) REUSE_CLUSTER=1; shift ;;
    --app-tag) APP_TAG="${2:?--app-tag needs a value}"; shift 2 ;;
    --app-tag=*) APP_TAG="${1#*=}"; shift ;;
    --wait-cnpg-secs) WAIT_CNPG_SECS="${2:?--wait-cnpg-secs needs a value}"; shift 2 ;;
    --wait-cnpg-secs=*) WAIT_CNPG_SECS="${1#*=}"; shift ;;
    --wait-kafka-secs) WAIT_KAFKA_SECS="${2:?--wait-kafka-secs needs a value}"; shift 2 ;;
    --wait-kafka-secs=*) WAIT_KAFKA_SECS="${1#*=}"; shift ;;
    --wait-infra-secs) WAIT_INFRA_SECS="${2:?--wait-infra-secs needs a value}"; shift 2 ;;
    --wait-infra-secs=*) WAIT_INFRA_SECS="${1#*=}"; shift ;;
    --wait-rollout-secs) WAIT_ROLLOUT_SECS="${2:?--wait-rollout-secs needs a value}"; shift 2 ;;
    --wait-rollout-secs=*) WAIT_ROLLOUT_SECS="${1#*=}"; shift ;;
    --wait-smoke-secs) WAIT_SMOKE_SECS="${2:?--wait-smoke-secs needs a value}"; shift 2 ;;
    --wait-smoke-secs=*) WAIT_SMOKE_SECS="${1#*=}"; shift ;;
    --skip-kafka) SKIP_KAFKA=1; shift ;;
    --skip-smoke-token) SKIP_SMOKE_TOKEN=1; shift ;;
    -h|--help) usage; exit 0 ;;
    *) echo "error: unknown argument '$1' (use --help)" >&2; exit 2 ;;
  esac
done

for budget_var in WAIT_CNPG_SECS WAIT_KAFKA_SECS WAIT_INFRA_SECS WAIT_ROLLOUT_SECS WAIT_SMOKE_SECS; do
  if ! [[ "${!budget_var}" =~ ^[0-9]+$ ]] || (( ${!budget_var} == 0 )); then
    echo "error: $budget_var must be a positive integer" >&2
    exit 2
  fi
done
if [[ -z "$APP_TAG" ]]; then
  echo "error: --app-tag must not be empty" >&2
  exit 2
fi

cd "$REPO_ROOT"

info "AgentFlow clean-room Kubernetes test (S16-08) — run suffix $RUN_SUFFIX"
info "repo root: $REPO_ROOT"
info "cluster: $CLUSTER_NAME   release namespace: $NAMESPACE   image tag: $APP_TAG"
if (( WIPE == 0 && REUSE_CLUSTER == 0 )); then
  printf '%swarning: clean-room mode DISABLED — phase 1 will refuse without --wipe; any existing cluster state is kept%s\n' "$C_YELLOW" "$C_OFF"
fi
if (( SKIP_KAFKA == 1 )); then
  printf '%swarning: --skip-kafka is a reduced run (D2=1 includes the Kafka surface)%s\n' "$C_YELLOW" "$C_OFF"
fi

# ---- The chain ---------------------------------------------------------------------------------
run_chain "phase0-preflight"   phase0_preflight
run_chain "phase1-wipe"        phase1_wipe
run_chain "phase2-cluster"     phase2_cluster
run_chain "phase3-secrets"     phase3_secrets
run_chain "phase4-infra-charts" phase4_infra_charts
run_chain "phase5-data-platform" phase5_data
run_chain "phase6-kafka"       phase6_kafka
run_chain "phase7-image"       phase7_image
run_chain "phase8-app-release" phase8_app_release
run_chain "phase9-rollout"     phase9_rollout
run_chain "phase10-smoke"      phase10_smoke
print_summary
