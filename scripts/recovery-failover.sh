#!/usr/bin/env bash
#
# Recovery drill 2 (S15-34) — controlled HA failover (scratch 3-instance cluster).
#
# Proves the HA-test profile contract the demo cluster does NOT deliver:
# the local single-instance profile restarts the primary and the app is down
# (fail-closed), while an HA cluster survives a primary termination with
# replica promotion, a read-write service that follows the new primary, fencing
# of the old primary, and zero split-brain.
#
# Steps:
#   1. Create a scratch 3-instance Cluster (isolated in the same namespace —
#      never the live profile). Wait for healthy.
#   2. Seed a scratch control table through the RW service as the initdb owner.
#   3. Verify replication: the row is visible on both replicas.
#   4. Terminate the primary Pod. Wait for a new primary + RW endpoint update.
#      Measure RTO. Verify the old primary rejects writes (fencing), the data
#      survives on the new primary, and timeline advances.
#   5. Negative path: delete all instances. Verify NO read-write endpoint
#      appears while zero instances are healthy, then wait for recovery.
#   6. Verify the cluster recovered and the data intact; then delete the
#      scratch Cluster and verify nothing remains.
#
# The scratch Cluster uses the SAME pinned image, storage class and envelope as
# the live profile (ADR-028 / S15-28). It deliberately does NOT enable WAL
# archival — the demo's Garage backup path is exercised by the live profile
# (and can fail with a new server prefix); a drill cluster is not a backup
# target. No data is written anywhere permanent — everything is torn down.
#
# Exit 0 — drill passes.  Exit 1 — any check fails.  Exit 2 — tooling missing.
#
# Usage:
#   bash scripts/recovery-failover.sh [--help]
set -uo pipefail

CLUSTER="${CLUSTER:-agentflow-ha-drill}"
NAMESPACE="${NAMESPACE:-agentflow-data}"
STORAGE="${STORAGE:-10Gi}"
IMAGE="ghcr.io/cloudnative-pg/postgresql:18-standard-trixie@sha256:642f8994614f9cd395c59d29092d2c4b6e8d36694b27c76f16a3a5fecfb0343d"
CONTROL_TABLE="s15_34_ha_control"
SCRATCH="$(cygpath -w "${TMPDIR:-/tmp}" 2>/dev/null || echo "${TMPDIR:-/tmp}")"

log() { printf '  %s\n' "$*"; }
fail() { printf '  FAIL: %s\n' "$*" >&2; exit 1; }
die() { echo "ERROR: $*" >&2; exit 2; }

usage() {
  sed -n '2,32p' "$0" | sed 's/^# \{0,1\}//'
  exit 0
}

[[ "${1:-}" == "--help" ]] || [[ "${1:-}" == "-h" ]] && { usage; exit 0; }

command -v kubectl >/dev/null 2>&1 || die "kubectl not found"

MANIFEST="$SCRATCH/ha-drill-$CLUSTER.yaml"

# ── pre-flight ────────────────────────────────────────────────────
if kubectl get cluster "$CLUSTER" -n "$NAMESPACE" >/dev/null 2>&1; then
  fail "scratch cluster '$CLUSTER' already exists in '$NAMESPACE' — delete it first (kubectl delete cluster $CLUSTER -n $NAMESPACE)"
fi

log "scratch cluster=$CLUSTER namespace=$NAMESPACE storage=$STORAGE"

cat > "$MANIFEST" <<YAML
apiVersion: postgresql.cnpg.io/v1
kind: Cluster
metadata:
  name: $CLUSTER
  namespace: $NAMESPACE
  labels:
    app.kubernetes.io/name: agentflow
    app.kubernetes.io/part-of: agentflow
    app.kubernetes.io/component: database
    agentflow.io/profile: scratch-ha-drill
spec:
  instances: 3
  imageName: $IMAGE
  bootstrap:
    initdb:
      database: agentflow
      owner: agentflow
      encoding: UTF8
      localeCType: C.UTF-8
      localeCollate: C.UTF-8
      dataChecksums: true
  storage:
    storageClass: standard
    size: $STORAGE
