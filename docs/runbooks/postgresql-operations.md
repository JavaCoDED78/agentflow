# PostgreSQL operations — status, primary/replica, connections, WAL, backup and events (S15-35)

> **Status:** Accepted
> **Owner:** engineering
> **Task:** `S15-35` (P1)
> **Upstream reference:** `AGENTFLOW_ARCHITECTURE_AND_PLAN.md` (Sprint 15, `S15-35`) ·
> `infra/postgresql/cluster/README.md` (S15-27/S15-28) · `infra/postgresql/operator/README.md` (S15-26) ·
> [`docs/deployment/postgresql.md`](../deployment/postgresql.md) (S15-30) ·
> [`docs/runbooks/postgresql-backup-restore.md`](postgresql-backup-restore.md) (S15-32) ·
> [`docs/runbooks/postgresql-security.md`](postgresql-security.md) (S15-33) ·
> [`docs/testing/postgresql-kubernetes-recovery.md`](../testing/postgresql-kubernetes-recovery.md) (S15-34)
> **Purpose:** the everyday operator surface for the `agentflow` CloudNativePG Cluster — what
> the status looks like, who is serving, how the app connects, where the WAL and the backup
> live, what the events mean, and the day-to-day procedures (status checks, capacity,
> reconnect, scale change, maintenance window, restore drill, troubleshooting). It is the
> companion to the [upgrade runbook](postgresql-upgrade.md) — this file is the "operate it"
> surface, that file is the "change it" surface.

---

## Scope and provenance

The local/demo profile is the environment this runbook was written against: the
single-instance `agentflow` Cluster in the `agentflow-data` namespace, the operator in
`cnpg-system`, Garage as the backup store (`agentflow-backups`) — one primary, one node,
no HA. The `ha-test` overlay (3 instances, `cluster-ha-test.yaml`) shares the same commands;
only the primary/replica section changes shape (§2).

The kind cluster was re-brought up and the verification pass (§9) was run live in the
S15-35 session (2026-12-04): `bash scripts/kind-cluster.sh up` (node Ready), operator pinned
`0.29.2` / `1.30.2` installed, cert-manager v1.21.3 (prerequisite) installed, Barman Cloud
Plugin `0.9.0` / `v0.16.0` installed, Garage deployed and the backup bucket + least-privilege
backup key provisioned, the `agentflow` Cluster healthy and serving. The commands below were
re-run live in that session and their observed output is recorded here — the §9 record. Any
command whose outcome was NOT re-run live then (e.g. the `ha-test` overlay) is marked as
drill-provenance, never as a fresh claim.

## 1. Cluster status — the daily check

The three status surfaces, in order of cost:

```bash
# Cheapest — the phase poll (expect "Cluster in healthy state"):
kubectl get cluster agentflow -n agentflow-data -o jsonpath='{.status.phase}'

# The operator's own view — primary, ready instance count, image, backup block:
kubectl cnpg status agentflow -n agentflow-data

# The Kubernetes truth — pods and services (the operator generates the Services):
kubectl get pods,svc -n agentflow-data
```

Healthy (verified 2026-12-04, S15-27/S15-28/S15-34):

```text
kubectl cnpg status agentflow -n agentflow-data
# -> Status: Cluster in healthy state; 1 ready instance; primary agentflow-1;
#    PostgreSQL Image: ghcr.io/cloudnative-pg/postgresql:18-standard-trixie@sha256:642f8994...
```

- `kubectl get cluster ... -o jsonpath='{.status.phase}'` — `Setting up primary` →
  `Waiting for the instances to become active` → `Cluster in healthy state`. A stuck phase
  is the first signal to investigate (§5).
- `kubectl cnpg status` — reads the operator's view: the primary, the ready instance
  count, the pinned image digest, and the **Continuous Backup status** block (§4).
