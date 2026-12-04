# PostgreSQL upgrades — operator, minor image, major version (S15-35)

> **Status:** Accepted
> **Owner:** engineering
> **Task:** `S15-35` (P1)
> **Upstream reference:** `AGENTFLOW_ARCHITECTURE_AND_PLAN.md` (Sprint 15, `S15-35`) ·
> `infra/postgresql/operator/README.md` (S15-26) · `infra/postgresql/cluster/README.md` (S15-27/S15-28) ·
> [`docs/architecture/postgresql-kubernetes.md`](../architecture/postgresql-kubernetes.md) ·
> `docs/runbooks/postgresql-backup-restore.md` (S15-32) ·
> `docs/testing/postgresql-kubernetes-recovery.md` (S15-34) ·
> [CNPG PostgreSQL upgrades](https://github.com/cloudnative-pg/cloudnative-pg/blob/main/docs/src/postgres_upgrades.md) (official)
> **Purpose:** the operator procedure for changing the PostgreSQL stack — the operator chart,
> the minor operand image, and the major version — each with its own shape, its own
> pre-flight, its own verification, and its honest rollback limitations. This is the
> "change it" surface; the "operate it" surface is
> [`docs/runbooks/postgresql-operations.md`](postgresql-operations.md).

---

## Scope — three layers, three procedures

| Layer | What it changes | Tool | Verified shape |
|---|---|---|---|
| **Operator** (`cnpg/cloudnative-pg` chart) | the operator binary, the CRDs, the webhook config | `helm upgrade --install ... --version <NEW>` | re-verified live at S15-28 (0 restarts) |
| **Minor image** (`imageName` tag, same major) | PostgreSQL `18.x → 18.y` — bug/security fixes, same major, **no storage-format change** | re-apply the Cluster manifest with the new pin | rolling restart (the operator replaces instances one by one, replicas first) |
| **Major image** (`imageName` tag, new major) | PostgreSQL `18 → 19` (or any major jump) — **storage-format change** | re-apply the Cluster manifest (offline in-place pg_upgrade) | documented from the official CNPG procedure — **not re-verified live in this session** |

Explicitly **not** this runbook:

- **The application image** — the Helm release upgrade path, migration ordering, rollback
  limits and forward fixes live in [`docs/runbooks/deployment.md`](deployment.md).
- **The Flyway schema** — forward-only migrations after a successful upgrade, not part of
  the stack change; the app restarts against the new schema like any release.
- **The PVC** — a database cannot be upgraded by deleting or recreating the PVC; the PVC is
  not a backup (the S15-32 backup is the only recovery path) and the `Delete` reclaim policy
  exists for local-path bookkeeping, not for operations.

## 1. Operator upgrade (the chart)

The operator is installed from the pinned official chart in `infra/postgresql/operator/`
(`cnpg/cloudnative-pg` **0.29.2**, appVersion `1.30.2`, verified against official releases
2026-12-03 — see the operator README). The chart supports only the latest minor/patch
release of the operator — every upgrade re-checks the pin and the compatibility matrix,
never a blind `--version` bump.

```bash
# 1. Verify the new release exists and read the release notes
helm search repo cnpg/cloudnative-pg --versions
# (the official release notes page — compatibility points, breaking changes)

# 2. Check compatibility (recorded facts for this pin):
#    - the chart supports Kubernetes >= 1.29  (kind v1.37.0 / k3d 1.29+ — in scope)
#    - PostgreSQL 14 is EOL (community 2026-11-12) — stay on the PostgreSQL 18 'standard' image
#    - the pinned chart already covers the `delete` permission on `leases`
#    - the `standard` image is the ADR-028 default (pgvector baked in) — do not
#      substitute the `minimal` image without re-verifying the extension path

# 3. Re-apply with the new pin — same command, new --version:
helm upgrade --install cnpg \
  --version <NEW_VERSION> \
  --namespace cnpg-system \
  --create-namespace \
  -f infra/postgresql/operator/values.yaml \
  cnpg/cloudnative-pg

# 4. Verify — Deployment Ready, CRDs intact (helm.sh/resource-policy: keep means the
#    CRDs survive), webhooks Ready, no duplicate resources:
kubectl -n cnpg-system get deployment cnpg-cloudnative-pg
kubectl -n cnpg-system wait --for=condition=Available --timeout=120s deployment/cnpg-cloudnative-pg
kubectl get crd clusters.postgresql.cnpg.io
kubectl get mutatingwebhookconfigurations cnpg-mutating-webhook-configuration
kubectl get validatingwebhookconfigurations cnpg-validating-webhook-configuration
```

**The app and the database are untouched by an operator upgrade** — the Cluster, its PVCs and
the running instances are not deleted, recreated or migrated. Verified live at S15-28: the
pinned re-apply reported `upgraded` with the same PV, 0 restarts, Cluster healthy.

**Downgrade** — `helm upgrade --install --version <OLD_VERSION>` is a valid rollback of the
render only. Never uninstall the chart to roll back: the operator cannot be removed while a
live Cluster exists, and uninstall would leave the CRDs and the running state in a half-reconciled
shape. If the render is wrong, re-apply the old pin — the database objects are never the
target of a downgrade.

## 2. Minor PostgreSQL image update (18.x → 18.y)

Minor releases are storage-format-compatible and are the routine maintenance path: a tag
bump, a rolling restart, a re-check of the baked extension.

Pre-flight:

1. **Resolve the new tag + digest** — `docker buildx imagetools inspect
   ghcr.io/cloudnative-pg/postgresql:<new-tag>` — record the **index digest** (the
   manifest-list digest, never a single-child-manifest digest).
2. **Verify the baked extension** — the new image must still bake **pgvector** (and the same
   PGAudit/pg_failover_slots contract). The verification gate is the S15-27 check: the
   image's `/share/extension/vector.control` present + `CREATE EXTENSION vector` on the new
   cluster/instance + `SELECT extname, extversion FROM pg_extension WHERE extname='vector'`.
   The pinned profile bakes **0.8.7** (one-patch drift from the compose/test pin 0.8.6 —
   recorded in the cluster README, never silently absorbed) — the new image must not regress
   or silently change that.
3. **Record the new pin** in `infra/postgresql/cluster/cluster-local.yaml` (and
   `cluster-ha-test.yaml` — never mixed): the tag **and** the index digest.

Apply and verify:

```bash
kubectl apply -f infra/postgresql/cluster/cluster-local.yaml
# the operator performs a rolling update — replicas first, then either a switchover
# or a restart of the primary (CNPG's documented behavior for a minor image change)

kubectl get cluster agentflow -n agentflow-data -o jsonpath='{.status.phase}'
kubectl cnpg status agentflow -n agentflow-data
kubectl exec -n agentflow-data agentflow-1 -- psql -U postgres -d agentflow -tAc 'SELECT version()'
kubectl exec -n agentflow-data agentflow-1 -- psql -U postgres -d agentflow -tAc \
  "SELECT extname, extversion FROM pg_extension WHERE extname='vector'"
```

Then the app path: re-check the readiness gate and the smoke query (the ops runbook's §3).
The rolling restart is **planned downtime of individual instances** — in the single-instance
profile there is no standby, so a pod restart is a database outage (fail-closed); schedule
it as a maintenance window.

**Rollback** — re-apply the previous pin (the previous tag + digest, both) and wait for the
rolling restart back to the old image. There is no storage-format change to undo; the PVC is
untouched. The previous pin must itself pass the extension gate (§Pre-flight).

## 3. Major PostgreSQL image update (18 → 19, or any major jump)

Major releases change the internal storage format — the in-place path is the operator's
declarative **offline `pg_upgrade`** (CNPG ≥ 1.26; this pin is 1.30.2). The three methods
the operator documents are, in order of fit for this profile:

1. **Offline in-place pg_upgrade** (recommended here) — update `spec.imageName` to a higher
   major tag; the operator shuts down all pods, validates the upgrade conditions, and
   executes `pg_upgrade` in a job with automatic cleanup/reversion when the image is
   reverted.
2. **Logical dump/restore** (blue/green, offline) — dump into a fresh cluster; the fallback
   when the in-place path is not valid.
3. **Native logical replication** (blue/green, online) — for a production-like HA profile;
   not this demo profile.

### 3.1 Pre-upgrade

1. **Pre-upgrade backup** — an on-demand backup **and** verification (the plugin's base
   backup + WAL archive + the recovery window; see the backup runbook). The PVC is not a
   backup — the restore path below depends on the backup existing, so verify it before the
   window:

   ```bash
   kubectl cnpg backup agentflow -n agentflow-data --method plugin \
     --plugin-name barman-cloud.cloudnative-pg.io
   kubectl cnpg status agentflow -n agentflow-data
   # -> Working WAL archiving: OK ; WALs waiting: 0 ; recovery window populated ; a Backup resource completed
   ```

2. **Extension compatibility** — CNPG **never manages extensions**. Before the upgrade,
   confirm the target image bakes **pgvector** and that the extension upgrade path is
   supported (the target image's baked extension version). If the target image does not
   carry pgvector (e.g. a `minimal` variant), the in-place path is not valid — use the
   logical dump/restore path (new cluster + extension):

   - record the current `SELECT extname, extversion FROM pg_extension WHERE extname='vector'`;
   - inspect the new image for `/share/extension/vector.control`;
   - if they do not match the expected contract, do not proceed with the in-place path.

3. **Rehearsal** — never run a first-time live major upgrade. Rehearse the full sequence
   (backup → image bump → pg_upgrade job → post-upgrade validation) against a scratch
   Cluster (or the PITR-restored scratch Cluster from the backups — never the live profile)
   and record the measured downtime and the job output. The S15-34 recovery drills and the
   S15-32 PITR drill are the two scripted precedents for this shape.

4. **Maintenance window** — the in-place upgrade is **offline**: the whole cluster is down
   for the duration of the pg_upgrade job; the app fails closed. Schedule it as a window
   with the restart/failover runbook's checklist (ops runbook §6.6), and announce it.

### 3.2 The upgrade

```bash
# 1. resolve + record the new major tag + index digest (never a floating tag)
docker buildx imagetools inspect ghcr.io/cloudnative-pg/postgresql:<new-major-tag>

# 2. update spec.imageName in cluster-local.yaml (and the ha-test manifest), re-apply
kubectl apply -f infra/postgresql/cluster/cluster-local.yaml

# 3. the operator shuts down the pods, validates the upgrade conditions and runs
#    pg_upgrade in the job named <primary-pod>-major-upgrade — wait for it:
kubectl -n agentflow-data get jobs -w
kubectl -n agentflow-data logs job/<primary-pod>-major-upgrade
```

`spec.instances` is unchanged — a major upgrade is not a scale change. Expected: the
operator restarts each instance, then the pg_upgrade job runs; each instance re-enters
ClusterReady.

### 3.3 Post-upgrade validation (every item, never a subset)

```bash
kubectl cnpg status agentflow -n agentflow-data                       # healthy
kubectl exec -n agentflow-data agentflow-1 -- psql -U postgres -d agentflow -tAc 'SELECT version()'
kubectl exec -n agentflow-data agentflow-1 -- psql -U postgres -d agentflow -tAc \
  "SELECT extname, extversion FROM pg_extension WHERE extname='vector'"
kubectl exec -n agentflow-data agentflow-1 -- psql -U postgres -d agentflow -tAc \
  "SELECT count(*) FROM flyway_schema_history"
kubectl exec -n agentflow-data agentflow-1 -- psql -U postgres -d agentflow -tAc \
  "SELECT count(*) FROM <scratch-control-table>"   # or compare counts against the pre-upgrade record
# then:
kubectl exec -n agentflow-data agentflow-1 -- psql -U postgres -d agentflow -tAc "VACUUM ANALYZE"
```

- The version line is the new major.
- pgvector is present at the expected version.
- `flyway_schema_history` matches the pre-upgrade row count (32 rows on the pinned profile —
  record the exact number before the window).
- A control record / the app's smoke query (ops runbook §3) passes.
- `VACUUM ANALYZE` rebuilds the planner statistics the physical upgrade resets — do not
  skip it.

### 3.4 Rollback — honest limits

- **There is no Flyway undo** — schema is forward-only. If the app breaks on the new
  schema, the answer is a forward fix (fix the cause, retag, upgrade — the deployment
  runbook), never a rollback that "restores" flyway to an old state.
- **The PVC is not a rollback mechanism** — never delete/recreate it. The PVC is `Delete`-
  reclaimed and the database is destroyed; the honest rollback is the operator's documented
  path.
- **The documented reversion path** — if the pg_upgrade job fails or the upgrade is wrong,
  re-apply the **previous imageName pin** and let the operator revert/clean up (the job
  carries the automatic cleanup when the image is reverted). Verify the old image is back
  and the data is intact (Flyway history, control records, the app smoke query). A
  half-broken in-place state is an incident — do not attempt manual repair; escalate to
  the recovery path (restore from the verified pre-upgrade backup into a scratch Cluster).
- **The app is not part of the rollback** — the app restart follows the deployment
  runbook's forward-fix path.

## 4. What is never the upgrade path

- **The PVC** — a database is never upgraded, fixed or "rolled back" by deleting/recreating
  the PVC or the namespace. The volume is destroyed by `Delete` reclaim; the recovery path
  is the backup (the S15-32 path), not the PVC.
- **`spec.storage.size`** — the StorageClass rejects in-place expansion (`allowVolumeExpansion:
  false`). Growth is a consciously larger envelope at creation or a restore into a new
  larger Cluster — never an in-place resize. The migration-to-new-envelope shape:
  restore into a new Cluster with the larger size, verify, point the app at it (ops runbook
  §6.3), delete the old Cluster after verification.
- **The app chart / operator** — the app release (`infra/helm/agentflow`) is a separate
  release with its own upgrade path (deployment runbook); the operator upgrade above never
  touches the app, and the app upgrade never touches the database.

## 5. Maintenance window checklist

For any upgrade window (minor or major) — record each step's real outcome in the devlog:

```text
[ ] pre-window: the pre-upgrade backup completed + verified (§3.1)
[ ] pre-window: the extension gate verified (§3.1)
[ ] pre-window: rehearsal recorded (§3.1)
[ ] pre-window: the maintenance window announced (the app fails closed for major;
     the app degrades for minor)
[ ] in-window:  the operator re-apply (§1), the re-apply of the Cluster manifest (§2/§3.2)
[ ] in-window:  the job/rolling update completes (pg_upgrade job success / instances Ready)
[ ] post-window: version, extension, Flyway history, control records, app smoke (§3.3)
[ ] post-window: VACUUM ANALYZE (major only)
[ ] post-window: the devlog entry — the pinned values, the measured downtime, the validation outcome
```

## 6. Honest limits (not done, deliberately)

- **The major-version procedure is documented from the official CNPG guide — it is NOT
  re-verified live in this session.** The live major upgrade was never exercised on this
  demo profile (no major jump has happened against it). The minor path (tag bump + rolling
  restart) is the routine, verifiable one; the major path is the verified-shape-but-unverified-
  live procedure the plan requires be documented. The first live major upgrade is the real
  gate for it — rehearse on a scratch Cluster first (§3.1).
- **The operator upgrade procedure is re-verified at S15-28 (0 restarts)** — the pin bump
  itself was not re-run live in this session.
- **No second-developer checklist** — the plan's "runbook verified by another developer"
  check is not claimed here; the fresh verification pass is recorded in the ops runbook
  §9 (S15-35, 2026-12-04) — a second developer walk-through remains the open item.
- **No multi-zone / HA upgrade drill** — the in-place upgrade on the `ha-test` overlay is
  not rehearsed (the failover drill is the S15-34 precedent).

## 7. Never do

- **Never delete the PVC, the namespace or the Cluster** to upgrade, fix or "roll back".
- **Never hand-edit `spec.imageName` via `kubectl edit`** — the manifests in
  `infra/postgresql/cluster/` are the single source of truth; change the pin in Git, then
  `kubectl apply -f`.
- **Never bump the pin without the digest re-check** — a tag can move; the pin is tag AND
  index digest.
- **Never skip the backup/rehearsal** for a major upgrade, and never skip the extension
  gate for any image change.
- **Never skip the post-upgrade validation or the VACUUM ANALYZE** (major).
- **Never present an operator upgrade as a database upgrade** — they are separate layers
  with separate procedures.
- **Never bypass the migration Job / readiness gate** to "speed up" a release — the release
  contract is owned by the deployment runbook.

## References

- `infra/postgresql/operator/README.md` — the operator contract (install, upgrade path, compatibility).
- `infra/postgresql/cluster/README.md` — the Cluster contract (topology, versions, apply order).
- `docs/deployment/configuration.md` — the configuration reference (PostgreSQL parameters).
- `docs/runbooks/postgresql-operations.md` — the everyday operations surface.
- `docs/runbooks/postgresql-backup-restore.md` — the backup/WAL/PITR runbook and the drill evidence.
- `docs/runbooks/postgresql-security.md` — the TLS/ingress runbook (operator-managed CA).
- `docs/runbooks/deployment.md` — the app release upgrade path (image update, migration ordering, rollback, forward fix).
- `docs/testing/postgresql-kubernetes-recovery.md` — the restart/failover/restore drill evidence.
- `docs/architecture/postgresql-kubernetes.md` — the CNPG architecture view (versions, storage §9).
