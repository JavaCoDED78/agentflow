#!/usr/bin/env bash
#
# Database bootstrap: roles, credentials, grants — S15-29.
#
# Makes the declarative bootstrap resources in infra/postgresql/bootstrap/
# effective and verifiable, idempotently:
#
#   1. The two role Secrets (kubernetes.io/basic-auth, `cnpg.io/reload: "true"`):
#      agentflow-migrator-credentials (agentflow_migrator, the DDL/Flyway role) and
#      agentflow-app-credentials (agentflow_app, the runtime application role).
#      When a Secret is missing it is created with a fresh random password; when
#      it exists it is left UNTOUCHED (the Secret is the source of truth — the
#      operator reads the password from it, never the reverse). The bootstrap
#      owner is NOT re-provisioned here: the operator owns the `agentflow-app`
#      Secret and the `agentflow` initdb owner (see infra/postgresql/bootstrap/README.md).
#   2. The three manifests (database.yaml, database-role-migrator.yaml,
#      database-role-app.yaml) are applied with kubectl apply — idempotent.
#   3. The roles are reconciled by the operator; the script polls pg_roles for
#      both roles with the expected attributes (login, no superuser, no createdb,
#      no createrole).
#   4. infra/postgresql/bootstrap/grants.sql is applied (in-pod peer auth as the
#      cluster superuser — the only in-pod admin path that needs no credentials).
#   5. Behavioral verification: the migrator creates a scratch table (DDL); a
#      temporary client pod (envFrom secretRef — the app credential is never on
#      the command line) inserts/reads/updates the table and is REJECTED for
#      CREATE TABLE / DROP TABLE / CREATE DATABASE (no DDL, no superuser); the
#      migrator drops the scratch table. The pod is deleted on every exit.
#
# Secrets never appear on stdout, in the command line, or in this file — the
# random password is carried only by an ephemeral temp file (600, deleted on
# exit) and a Kubernetes Secret.
#
# Idempotency: re-running is a no-op except for the verification phase (fresh
# probe table, same grants). It never deletes or re-creates an existing Secret.
#
# NOTE (honest): the verification phase (grants + the behavioral probe pod) must never run
# once the app/migration workloads are connected to the roles — they are the roles'
# consumers and are owned by their own tasks (S15-30/S15-31). The release-namespace mirror
# path (3b/3c/3d) IS designed to run BEFORE the release deploy, never after it.
#
# Usage:
#   bash scripts/bootstrap-roles.sh [--namespace NS] [--cluster NAME] [--skip-verify]
#                                  [--release-namespace NS]
#
# Defaults (the local/demo profile):
#   --namespace       agentflow-data
#   --cluster         agentflow
#   --release-namespace  (unset — the release-namespace mirrors are NOT created)
#
# --release-namespace NS:
#   Mirror the runtime credentials into the RELEASE namespace (S15-30/S15-31). Kubernetes
#   Secrets are namespace-scoped and the app workloads live in the release namespace (the
#   chart renders them there), so the workloads cannot consume the CNPG-side Secrets directly.
#   The bootstrap creates three minimal mirror Secrets in the release namespace, never printing
#   a value and never overwriting an existing Secret:
#     - 'agentflow-app-credentials' (S15-30): the app's runtime credential, single key
#       AGENTFLOW_DB_PASSWORD.
#     - 'agentflow-postgresql-ca-secret' (S15-31): the operator-generated cluster CA, single
#       key ca.crt (NEVER the ca.key private key) — the chart mounts it read-only into every
#       workload (app + migration Job) at /etc/agentflow/db-ca/ca.crt.
#     - 'agentflow-migrator-credentials' (S15-31): the migration Job's credential, the three
#       FLYWAY_* keys (URL/USERNAME/PASSWORD) the FlywayMigrate entry point reads. The URL
#       is derived from the read-write Service path (<cluster>-rw.<data-namespace>, verify-full
#       TLS, the CA mount) — the same connection contract as the app, never a Pod IP.
#   Idempotent: an existing release-namespace Secret is left UNTOUCHED.
#
# Exit codes:
#   0  bootstrap + verification passed
#   1  bootstrap or verification failed — the message and the recovery note are printed
#   2  usage error
set -uo pipefail