- `kubectl get pods,svc` — the Services are `agentflow-rw` / `agentflow-r` / `agentflow-ro`
  (ClusterIP). The `-rw` Service is what the app connects to; the `-ro` Service carries **no
  endpoints** in the single-instance profile (no replicas) — that is expected, not a fault.

**The events log** — for "what happened recently":

```bash
kubectl get events -n agentflow-data --sort-by=.lastTimestamp
kubectl describe cluster agentflow -n agentflow-data   # conditions, events, reconciliation state
```

Read the events with the pods/log state, never in isolation — a `Backoff` event with a
healthy app is usually a transient; a persistent `Backoff`/`CrashLoopBackOff` is the §5
investigation path.

## 2. Primary and replicas — who is serving

The services carry the routing contract (`infra/postgresql/cluster/README.md`):

| Service | Route | When present |
|---|---|---|
| `agentflow-rw` | the primary (read-write) | always |
| `agentflow-r` | any instance (load-balanced) | always |
| `agentflow-ro` | read-only replicas | **absent in the single-instance profile** — no replicas; exists with endpoints only in `ha-test` |

The app never connects to a Pod name or IP — only to the stable `agentflow-rw` DNS
(`host: agentflow-rw`, the CNPG read-write Service; the connection contract is
[`docs/deployment/postgresql.md`](../deployment/postgresql.md) §2).

Single-instance profile — the honest shape:

- one instance, `primary agentflow-1`, no read-only off-load;
- **a pod restart loses the primary and the app is down (fail-closed, never a silent
  fallback)** — the profile is deliberately non-HA;
- the verified answer to data loss is the S15-32 backup path + the S15-34 drills, never a
  replica failover.

`ha-test` profile (opt-in, `cluster-ha-test.yaml` — 3 instances):

```bash
kubectl cnpg status agentflow -n agentflow-data   # primary + both replicas in recovery mode
# in-pod, peer auth (the operator's superuser context) — the primary pod, per cnpg status:
kubectl exec -n agentflow-data <primary-pod> -- psql -U postgres -d agentflow -tAc "SELECT pg_is_in_recovery()"   # -> f
kubectl exec -n agentflow-data <primary-pod> -- psql -U postgres -d agentflow -tAc "SELECT state FROM pg_stat_replication"   # both replicas stream
# a replica carries: SELECT pg_is_in_recovery()   # -> t
```

A replica that is neither in recovery mode nor replicating (`state` empty /
`pg_is_in_recovery() = t` on an instance expected to be a primary) is the failover/recovery
investigation path — see the recovery drills in
[`docs/testing/postgresql-kubernetes-recovery.md`](../testing/postgresql-kubernetes-recovery.md).

## 3. Connections and the pool

### How the app connects

Per the S15-30 contract: the chart renders the non-secret wiring (`AGENTFLOW_DB_HOST=agentflow-rw`,
`AGENTFLOW_DB_PORT=5432`, `AGENTFLOW_DB_NAME=agentflow`, `AGENTFLOW_DB_USERNAME=agentflow_app`,
`AGENTFLOW_DB_TLS_ENABLED=true`, `AGENTFLOW_DB_CA_CERT_PATH=/etc/agentflow/db-ca/ca.crt`);
the password arrives via the per-role `envFrom` secretRef (never in Git, ConfigMap or a
rendered manifest); the app composes the JDBC URL with `sslmode=verify-full` against the
read-only CA mount. The pool defaults (`max-size 10`, `min-idle 2`, `max-lifetime-seconds
1800`, `connection-timeout-seconds 30`, `validation-timeout-seconds 5`) are the S03-18
starting values reconciled against `max_connections: 100` and the replica count — the budget
is **~46 of 100** for the default 3-role/1-replica chart (§ Verification table in
[`docs/deployment/postgresql.md`](../deployment/postgresql.md) §4). Scaling beyond that needs
the per-role pool re-derived, never `pool.max-size` raised in isolation.

### Smoke query — the connection contract

