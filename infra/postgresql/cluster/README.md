# PostgreSQL Cluster — AgentFlow local/demo profile (S15-27/S15-28)

The PostgreSQL `Cluster` resource for the local kind cluster (`agentflow-local`)
— one pinned PostgreSQL 18 instance with baked pgvector, managed by the CloudNativePG
Operator (`infra/postgresql/operator/`, S15-26) in the separate `agentflow-data`
namespace. This file is the owner-facing contract for the cluster: what it is, what it
is explicitly not, and how to apply/verify it.

**ADR-028** — PostgreSQL in Kubernetes: CloudNativePG. **Not** the app chart — the
app chart renders stateless workloads only; this namespace owns the database.

## Topology

| Profile | Manifest | Instances | Use | HA? |
|---|---|---|---|---|
| **Local/demo (DEFAULT)** | `cluster-local.yaml` | 1 | Local kind cluster, demo, dev | **NO — explicitly not HA** |
| `ha-test` (opt-in) | `cluster-ha-test.yaml` | 3 | Replication/failover drills only | Demo failover, not production HA |

The two profiles share the same operator, chart, image, bootstrap and secrets
discipline; they differ only in the instance count. Never apply both manifests —
the `ha-test` manifest is a **replacement** for the local profile, never a second
Cluster alongside it.

**The single-instance profile is not HA.** A pod restart loses the primary and the
app is down (fail-closed, never a silent fallback). It is **backed up** — WAL archiving
and the base-backup plugin landed with S15-32 (2026-12-04: WAL archiving + nightly base
backup + 30d retention + a PITR drill); the failover drill — and the full restart / failover / restore story — landed with S15-34 (2026-12-04; see `docs/testing/postgresql-kubernetes-recovery.md`). Do not present
this profile as production.

## Pinned versions (stable, never `latest`)

| Component | Pinned value (2026-12-04) | Source |
|---|---|---|
| Cluster CR | `postgresql.cnpg.io/v1` | CRD installed by the pinned operator chart (S15-26) |
| PostgreSQL image | `ghcr.io/cloudnative-pg/postgresql:18-standard-trixie@sha256:642f8994614f9cd395c59d29092d2c4b6e8d36694b27c76f16a3a5fecfb0343d` | CNPG `postgres-containers` (`standard` = minimal + PGAudit + pg_failover_slots + **pgvector** + all locales + LLVM JIT); pinned by tag AND index digest |
| pgvector | baked into the `standard` image (`CREATE EXTENSION vector` — verified live, see Verification) | CNPG release notes; version re-checked on every upgrade |
| Operator (S15-26) | chart `cnpg/cloudnative-pg` **0.29.2** (appVersion **1.30.2**), image `ghcr.io/cloudnative-pg/cloudnative-pg:1.30.2` | `infra/postgresql/operator/values.yaml` |
| Namespace | `agentflow-data` (label `agentflow.io/component: database`) | this directory |

The digest is resolved once per pin and never re-floated. Re-verify it with
`docker buildx imagetools inspect ghcr.io/cloudnative-pg/postgresql:18-standard-trixie`
and never silently bump the tag without a re-verification of pgvector (extension
presence + version).

## Services (CNPG-generated — never pod IPs)

The operator generates ClusterIP Services; the app (S15-30) connects via the
**read-write** Service, never to a Pod IP:

| Service | Route | When present |
|---|---|---|
| `agentflow-rw` | primary (read-write) | always |
| `agentflow-r` | any instance | always (load-balanced) |
| `agentflow-ro` | read-only replicas | **absent in the local single-instance profile** (no replicas) — exists only in `ha-test` |

The app/migration Job uses `agentflow-rw`. Read-only off-load is an `ha-test`-only
concern. All services are internal ClusterIP — no Ingress, no NodePort, no LoadBalancer
(NetworkPolicy landed in S15-33 — `infra/postgresql/networkpolicy/`).

## Configuration

- **Bootstrap** — `initdb` into database `agentflow`, owner `agentflow`, `UTF8`,
  `C.UTF-8` (`localeCType`/`localeCollate`), data checksums on (PG18 default). The
  consumer roles (`agentflow_migrator` / `agentflow_app`) are declared declaratively in
  `infra/postgresql/bootstrap/` (S15-29 — ADR-029); `postInitSQL` is intentionally empty
  here.
