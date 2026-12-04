# ADR-028. PostgreSQL in Kubernetes: CloudNativePG

- **Status:** Accepted
- **Date:** 2026-12-03
- **Task:** S02-22 (Sprint 2 — bounded contexts and automated architecture constraints)
- **Supersedes:** none. Extends `ADR-002` (PostgreSQL is the source of truth) and the
  Compose fix in `S01-12` by fixing *how* PostgreSQL runs in the local Kubernetes profile;
  neither of those changes is touched by this record. Relation to `ADR-013`/`ADR-024`: the
  backup target is an S3-compatible object store, the same class of store Garage is, but the
  Backup-side contract is the CNPG plugin path, not the storage contract.
- **Superseded by:** none

## Context

AgentFlow's runtime stack has one source of truth — PostgreSQL (`ADR-002`), with pgvector and
FTS — and the same image (`pgvector/pgvector:0.8.6-pg18`) is pinned by the `core` Compose profile
(`S01-12`) and exercised by the Testcontainers tier. The app chart (`infra/helm/agentflow`,
S15-xx) intentionally renders only stateless workloads (api / workflow-worker /
ingestion-worker) plus one controlled migration Job — it **renders infrastructure services
never**. The local kind cluster is the live local production-like profile, but today its
migration Job is disabled: "the LOCAL demo has no database (the compose stack starts none)"
(`infra/helm/agentflow/values-local.yaml`).

The forces on the decision:

- The database must live in the local Kubernetes profile with the same PostgreSQL 18 + pgvector
  contract as Compose (`ADR-002`, `S01-12`), never a second, unpinned PostgreSQL.
- The managed lifecycle — bootstrap, instance reconciliation, TLS renewal, PVC, switchover/
  failover, backup/WAL/PITR, restore — is more than a hand-rolled StatefulSet can safely
  deliver; a Helm chart for a stateful service still leaves the operator concern unmanaged.
- The stack table (`AGENTFLOW_ARCHITECTURE_AND_PLAN.md`, updated with `S02-22`'s prerequisite
  work) fixes **CloudNativePG Operator** via a pinned official Helm chart and **PostgreSQL
  Cluster via CRD**, not a hand-rolled StatefulSet.
- The kind cluster (`agentflow-local`, S15-04) is a single control-plane node, kindnet-enforced,
  plain HTTP, and is the *local/demo* profile — not production. The same chart serves a
  demo/prod-like profile later, so the topology decision must not bake HA into the default.
- Backup must not be built on the in-core `barmanObjectStore` path: deprecated since CNPG 1.26
  (1.31 is the last minor release supporting it; the native path is removed in 1.32).
- The Sprint 2 gate requires the decision to reach `Accepted` — the ADR is the artifact.

## Decision

**1. Operator (pinned, dedicated namespace).**

CloudNativePG Operator, installed via the official Helm chart from
`cloudnative-pg.github.io/charts` — chart **`cloudnative-pg` `0.29.2`** (appVersion
**1.30.2**, verified 2026-12-03 against the official chart releases and documentation; only
the latest minor/patch release is supported, so every upgrade re-checks the chart and the
compatibility matrix). Installed in the **`cnpg-system`** namespace — separate from the
database's namespace, exactly like the CNPG default. Never installed via a `latest` tag.

**2. Database placement (separate infrastructure namespace).**

A dedicated **`agentflow-data`** namespace holds the `Cluster` CR, the PVC, the generated
Services, the NetworkPolicy and the backup `ObjectStore`. It is **not** part of the app chart
and is never rendered by it. The app chart (`infra/helm/agentflow`) keeps only the stateless
workloads + the migration Job. Argo CD/GitOps applies the two namespaces as separate sync
waves/applications; ordinary app rollback must never touch stateful resources.

**3. Topology — two profiles, never mixed.**

- **Default local/demo profile:** `instances: 1` — single node, a plain ClusterIP Service for
  the single instance. It is an explicitly bounded **non-HA** profile and is never presented as
  production.
- **`ha-test` overlay (opt-in, only for replication/failover demonstrations):** `instances: 3` —
  one primary + two hot-standby replicas. The failover drill is run against this overlay only.
  It never changes the default profile.

The two profiles share the same operator, chart, image, bootstrap and secrets discipline; they
differ only in instance count and are rendered from separate manifests. The single-instance
local profile is **not HA** and gives no survivability guarantee — its value is a fast,
verifiable local database with the same pinned stack as Compose.

**4. Version pinning and verification.**

