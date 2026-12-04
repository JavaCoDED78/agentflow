# PostgreSQL in Kubernetes — AgentFlow

> **Status:** Accepted
> **Owner:** engineering (the `storage`/`workflowexecution` data path; the cluster is owned by
> the `agentflow-data` infrastructure namespace, not by the app chart)
> **Task:** `S02-22`
> **Upstream reference:** `AGENTFLOW_ARCHITECTURE_AND_PLAN.md` (Sprint 2 `S02-22`, Sprint 15
> deployment tasks, Sprint 13 PostgreSQL/CloudNativePG observability) ·
> `ADR-028` ([PostgreSQL in Kubernetes: CloudNativePG](../adr/ADR-028-postgresql-kubernetes.md)) ·
> `ADR-002` (PostgreSQL is the source of truth) · `ADR-013`/`ADR-024` (Garage and backups share
> the S3 class of store) · `S01-12` (the Compose profile, the source of truth for the pinned
> stack)
> **Purpose:** the operational reference for how the source-of-truth database runs in the
> local Kubernetes profile — what is managed, what is not, how the versions are pinned and
> verified, and what the local profile explicitly does **not** promise.

---

## 0. Where this sits

The runtime stacks are deliberately separate:

| Scope | What it owns | Who manages it |
|---|---|---|
| **Compose** (`infra/compose/docker-compose.yml`) | The pinned local development stack — PostgreSQL 18 + pgvector (`pgvector/pgvector:0.8.6-pg18`), Redis, Garage, Keycloak | Compose (`core` / `full` profile) |
| **Kubernetes** (`infra/helm/agentflow/`) | The stateless workloads (api / workflow-worker / ingestion-worker) + one controlled migration Job | the app Helm chart |
| **Kubernetes — data** (`agentflow-data` namespace, `infra/postgresql/`) | The `Cluster` CR (S15-27), PVC (S15-28), Services, bootstrap/roles (S15-29), NetworkPolicy (S15-33), secrets, backup `ObjectStore` (S15-32) | the CloudNativePG operator |

The app chart is **stateless** and renders no infrastructure services; the database is owned by
the dedicated `agentflow-data` namespace, not the app chart. The app chart's migration Job is the
only workload that touches the database (Flyway), and it runs **after** the Cluster is Ready and
bootstrapped, **before** any API/workload that needs the new schema rolls out.

The compose profile is unchanged by this document — `S01-12` is still the default local
development path. This document governs the Kubernetes profile.

---

## 1. The operator: CloudNativePG

**Operator:** CloudNativePG via the pinned official Helm chart, installed in the dedicated
`cnpg-system` namespace (separate from the data namespace).

- Chart: `cloudnative-pg` `0.29.2` (appVersion `1.30.2`, verified 2026-12-03 against the official
  chart releases; only the latest minor/patch release is supported — every upgrade re-checks the
  pin and the compatibility matrix).
- The operator manages instances, replication, PVC, Services, TLS renewal, switchover/failover,
  backup/WAL/PITR and restore.
- A separate `agentflow-data` namespace owns the `Cluster` CR — never the app chart, never a
  `latest` tag.

---

## 2. Topology — two profiles, never mixed

The default local profile and the HA demo overlay share one operator, chart, image, bootstrap
and secrets discipline — they differ only in instance count.

| Profile | Instances | Use | Guarantees |
|---|---|---|---|
| **Default local/demo** (`instances: 1`) | 1 (single node) | Fast, verifiable local database with the same pinned stack as Compose | Non-HA; single instance; no survivability guarantee; no PITR, no retention |
| **`ha-test`** (opt-in) | 3 (primary + two hot standbys) | Replication and failover demonstrations | HA-shaped, best-effort; run the failover drill only here; the local kind cluster is one control plane — the failover drill is a demonstration, not a production HA claim |

**The single-instance local profile is not HA.** It is not to be used for production-like
demonstrations of resilience; its value is a pinned, fast, verifiable local database.

---

## 3. Version pinning and the pgvector verification gate

The pinned set (recorded once, re-verified at every upgrade):