NAMESPACE="agentflow-data"
CLUSTER="agentflow"
SKIP_VERIFY=0
RELEASE_NAMESPACE=""

usage() {
  sed -n '2,47p' "$0" | sed 's/^# \{0,1\}//'
  exit 0
}

while (($#)); do
  case "$1" in
    --namespace) NAMESPACE="${2:?--namespace needs a value}"; shift 2 ;;
    --namespace=*) NAMESPACE="${1#*=}"; shift ;;
    --cluster) CLUSTER="${2:?--cluster needs a value}"; shift 2 ;;
    --cluster=*) CLUSTER="${1#*=}"; shift ;;
    --skip-verify) SKIP_VERIFY=1; shift ;;
    --release-namespace) RELEASE_NAMESPACE="${2:?--release-namespace needs a value}"; shift 2 ;;
    --release-namespace=*) RELEASE_NAMESPACE="${1#*=}"; shift ;;
    -h|--help) usage ;;
    *) echo "error: unknown argument '$1' (use --help)" >&2; exit 2 ;;
  esac
done

info() { printf '==> %s\n' "$*"; }
fail() { printf 'error: %s\n' "$*" >&2; }

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# Native (Windows) path form — kubectl and python3 are native binaries that do
# NOT resolve MSYS paths like /d/Project/...
ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
ROOT_NATIVE="$(cygpath -w "$ROOT" 2>/dev/null || echo "$ROOT")"
BOOTSTRAP_DIR="$ROOT_NATIVE/infra/postgresql/bootstrap"

# Scratch directory for the temp Secret/pod files — never printed, always deleted.
TMP_DIR="$(mktemp -d "${TMPDIR:-/tmp}/bootstrap-roles.XXXXXXXX")"
TMP_DIR="$(cygpath -w "$TMP_DIR" 2>/dev/null || echo "$TMP_DIR")"
trap 'rm -rf "$TMP_DIR" >/dev/null 2>&1' EXIT

# 1) Kubernetes tooling is reachable.
if ! command -v kubectl >/dev/null 2>&1; then
  fail "kubectl is not installed or not on PATH"; exit 1
fi
if ! kubectl config current-context >/dev/null 2>&1; then
  fail "kubectl has no current context (is the cluster reachable?)"; exit 1
fi
if ! command -v python3 >/dev/null 2>&1; then
  fail "python3 is not installed or not on PATH (generates the random passwords and builds temp manifests)"; exit 1
fi

# 2) The cluster exists and is healthy — a role without a live cluster is a lie.
CLUSTER_PHASE="$(kubectl get cluster "$CLUSTER" -n "$NAMESPACE" -o jsonpath='{.status.phase}' 2>/dev/null)"
if [[ "$CLUSTER_PHASE" != "Cluster in healthy state" ]]; then
  fail "cluster '$CLUSTER' is not in healthy state (status: '$CLUSTER_PHASE')"
  echo "       recovery: kubectl get cluster $CLUSTER -n $NAMESPACE; kubectl cnpg status $CLUSTER -n $NAMESPACE" >&2
  exit 1
fi

# 2b) The release namespace (when the release-namespace mirror is requested) —
# create it idempotently so the mirrors can be applied. The release is then
# deployed into it by the operator/CI step, never by this script.
if [[ -n "$RELEASE_NAMESPACE" ]]; then
  kubectl create namespace "$RELEASE_NAMESPACE" --dry-run=client -o yaml 2>/dev/null \
    | kubectl apply -f - >/dev/null 2>&1 \
    || kubectl get namespace "$RELEASE_NAMESPACE" >/dev/null 2>&1 \
    || {
      fail "could not create release namespace '$RELEASE_NAMESPACE'"
      echo "       recovery: kubectl get namespaces; kubectl describe namespace $RELEASE_NAMESPACE" >&2
      exit 1
    }
  info "release namespace '$RELEASE_NAMESPACE' is ready (idempotent)"