The pinned set, recorded once in the infra tree (see `infra/postgresql/` in the plan) and
re-verified at every upgrade:

| Component | Pinned value (2026-12-03) | Source |
|---|---|---|
| Operator Helm chart | `cloudnative-pg` `0.29.2` (appVersion `1.30.2`) | official chart releases (`cloudnative-pg/charts`) |
| PostgreSQL image | `ghcr.io/cloudnative-pg/postgresql:18-standard-trixie` | CNPG `postgres-containers` (§ verification below) |
| pgvector | baked into the `standard` image | CNPG `postgres-containers` README — `standard` = `minimal` + PGAudit + pg_failover_slots + **pgvector** + all locales + LLVM JIT |
| Backup plugin | `plugin-barman-cloud` `0.8.1` | official chart releases (`cloudnative-pg/charts`); requires cert-manager and CNPG ≥ 1.26 |

Verification at deployment time (never assumed):

1. **Extension presence** — the pinned image is checked to actually contain `vector`. The
   check: inspect the image for the `vector` control file (`... /share/extension/vector.control`
   via the image layer or a temporary container) and **probe** with `CREATE EXTENSION vector` /
   `SELECT extname, extversion FROM pg_extension WHERE extname='vector'` on the live cluster.
2. **Version match** — the compose/test pin is `pgvector/pgvector:0.8.6-pg18` (pgvector 0.8.6 on
   PostgreSQL 18). The `standard` image's baked pgvector version is recorded (`extversion`) and
   compared; the Kubernetes profile must not silently drift from the compose/test pin.