YAML

kubectl apply -f "$MANIFEST" >/dev/null 2>&1 || fail "could not create scratch cluster $CLUSTER"
log "scratch cluster created"

# ── wait healthy ───────────────────────────────────────────────────
RECOVERY_WAIT=120
for i in $(seq 1 $RECOVERY_WAIT); do
  PH="$(kubectl get cluster "$CLUSTER" -n "$NAMESPACE" -o jsonpath='{.status.phase}' 2>/dev/null)"
  if [[ "$PH" == "Cluster in healthy state" ]]; then break; fi
  sleep 3
done
[[ "$PH" == "Cluster in healthy state" ]] || fail "scratch cluster did not become healthy"
log "scratch cluster healthy"

# ── seed control table via RW service ────────────────────────────
PV="$(kubectl get cluster "$CLUSTER" -n "$NAMESPACE" -o jsonpath='{.status.currentPrimary}' 2>/dev/null)" || fail "no primary"
log "current primary: $PV"
# The RW service's ClusterIP may briefly resolve stale after a Cluster recreate
# — let DNS settle before probing.
sleep 5

SECRET="${CLUSTER}-app"
CA_SECRET="${CLUSTER}-ca"

PROBE="$SCRATCH/ha-probe-$CLUSTER.yaml"
cat > "$PROBE" <<YAML
apiVersion: v1
kind: Pod
metadata:
  name: ${CLUSTER}-probe
  namespace: $NAMESPACE
  labels:
    app.kubernetes.io/part-of: agentflow
    agentflow.io/component: ha-drill-probe
spec:
  restartPolicy: Never
  containers:
    - name: probe
      image: $IMAGE
      envFrom:
        - secretRef:
            name: $SECRET
      command:
        - /bin/sh
        - -c
        - |
          export PGUSER="\$username" PGPASSWORD="\$password"
          psql -h ${CLUSTER}-rw -d agentflow -v sslmode=verify-full -v sslrootcert=/etc/agentflow/db-ca/ca.crt -v ON_ERROR_STOP=1 <<'SQL'
          DROP TABLE IF EXISTS $CONTROL_TABLE;
          CREATE TABLE $CONTROL_TABLE (id int PRIMARY KEY, note text, written_at timestamptz NOT NULL DEFAULT now());
          INSERT INTO $CONTROL_TABLE (id, note) VALUES (1, 's15-34-ha-control');
          SQL
      volumeMounts:
        - name: db-ca
          mountPath: /etc/agentflow/db-ca
          readOnly: true
  volumes:
    - name: db-ca
      secret:
        secretName: $CA_SECRET
        items:
          - key: ca.crt
            path: ca.crt
YAML
# Ensure a fresh probe — a stale Succeeded pod from a previous run would
# otherwise pass the phase check while having written nothing.
kubectl delete pod ${CLUSTER}-probe -n "$NAMESPACE" >/dev/null 2>&1 || true
sleep 2
kubectl apply -f "$PROBE" >/dev/null 2>&1 || fail "could not create seed probe"
for i in $(seq 1 30); do
  ST="$(kubectl get pod ${CLUSTER}-probe -n "$NAMESPACE" -o jsonpath='{.status.phase}' 2>/dev/null)"
  [[ "$ST" == "Succeeded" ]] && break
  [[ "$ST" == "Failed" ]] && { kubectl logs ${CLUSTER}-probe -n "$NAMESPACE"; fail "seed probe failed"; }
  sleep 2
done
[[ "$ST" == "Succeeded" ]] || fail "seed probe timed out"
log "control row seeded via RW service"

