# PostgreSQL Cluster — AgentFlow local/demo profile (S15-27)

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
app is down (fail-closed, never a silent fallback). It is also **not** backed up or
archived yet — WAL archiving and the backup plugin are S15-32, and a restore drill is
not part of this task. Do not present this profile as production.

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
(NetworkPolicy is S15-33).

## Configuration

- **Bootstrap** — `initdb` into database `agentflow`, owner `agentflow`, `UTF8`,
  `C.UTF-8` (`localeCType`/`localeCollate`), data checksums on (PG18 default). The
  operator creates the application-role Secret out of band (S15-29 owns the role
  contract — `postInitSQL` is intentionally empty here).
- **Parameters** — `timezone: UTC`, `max_connections: 100` (the shared cap API/Worker
  pools must respect — S15-30), `shared_buffers: 256MB`, `work_mem: 8MB`,
  `maintenance_work_mem: 128MB`, `effective_cache_size: 1GB`, `wal_buffers: 16MB`.
  No WAL archiving until S15-32; `wal_level` stays at its default `replica`.
- **Probes** — the CNPG-supported model (`pg_isready` type): startup `failureThreshold: 30`
  (covers the initdb + first boot), readiness `failureThreshold: 3`, liveness lenient
  (`initialDelaySeconds: 30`) to avoid restart loops. The liveness probe keeps the
  CNPG default primary isolation check — the fail-closed, supported model.
- **Resources** — a conscious starting envelope (requests `250m` / `512Mi`, limits
  `1000m` / `1Gi`), deliberately modest for a local demo. **S15-28 owns the final
  requests/limits** and re-tunes against measurement; this manifest is the base contract.
- **Storage** — `size: 10Gi` (a starting envelope — **S15-28 owns the PVC size, accessMode,
  StorageClass and capacity threshold**). Size cannot be decreased after creation.
- **Monitoring, NetworkPolicy, backup, plugins** — deliberately absent. Monitoring
  needs the Prometheus Operator CRDs; NetworkPolicy and TLS are S15-33; backup/WAL/PITR
  is S15-32.

## Owner and lifecycle (Git-owned)

This namespace owns the database lifecycle. Changes are reviewed in Git like any other
code: `infra/postgresql/cluster/` is the single source of truth, applied via
`kubectl apply -f`. Ordinary app rollbacks never touch this namespace or its resources.

**Never** delete the PVC or the namespace to "fix" a problem — that destroys the database
(forward-fix, not PVC deletion; the backup/restore drill is S15-34).

**Apply order** (ADR-028): the operator is Ready (S15-26) → this Cluster CR (S15-27) →
PVC/roles/bootstrap (S15-28/S15-29) → migration Job (S15-31) → API/Workers (S15-30).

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

## Not in this directory

- **PVC size/accessMode/StorageClass, requests/limits, capacity threshold** — S15-28.
- **Database bootstrap, roles (`agentflow_migrator`/`agentflow_app`), credentials** — S15-29.
- **TLS/NetworkPolicy/secret rotation** — S15-33.
- **Backup/WAL/PITR, restore drill** — S15-32/S15-34.
- **App wiring to `agentflow-rw` (JDBC host/port/credentials, Hikari pools)** — S15-30.
- **The `ha-test` failover drill** — S15-34.