fi

# 3) The role Secrets — create only what is missing, never overwrite.
ensure_secret() {
  local secret_name="$1" username="$2"
  local manifest="$TMP_DIR/secret-${username}.yaml"
  if [[ -n "$(kubectl get secret "$secret_name" -n "$NAMESPACE" -o jsonpath='{.metadata.name}' 2>/dev/null)" ]]; then
    info "secret '$secret_name' already exists — leaving it UNTOUCHED (it is the source of truth)"
    return 0
  fi
  export AGENTFLOW_PW="$(python3 -c 'import secrets; print(secrets.token_urlsafe(32))')"
  export NS="$NAMESPACE"
  # The password rides only in this subprocess's environment — never argv, never stdout.
  python3 - "$secret_name" "$username" "$manifest" <<'PY'
import json, base64, os, sys
secret_name, username, path = sys.argv[1], sys.argv[2], sys.argv[3]
pw = os.environ["AGENTFLOW_PW"]
manifest = {
    "apiVersion": "v1",
    "kind": "Secret",
    "metadata": {
        "name": secret_name,
        "namespace": os.environ["NS"],
        "labels": {
            "cnpg.io/reload": "true",
            "app.kubernetes.io/part-of": "agentflow",
            "agentflow.io/component": "database",
            "agentflow.io/role": "bootstrap",
        },
    },
    "type": "kubernetes.io/basic-auth",
    "data": {
        "username": base64.b64encode(username.encode()).decode(),
        "password": base64.b64encode(pw.encode()).decode(),
    },
}
with open(path, "w") as f:
    json.dump(manifest, f)
os.chmod(path, 0o600)
PY
  unset AGENTFLOW_PW NS
  if ! kubectl apply -f "$manifest" >/dev/null 2>"$TMP_DIR/secret.log"; then
    fail "failed to create secret '$secret_name'"
    cat "$TMP_DIR/secret.log" >&2
    echo "       recovery: re-run this script; if it keeps failing, inspect 'kubectl describe secret $secret_name -n $NAMESPACE'" >&2
    exit 1
  fi
  info "secret '$secret_name' created (password stored in the cluster only; never printed)"
}

ensure_secret "agentflow-migrator-credentials" "agentflow_migrator"
ensure_secret "agentflow-app-credentials" "agentflow_app"