The verified shape (peer auth, no credentials, in-pod):

```bash
kubectl exec -n agentflow-data agentflow-1 -- psql -U postgres -d agentflow -tAc 'SELECT version()'
# -> PostgreSQL 18.7 (Debian 18.7-1.pgdg13+5) ...   (S15-27, verified live 2026-12-04)
```

The app-credential path (least-privilege role, the stable RW service, verify-full TLS) is
proven by a temporary client pod —never a direct `psql` from the host:

```yaml
# temporary Pod in agentflow-data — pinned image, restartPolicy: Never, never in the repo:
#   envFrom: { secretRef: { name: agentflow-app-credentials } }   # runtime credential, never printed
#   command: ["/bin/sh", "-c", "PGPASSWORD=\"$PASSWORD\" PGUSER=\"$USER\" PGDATABASE=\"$NAME\" psql -h agentflow-rw -tAc 'SELECT version()'"]
# -> PostgreSQL 18.7 ...   (verified shape, S15-33/S15-34)
```

The scratch pod is deleted right after the check; nothing is printed from the Secret.

### Capacity — the human-checked threshold

No automatic capacity alert exists on this profile — kind local-path does not enforce the
size, so the guard is a documented human-checked threshold. (Server-side alert rules are a
separate surface — see
[`docs/runbooks/postgresql-monitoring.md`](postgresql-monitoring.md) (S13-23), which covers
the metrics/exporter side, not the CNPG capacity threshold.) The local-path volume is
accounting, never a hard quota:

| Level | Trigger | Action |
|---|---|---|
| **Warning** | data dir + WAL ≥ **8 Gi** (80% of 10 Gi) | investigate before the next write; free space; do not grow by hand (in-place expansion is not supported — see the upgrade runbook) |
| **Critical** | data dir + WAL ≥ **9 Gi** (90% of 10 Gi) | stop accepting writes to the instance; forward-fix, never PVC delete/recreate; record the event |

```bash
kubectl exec -n agentflow-data agentflow-1 -- sh -c 'du -sh /var/lib/postgresql/data'
kubectl exec -n agentflow-data agentflow-1 -- psql -U postgres -d agentflow -tAc "SELECT pg_size_pretty(pg_database_size('agentflow'))"
# -> 112M (data dir, pre-drill baseline) / ~8.1MB database (S15-28, measured live 2026-12-04)
```

## 4. WAL and backup