3. **Fallback if the check fails** — if the pinned image is missing or incompatible, build the
   reproducible CNPG-compatible image from the
   [`postgres-extensions-containers`](https://github.com/cloudnative-pg/postgres-extensions-containers)
   reference (Debian-trixie base, APT-packaged `postgresql-18-pgvector`, same PostgreSQL major),
   pinned by digest, and record the digest. Do not silently substitute an unpinned or unverified
   image.

The `minimal` image (no pgvector, ImageVolume-extension path) is **not** the default: it needs
Kubernetes 1.33+ with the `ImageVolume` gate (default from 1.35), a containerd ≥ 2.1.0 / CRI-O ≥
1.31 runtime and the official extension image — an unverified prerequisite set on the kind
cluster today. It is retained as a documented alternative if those conditions are verified later.

**5. Backup / WAL / PITR / restore (plugin path, never native).**

- CNPG-I **Barman Cloud Plugin** (`barman-cloud.cloudnative-pg.io`), not the deprecated in-core
  `barmanObjectStore`: `Cluster` gets `plugins: [{name: barman-cloud.cloudnative-pg.io, isWALArchiver: true, parameters: {barmanObjectName: <name>}}]` (no `.spec.backup.barmanObjectStore`), plus a
  `barmancloud.cnpg.io/v1` `ObjectStore` resource in the data namespace with the S3 credentials,
  `destinationPath` and **`retentionPolicy` (30d default)**. WAL archiving starts when the Cluster
  is healthy; base backups are scheduled via a `ScheduledBackup` (`method: plugin`). Restore is
  `recovery` bootstrap into a **separate Cluster** — never the live primary.
- **Prerequisites:** cert-manager must be installed and ready in the cluster before the plugin
  chart is applied (the plugin issues TLS certificates from cert-manager); cert-manager is a
  separate, recorded prerequisite, not a default. The plugin lives in the operator namespace
  (`cnpg-system`), same as the operator.
- **Backup target — decision with one gate — GATE GREEN (S15-32, 2026-12-04).**
  Garage is the intended candidate (it is already the app's S3-compatible object store). The
  separate S3 compatibility test against Garage — with the plugin's credentials and the same
  endpoint/region — has been run and is green: the Barman Cloud Plugin (`barman-cloud.cloudnative-pg.io`,
  0.9.0 / appVersion v0.16.0) successfully wrote a base backup (`backup-20261204135728`,
  `backupId: 20261204T135728`), archived WAL continuously (0 WALs waiting), applied the 30d
  retention policy and populated the ObjectStore recovery window (`firstRecoverabilityPoint` /
  `lastSuccessfulBackupTime`). The Gate is also recorded in `infra/postgresql/backup/README.md`
  ("Verified"). Two pitfalls had to be fixed to get the gate green — both in the repo, both
  recorded there: (1) the provisioning script wrote the Key ID / Secret key with a trailing
  newline, which the AWS SDK embeds in the `Authorization` header (`Invalid header value ...`);
  (2) the endpoint URL must be the **fully-qualified** DNS name — a short service name does
  not resolve across the `agentflow-data` → `agentflow-local` boundary; (3) the sidecar signs
  S3 requests with the Garage region (`garage` — Garage pins `s3_region = "garage"`), and the
  ObjectStore `s3Credentials.region` reference does not propagate `AWS_DEFAULT_REGION` to the
  sidecar (upstream issue #9724) — the working fix is the `AWS_DEFAULT_REGION=garage` env entry
  in `instanceSidecarConfiguration` in `objectstore.yaml`. The S15-35 re-verification (2026-12-04)
  surfaced the missing region (every S3 request rejected with `Bad request … unexpected scope:
  '…/us-east-1/s3/aws4_request'`); after the fix the pod was recreated, the sidecar injected
  the region, and `Working WAL archiving: OK` + a completed on-demand backup + a populated
  recovery window were observed (recorded in `infra/postgresql/backup/README.md`).
  Caveats (honest):
  the demo works because kind's `kindnet` does not enforce NetworkPolicy at the packet
  level — live packet-level denial is not exercised here. The `agentflow-data` ingress
  rule landed in S15-33 (2026-12-04, `infra/postgresql/networkpolicy/`): it admits only the
  chart's workload identities (api / workflow-worker / ingestion-worker / migrations on
  `5432`) plus the monitoring scraper (`9187`). The remaining follow-up, honestly recorded,
  is the **Garage-side** ingress: the sidecar runs in `agentflow-data`, the Garage rule
  admits only `agentflow-local` app-pod identities, and closing that admission before
  production is a separate task. The `Last Failed WAL` stamp
  in `cnpg status` is a display lag from the mismatch window, not an actual failure.
- Retention is applied by the plugin (every ~30 minutes by default); on-demand `Backup` /
  `ScheduledBackup` resources use `method: plugin`.

**6. Services and access (internal, read/write/read-only).**

CNPG-managed Services, all ClusterIP, no public ingress/NodePort:

- `agentflow-rw` — the app and migration Job connect here (primary).
- `agentflow-ro` — read-only off-load from replicas (ha-test only; absent in single-instance).
- `agentflow-r` — any instance (optional; used by the ha-test overlay for read-only workloads).

The app connects over `rw`; read-only off-load must not be used by the migration Job or by any
transaction that writes. The app chart's `networkPolicy.gateways` (`dependencies`) records the
`postgres` destination; in the split namespace, `dependencies.postgres.namespace: agentflow-data`
is set and the egress rules name the namespace. The NetworkPolicy is bounded to (namespace, port
5432) — no arbitrary external host, no ipBlock.

**7. Bootstrap, roles and database.**

`initdb` bootstrap. Convention (not re-invented): database `agentflow`, owner `agentflow`
(least-privilege application role). The operator generates the `postgres` superuser secret; it is
never shared with the app or the migration Job. PostgreSQL's `postgres` user and database are
never deleted or renamed — the operator requires them for peer-authenticated administrative
work. Additional roles (e.g. a dedicated `agentflow_migration` role if the app role is tightened
later) are created via `postInitSQL` after the bootstrap, not via a hand `CREATE ROLE`.

**8. Secrets.**

- The `<cluster>-app` secret (owner password) — the app and migration Job reference it by name;
  never in Git, ConfigMaps, values or logs.
- The superuser secret — auto-provisioned by the operator; never referenced by the app.
- Backup credentials — `ObjectStore` references an S3-credential Secret (`AWS_ACCESS_KEY_ID` /
  `AWS_SECRET_ACCESS_KEY`, or plugin-specific keys); never in Git. The backup credential is
  **distinct** from app credentials and carries only the S3 operations the plugin needs
  (`PutObject`/`GetObject`/`DeleteObject`/`ListBucket`), not a superuser or an app role.

**9. Installation and rollout order.**

```text
1. CNPG Operator in cnpg-system (helm install)
2. cert-manager (prerequisite for the backup plugin, when the plugin is used)
3. ObjectStore + backup credential Secret (data namespace, plugin path only)
4. Cluster CR (data namespace) — instances × size; Ready and bootstrap complete
5. Database/bootstrap roles + migration Job (app release namespace) — Flyway
6. API / Workers (app release namespace) — after the migration Job is complete
```

1 → 2 → 3 → 4 is a strict ordering: the cluster must be Ready and bootstrapped **before** the
migration Job is allowed to run, and the migration Job completes **before** the workloads that
need the new schema roll out. A single `agentflow-data` release owns the cluster lifecycle; an
ordinary app rollback never touches it.

## Alternatives considered

1. **Hand-rolled StatefulSet + PVC + Service (no operator).** Full control, but the cluster must
   be managed by hand for TLS rotation, replication, failover, storage lifecycle, backup/WAL/PITR
   and restore — exactly the surface the stack table fixed CNPG to cover. Rejected.
2. **A third-party PostgreSQL Helm chart (e.g. a community one).** Plausible, but the operator's
   reconciliation/failover/cert-renewal story is not reproduced; the plan fixed CNPG; rejected.
3. **CNPG `minimal` image + ImageVolume extensions.** Lighter and honest about the extension
   path, but requires Kubernetes 1.33+ (gate) / 1.35+ (default), containerd ≥ 2.1.0 / CRI-O ≥ 1.31
   and the official extension image — all prerequisites unverified on the local kind cluster today.
   Retained as a documented alternative, not the default. The `standard` image (baked pgvector +
   PGAudit + failover slots + all locales + JIT) is the chosen default.
4. **Native in-core `barmanObjectStore`.** Deprecated since 1.26; 1.31 is the last release with
   native support (removed in 1.32). Building new clusters on it contradicts the operator's own
   lifecycle. Rejected.
5. **Garage as the backup target right now.** Tempting (it is already the app's object store)
   but unverified for the plugin's S3 operations and unrestricted for retention. Rejected until
   the separate S3 compatibility test is green; the local single-instance profile has no backup
   in the meantime — a documented limitation, not a silent guarantee.
6. **HA in the default profile (`instances: 3`).** Mirrors production-like thinking but is
   dishonest for a local kind profile: it doubles the local resources, adds replication/failover
   machinery to every demo, and bakes the demo into a non-demo claim. Rejected for the default;
   kept as the opt-in `ha-test` overlay.
7. **One release namespace (app + database together).** Simpler render, but violates the plan's
   "separate infrastructure release/namespace" gate, makes app rollback touch stateful resources,
   and breaks Argo CD wave ordering. Rejected.
8. **TLS disabled / plain HTTP for the database.** CNPG always issues and rotates TLS; disabling it
   (or overriding the cert) is an anti-pattern and loses replication verification. Rejected.
   TLS stays on; the local app profile trusts the operator-generated self-signed CA.

## Consequences

- **Positive:** a single source of truth that is managed, not hand-held; the app chart stays
  stateless and the database lifecycle lives in its own release/namespace; TLS renewal,
  replication, failover, PVC management and the backup/restore path are all operator-driven;
  the local demo profile is a fast, verifiable, pinned database; the HA path is a real
  (opt-in) overlay instead of a pretend HA.
- **Negative / operational:**
  - The local single-instance profile is **not HA** and gives no survivability guarantee: a pod
    restart loses the primary and the app is down (fail-closed, never a silent fallback).
  - The single-instance profile has **no PITR, no backup and no retention** until the backup
    target gate (Garage compatibility test) is green — this is an accepted, documented limitation
    and is not hidden anywhere in the docs.
  - The standard image is larger than the minimal one (~400 MB) — the price for a stable
    pgvector/JIT/locales baseline.
  - cert-manager is a new prerequisite for the plugin path; it is recorded and installed
    explicitly, never left implicit.
  - The kind cluster remains a single control-plane node, kindnet-enforced, plain HTTP at the
    ingress layer — the local profile remains a local profile and is never presented as
    production.
  - The plugin path requires the operator to support CNPG-I plugins (≥ 1.26) — the pinned
    chart (1.30.2) does.
- **Follow-ups:**
  - S15-xx deployment tasks (after this ADR, in the kind cluster and GitOps): install the
    operator, deploy the Cluster (default single-instance + the `ha-test` overlay), verify the
    pgvector extension (presence + version), deploy the migration Job (enabled in
    `values-local.yaml`), and wire the app's postgres dependency (`dependencies.postgres.namespace`).
  - A restore drill — the `recovery` bootstrap path — is a planned task of the same class as
    `S15-24`/`S15-25` (Garage backup/restore), executed against the `ha-test` overlay.
  - The exact StorageClass (the kind default), per-instance PVC size and the operator/plugin
    values are recorded in the deployment/configuration reference (`docs/deployment/`).
  - The Garage S3 compatibility test and the backup-target decision (plugin + Garage) is a
    separate task before the backup path is enabled.