# 3b) Mirror the app runtime credential into the release namespace (S15-30).
# The app workloads live in the release namespace and can only read Secrets in their own
# namespace (Kubernetes envFrom is not cross-namespace), so the CNPG-side Secret is mirrored
# as a minimal release-namespace Secret carrying the single key the kubernetes profile reads
# (AGENTFLOW_DB_PASSWORD — the spring.datasource.password mapping).
# Never prints the password; never overwrites an existing release-namespace Secret.
mirror_app_secret() {
  [[ -z "$RELEASE_NAMESPACE" ]] && return 0
  local secret_name="agentflow-app-credentials"
  if [[ -n "$(kubectl get secret "$secret_name" -n "$RELEASE_NAMESPACE" -o jsonpath='{.metadata.name}' 2>/dev/null)" ]]; then
    info "release-namespace secret '$secret_name' ($RELEASE_NAMESPACE) already exists — leaving it UNTOUCHED"
    return 0
  fi
  local encoded
  encoded="$(kubectl get secret "$secret_name" -n "$NAMESPACE" -o jsonpath='{.data.password}' 2>/dev/null)"
  if [[ -z "$encoded" ]]; then
    fail "could not read the CNPG-side secret '$secret_name' in namespace '$NAMESPACE'"
    return 1
  fi
  export AGENTFLOW_PW=""
  export ENCODED="$encoded"
  export NS="$RELEASE_NAMESPACE"
  local manifest="$TMP_DIR/app-secret-release.yaml"
  python3 - "$secret_name" "$manifest" <<'PY'
import json, base64, os, sys
secret_name, path = sys.argv[1], sys.argv[2]
password = base64.b64decode(os.environ["ENCODED"]).decode()
manifest = {
    "apiVersion": "v1",
    "kind": "Secret",
    "metadata": {
        "name": secret_name,
        "namespace": os.environ["NS"],
        "labels": {
            "app.kubernetes.io/part-of": "agentflow",
            "agentflow.io/component": "database",
            "agentflow.io/role": "app",
        },
    },
    "type": "Opaque",
    "data": {
        "AGENTFLOW_DB_PASSWORD": base64.b64encode(password.encode()).decode(),
    },
}
with open(path, "w") as f:
    json.dump(manifest, f)
os.chmod(path, 0o600)
PY
  unset AGENTFLOW_PW ENCODED NS
  if ! kubectl apply -f "$manifest" >/dev/null 2>"$TMP_DIR/mirror.log"; then
    fail "failed to mirror secret '$secret_name' into namespace '$RELEASE_NAMESPACE'"
    cat "$TMP_DIR/mirror.log" >&2
    echo "       recovery: kubectl describe secret $secret_name -n $RELEASE_NAMESPACE" >&2
    return 1
  fi
  info "release-namespace secret '$secret_name' created in '$RELEASE_NAMESPACE' (single key AGENTFLOW_DB_PASSWORD; never printed)"
}

if ! mirror_app_secret; then
  exit 1
fi

# 3c) Mirror the cluster CA certificate into the release namespace (S15-31).
# The chart mounts the CA read-only into every workload (app + migration Job) at
# /etc/agentflow/db-ca/ca.crt, and Kubernetes mounts are namespace-scoped — the CNPG-side
# CA Secret cannot be mounted from the release namespace directly. The bootstrap mirrors
# the single key `ca.crt` — NEVER the `ca.key` private key — into the release namespace as
# agentflow-postgresql-ca-secret, the exact name the chart's postgresql.tls.caSecretRef
# references (values-local.yaml). Never prints the material; never overwrites an existing
# release-namespace Secret.
mirror_ca_secret() {
  [[ -z "$RELEASE_NAMESPACE" ]] && return 0
  local secret_name="agentflow-postgresql-ca-secret"
  if [[ -n "$(kubectl get secret "$secret_name" -n "$RELEASE_NAMESPACE" -o jsonpath='{.metadata.name}' 2>/dev/null)" ]]; then
    info "release-namespace secret '$secret_name' ($RELEASE_NAMESPACE) already exists — leaving it UNTOUCHED"
    return 0
  fi
  local raw
  raw="$(kubectl get secret "${CLUSTER}-ca" -n "$NAMESPACE" -o json 2>/dev/null)"
  if [[ -z "$raw" ]]; then
    fail "could not read the operator-generated CA secret '${CLUSTER}-ca' in namespace '$NAMESPACE'"
    return 1
  fi
  export ENCODED="$raw"
  export NS="$RELEASE_NAMESPACE"
  local manifest="$TMP_DIR/ca-secret-release.yaml"
  python3 - "$secret_name" "$manifest" <<'PY'
import json, base64, os, sys
secret_name, path = sys.argv[1], sys.argv[2]
raw = json.loads(os.environ["ENCODED"])
data = raw.get("data") or {}
ca = data.get("ca.crt")
if not ca:
    raise SystemExit("CA secret carries no ca.crt key — refusing to mirror")
manifest = {
    "apiVersion": "v1",
    "kind": "Secret",
    "metadata": {
        "name": secret_name,
        "namespace": os.environ["NS"],
        "labels": {
            "app.kubernetes.io/part-of": "agentflow",
            "agentflow.io/component": "database",
            "agentflow.io/role": "ca",
        },
    },
    "type": "Opaque",
    "data": {
        "ca.crt": ca,  # base64 — the same encoding the CNPG-side Secret carries (never the key)
    },
}
with open(path, "w") as f:
    json.dump(manifest, f)
os.chmod(path, 0o600)
PY
  unset ENCODED NS
  if ! kubectl apply -f "$manifest" >/dev/null 2>"$TMP_DIR/mirror.log"; then
    fail "failed to mirror the CA secret '$secret_name' into namespace '$RELEASE_NAMESPACE'"
    cat "$TMP_DIR/mirror.log" >&2
    echo "       recovery: kubectl describe secret $secret_name -n $RELEASE_NAMESPACE" >&2
    return 1
  fi
  info "release-namespace secret '$secret_name' created in '$RELEASE_NAMESPACE' (single key ca.crt — never the private key)"
}