WAL archiving is continuous — the Barman Cloud Plugin owns the wiring (`isWALArchiver: true`
in the Cluster's `spec.plugins`, `barmanObjectName: agentflow-backups`); `wal_level` is
`logical` (the plugin's requirement, verified live 2026-12-04), not the default `replica`.
The plugin sidecar runs on the same pod — it is **not** an egress-only component.

```bash
kubectl cnpg status agentflow -n agentflow-data
# Continuous Backup status block (verified 2026-12-04, S15-32):
#   ObjectStore / Server name:      agentflow-backups/agentflow
#   First Point of Recoverability:  2026-12-04 16:53:36 +03
#   Last Successful Backup:         2026-12-04 16:57:37 +03
#   Last Failed Backup:             -
#   Working WAL archiving:          OK
#   WALs waiting to be archived:    0
#   Last Archived WAL:              00000001000000000000001E   @   2026-12-04T14:22:38Z
#   Last Failed WAL:                000000010000000000000014   @   2026-12-04T13:52:00Z  (stale display lag — not an open failure)
```

Healthy signals and what to do with each is in
[`docs/runbooks/postgresql-backup-restore.md`](postgresql-backup-restore.md) — read it when
the block shows `Working WAL archiving: Failing`, `WALs waiting to be archived: N>0`,
`No recovery window information found` or a populated `Last Failed Backup`.

**On-demand backup** (not the scheduled one):

```bash
kubectl cnpg backup agentflow -n agentflow-data --method plugin \
  --plugin-name barman-cloud.cloudnative-pg.io
```

The scheduled backup (`ScheduledBackup/agentflow-backup`, `method: plugin`, daily 04:00 UTC)
lives in `infra/postgresql/backup/scheduled-backup.yaml` — a `kubectl cnpg backup` is the
on-demand path, not the scheduled one. The daily backup, the recovery window and the PITR
drill evidence are the backup runbook's surface, not this file.

## 5. Failures and events

| Symptom | Likely cause | Recovery |
|---|---|---|
| `Cluster is not in healthy state` (phase stuck) | reconciliation failure, webhook rejection, or an instance failure | `kubectl describe cluster agentflow -n agentflow-data`; pods/logs; the operator Deployment in `cnpg-system` |
| `CrashLoopBackOff` / repeated restart of `agentflow-1` | image/probe/config failure; resource pressure | pod logs + `du -sh /var/lib/postgresql/data` (capacity); the memory budget in the cluster README |
| Readiness red / `/actuator/health/readiness` 503 with a healthy pod | the app's DB dependency is down (readiness group added at runtime by `DatabaseReadinessGroupPostProcessor`) | check the Cluster health first, then the pool path in `docs/deployment/postgresql.md` §5 — a short DB outage removes the pod from rotation without restarting it |
| App boot fails with a missing-value message (host / name / username / password) | the wiring or the secret mirror is missing | the S15-30 wiring checklist: chart ConfigMap keys, the release-namespace mirror (`agentflow-app-credentials`), the `FLYWAY_*` mirror for the Job — see the bootstrap runbook |
| `Last Archived WAL` stale / `WALs waiting` > 0 | plugin sidecar failure (endpoint, credential, auth) | sidecar log (`agentflow-1 -c plugin-barman-cloud`); the ObjectStore status; the Garage endpoint (`infra/postgresql/backup/README.md`) |
| App `psql`/`CONNECTION REFUSED` | pod not ready / service not routed | `kubectl get pods,svc -n agentflow-data`; `kubectl get endpoints agentflow-rw -n agentflow-data` (the RWService endpoints must resolve to the primary) |
| App `verify-full` TLS failure | CA mismatch (rotated CA, wrong CA mount) | the certificate contract is `docs/runbooks/postgresql-security.md` — the operator-generated CA, `verify-full` client-side; re-check the mounted CA path, never relax to `sslmode=allow` |
| `max_connections` exhaustion | scale-out beyond the budget, or a pool leak | the budget in `docs/deployment/postgresql.md` §4 — if replicas scaled past 3, re-derive the per-role pool; never raise `pool.max-size` in isolation |

## 6. Day-to-day procedures

### 6.1 Status check (weekly/before a release)

```bash
kubectl get cluster agentflow -n agentflow-data -o jsonpath='{.status.phase}'
kubectl cnpg status agentflow -n agentflow-data
kubectl get pods,svc,endpoints -n agentflow-data
```

Expected: `Cluster in healthy state`, 1 ready instance (or 3 in `ha-test`), the RW Service
resolving to the primary, the backup block healthy (`Working WAL archiving: OK`, `WALs
waiting: 0`). Anything else is a §5 investigation, not a restart.

### 6.2 Restart and reconnect

The single-instance profile restarts deliberately — it is not HA, so a restart is a
controlled outage, not a failover:

```bash
kubectl delete pod agentflow-1 -n agentflow-data      # single-instance profile
kubectl wait --for=condition=Ready pod/agentflow-1 -n agentflow-data --timeout=300s
```

Then verify: the Cluster reaches healthy state, `agentflow-rw` is re-routed, a committed
row from before the restart is still present, and the app's readiness passes (the S15-34
Drill 1 path — scratch row seeded pre-delete, reconnect through `agentflow-rw` with the
app credential, scratch table dropped afterwards). The recovery scripts that encode this
drill are `scripts/recovery-restart.sh` (and the failover/restore siblings).

### 6.3 Capacity

The human-checked threshold is in §3 — no automatic grow is possible (the PVC size is fixed
at creation; in-place expansion is not supported by the `standard` StorageClass). The
honest growth paths are: (a) the backup/restore path — restore into a new Cluster with a
larger envelope (the upgrade runbook's §4 — storage/topology changes), never hand-edit;
(b) the documented threshold action (stop accepting writes, investigate, never delete the
PVC).

### 6.4 Secret rotation (app / migrator credentials)

The rotation procedure is owned by the security runbook — do not duplicate it here:
[`docs/runbooks/postgresql-security.md`](postgresql-security.md) §Rotation, backed by the
bootstrap runbook's rotation section. The summary: Secret replacement (never re-bootstrap)
→ the operator re-applies (`PasswordSecretChange` condition) → the release-namespace
mirror's password key is replaced by hand (the bootstrap script only populates a mirror
for a Secret it created) → verify the rotated credential authenticates through
`agentflow-rw` with a temp client pod.

### 6.5 Scale change (`ha-test` ↔ local)

The profiles are never mixed — the local single-instance profile and the `ha-test` overlay
are **separate manifests** (`cluster-local.yaml` vs `cluster-ha-test.yaml`), never one file
with an instance-count flag. Changing the topology means swapping the manifest:

```bash
kubectl apply -f infra/postgresql/cluster/cluster-ha-test.yaml   # 3 instances, drills only
# the reverse:
kubectl apply -f infra/postgresql/cluster/cluster-local.yaml
```

The swap is a **deliberate, documented, maintenance-window-scheduled** operation, not a
routine step — the PVC/StorageClass/size contract is identical across both manifests
(10 Gi, `standard`, `ReadWriteOnce`). A **1→3 change creates the new instances** — the
new instances get their own PVCs. A **3→1 change deletes the extra instances** — the PVC
reclaim policy is `Delete`, so the data on a deleted instance's PVC is destroyed; verify
the target state and that the committed data is on the remaining instances before
deleting anything. In-place `spec.instances` edits through
`kubectl edit` are not the supported path and are never performed — the manifests are the
single source of truth (Git-owned apply).

### 6.6 Maintenance window

The local single-instance profile has no HA — a maintenance window is an **outage by
design**:

1. announce the window (the app goes fail-closed — no silent fallback),
2. confirm the pre-window status (§6.1),
3. perform the change (§6.4 rotation, §6.5 topology swap, the upgrade runbook's §2/§3 minor
   or major image update, or the recovery scripts),
4. verify post-window (§6.1) + the smoke query (§3),
5. record the window, the commands, and the measured outcome in the devlog.

The `ha-test` overlay is the same contract, plus a live failover path — a maintenance
window there is the primary-termination drill, never a "rolling restart" claim on the
single-instance profile.

### 6.7 Restore drill (PVC loss → backup restore)

The recovery path for a lost PVC is **the verified backup, never a volume snapshot** —
none exists in this profile. The drill is scripted and recorded in
[`docs/testing/postgresql-kubernetes-recovery.md`](../testing/postgresql-kubernetes-recovery.md)
(`scripts/recovery-restore.sh` — scratch Cluster rebuilt from the verified `agentflow-backups`
backup, System ID + schema + Flyway history compared, reconnect through the restored RW
Service with the app credential, scratch Cluster deleted afterwards). The RTO/RPO numbers
are recorded there as targets, never SLOs.

### 6.8 Upgrade (operator / minor / major)

The upgrade is a separate, verified procedure — [the upgrade runbook](postgresql-upgrade.md)
— never a routine operations step. This file owns what happens **between** releases; the
upgrade runbook owns what happens **at** releases.

## 7. Never do

- **Never delete the PVC or the namespace** to "fix" a problem — the `Delete` reclaim policy
  destroys the database (the PVC is not a backup; the S15-32 backup is the only recovery
  path). Deleting data to make something pass is never a fix.
- **Never hand-edit** `spec.instances` / `spec.storage.size` / `postgresql.parameters` via
  `kubectl edit` — the manifests are the Git-owned single source of truth; change them in
  Git. (The Cluster's `postgresql.parameters` like `max_connections` is the shared cap the
  pools reconcile against — changing it without re-deriving the pool budget is the bug.)
- **Never change the PVC size in place** — `local-path` rejects the resize and the failure is
  visible; growth is a conscious envelope at creation, or a restore into a new larger
  Cluster.
- **Never delete the `ha-test` overlay's PVC** to "restart" — same as above.
- **Never bypass the migration Job or readiness gate** — those are the release contract
  (`docs/deployment/postgresql.md` §2; the migration ordering is owned by
  [`docs/runbooks/deployment.md`](deployment.md)).
- **Never relax TLS** — `verify-full` stays; a TLS failure is a §5 investigation, never a
  widened `sslmode`.
- **Never put credentials on the command line or in a log** — the scratch-pod pattern
  (§3) is the discipline, never `psql "postgresql://user:password@…"`.
- **Never present the single-instance profile as HA** — it is fail-closed by design; a
  restart is an outage, and the recovery contract is the backup path, not a failover claim.

## 8. Honest limits (not done, deliberately)

- **Evidence provenance** — the commands below were re-run live in the S15-35 session
  (2026-12-04) against the re-created kind cluster (see §9); the §9 record carries the
  observed output. The `ha-test` overlay is **not** live-re-verified in this session.
- **The demo profile is non-HA, single-node, single-namespace** — kind is one control-plane
  node; the `ha-test` overlay is a demo of the promotion/fencing mechanics, never a
  production HA claim. No multi-zone, no real network-partition drill.
- **The `ha-test` overlay is not live-re-verified in this session** — the failover mechanics
  were proven by the S15-34 scratch-Cluster drill (`scripts/recovery-failover.sh`), not by
  an apply of `cluster-ha-test.yaml` to the demo cluster.
- **The backup path revealed one live defect during this verification** — the plugin's S3
  requests were rejected with `Bad request … unexpected scope: '20261204/us-east-1/s3/aws4_request'`
  because Garage pins `s3_region = "garage"` but the ObjectStore manifest carried no region
  and the `s3Credentials.region` reference does not propagate `AWS_DEFAULT_REGION` to the
  sidecar (upstream issue #9724). The fix is the `AWS_DEFAULT_REGION=garage` env entry in
  `instanceSidecarConfiguration` (recorded in `infra/postgresql/backup/objectstore.yaml`);
  WAL archiving went `OK` and a base backup completed afterwards (§9). The stale
  `Last Failed WAL` stamp in `cnpg status` is the pre-fix window — not an open failure.
- **No second-developer checklist** — the plan requires the runbook to be verified by
  another developer; that check is not claimed here.

## 9. Fresh verification pass — recorded outcome (2026-12-04, this session)

The plan's acceptance — a clean install with an empty cluster, the migration, the smoke
query, the backup drill — was exercised in this session by re-bringing the cluster up from
the stale state (the stale `agentflow-local` registration was deleted — zero containers,
nothing lost — and `bash scripts/kind-cluster.sh up` recreated it, node Ready):

```bash
bash scripts/kind-cluster.sh up                    # node Ready, kind v1.37.0
helm upgrade --install cnpg cnpg/cloudnative-pg --version 0.29.2 --namespace cnpg-system \
  --create-namespace -f infra/postgresql/operator/values.yaml     # operator 1/1 Running
helm upgrade --install cert-manager jetstack/cert-manager --version v1.21.3 \
  --namespace cert-manager --create-namespace --set crds.enabled=true   # TLS prerequisite
helm upgrade --install plugin-barman-cloud cnpg/plugin-barman-cloud --version 0.9.0 \
  --namespace cnpg-system                          # plugin 1/1 Running
helm upgrade --install agentflow-garage infra/helm/garage -n agentflow-local \
  --create-namespace   # Garage 1/1 Running (demo credentials file — never printed)
bash scripts/garage-provision-k8s.sh --namespace agentflow-local --bucket agentflow-backups \
  --key agentflow-backup --secret agentflow-backup-credentials --secret-namespace agentflow-data   # backup key + Secret
kubectl apply -f infra/postgresql/backup/objectstore.yaml                                              # + scheduled-backup
kubectl apply -f infra/postgresql/cluster/cluster-local.yaml       # the Cluster
```

Live checks run in this session (outcome — observed output):

| Check (§) | Result |
|---|---|
| Phase (§1) | `Cluster in healthy state` ✓ |
| `cnpg status` (§1/§4) | healthy, 1 ready instance, `Working WAL archiving: OK`, `WALs waiting to be archived: 0`, `Last Archived WAL: 000000010000000000000005 … @ 2026-12-04T20:16:59Z` ✓ |
| `get pods,svc` (§1) | `agentflow-1` 2/2 Running; `agentflow-rw/r/ro` Services present; `agentflow-ro` has **no** endpoints (expected, single-instance); `agentflow-rw`/`agentflow-r` → `10.244.0.17:5432` (the primary) ✓ |
| `get events` (§1) | recent `backup/agentflow-20261204201649` events (`Starting` → `Completed`) ✓ |
| Smoke query (§3) | `PostgreSQL 18.7 (Debian 18.7-1.pgdg13+5)` ✓ |
| Capacity (§3) | data dir `128M`, database `7910 kB` — far below the 8 Gi warning threshold ✓ |
| `agentflow-ro` endpoints (§1) | `<none>` — expected in the single-instance profile ✓ |
| Base backup on demand (§4) | `backup/agentflow-20261204201649` **completed** ✓ |
| Recovery window (§4) | populated — `First Point of Recoverability: 2026-12-04 23:16:58 +03` / `Last Successful Backup: 2026-12-04 23:16:58 +03` ✓ |
| Region fix (§8) | sidecar injects `AWS_DEFAULT_REGION=garage` after the manifest change + pod recreate; `cnpg status` WAL archiving went **OK** (was Failing) ✓ |

The honest residuals: the `ha-test` overlay is **not** re-verified live (drill provenance
only); the operator upgrade (minor/major image) is documented but not re-run; the §3 app
credentials path depends on the S15-30 wiring (not re-run live here — the app is not
deployed on this cluster); and the "another developer" check is not claimed. The
pre-existing failure mode this surfaced (the region bug) is fixed in-tree; everything else
carries its drill-time provenance.

## References

- `infra/postgresql/cluster/README.md` — the Cluster contract (topology, versions, services, capacity, reclaim/retention, apply order).
- `infra/postgresql/operator/README.md` — the operator contract (pinned chart, CRD-first, upgrade path).
- `docs/deployment/postgresql.md` — the app-side connection contract (host/TLS/pool budget/readiness/reconnect).
- `docs/deployment/configuration.md` — the configuration reference incl. the PostgreSQL parameters.
- `docs/runbooks/postgresql-upgrade.md` — the upgrade procedure (operator / minor / major).
- `docs/runbooks/postgresql-backup-restore.md` — the backup/WAL/PITR runbook + the drill evidence.
- `docs/runbooks/postgresql-security.md` — the TLS/ingress runbook + rotation procedures.
- `docs/runbooks/postgresql-bootstrap.md` — the bootstrap/rotation runbook.
- `docs/testing/postgresql-kubernetes-recovery.md` — the restart/failover/restore drill evidence and the honest limits.
- `docs/architecture/postgresql-kubernetes.md` — the CNPG architecture view (operator, versions, storage §9).
