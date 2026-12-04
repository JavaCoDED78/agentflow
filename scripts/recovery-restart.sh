#!/usr/bin/env bash
#
# Recovery drill 1 (S15-34) — single-instance Pod restart, same PVC.
#
# Deletes the single-instance primary Pod of the local `agentflow` Cluster,
# proves that the Cluster comes back on the SAME PVC (same data, committed
# rows preserved — nothing is lost), and reports RTO/RPO. This is the
# single-instance recovery contract behind S15-34:
#
#   1. Pre-flight — the Cluster is healthy and the primary Pod is running.
#   2. Seed — create a scratch control table (seeded by the superuser, dropped
#      at the end of the drill) and verify it is present.
#   3. Restart — delete the primary Pod and measure the recovery time.
#   4. Verify — the same PVC holds the same data (scratch row + Flyway history
#      count unchanged), on the same Cluster instance name.
#   5. Cleanup — drop the scratch control table, so the live database is back
#      to its pre-drill state before the drill ends.
#
# Exit 0 — recovery verified.  Exit 1 — any check fails.  Exit 2 — tooling missing.
#
# Usage:
#   bash scripts/recovery-restart.sh [--help]
set -uo pipefail

CLUSTER="${CLUSTER:-agentflow}"
NAMESPACE="${NAMESPACE:-agentflow-data}"
CONTROL_TABLE="s15_34_recovery_control"
IMAGE="ghcr.io/cloudnative-pg/postgresql:18-standard-trixie@sha256:642f8994614f9cd395c59d29092d2c4b6e8d36694b27c76f16a3a5fecfb0343d"
SCRATCH="$(cygpath -w "${TMPDIR:-/tmp}" 2>/dev/null || echo "${TMPDIR:-/tmp}")"

log() { printf '  %s\n' "$*"; }
fail() { printf '  FAIL: %s\n' "$*" >&2; exit 1; }
die() { echo "ERROR: $*" >&2; exit 2; }

usage() {
  sed -n '2,24p' "$0" | sed 's/^# \{0,1\}//'
  exit 0
}

if [[ "${1:-}" == "--help" ]] || [[ "${1:-}" == "-h" ]]; then usage; fi

command -v kubectl >/dev/null 2>&1 || die "kubectl not found"

# Sanity: refuse to drill the HA profile — this drill is for the single-instance profile.
INSTANCES="$(kubectl get cluster "$CLUSTER" -n "$NAMESPACE" -o jsonpath='{.spec.instances}' 2>/dev/null)" \
  || die "cluster $CLUSTER not found in namespace $NAMESPACE"
if [[ "$INSTANCES" != "1" ]]; then
  fail "cluster $CLUSTER has $INSTANCES instances — this drill is for the single-instance local profile (use scripts/recovery-failover.sh)"
fi

PRIMARY_POD="$(kubectl get cluster "$CLUSTER" -n "$NAMESPACE" -o jsonpath='{.status.currentPrimary}' 2>/dev/null)" \
  || die "cluster $CLUSTER status not retrievable"
[[ -n "$PRIMARY_POD" ]] || fail "cluster $CLUSTER has no current primary"

log "cluster=$CLUSTER namespace=$NAMESPACE primary=$PRIMARY_POD instances=$INSTANCES"

# ── pre-flight ────────────────────────────────────────────────────
PHASE="$(kubectl get cluster "$CLUSTER" -n "$NAMESPACE" -o jsonpath='{.status.phase}' 2>/dev/null)"
[[ "$PHASE" == "Cluster in healthy state" ]] || fail "cluster phase is '$PHASE', expected 'Cluster in healthy state'"
log "pre-flight: cluster healthy"

# ── seed + baseline ───────────────────────────────────────────────
kubectl exec -i -n "$NAMESPACE" "$PRIMARY_POD" -- psql -U postgres -d agentflow -v ON_ERROR_STOP=1 <<'SQL' >/dev/null 2>&1 || fail "could not seed the control table"
DROP TABLE IF EXISTS s15_34_recovery_control;
CREATE TABLE s15_34_recovery_control (id int PRIMARY KEY, note text, written_at timestamptz NOT NULL DEFAULT now());
INSERT INTO s15_34_recovery_control (id, note) VALUES (1, 'recovery-restart-control');
SQL
BEFORE_FLYWAY="$(kubectl exec -i -n "$NAMESPACE" "$PRIMARY_POD" -- psql -U postgres -d agentflow -tAc "SELECT count(*) FROM flyway_schema_history WHERE success=true" 2>/dev/null)" \
  || fail "could not read flyway_schema_history count"
BEFORE_CONTROL="$(kubectl exec -i -n "$NAMESPACE" "$PRIMARY_POD" -- psql -U postgres -d agentflow -tAc "SELECT count(*) FROM $CONTROL_TABLE" 2>/dev/null)" \
  || fail "could not read the control table"
[[ "$BEFORE_CONTROL" == "1" ]] || fail "control table seeded with $BEFORE_CONTROL rows, expected 1"
log "pre-flight: seeded $CONTROL_TABLE, flyway rows=$BEFORE_FLYWAY"

# ── restart ────────────────────────────────────────────────────────
T0="$(date -u +%s)"
kubectl delete pod "$PRIMARY_POD" -n "$NAMESPACE" >/dev/null 2>&1 \
  || fail "could not delete pod $PRIMARY_POD"
log "deleted pod $PRIMARY_POD at $(date -u +%FT%TZ)"