| Component | Pinned value (2026-12-03) | Notes |
|---|---|---|
| Operator chart | `cloudnative-pg` `0.29.2` (appVersion `1.30.2`) | official chart releases |
| PostgreSQL image | `ghcr.io/cloudnative-pg/postgresql:18-standard-trixie` | CNPG standard image: Debian trixie + APT PostgreSQL 18 + **pgvector** + PGAudit + pg_failover_slots + all locales + LLVM JIT |
| pgvector | baked into the standard image | verify at deployment time (below) |
| Backup plugin | `plugin-barman-cloud` `0.8.1` | official chart releases; requires cert-manager and CNPG ≥ 1.26 |

**Verification gate (checked, never assumed):**

1. **Presence** — the pinned image must actually contain `vector`: inspect the image for
   `/share/extension/vector.control` (or an equivalent probe) and confirm with
   `CREATE EXTENSION vector` / `SELECT extname, extversion FROM pg_extension WHERE extname='vector'`
   on the live cluster.
2. **Version** — the compose/test pin is `pgvector/pgvector:0.8.6-pg18` (pgvector 0.8.6 /
   PostgreSQL 18). Record the `extversion` from the live cluster and compare it against the
   compose pin; the Kubernetes profile must not silently drift. **Recorded (S15-27, 2026-12-04):**
   the pinned `18-standard-trixie` image bakes pgvector **0.8.7** (`vector|0.8.7` via
   `SELECT extname, extversion FROM pg_extension WHERE extname='vector'`) — a one-patch drift
   from the compose/test pin (0.8.6), recorded and kept as-is; bumping the compose/test
   pin to 0.8.7 is a separate, unassigned decision.