# 3d) Mirror the migration-Job credentials into the release namespace (S15-31).
# The migration Job renders in the release namespace and pulls the same envFrom contract
# as the app (the chart's migrations.secretRef), so the CNPG-side Secret is mirrored as a
# minimal release-namespace Secret carrying the three FLYWAY_* keys the FlywayMigrate
# entry point reads (FLYWAY_URL / FLYWAY_USERNAME / FLYWAY_PASSWORD — the exact env contract
# the Job renders, never a value on the command line or in the logs). The URL is derived
# from the read-write Service path (<cluster>-rw.<data-namespace>, port 5432, database
# 'agentflow' — the name the bootstrap Database manifest carries, verify-full TLS with the
# CA mount at /etc/agentflow/db-ca/ca.crt) — the same connection contract as the app,
# never a Pod IP and never the primary Service. Never prints the password; never
# overwrites an existing release-namespace Secret.
mirror_migrator_secret() {
  [[ -z "$RELEASE_NAMESPACE" ]] && return 0
  local secret_name="agentflow-migrator-credentials"
  if [[ -n "$(kubectl get secret "$secret_name" -n "$RELEASE_NAMESPACE" -o jsonpath='{.metadata.name}' 2>/dev/null)" ]]; then
    info "release-namespace secret '$secret_name' ($RELEASE_NAMESPACE) already exists — leaving it UNTOUCHED"
    return 0
  fi
  local encoded_pw encoded_user
  encoded_pw="$(kubectl get secret "$secret_name" -n "$NAMESPACE" -o jsonpath='{.data.password}' 2>/dev/null)"
  encoded_user="$(kubectl get secret "$secret_name" -n "$NAMESPACE" -o jsonpath='{.data.username}' 2>/dev/null)"
  if [[ -z "$encoded_pw" || -z "$encoded_user" ]]; then
    fail "could not read the CNPG-side secret '$secret_name' in namespace '$NAMESPACE'"
    return 1
  fi
  export ENCODED_PW="$encoded_pw"
  export ENCODED_USER="$encoded_user"
  export NS="$RELEASE_NAMESPACE"
  export PG_HOST="${CLUSTER}-rw.${NAMESPACE}"
  local manifest="$TMP_DIR/migrator-secret-release.yaml"
  python3 - "$secret_name" "$manifest" <<'PY'
import json, base64, os, sys
secret_name, path = sys.argv[1], sys.argv[2]
password = base64.b64decode(os.environ["ENCODED_PW"]).decode()
username = base64.b64decode(os.environ["ENCODED_USER"]).decode()
host = os.environ["PG_HOST"]
# The connection contract: read-write Service (never the Pod IP or the primary Service),
# verify-full TLS against the mounted CA (the same contract the app uses, S15-30).
# The database name is the one the bootstrap Database manifest declares — never invented.
url = f"jdbc:postgresql://{host}:5432/agentflow?sslmode=verify-full&sslrootcert=/etc/agentflow/db-ca/ca.crt"
manifest = {
    "apiVersion": "v1",
    "kind": "Secret",
    "metadata": {
        "name": secret_name,
        "namespace": os.environ["NS"],
        "labels": {
            "app.kubernetes.io/part-of": "agentflow",
            "agentflow.io/component": "database",
            "agentflow.io/role": "migrator",
        },
    },
    "type": "Opaque",
    "data": {
        "FLYWAY_URL": base64.b64encode(url.encode()).decode(),
        "FLYWAY_USERNAME": base64.b64encode(username.encode()).decode(),
        "FLYWAY_PASSWORD": base64.b64encode(password.encode()).decode(),
    },
}
with open(path, "w") as f:
    json.dump(manifest, f)
os.chmod(path, 0o600)
PY
  unset ENCODED_PW ENCODED_USER NS PG_HOST
  if ! kubectl apply -f "$manifest" >/dev/null 2>"$TMP_DIR/mirror.log"; then
    fail "failed to mirror secret '$secret_name' into namespace '$RELEASE_NAMESPACE'"
    cat "$TMP_DIR/mirror.log" >&2
    echo "       recovery: kubectl describe secret $secret_name -n $RELEASE_NAMESPACE" >&2
    return 1
  fi
  info "release-namespace secret '$secret_name' created in '$RELEASE_NAMESPACE' (FLYWAY_URL/USERNAME/PASSWORD — never printed)"
}