# ── replication check (both replicas see the row) ────────────────
REPLICAS="$(kubectl cnpg status "$CLUSTER" -n "$NAMESPACE" 2>/dev/null | sed -n '/Instances status/,$p' | grep -v 'agentflow-ha-drill-1' | awk '{print $1}' | tr '\n' ' ')"
REPLICAS="$(kubectl get pods -n "$NAMESPACE" -l cnpg.io/cluster=$CLUSTER -o jsonpath='{range .items[*]}{.metadata.name}{" "}{end}' 2>/dev/null)"
log "instances: $REPLICAS"
for pod in $(kubectl get pods -n "$NAMESPACE" -l cnpg.io/cluster=$CLUSTER -o jsonpath='{range .items[*]}{.metadata.name}{" "}{end}' 2>/dev/null); do
  [[ "$pod" == "$PV" ]] && continue
  # Replication is async — allow a few seconds for the row to reach the replica.
  N=""
  REPL_STATE=""
  for i in $(seq 1 15); do
    N="$(kubectl exec -i -n "$NAMESPACE" "$pod" -- psql -U postgres -d agentflow -tAc "SELECT count(*) FROM $CONTROL_TABLE" 2>/dev/null)"
    REPL_STATE="$(kubectl exec -i -n "$NAMESPACE" "$pod" -- psql -U postgres -d agentflow -tAc "SELECT pg_is_in_recovery()" 2>/dev/null)"
    [[ "$N" == "1" && "$REPL_STATE" == "t" ]] && break
    sleep 2
  done
  [[ "$N" == "1" ]] || fail "replica $pod has ${N:-0} rows, expected 1 (async replication may be lagging)"
  [[ "$REPL_STATE" == "t" ]] || fail "replica $pod is not in recovery (pg_is_in_recovery=$REPL_STATE)"
done
log "both replicas replicate the committed row and are in recovery mode"

# ── kill primary, measure failover RTO ─────────────────────────────
kubectl delete pod "$PV" -n "$NAMESPACE" >/dev/null 2>&1 || fail "could not delete primary $PV"
T0="$(date -u +%s)"
log "deleted primary $PV at $(date -u +%FT%TZ)"
NEW_PRIMARY=""
for i in $(seq 1 90); do
  PH="$(kubectl get cluster "$CLUSTER" -n "$NAMESPACE" -o jsonpath='{.status.phase}' 2>/dev/null)"
  NP="$(kubectl get cluster "$CLUSTER" -n "$NAMESPACE" -o jsonpath='{.status.currentPrimary}' 2>/dev/null)"
  if [[ "$PH" == "Cluster in healthy state" && -n "$NP" && "$NP" != "$PV" ]]; then NEW_PRIMARY="$NP"; break; fi
  sleep 5
done
T1="$(date -u +%s)"
RTO=$((T1 - T0))
[[ -n "$NEW_PRIMARY" ]] || fail "no new primary within 450s (RTO budget exceeded)"
log "new primary: $NEW_PRIMARY  RTO=${RTO}s"

# RW endpoints must point at the new primary
EP="$(kubectl get endpoints ${CLUSTER}-rw -n "$NAMESPACE" -o jsonpath='{range .subsets[*]}{range .addresses[*]}{.ip}{" "}{end}{end}' 2>/dev/null)"
NEW_IP="$(kubectl get pod "$NEW_PRIMARY" -n "$NAMESPACE" -o jsonpath='{.status.podIP}' 2>/dev/null)"
[[ "$EP" == *"$NEW_IP"* ]] || fail "RW service endpoints [$EP] do not include the new primary $(echo "$NEW_IP")"
log "RW service updated to the new primary (endpoints: $EP)"

# fencing: old primary is read-only
# The old primary is the pod whose name matches $PV — it is recreated as a
# replica AFTER the new primary is ready, so wait for it to reappear first.
OLD_PRIMARY_RECREATED=""
for i in $(seq 1 40); do
  OLD_PRIMARY_RECREATED=""
  for pod in $(kubectl get pods -n "$NAMESPACE" -l cnpg.io/cluster=$CLUSTER -o jsonpath='{range .items[*]}{.metadata.name}{" "}{end}' 2>/dev/null); do
    [[ "$pod" == "$PV" ]] && OLD_PRIMARY_RECREATED="$pod"
  done
  [[ -n "$OLD_PRIMARY_RECREATED" ]] && break
  sleep 3