3. **Fallback** — if the check fails, build the reproducible CNPG-compatible image from the
   [`postgres-extensions-containers`](https://github.com/cloudnative-pg/postgres-extensions-containers)
   reference (Debian trixie + APT `postgresql-18-pgvector`, same PostgreSQL major, pinned by
   digest). Do not substitute an unpinned image silently.

**`minimal` image alternative** — documented but not the default: no pgvector (ImageVolume
extension path, Kubernetes 1.33+ / 1.35 default, containerd ≥ 2.1.0 / CRI-O ≥ 1.31, official
extension image). Reconsider only after those prerequisites are verified on the local kind
cluster.

---

## 4. Installation and rollout order

Strict order; the order is the contract:

```text
1. CloudNativePG Operator — cnpg-system (helm install)
2. cert-manager — prerequisite for the backup plugin (only when the plugin is used)
3. ObjectStore + backup credential Secret — data namespace (plugin path only)
4. Cluster CR — data namespace; Ready and bootstrapped
5. DB roles / database bootstrap — initdb (database + owner), plus postInitSQL if needed
6. Migration Job (app release namespace) — Flyway, runs as the app role
7. API / Workers (app release namespace) — after the migration Job is complete
```

Never start the migration Job before the Cluster is Ready; never roll out workloads that need
the new schema before the migration Job completes. An ordinary app rollback never touches the
stateful resources — the two namespaces are separate GitOps releases.

---

## 5. Services, access, TLS, NetworkPolicy

**Services** (CNPG-managed, ClusterIP, no public exposure, never via Ingress/NodePort):

| Service | Target | Who connects |
|---|---|---|
| `agentflow-rw` | the primary | the app role and the migration Job |
| `agentflow-ro` | the replicas | read-only off-load (ha-test only; in the single-instance profile the Service object exists but carries no endpoints) |
| `agentflow-r` | any instance | optional — failover/read-only demonstrations |

**TLS** — always on by default (the operator generates a self-signed CA; the server certificate
is signed by it, replication uses client certificates, renewal is automatic ~7 days before
expiry). The local app profile trusts the operator-generated CA (`ca.crt` from the CNPG CA
secret). Plain-HTTP database access is not a supported path; a dedicated cert-manager-managed
server TLS (issuer, not self-signed) is a future hardening step, never an ad-hoc override.

**NetworkPolicy** — the data namespace denies all ingress except the app release namespace on
port 5432 (bounded by namespace + port; no ipBlock, no arbitrary external host). The app chart's
networkPolicy records the `postgres` destination with `dependencies.postgres.namespace: agentflow-data`;
the migration Job gets the `migrations` role (already declared in `values.yaml`).

**Secrets** — never in Git, ConfigMaps or values:

- `<cluster>-app` Secret — owner role password; referenced by the app and migration Job.
- The superuser Secret — auto-generated by the operator; never referenced by the app.
- Backup credentials — the `ObjectStore` Secret (`AWS_ACCESS_KEY_ID` / `AWS_SECRET_ACCESS_KEY`);
  never the app credentials; carries only the plugin's S3 operations.

**Roles and database** — `initdb`: database `agentflow`, owner `agentflow` (least-privilege
application role). The operator creates and owns the `postgres` superuser; the operator's `postgres`
user and database are never deleted or renamed (the operator requires them for peer-authenticated
administrative work). A dedicated `agentflow_migration` role (if the app role is ever tightened
below the owner privilege needed for Flyway) is created via `postInitSQL`, not hand-rolled.

---

## 6. Backup, WAL, PITR and restore (plugin path)

**Path: CNPG-I Barman Cloud Plugin** (`barman-cloud.cloudnative-pg.io`), not the deprecated
in-core `barmanObjectStore` (deprecated since 1.26; 1.31 is the last minor release with native
support; removed in 1.32).

- `Cluster` gets `plugins: [{name: barman-cloud.cloudnative-pg.io, isWALArchiver: true, parameters: {barmanObjectName: <name>}}]`.
- `ObjectStore` (`barmancloud.cnpg.io/v1`, in the data namespace) carries the S3 credentials,
  `destinationPath`, and the **`retentionPolicy`** (default `30d`).
- WAL archiving starts when the Cluster is healthy; base backups run on a schedule via a
  `ScheduledBackup` (`method: plugin`). Restore is `recovery` bootstrap **into a separate
  Cluster** — never the live primary.
- **Prerequisites:** cert-manager must be installed and ready before the plugin is applied (the
  plugin issues its TLS certificates from cert-manager); the plugin lives in the operator
  namespace (`cnpg-system`), same as the operator.

**Backup target — one explicit gate.** Garage is the intended candidate (it is already the app's
S3-compatible object store) only after a separate S3 compatibility test passes — the plugin's
S3 operations (`PutObject`/`GetObject`/`DeleteObject`/`ListBucket`) against Garage, with the
plugin's credentials and the endpoint/region the app uses. Until that gate is green, the backup
path is **not** a delivery target and the local profile has no PITR/retention. Volume Snapshots
(the operator's native non-object-store method) or an explicitly verified external S3-compatible
store is the verified substitute until then. Do not declare Garage a backup target before the
compatibility test.

Restore drills run against the `ha-test` overlay, never against the live cluster.

---

## 7. Limits and honest non-claims

- **Single-instance local profile is not HA** — a pod restart loses the primary; the app is
  down (fail-closed; no silent fallback). It is not a production profile and is never presented
  as one.
- **No PITR, no backup, no retention in the default local profile** — the local single-instance
  profile has no recovery guarantee until the backup-target gate (Garage compatibility test) is
  green. A restore drill is a separate, gated task.
- **The kind cluster is a single control plane** with kindnet-enforced policies; plain HTTP at
  the ingress layer; never a production topology.
- **ha-test is a demonstration**, not a production HA claim: it demonstrates replication and
  failover shape, not production-grade durability.
- **Tenant isolation is app-layer** — one cluster, one application database; `ADR-007` governs
  tenant isolation, not a per-tenant database. The namespace separation isolates the data
  surface from the app workloads at the network level, not at the data-ownership level.
- **Compose is unchanged** — the local development path remains the `core`/`full` Compose
  profile; this document governs the Kubernetes profile only.

---

## 8. PostgreSQL metrics — the CNPG built-in endpoint vs the repo-owned exporter (`S13-23`)

Two surfaces carry PostgreSQL server metrics, and they are deliberately kept separate:

| Surface | Where | Source | What it covers |
|---|---|---|---|
| **CNPG built-in metrics endpoint** | the `agentflow-rw` Service (pod `:9187`) — the Kubernetes path | the CNPG operator — `status.metrics` / the `customTranslations` `Cluster` spec (`monitoring`) | the bounded CNPG-built-in set: server up, uptime, connection/transaction/lock/deadlock/wal/checkpoint/archiver counters, plus the `pl.*` extension metrics when the `monitoring` plugin is configured. Advanced/custom metrics come from the **CNPG-I monitoring plugin** (≥ 1.27) — see the CNPG monitoring docs for the current plugin API; do not hand-roll it. |
| **Repo-owned `postgres-exporter`** | the local `observability` compose profile — `postgres-exporter` service on `:9187`, scraped by the dedicated Prometheus (job `postgres-exporter`) | `prometheuscommunity/postgres-exporter:v0.21.1` (pinned by digest) | the same port convention, the same "Prometheus scrapes an internal target" shape, and a deliberately bounded collector set (the high-cardinality/per-table/per-role/`stat_statements` collectors are disabled in the compose file and in `docs/observability/metrics.md`). Not a dependency of the app — a separate service. |

**Split rule (decided in `S13-23`).**

- **Kubernetes** owns the CNPG built-in endpoint: the architecture does not add a second exporter to the app pods. Where the built-in set is too thin, the CNPG-I monitoring plugin is the escalation path — never a hand-rolled sidecar.
- **Local Compose** owns the repo-owned `postgres-exporter`: the local stack's PostgreSQL is a plain `pgvector/pgvector` container (not a CNPG Cluster), so the CNPG built-in endpoint does not exist here — the repo-owned exporter on the same port and the same network shape is the local sibling. The exporter is internal-only and never host-published.
- The `agentflow-postgresql` dashboard (`agentflow-postgresql.json`) consumes the local exporter's series (bounded, filtered to `datname="agentflow"`); the CNPG built-in endpoint will back the Kubernetes-side dashboard in the deployment sprint — the same dashboard UID/query shapes, a different target.
- The five S13-23 alert rules (`agentflow-db-primary-unreachable`, `agentflow-db-connection-saturation`, `agentflow-db-database-size`, `agentflow-db-backup-archive-failure`, `agentflow-db-replication-lag`) are provisioned from Git and fire on the local exporter's series; the app-side `agentflow-db-saturation` rule stays on the HikariCP pool (the request-path signal). The Kubernetes path will own its own alert set in the deployment sprint — the same query shapes, a different target. The exporter deliberately carries no `depends_on: postgres`: it is independent of the server it reads (the observability profile must validate and start on its own), and a dead server shows up honestly as `pg_up = 0` / a down scrape target rather than a stuck startup.
- Metric labels in both surfaces are bounded (`state`, `mode`, `datname`, no tenant/run/user/document IDs — invariant 9). The exporter is **not** in the machine-checked S13-19 catalogue — same posture as the Boot-native meters and the CNPG built-in endpoint.

---

## 9. Trace to plan and follow-ups

- **Plan:** `S02-22` (this decision), `S13-23` (PostgreSQL server metrics — the split in §8),
  `S15-xx` (deployment tasks: operator install, cluster deploy, migration Job, restore drill).
- **Follow-ups (not done by `S02-22`):**
  - S15-xx deployment: install the operator, deploy the Cluster (default + `ha-test` overlays),
    verify extension presence/version, enable the migration Job, wire the app's postgres
    dependency and the app's `dependencies.postgres.namespace`.
  - A restore drill (`recovery` bootstrap into a separate Cluster) — same class as the
    `S15-24`/`S15-25` Garage backup/restore tasks, executed against the `ha-test` overlay.
  - The Garage S3 compatibility test and the backup-target decision (plugin + Garage) — a
    separate task, required before the backup path is enabled.
  - A deployment/configuration reference entry for the operator/plugin/image versions in
    `docs/deployment/`.