if ! mirror_ca_secret; then
  exit 1
fi
if ! mirror_migrator_secret; then
  exit 1
fi

# 4) Apply the three declarative manifests (idempotent).
for manifest in database.yaml database-role-migrator.yaml database-role-app.yaml; do
  info "applying $manifest"
  if ! kubectl apply -f "$BOOTSTRAP_DIR/$manifest" >/dev/null 2>"$TMP_DIR/apply.log"; then
    fail "kubectl apply failed for $manifest"
    cat "$TMP_DIR/apply.log" >&2
    echo "       recovery: kubectl describe $(basename "$manifest" .yaml) -n $NAMESPACE (first error wins)" >&2
    exit 1
  fi
done

# 5) Wait for the operator to reconcile both roles.
info "waiting for the operator to reconcile the roles (polling pg_roles)…"
POD="$(kubectl get pods -n "$NAMESPACE" -l app.kubernetes.io/name=agentflow -o jsonpath='{.items[0].metadata.name}' 2>/dev/null)"
if [[ -z "$POD" ]]; then
  POD="$(kubectl get pods -n "$NAMESPACE" -o jsonpath='{.items[0].metadata.name}' 2>/dev/null)"
fi
if [[ -z "$POD" ]]; then
  fail "no pod found in namespace '$NAMESPACE'"; exit 1
fi

roles_ok=0
for attempt in $(seq 1 18); do
  roles_ok="$(kubectl exec -n "$NAMESPACE" "$POD" -- psql -U postgres -d agentflow -tAc "SELECT COUNT(*) FROM pg_roles WHERE rolname IN ('agentflow_migrator','agentflow_app') AND rolcanlogin AND NOT rolsuper AND NOT rolcreatedb AND NOT rolcreaterole" 2>/dev/null)"
  [[ "$roles_ok" == "2" ]] && break
  sleep 5
done
if [[ "$roles_ok" != "2" ]]; then
  fail "the operator did not reconcile both roles within the poll window (found: '$roles_ok')"
  echo "       recovery: kubectl cnpg status $CLUSTER -n $NAMESPACE; kubectl get databaserole -n $NAMESPACE" >&2
  exit 1
fi
info "both roles reconciled (login, no superuser, no createdb, no createrole)"