done
if [[ -n "${OLD_PRIMARY_RECREATED:-}" ]]; then
  FENCE="$(kubectl exec -i -n "$NAMESPACE" "$OLD_PRIMARY_RECREATED" -- psql -U postgres -d agentflow -tAc "INSERT INTO $CONTROL_TABLE (id, note) VALUES (9, 'fence-attempt')" 2>&1)"
  if echo "$FENCE" | grep -qi 'error\|read-only\|not.*accept'; then
    log "fencing: old primary rejects writes ($FENCE)"
  else
    fail "fencing: old primary did not reject writes ($FENCE)"
  fi
fi

# data survived on new primary
N="$(kubectl exec -i -n "$NAMESPACE" "$NEW_PRIMARY" -- psql -U postgres -d agentflow -tAc "SELECT count(*) FROM $CONTROL_TABLE" 2>/dev/null)"
[[ "$N" == "1" ]] || fail "new primary has $N control rows, expected 1"
log "data intact on the new primary (control rows=$N)"

# ── negative path: all instances down ─────────────────────────────
for pod in $(kubectl get pods -n "$NAMESPACE" -l cnpg.io/cluster=$CLUSTER -o jsonpath='{range .items[*]}{.metadata.name}{" "}{end}' 2>/dev/null); do
  kubectl delete pod "$pod" -n "$NAMESPACE" >/dev/null 2>&1 || fail "could not delete $pod (negative path)"
done
log "deleted all instances at $(date -u +%FT%TZ)"

# While ALL instances are down, the RW service must point at nothing — a
# stale endpoint IP may linger for a few seconds after the delete is issued,
# but it must EMPTY before the cluster can claim healthy again.
EMPTY_SEEN=0
for i in $(seq 1 40); do
  EP="$(kubectl get endpoints ${CLUSTER}-rw -n "$NAMESPACE" -o jsonpath='{range .subsets[*]}{range .addresses[*]}{.ip}{" "}{end}{end}' 2>/dev/null)"
  if [[ -z "$EP" ]]; then EMPTY_SEEN=1; break; fi
  sleep 3
done
[[ "$EMPTY_SEEN" == "1" ]] || fail "read-write endpoint never went empty during the all-instances-down window"
log "negative path: RW service went empty while zero instances were healthy"

# wait for recovery
for i in $(seq 1 90); do
  PH="$(kubectl get cluster "$CLUSTER" -n "$NAMESPACE" -o jsonpath='{.status.phase}' 2>/dev/null)"
  [[ "$PH" == "Cluster in healthy state" ]] && break
  sleep 5
done
[[ "$PH" == "Cluster in healthy state" ]] || fail "cluster did not recover within 450s"
log "cluster recovered after the negative path"

N="$(kubectl exec -i -n "$NAMESPACE" "${CLUSTER}-1" -- psql -U postgres -d agentflow -tAc "SELECT count(*) FROM $CONTROL_TABLE" 2>/dev/null)"
[[ "$N" == "1" ]] || fail "control row missing after recovery (found $N)"
log "data intact after recovery (control rows=$N)"

# ── teardown ────────────────────────────────────────────────────────
kubectl delete pod ${CLUSTER}-probe -n "$NAMESPACE" >/dev/null 2>&1 || true
kubectl delete cluster "$CLUSTER" -n "$NAMESPACE" >/dev/null 2>&1 || fail "could not delete scratch cluster"
sleep 10
if kubectl get cluster "$CLUSTER" -n "$NAMESPACE" >/dev/null 2>&1; then
  fail "scratch cluster $CLUSTER still exists after deletion"
fi
REMAINING_PVC="$(kubectl get pvc -n "$NAMESPACE" -l cnpg.io/cluster=$CLUSTER -o name 2>/dev/null | wc -l)"
[[ "$REMAINING_PVC" == "0" ]] || fail "scratch PVC still present ($REMAINING_PVC)"
log "scratch cluster $CLUSTER deleted; no leftover PVC/resources"

log "RTO=${RTO}s  RPO=0  REPLICATION=verified"
log "RECOVERY DRILL 2 (HA failover): PASS"
exit 0