- **Parameters** — `timezone: UTC`, `max_connections: 100` (the shared cap API/Worker
  pools must respect — S15-30), `shared_buffers: 256MB`, `work_mem: 8MB`,
  `maintenance_work_mem: 128MB`, `effective_cache_size: 1GB`, `wal_buffers: 16MB`.
  WAL archiving is enabled by the Cluster's `spec.plugins` block (S15-32 — the Barman
  Cloud Plugin, `isWALArchiver: true`); `wal_level` is `logical` (the plugin's
  requirement, verified live 2026-12-04), not the default `replica`. Archive mode is `on`.
- **Probes** — the CNPG-supported model (`pg_isready` type): startup `failureThreshold: 30`
  (covers the initdb + first boot), readiness `failureThreshold: 3`, liveness lenient
  (`initialDelaySeconds: 30`) to avoid restart loops. The liveness probe keeps the
  CNPG default primary isolation check — the fail-closed, supported model.
- **Resources** — the local/demo envelope (requests `250m` / `512Mi`, limits
  `1000m` / `1Gi`), sized against the fixed memory base (shared_buffers 256MB +
  wal_buffers 16MB + ~100MB postgres overhead ≈ 272-380MB) with headroom for
  work_mem bursts; the 1Gi limit bounds page cache + work_mem without runaway.
  The JVM/app pods (S15-07: 250m/512Mi → 1000m/1Gi each) run in separate pods, so a
  local machine with ~8-16GB accommodates database + app workloads comfortably.
  Not sized for production. Envelope fixed in the manifest (S15-28).
- **Storage** — explicit StorageClass `standard`, explicit access mode
  `ReadWriteOnce`, explicit `size: 10Gi` (cannot be decreased after creation).
  No WAL separation (no measured justification — see the Storage and resources
  section below). Size is **not** in-place expandable on this profile (see below).
- **Monitoring, NetworkPolicy, backup** — deliberately absent / landed. Monitoring
  needs the Prometheus Operator CRDs (pending); NetworkPolicy and TLS **landed in S15-33**
  (2026-12-04 — ingress contract + verify-full TLS; see `infra/postgresql/networkpolicy/` and
  `docs/runbooks/postgresql-security.md`);
  backup/WAL/PITR **landed in S15-32** (2026-12-04 — WAL archiving + nightly base
  backup + 30d retention + a PITR drill, verified live; see
  `infra/postgresql/backup/README.md` and `docs/runbooks/postgresql-backup-restore.md`).
  The plugins block is present in the manifest; the backup manifests live in
  `infra/postgresql/backup/`.

## Storage and resources (S15-28)

### StorageClass — the one available and used

The kind cluster's only dynamic StorageClass is `standard` (the kind-provided
default, provisioner `rancher.io/local-path`):

| Aspect | Value (verified live 2026-12-04) |
|---|---|
| Provisioner | `rancher.io/local-path` (node-local path, single-node — not an external store) |
| Default | yes — the PVC binds to it without an explicit `storageClassName` |
| Reclaim policy | `Delete` (deleting the PVC deletes the underlying volume) |
| Volume binding | `WaitForFirstConsumer` |
| Allow volume expansion | **no** (`false`) — **the PVC size is fixed at creation** |
| Access mode | `ReadWriteOnce` (single-writer node-local volume) |

The `Cluster` sets `storage.storageClass: standard` **explicitly** (not relying on
the implicit default), `pvcTemplate.accessModes: [ReadWriteOnce]` explicitly,
`size: 10Gi` explicitly. Per-instance PVC size is `10Gi`, not per-instance
`storage.pvcTemplate.resources` — the envelope is bounded, conscious, and **cannot
be decreased** after creation (a `10Gi` → smaller change is rejected by the API; a
larger change attempts an in-place resize that local-path rejects — the failure is
visible, never a silent no-op).

**In-place expansion is not supported on this profile.** The honest procedure for
growing the database: provision a consciously larger envelope at creation (a
conscious restart-from-clean-state decision — the single-instance local profile is
not HA and is never presented as production), or migrate to a future
expandable-StorageClass profile with the restore-before-resize runbook as its gate.
Do not enlarge the PVC by hand or by deleting/recreating it — that destroys the
database. The ADR-028 follow-up records the StorageClass/size as a deployment
reference value (see `docs/deployment/configuration.md`).

**The PVC size is not a quota.** The kind local-path volume is a plain node-local
directory — the kernel does not enforce the 10Gi at the filesystem level (the
container sees the node root filesystem, e.g. `overlay 1007G`). The 10Gi is a
logical envelope and an accounting discipline, never a hard quota. Real enforcement
requires an external StorageClass with a quota-capable provisioner (a future,
production-like profile) — deliberately out of scope for the local demo.

### Capacity warning threshold

The local/demo profile has no Prometheus-operated capacity alert yet (the CNPG
built-in metrics endpoint and the Prometheus Operator are not installed — the
monitoring path is a separate decision, not this task). The capacity guard is a
documented human-checked threshold instead:

| Level | Trigger | Action |
|---|---|---|
| **Warning** | data dir + WAL ≥ **8 Gi** (80% of 10 Gi) | investigate before the next write; free space; do not grow by hand (expansion not supported — see above) |
| **Critical** | data dir + WAL ≥ **9 Gi** (90% of 10 Gi) | stop accepting writes to the instance; forward-fix, never PVC delete/recreate; record the event |

Check it in-pod (peer auth, no credentials needed):

```bash
kubectl exec -n agentflow-data agentflow-1 -- sh -c 'du -sh /var/lib/postgresql/data'
kubectl exec -n agentflow-data agentflow-1 -- psql -U postgres -d agentflow -tAc "SELECT pg_size_pretty(pg_database_size('agentflow'))"
```

**Disk-fill behavior (honest):** kind's local-path does not enforce the quota at
the filesystem level (see the non-quota note above), so a real ENOSPC-at-10Gi
drill cannot occur on this profile — the 10 Gi is never a hard bound, and it is
**not** attempted (nor would it be meaningful). What is verified live is that the
volume is an accounting-visible, persistent, single-instance PVC and that a real
write grows the measured usage (`du`/`pg_database_size` both observe it) — e.g.
a bounded 1 Gi probe file grew `du` from 112M to ~1.2G and returned to 112M after
removal. Plus a throwaway-namespace probe (never the database): a 512Mi PVC was
written 1 Gi (1.0G observed) and the write **succeeded** — the 512Mi is accounting,
not a bound — and deleting the namespace deleted the PVC and the underlying PV
(Delete reclaim), leaving the database 10Gi PVC untouched. The honest consequence:
**capacity is a human-checked threshold on this profile, not an enforced quota.**

### Memory budget (requests/limits)

| Component | Value | Basis |
|---|---|---|
| Base (fixed) | shared_buffers **256MB** + wal_buffers **16MB** + postgres overhead **~100MB** ≈ **272-380MB** | the pinned parameters (`shared_buffers`, `wal_buffers` in the manifest) |
| Requests | **250m** CPU / **512Mi** memory | comfortably above the fixed base, leaves headroom for `work_mem` bursts (8MB × connections, not 800MB — the 100 `max_connections` are a cap, not a simultaneous-sort baseline) |
| Limits | **1000m** CPU / **1Gi** memory | bounds page cache + work_mem without runaway; effective_cache_size is a planner hint, not an allocation |
| App (JVM) pods | separate pods (S15-07: 250m/512Mi → 1000m/1Gi each) | never the same pod; a local machine with ~8-16GB accommodates database + app |

Measured live at S15-28: data dir **128M**, database **~8.1MB**, cluster healthy
(`kubectl top` unavailable — the metrics API is not installed on this cluster; the
memory budget above is a documented static evaluation, not a measured number).

**No WAL separation** — `spec.walStorage` is intentionally unset. The task requires
WAL storage separation only with a measured justification and support from the
chosen storage profile; local-path (kind) has no measured WAL-growth justification
and no separation support, so WAL stays inside the single 10Gi data volume
(`du` covers it). If a future profile shows WAL growth demanding a separate
volume, that is a separate, measured change — never silently assumed here.

### Reclaim and retention

**Reclaim** — the `standard` StorageClass carries `reclaimPolicy: Delete`. The
single source of truth for the lifecycle:

- Deleting the **PVC** → the PV is deleted (`Delete` reclaim) — the database and its
  commits are destroyed. This is a destructive, never-routine operation.
- Deleting the **Cluster CR** → the operator cascades and deletes the PVC → the
  volume is deleted. The PVC is not a retained artifact; CNPG has no first-class
  "keep the PVC on cluster deletion" flag. The storage class's `Delete` reclaim makes
  the volume itself disappear.
- Deleting the **namespace** (`agentflow-data`) → the Cluster, PVC, Services and pods
  cascade → the volume is deleted — the same destructive outcome.
- **Helm/Argo operations** — the app Helm chart renders stateless workloads and **never**
  renders the Cluster, the PVC, the namespace or any database resource (the deployment
  config reference, `docs/deployment/configuration.md`). The only Helm release in this
  cluster is the operator (`cnpg` in `cnpg-system`), which owns the operator, not the
  database. Ordinary Helm **upgrades/rollbacks of the app chart never touch the
  `agentflow-data` namespace** — verified live: `helm upgrade --install` of the pinned
  operator release left the Cluster healthy, the same PV bound, 0 restarts. Argo CD is
  not installed for this namespace (the cluster is Git-owned, `kubectl apply`).