# 6) The vector extension is present — the Database resource declares it; this poll
#    confirms the operator reconciled it rather than trusting the manifest.
vector="$(kubectl exec -n "$NAMESPACE" "$POD" -- psql -U postgres -d agentflow -tAc "SELECT COUNT(*) FROM pg_extension WHERE extname='vector'" 2>/dev/null)"
if [[ "$vector" != "1" ]]; then
  fail "vector extension is missing or not reconciled (found: '$vector')"
  echo "       recovery: kubectl cnpg status $CLUSTER -n $NAMESPACE; kubectl get databases.postgresql.cnpg.io -n $NAMESPACE" >&2
  exit 1
fi
info "vector extension present (owned by the Database resource)"

# 7) Apply the schema grants + default privileges (idempotent).
info "applying grants.sql (in-pod peer auth, never a command-line credential)"
if ! kubectl exec -i -n "$NAMESPACE" "$POD" -- psql -U postgres -d agentflow -f - < "$BOOTSTRAP_DIR/grants.sql" >/dev/null 2>"$TMP_DIR/grants.log"; then
  fail "grants.sql failed"
  cat "$TMP_DIR/grants.log" >&2
  echo "       recovery: re-run scripts/bootstrap-roles.sh — grants are idempotent; inspect infra/postgresql/bootstrap/grants.sql" >&2
  exit 1
fi
info "grants applied (schema USAGE/CREATE, existing-table DML, default privileges)"

if [[ "$SKIP_VERIFY" -eq 1 ]]; then
  info "verification skipped (--skip-verify)"
  echo "bootstrap: OK (provisioning only)"
  exit 0
fi

# 8) Behavioral verification — the roles do what the README promises.
PROBE="_bootstrap_probe"

# 8a. Migrator DDL: create a scratch table as the migrator.
if ! kubectl exec -n "$NAMESPACE" "$POD" -- psql -U postgres -d agentflow -v ON_ERROR_STOP=1 -c "SET ROLE agentflow_migrator; CREATE TABLE $PROBE (id int PRIMARY KEY, marker text);" >/dev/null 2>"$TMP_DIR/probe.log"; then
  fail "migrator could not create a scratch table (DDL denied?)"
  cat "$TMP_DIR/probe.log" >&2
  echo "       recovery: kubectl exec -n $NAMESPACE $POD -- psql -U postgres -d agentflow -c \"\\du agentflow_migrator\"" >&2
  exit 1
fi
info "migrator DDL: scratch table created (as agentflow_migrator)"

# 8b. App runtime DML + the negative probes, via a temporary client pod that reads
#     ONLY the app credential (envFrom, never on the command line).
POD_YAML="$TMP_DIR/probe-pod.yaml"
cat > "$POD_YAML" <<YAML
apiVersion: v1
kind: Pod
metadata:
  name: agentflow-bootstrap-probe
  namespace: $NAMESPACE
  labels:
    app.kubernetes.io/part-of: agentflow
    agentflow.io/component: bootstrap-probe
spec:
  restartPolicy: Never
  containers:
    - name: probe
      image: ghcr.io/cloudnative-pg/postgresql:18-standard-trixie@sha256:642f8994614f9cd395c59d29092d2c4b6e8d36694b27c76f16a3a5fecfb0343d
      envFrom:
        - secretRef:
            name: agentflow-app-credentials
      command:
        - /bin/sh
        - -c
        - |
          export PGUSER="\$username" PGPASSWORD="\$password"
          printf '== DML ==\\n'
          psql -h agentflow-rw -d agentflow -c "INSERT INTO $PROBE VALUES (1,'probe')" >/dev/null 2>&1 \
            && echo "insert: ok" || echo "insert: DENIED"
          psql -h agentflow-rw -d agentflow -tAc "SELECT marker FROM $PROBE WHERE id=1" 2>/dev/null \
            | head -1 | grep -q probe && echo "select: ok" || echo "select: DENIED"
          psql -h agentflow-rw -d agentflow -c "UPDATE $PROBE SET marker='updated' WHERE id=1" >/dev/null 2>&1 \
            && echo "update: ok" || echo "update: DENIED"
          printf '== negative ==\\n'
          psql -h agentflow-rw -d agentflow -c "CREATE TABLE hack(y int)" >/dev/null 2>&1 \
            && echo "create-table: NOT BLOCKED (bad)" || echo "create-table: blocked (good)"
          psql -h agentflow-rw -d agentflow -c "DROP TABLE $PROBE" >/dev/null 2>&1 \
            && echo "drop-table: NOT BLOCKED (bad)" || echo "drop-table: blocked (good)"
          psql -h agentflow-rw -d agentflow -c "CREATE DATABASE hack" >/dev/null 2>&1 \
            && echo "create-database: NOT BLOCKED (bad)" || echo "create-database: blocked (good)"
          psql -h agentflow-rw -d agentflow -tAc "SELECT version()" >/dev/null 2>&1 \
            && echo "authenticated: ok" || echo "authenticated: FAILED"