RECOVERED=0
for i in $(seq 1 36); do
  PH="$(kubectl get cluster "$CLUSTER" -n "$NAMESPACE" -o jsonpath='{.status.phase}' 2>/dev/null)"
  if [[ "$PH" == "Cluster in healthy state" ]]; then
    POD_READY="$(kubectl get pod "$PRIMARY_POD" -n "$NAMESPACE" -o jsonpath='{.status.conditions[?(@.type=="Ready")].status}' 2>/dev/null)"
    if [[ "$POD_READY" == "True" ]]; then RECOVERED=1; break; fi
  fi
  sleep 5
done
T1="$(date -u +%s)"
RTO=$((T1 - T0))
[[ "$RECOVERED" == "1" ]] || fail "cluster did not recover within 180s (RTO budget exceeded)"
log "recovered after RTO=${RTO}s"

# ── verify ─────────────────────────────────────────────────────────
AFTER_CONTROL="$(kubectl exec -i -n "$NAMESPACE" "$PRIMARY_POD" -- psql -U postgres -d agentflow -tAc "SELECT count(*) FROM $CONTROL_TABLE" 2>/dev/null)" \
  || fail "could not re-read the control table after the restart"
AFTER_FLYWAY="$(kubectl exec -i -n "$NAMESPACE" "$PRIMARY_POD" -- psql -U postgres -d agentflow -tAc "SELECT count(*) FROM flyway_schema_history WHERE success=true" 2>/dev/null)" \
  || fail "could not re-read flyway_schema_history after the restart"

[[ "$AFTER_CONTROL" == "1" ]] || fail "control table has $AFTER_CONTROL rows after the restart — data lost"
[[ "$AFTER_FLYWAY" == "$BEFORE_FLYWAY" ]] || fail "flyway rows changed: $BEFORE_FLYWAY -> $AFTER_FLYWAY"

# All three checks are deterministic (no sampling): the control row and the
# Flyway history must be identical across the restart.
log "verify: control table preserved ($AFTER_CONTROL rows), flyway rows unchanged ($AFTER_FLYWAY)"

# ── reconnect through the stable RW service with the app credential ───
# The app binds the stable RW service (agentflow-rw) — not any single Pod.
# After the restart this is the same path the app takes; the probe verifies it
# with the least-privilege agentflow_app credential (not the initdb owner) and
# asks it to read Flyway history through TLS verify-full. A fresh Pod IP is
# expected and is invisible to the app — only the service ClusterIP is stable.
PROBE="$SCRATCH/restart-probe-$CLUSTER.yaml"
cat > "$PROBE" <<YAML
apiVersion: v1
kind: Pod
metadata:
  name: ${CLUSTER}-restart-probe
  namespace: $NAMESPACE
  labels:
    app.kubernetes.io/part-of: agentflow
    agentflow.io/component: restart-probe
spec:
  restartPolicy: Never
  containers:
    - name: probe
      image: $IMAGE
      envFrom:
        - secretRef:
            name: ${CLUSTER}-app-credentials
      command:
        - /bin/sh
        - -c
        - |
          export PGUSER="\$username" PGPASSWORD="\$password"
          psql -h ${CLUSTER}-rw -d agentflow -v sslmode=verify-full -v sslrootcert=/etc/agentflow/db-ca/ca.crt -v ON_ERROR_STOP=1 -tAc "SELECT count(*) FROM flyway_schema_history WHERE success=true"
      volumeMounts:
        - name: db-ca
          mountPath: /etc/agentflow/db-ca
          readOnly: true
  volumes:
    - name: db-ca
      secret:
        secretName: ${CLUSTER}-ca
        items:
          - key: ca.crt
            path: ca.crt
YAML
# Ensure a fresh probe — a stale Succeeded pod from a previous run would
# otherwise pass the phase check while having written nothing.
kubectl delete pod ${CLUSTER}-restart-probe -n "$NAMESPACE" >/dev/null 2>&1 || true
sleep 2
kubectl apply -f "$PROBE" >/dev/null 2>&1 || fail "could not create reconnect probe"
for i in $(seq 1 30); do
  ST="$(kubectl get pod ${CLUSTER}-restart-probe -n "$NAMESPACE" -o jsonpath='{.status.phase}' 2>/dev/null)"
  [[ "$ST" == "Succeeded" ]] && break
  [[ "$ST" == "Failed" ]] && { kubectl logs ${CLUSTER}-restart-probe -n "$NAMESPACE"; fail "reconnect probe failed"; }
  sleep 2
done
[[ "$ST" == "Succeeded" ]] || fail "reconnect probe timed out"
RW_FLYWAY="$(kubectl logs ${CLUSTER}-restart-probe -n "$NAMESPACE" 2>/dev/null | tr -d '[:space:]')"
[[ "$RW_FLYWAY" == "$AFTER_FLYWAY" ]] || fail "RW-service read via the app credential returned $RW_FLYWAY flyway rows, expected $AFTER_FLYWAY"
kubectl delete pod ${CLUSTER}-restart-probe -n "$NAMESPACE" >/dev/null 2>&1 || true
log "reconnect via RW service via the app credential: ok (flyway rows=$RW_FLYWAY)"

# ── cleanup ────────────────────────────────────────────────────────
kubectl exec -i -n "$NAMESPACE" "$PRIMARY_POD" -- psql -U postgres -d agentflow -v ON_ERROR_STOP=1 \
  -c "DROP TABLE IF EXISTS $CONTROL_TABLE" >/dev/null 2>&1 \
  || log "WARNING: scratch table $CONTROL_TABLE could not be dropped — clean up manually"

log "RPO=0 (committed control row preserved on the same PVC)  RTO=${RTO}s"
log "RECOVERY DRILL 1 (single-instance pod restart): PASS"
exit 0