**Reclaim/retention — verified live** — deleting the namespace (all resources inside it,
including the throwaway probe PVC and its PV) deletes the underlying PV via the
`Delete` reclaim policy, leaving the database PVC untouched (verified on 2026-12-04 with
the throwaway-namespace probe in the Verify section: a 512Mi PVC written 1 Gi was deleted
by the namespace delete, the PV disappeared, and the 10Gi database PVC/pod/Cluster were
unchanged — 0 restarts). Deleting the database PVC or namespace is a deliberate,
destructive, never-routine operation — never a routine upgrade step, never a "fix" for a
problem.

**Retention** — nothing in this profile is retained automatically. **The PVC is not a
backup** — a PVC holds committed data that dies with the cluster; it is not an
off-cluster recovery copy. The only recovery paths are the S15-32 backup/WAL plugin
(base backup + WAL archive + PITR) and the S15-34 drills (2026-12-04, landed — see `docs/testing/postgresql-kubernetes-recovery.md`) — the drills record the verified recovery contracts, never a runtime mechanism.
Do not treat a `Delete`-reclaim PVC as a recovery point.

**Forbid automatic deletion of the production-like data volume** — ordinary
upgrade/rollback is a no-op against the database by construction (the app chart never
renders it); the only ways the database volume is destroyed are a deliberate,
out-of-band namespace/PVC/Cluster deletion, which is never a routine upgrade step.
A production-like profile that needs retained data must use a StorageClass with
`reclaimPolicy: Retain` (or a managed snapshot path) **and** the S15-32 backup — the
`Delete` reclaim here is the kind-local default, not a production posture.

## Owner and lifecycle (Git-owned)

This namespace owns the database lifecycle. Changes are reviewed in Git like any other
code: `infra/postgresql/cluster/` is the single source of truth, applied via
`kubectl apply -f`. Ordinary app rollbacks never touch this namespace or its resources.

**Never** delete the PVC or the namespace to "fix" a problem — that destroys the database
(forward-fix, not PVC deletion; the backup/restore drill landed in S15-32 and is
documented in `docs/runbooks/postgresql-backup-restore.md`; the failover and restore drills landed with S15-34
(2026-12-04 — see `docs/testing/postgresql-kubernetes-recovery.md`)).

**Apply order** (ADR-028): the operator is Ready (S15-26) → this Cluster CR (S15-27) →
PVC is fixed in this manifest (S15-28) → roles/bootstrap (S15-29 — `infra/postgresql/bootstrap/`,
ADR-029) → migration Job (S15-31) → API/Workers (S15-30).

## Apply

```bash
# Namespaces + the default local profile (never apply cluster-ha-test.yaml in parallel)
kubectl apply -f infra/postgresql/cluster/namespace.yaml
kubectl apply -f infra/postgresql/cluster/cluster-local.yaml
```

The `ha-test` profile is a replacement for the local one — swap the manifest, don't
add it:

```bash
kubectl apply -f infra/postgresql/cluster/cluster-ha-test.yaml   # 3 instances, drills only
```

## Verify (live, kind cluster `agentflow-local`)

Everything below was run live on 2026-12-04 against the local profile (kind v1.37.0,
operator 1.30.2, `agentflow-data` namespace):

```bash
kubectl get cluster agentflow -n agentflow-data
# -> agentflow  Ready, 1/1, primary agentflow-1 — status "Cluster in healthy state"

kubectl cnpg status agentflow -n agentflow-data
# -> Status: Cluster in healthy state; 1 ready instance; primary agentflow-1;
#    PostgreSQL Image: <pinned image + digest>

kubectl get pods,svc -n agentflow-data
# -> pod agentflow-1  Running (postgres image)
# -> svc agentflow-rw  ClusterIP  <ip>:5432   (endpoints: the primary pod)
# -> svc agentflow-r   ClusterIP  <ip>:5432   (endpoints: the primary pod)
# -> svc agentflow-ro  ClusterIP  <ip>:5432   (no endpoints — single instance, no replicas)
```

PostgreSQL 18 + the baked pgvector extension (proven in-pod via peer auth — create is
a privileged DDL and must run as the cluster superuser):

```bash
kubectl exec -n agentflow-data agentflow-1 -- psql -U postgres -d agentflow -tAc "SELECT version()"
# -> PostgreSQL 18.7 (Debian 18.7-1.pgdg13+5) on x86_64-pc-linux-gnu ...

kubectl exec -n agentflow-data agentflow-1 -- psql -U postgres -d agentflow -tAc "CREATE EXTENSION IF NOT EXISTS vector"
# -> CREATE EXTENSION

kubectl exec -n agentflow-data agentflow-1 -- psql -U postgres -d agentflow -tAc "SELECT extname, extversion FROM pg_extension WHERE extname='vector'"
# -> vector|0.8.7
```