YAML

kubectl delete pod agentflow-bootstrap-probe -n "$NAMESPACE" --ignore-not-found --wait=false >/dev/null 2>&1 || true
if ! kubectl apply -f "$POD_YAML" >/dev/null 2>"$TMP_DIR/pod.log"; then
  fail "failed to create the temporary app-probe pod"
  cat "$TMP_DIR/pod.log" >&2
  kubectl exec -n "$NAMESPACE" "$POD" -- psql -U postgres -d agentflow -v ON_ERROR_STOP=1 -c "DROP TABLE IF EXISTS $PROBE;" >/dev/null 2>&1
  exit 1
fi
# The probe pod is deleted on every exit — including failures inside this block.
trap 'kubectl delete pod agentflow-bootstrap-probe -n "$NAMESPACE" --wait=false >/dev/null 2>&1; rm -rf "$TMP_DIR" >/dev/null 2>&1' EXIT

# Wait (bounded) for the probe pod to finish its command.
probe_phase=""
for attempt in $(seq 1 30); do
  probe_phase="$(kubectl get pod agentflow-bootstrap-probe -n "$NAMESPACE" -o jsonpath='{.status.phase}' 2>/dev/null)"
  [[ "$probe_phase" == "Succeeded" || "$probe_phase" == "Failed" ]] && break
  [[ "$probe_phase" == "Unknown" ]] && break
  sleep 2
done

PROBE_LOG="$(kubectl logs pod/agentflow-bootstrap-probe -n "$NAMESPACE" 2>/dev/null)"
probe_ok=1
for line in "insert: ok" "select: ok" "update: ok" "authenticated: ok" \
           "create-table: blocked (good)" "drop-table: blocked (good)" "create-database: blocked (good)"; do
  if ! grep -qF "$line" <<<"$PROBE_LOG"; then
    fail "probe line missing or bad: '$line'"
    printf '%s\n' "$PROBE_LOG" >&2
    probe_ok=0
    break
  fi
done

# 8c. Clean the scratch table (the migrator drops its own object).
kubectl exec -n "$NAMESPACE" "$POD" -- psql -U postgres -d agentflow -v ON_ERROR_STOP=1 -c "SET ROLE agentflow_migrator; DROP TABLE IF EXISTS $PROBE;" >/dev/null 2>&1

if [[ "$probe_ok" -ne 1 ]]; then
  info "bootstrap: FAILED at the behavioral verification phase"
  exit 1
fi

info "behavioral verification: migrator DDL ok; app DML ok; app DDL/superuser blocked"
echo ""
echo "bootstrap: OK"
echo "  roles:    agentflow_migrator (DDL/Flyway) + agentflow_app (runtime) — distinct credentials"
echo "  database: agentflow (owner agentflow, extension vector present)"
echo "  secrets:  agentflow-migrator-credentials / agentflow-app-credentials (never in Git; source of truth = the Secret)"