Read-write Service route with the app credentials (proven with a temporary client pod
using `envFrom: secretRef: agentflow-app` — the secret stays inside the pod's process
space, nothing is printed; the pod is deleted right after the check):

```bash
# (in a temporary Pod manifest in agentflow-data — same pinned image)
#   container: command ["/bin/sh","-c","PGPASSWORD=\"$password\" PGUSER=\"$user\" PGDATABASE=\"$dbname\" psql -h agentflow-rw -tAc 'SELECT version()'"]
#   envFrom: secretRef -> agentflow-app
# -> PostgreSQL 18.7 (Debian 18.7-1.pgdg13+5) ...
```

**pgvector version note** — the baked extension is **0.8.7**; the Compose/Testcontainers
pin is `pgvector/pgvector:0.8.6-pg18` (0.8.6). A one-patch drift is recorded here, not
silently accepted (ADR-028 requires the check to be recorded). The Kubernetes profile
keeps the pinned image as-is; bumping the compose/Testcontainers pin to 0.8.7 is a
separate decision and out of scope for S15-27.

Storage, restart and Helm-no-touch (S15-28, all live on 2026-12-04):

```bash
kubectl get pvc -n agentflow-data
# -> agentflow-1  Bound  10Gi  RWO  standard  (PV pvc-3a4f891b-e1d6-4961-acfb-5660d9c418b1, unchanged across S15-28)

kubectl apply -f infra/postgresql/cluster/cluster-local.yaml   # after the S15-28 contract landed
# -> the Cluster stays healthy (1/1), the same PV stays bound, 0 restarts

# pod delete/recreate — data persists
kubectl delete pod agentflow-1 -n agentflow-data
kubectl wait --for=condition=Ready pod/agentflow-1 -n agentflow-data --timeout=300s
# -> same PVC/PV, 1/1 ready, ~14s to healthy; the committed probe row survives:
kubectl exec -n agentflow-data agentflow-1 -- psql -U postgres -d agentflow -tAc "SELECT id, marker FROM _s15_28_probe WHERE id=1"
# -> 1|s15-28-restart-probe     (probe table then dropped)

# bounded fill probe — usage is real and observable (1 Gi scratch file, then removed)
kubectl exec -n agentflow-data agentflow-1 -- sh -c 'dd if=/dev/zero of=/var/lib/postgresql/data/_s15_28_fill_probe bs=1M count=1024 status=none && du -sh /var/lib/postgresql/data && rm /var/lib/postgresql/data/_s15_28_fill_probe && du -sh /var/lib/postgresql/data'
# -> 1.2G after write (112M base + 1Gi), then 112M after removal

# disk-fill + reclaim probe (throwaway namespace, never the database)
# -> a 512Mi PVC (throwaway namespace) is created and written 1 Gi with
#    a busybox pod — the write SUCCEEDS (local-path enforces no quota; the
#    512Mi is accounting, not a bound); deleting the namespace deletes the
#    PVC and the underlying PV (Delete reclaim), leaving the database PVC
#    untouched (10Gi, same PV, 0 restarts)

# Helm no-touch — the pinned operator release re-applied, cluster untouched
helm upgrade --install cnpg --version 0.29.2 --namespace cnpg-system --create-namespace -f infra/postgresql/operator/values.yaml cnpg/cloudnative-pg
# -> "Release \"cnpg\" has been upgraded", same PVC/PV, 0 restarts

kubectl cnpg status agentflow -n agentflow-data   # current-write LSN, primary role, Burstable
```

## Not in this directory

- **TLS/NetworkPolicy/secret rotation** — landed in S15-33 (`infra/postgresql/networkpolicy/`;
  runbook in `docs/runbooks/postgresql-security.md`).
- **Backup/WAL/PITR** — landed in S15-32 (2026-12-04, WAL archiving + base backups + PITR,
  verified live; see `infra/postgresql/backup/README.md` and
  `docs/runbooks/postgresql-backup-restore.md`). **The failover/restore drill** — landed in S15-34
  (2026-12-04, see `docs/testing/postgresql-kubernetes-recovery.md`).
- **App wiring to `agentflow-rw` (JDBC host/port/credentials, Hikari pools)** — S15-30.
- **The `ha-test` overlay** — validated, never applied; the failover drill (S15-34) uses a scratch
  3-instance Cluster, not the `ha-test` manifest.
