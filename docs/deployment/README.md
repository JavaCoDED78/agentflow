# AgentFlow deployment guide

> **Status:** Accepted
> **Owner:** engineering
> **Task:** `S15-19`
> **Upstream reference:** `AGENTFLOW_ARCHITECTURE_AND_PLAN.md` (Sprint 15, `S15-19`) ·
> `docs/runbooks/deployment.md` (S15-18) · `infra/helm/README.md` · `infra/compose/docker-compose.yml`
> **Purpose:** the entry point to deploying and running AgentFlow — Compose profiles, the Helm
> chart, the API / workflow-worker / ingestion-worker roles, the required environment/config keys,
> the secret references, the migration Job, probes, resource budgets, rollout/rollback and upgrade
> order, local URLs and verification. It is the onboarding document; the operator procedure
> (image update, migration ordering, rollback limitations, forward fixes, never-do list) lives in
> the [deployment/upgrade runbook](../runbooks/deployment.md) — read it before touching a release.

---

## The three deployment surfaces

| Surface | What it is | Where it is | When it is used |
|---|---|---|---|
| **Compose profiles** | Local infrastructure stack (PostgreSQL+pgvector, Redis, Garage, Kafka, Keycloak, Ollama, observability) | `infra/compose/docker-compose.yml` | Local development and verification — `core` for the minimum, `full` for everything |
| **Kubernetes (Helm)** | The one image rendered as three role Deployments + a migration Job + an API-only Ingress; plus the demo-cluster Redis, Keycloak and Garage charts (S15-20, S15-21, S15-22) | `infra/helm/agentflow/`, `infra/helm/redis/`, `infra/helm/keycloak/`, `infra/helm/garage/` | The local kind cluster (`agentflow-local`) and the demo/prod-like profiles |
| **GitOps (Argo CD)** | The desired-state manifests for the local profile — one least-privilege `AppProject` + one pinned `Application` | `infra/argocd/` | Manifests only today — no Argo CD instance is installed or synced (S15-14) |

The chart ships **one image** built from `infra/docker/Dockerfile` (multi-stage, non-root uid 10001,
read-only rootfs + `/app/tmp` emptyDir, `-XX:MaxRAMPercentage=50.0`). The three roles are the
same artifact with different `@ConditionalOnProperty` flags — see [Roles](#roles--one-image-three-deployments) below.

There is no CI release pipeline in this repository yet: the release gate is the script
`scripts/smoke-k8s.sh` (S15-17), which blocks a broken release with diagnostics. The chart is
stateless — it never renders a `PersistentVolumeClaim`, no `StatefulSet`, no `volumeClaimTemplates`;
the data plane (PostgreSQL, Kafka, Redis, Garage, Keycloak) is external to the chart and is never
rendered by it.

## Topology at a glance

The Kubernetes deployment topology as committed in `infra/helm/`, `infra/postgresql/` and
`infra/kafka/`: one image rendered as three role Deployments plus one migration Job in the release
namespace; the Ingress is the chart's only external surface and routes the API Service only — the
workers carry no Service and no Ingress. The data plane is external to the app chart: CloudNativePG
PostgreSQL and Strimzi Kafka in dedicated namespaces; Redis, Keycloak and Garage run as sibling
charts in the release namespace. Every drawn edge is a rendered NetworkPolicy egress destination
(deny-all ingress by default) or a runtime flow in code.

```mermaid
flowchart TB
    user["User / API client"]

    subgraph rel["Release namespace agentflow-local — app chart + Redis / Keycloak / Garage sibling charts"]
        ingress["Ingress — the chart's ONLY external surface,<br/>routing the API Service only. Disabled on the local kind<br/>cluster (no controller): the demo reaches the API via<br/>kubectl port-forward"]
        api["Deployment api<br/>+ ClusterIP Service :8080 — no consumer flags"]
        ww["Deployment workflow-worker<br/>step loop + lease recovery · DB-polling run drive<br/>NO Service, NO Ingress · no in-app Kafka consumer (S16-26)"]
        iw["Deployment ingestion-worker<br/>ingestion consumer · NO Service, NO Ingress"]
        job["Job migrations — pre-install/pre-upgrade hook,<br/>same image (FlywayMigrate) · never a per-replica step"]
        redis["Redis 8.10.2 (chart) :6379"]
        kc["Keycloak 26.8.2 (chart) :8080 — token issuer"]
        garage["Garage v2.4.1 (chart) :3900 — S3 API"]
    end

    subgraph pgns["Namespace agentflow-data"]
        pg["PostgreSQL 18 — CloudNativePG Cluster :5432<br/>TLS verify-full via the agentflow-rw Service"]
    end

    subgraph kdns["Namespace agentflow-kafka"]
        kafka["Kafka 4.3.1 — Strimzi KRaft :9093<br/>TLS + SCRAM-SHA-512 · no external listener"]
    end

    user -->|"prod-like profile: TLS at the controller"| ingress
    ingress --> api
    api -->|"5432"| pg
    api -->|"6379"| redis
    api -->|"8080"| kc
    api -->|"3900"| garage
    api -.->|"outbox publish — the only publisher; OFF in the local demo render"| kafka
    ww --> pg
    ww --> redis
    ww --> garage
    iw --> pg
    iw --> redis
    iw --> garage
    iw -->|"9093 — consumes agentflow.document.ingestion-requested.v1"| kafka
    job -->|"5432 — migrator credentials"| pg
```

Notes on the diagram's honesty markings:

- The workflow Kafka topics are a **declared surface with no in-app consumer** — the workflow-worker
  drives runs by database polling (`WorkflowWorker.pollOnce` → `findClaimableRuns`); the correction
  record is [`../architecture/kafka-topics.md`](../architecture/kafka-topics.md) (S16-26/S16-28).
  The ingestion-worker is the one in-app Kafka consumer
  (`DocumentIndexingWorker`, topic `agentflow.document.ingestion-requested.v1`).
- The outbox publisher runs in the **api role only** in a kafka-wired profile (the worker roles pin
  it off); the local demo render keeps the producer off entirely (`values-local.yaml`).
- Every workload carries a NetworkPolicy: deny-all ingress by default; egress bounded to the
  declared destinations — PostgreSQL 5432 (all workloads incl. the Job), Redis 6379, Kafka 9093 and
  Garage 3900 (the three roles), Keycloak 8080 (the api role only), DNS 53.

The local Compose stack (the profile table below) is the same data plane as containers on the
developer host — six profiles: `core`, `messaging`, `identity`, `ai-local`, `observability`, `full`.
The application itself is **not** a Compose service: it runs on the host via `bootRun` (the
clean-room script [`scripts/clean-room-compose.sh`](../../scripts/clean-room-compose.sh) prints the
exact command and only waits for the app), and the observability stack is Compose-only — the
Kubernetes clean-room runner [`scripts/clean-room-k8s.sh`](../../scripts/clean-room-k8s.sh) deploys
no Prometheus/Grafana/Loki/Tempo.

## Compose profiles (local development)

`infra/compose/docker-compose.yml` groups services into Compose profiles. Images are pinned to
immutable tags, never `latest`. Secrets are never committed — the file carries local-only defaults
(`POSTGRES_PASSWORD=agentflow-dev`, `KEYCLOAK_ADMIN_PASSWORD=admin`, Garage default keys, etc.) that
are **local-dev only** and must be overridden through the git-ignored `.env`
(`.env.example` holds placeholders only).

| Profile | Services | Host ports (default) |
|---|---|---|
| `core` | PostgreSQL+pgvector 0.8.6-pg18, Redis 8.10.2, Garage v2.4.1 | `5432` (PostgreSQL), `6379` (Redis), `3900` (Garage S3 API) |
| `messaging` | Kafka 4.3.1 (KRaft) + kafka-exporter + kafka-jmx-exporter (internal-only) | `9092` |
| `identity` | Keycloak 26.8.2 (realm import from Git) | `8083` |
| `ai-local` | Ollama 0.40.6 | `11434` |
| `observability` | grafana/otel-lgtm (pinned digest), otel-collector, loki, tempo, prometheus, postgres-exporter (internal-only) | `3000` (Grafana), `4317`/`4318` (OTLP gRPC/HTTP), `13133` (collector health), `3100` (Loki), `3200` (Tempo), `9090` (Prometheus) |
| `full` | every service above | as above |

The `messaging` and `full` profiles need a one-time `KAFKA_CLUSTER_ID` — the local
`infra/compose/.env` provides it (the compose `kafka` service fails fast without it).

```bash
docker compose --file infra/compose/docker-compose.yml --profile core up -d
docker compose --file infra/compose/docker-compose.yml --profile core down        # keep volumes
docker compose --file infra/compose/docker-compose.yml --profile full up -d       # everything
```

The Sprint 1 smoke test (`scripts/smoke-local.sh`) starts a profile, waits for every service to
become `healthy` through its healthcheck, probes the Garage S3 endpoint from the Compose network
(a `403` is the expected pass shape — the bucket is private) and tears the stack down.

## Roles — one image, three Deployments

| Role | Container env (flags) | Consumes | Exposed | Default replicas | Budget (request / limit) |
|---|---|---|---|---|---|
| `api` | (none) | nothing — no worker topics | ClusterIP Service `:8080` | 1 | `250m / 512Mi` → `1000m / 1Gi` |
| `workflow-worker` | `AGENTFLOW_WORKER_LOOP_ENABLED=true` + `AGENTFLOW_WORKER_RECOVERY_ENABLED=true` | nothing — DB-polling run drive, no in-app Kafka consumer (S16-26) | no Service, no ingress | 1 | `250m / 512Mi` → `1000m / 1Gi` |
| `ingestion-worker` | `AGENTFLOW_WORKER_INGESTION_LOOP_ENABLED=true` | `agentflow.document.ingestion-requested.v1` | no Service, no ingress | 1 | `250m / 768Mi` → `1000m / 1.5Gi` |

The API never starts a consumer (no flags); the workers never expose a Service or an Ingress — only
kubelet probes. One image, one image tag, independent `roles.<role>.replicaCount` scaling.

The workflow-worker scale-out is verified live on the local kind cluster (S15-16 — 2 replicas,
mid-flight restart, fencing/inbox/uniqueness); autoscaling is not implemented yet.

## Helm — the values surface

The chart (`infra/helm/agentflow/`, `helm lint`-validated by `values.schema.json` — a missing,
extra or mistyped key fails the gate) renders: three role Deployments (one per enabled role) from
one image, one ClusterIP Service for the API only, one ConfigMap (non-secret config), one
least-privilege ServiceAccount per role (+ one for the migration Job), one NetworkPolicy per
workload (+ one for the Job), one controlled migration Job and one Ingress publishing **only** the
API. See `infra/helm/README.md` for the full reference.

Key values blocks:

| Block | Purpose |
|---|---|
| `image` | `repository`/`tag` (required); `digest` (optional sha256 pin — wins over the tag); `pullPolicy` (default `IfNotPresent`); `pullSecrets` (e.g. registry credentials — **names only**) |
| `roles.<role>` | `enabled`, `replicaCount` (1–50), `env` (the role flags), `secretRefs` (per-role `{name, optional}`), `resources` (required — `requests`/`limits`) |
| `serviceAccount` | `create: true` (default) — one SA per role, token never auto-mounted, no RBAC. `create: false` renders no SA manifests and the workloads reference the pre-created per-role names |
| `podSecurityContext` / `containerSecurityContext` | Pod: `runAsNonRoot` (uid 10001, `fsGroup` 10001, `seccompProfile: RuntimeDefault`); container: `allowPrivilegeEscalation: false`, `readOnlyRootFilesystem: true`, `capabilities.drop: [ALL]` |
| `service` | The API's ClusterIP Service — `port: 8080`, `targetPort: http` |
| `configMap` | Shared non-secret config (`SPRING_PROFILES_ACTIVE=kubernetes`, `AGENTFLOW_DEPLOYMENT_ENVIRONMENT=kubernetes`) — credentials never ride in here |
| `probes` | `startup` / `readiness` / `liveness` — httpGet against the actuator health groups (see [Probes](#probes--process-level-only)) |
| `migrations` | The controlled Job — `enabled`, `secretRef` (name-only), `backoffLimit`, `activeDeadlineSeconds`, `ttlSecondsAfterFinished`, `resources` |
| `ingress` | The one external surface — `enabled`, `className`, `annotations`, `hosts[]`, `tls` (name-only cert reference) |
| `networkPolicy` | `enabled`, `dns`, `ingress.allowedFrom` (null = deny-all ingress), `egress.destinations[]` (`{name, ports, roles, podSelector?}`, additive) |
| `nameOverride` / `fullnameOverride` | Name-override knobs — empty = deterministic `fullname` |

**Secrets are never in values** — only name-only references. `roles.<role>.secretRefs[]` carries
`{name, optional}` per role (a compromised or mis-scoped role can never see another role's
credentials); the migration Job reads its own name-only `migrations.secretRef`. A production
profile would give each role its own Secret via its own ref — never a shared one.

## PostgreSQL — the demo-cluster database

The app chart never renders a database. The demo cluster's database is a CloudNativePG `Cluster` in the dedicated
`agentflow-data` namespace (S15-27/S15-28, ADR-028) — one single-instance profile (`cluster-local.yaml`,
non-HA by design, fail-closed) plus a 3-instance `ha-test` overlay for failover drills. The app connects over the
read-write Service `agentflow-rw` with TLS `verify-full`; the app-side contract is
[`postgresql.md`](postgresql.md).

| Surface | Where |
|---|---|
| Contract + capacity, parameters, reclaim/retention | [`infra/postgresql/cluster/README.md`](../../infra/postgresql/cluster/README.md) |
| App-side connection (host, TLS, pool budget, readiness) | [`postgresql.md`](postgresql.md) |
| Configuration reference (table + parameters) | [`configuration.md`](configuration.md) |
| **Everyday operations** — status, primary/replica, connections, WAL/backup, events, capacity, scale change, maintenance window, restore drill, troubleshooting | [`../runbooks/postgresql-operations.md`](../runbooks/postgresql-operations.md) (S15-35) |
| **Changes** — operator upgrade, minor update, major upgrade (pre-backup / extension gate / rehearsal / validation / rollback) | [`../runbooks/postgresql-upgrade.md`](../runbooks/postgresql-upgrade.md) (S15-35) |
| Backup / retention / restore drills | [`../runbooks/postgresql-backup-restore.md`](../runbooks/postgresql-backup-restore.md) |

The operator is installed separately from the Helm chart (`infra/postgresql/operator/`, S15-26) — a chart upgrade
never touches the database, and a database upgrade never touches the chart.

## Kafka — the event transport (Strimzi)

The app chart never renders Kafka infrastructure. On the Kubernetes profile the event transport is a
Strimzi-managed KRaft cluster (no ZooKeeper) in the dedicated `agentflow-kafka` namespace, with the
operator in `strimzi-system` (ADR-030): one internal TLS listener on 9093 with SCRAM-SHA-512 client
auth + deny-by-default ACL, no external listener/Ingress/NodePort/LoadBalancer anywhere, topics and
users as declared CRs (GitOps is the only write path), broker PVCs protected from prune. The full
reference is [`../architecture/kafka-kubernetes.md`](../architecture/kafka-kubernetes.md) — topologies
(`local`/`ha-test`/`prod-like`), version pins, the access matrix, storage, monitoring, the DR policy
and the honest non-claims (§10).

| Surface | Where |
|---|---|
| Architecture + the clean-deployment runbook (empty kind cluster → verified stack, §11) | [`../architecture/kafka-kubernetes.md`](../architecture/kafka-kubernetes.md) |
| Operator install (pinned chart 1.3.1, `strimzi-system`) | [`infra/kafka/operator/README.md`](../../infra/kafka/operator/README.md) |
| Cluster CR, node pools, storage, durability | [`infra/kafka/cluster/README.md`](../../infra/kafka/cluster/README.md) |
| App-side client wiring (the chart `kafka` block, the mirrors, the truststore) | [`configuration.md`](configuration.md) — "Kafka client wiring" |
| **Everyday operations** — alert diagnostics (Compose + Kubernetes), safe `kubectl`/`kafka-*` commands, consumer lag, rebalance, broker/controller health, secret rotation | [`../runbooks/kafka-operations.md`](../runbooks/kafka-operations.md) (S15-47, extended by S15-53) |
| Disaster recovery / replay | [`../runbooks/kafka-recovery.md`](../runbooks/kafka-recovery.md) (S15-50) |
| Upgrades (operator/CRD → Kafka version → brokers, the compatibility matrix) | [`../runbooks/kafka-upgrade.md`](../runbooks/kafka-upgrade.md) (S15-51) |
| Promotion smoke gate + provisioning | `scripts/k8s/kafka-smoke.sh` (S15-48); mirrors: `scripts/kafka-provision-k8s.sh` (S15-44) |

The demo render keeps the app-side publisher **off** (`values-local.yaml`:
`AGENTFLOW_KAFKA_PRODUCER_ENABLED: "false"` — the demo render proves the pod contract and the
rollout procedure, never a live message flow); the kind cluster itself runs the broker stack, and
wiring a release to it is the opt-in procedure in `configuration.md` ("Kafka client wiring") + §11
step 8 of the architecture doc.

## Required environment and config keys

The app reads **typed `@ConfigurationProperties`** (validated at startup — a missing required value
fails boot with a clear message, never a silent default) plus environment variables. The full,
per-environment reference — Compose/local, Kubernetes (ConfigMap/Secret), the Helm values
surface — is in [`configuration.md`](configuration.md). The essentials:

| Key | Where | Required | Notes |
|---|---|---|---|
| `SPRING_PROFILES_ACTIVE` | ConfigMap | yes (chart sets `kubernetes`) | Selects the `kubernetes` profile |
| `AGENTFLOW_DEPLOYMENT_ENVIRONMENT` | ConfigMap | yes (chart sets `kubernetes`) | Telemetry/env tagging |
| `AGENTFLOW_KEYCLOAK_ISSUER_URI` | ConfigMap (local overlay) | **yes, no default** | The realm URL that signs tokens — missing → boot fails loudly |
| `AGENTFLOW_REDIS_PASSWORD` | Secret | **yes, no default** | Redis auth — missing → boot fails loudly |
| `AGENTFLOW_KAFKA_BOOTSTRAP` | ConfigMap or Secret | no (default `kafka:9092`) | The Kafka bootstrap server (the chart's egress rule covers `9092`) |
| `AGENTFLOW_REDIS_HOST` / `AGENTFLOW_REDIS_PORT` | ConfigMap | no (default `redis` / `6379`) | The Redis service DNS |
| `FLYWAY_URL` / `FLYWAY_USERNAME` / `FLYWAY_PASSWORD` | Secret (`migrations.secretRef`) | required **for the Job** | A missing one → the Job exits `2` with the exact missing-key message |
| `AGENTFLOW_DB_*` | env | no | The typed PostgreSQL contract — the chart is not a database: `enabled` defaults off, so the app boots and passes readiness with no database; the pool and its `HikariPool` metrics activate when `agentflow.database.enabled=true` (the migrations/runtime secrets carry the credentials) |

**Secrets never live in Git, values, ConfigMap, logs, metrics or traces.** The kubernetes profile
carries no secret default: a missing `AGENTFLOW_KEYCLOAK_ISSUER_URI` or `AGENTFLOW_REDIS_PASSWORD`
fails boot loudly, by design.

## Migrations Job

One controlled, one-shot migration step per release — **never on application startup, never per
replica**, and never in the app itself (`spring.flyway.enabled=false` pins it out of the startup
path). The chart renders a `batch/v1` Job (`<release>-migrations`):

- **Hook contract** — `pre-install,pre-upgrade`, `hook-weight: "-10"` (runs **before** any
  Deployment is created or updated), `hook-delete-policy: before-hook-creation` (the old Job is
  deleted before the new one is created — upgrades never leave stale finished Jobs).
- **Bounded** — `backoffLimit: 2`, `activeDeadlineSeconds: 600`, `ttlSecondsAfterFinished: 86400`
  (schema-validated: `backoffLimit` 0–10, `activeDeadlineSeconds` 1–3600, `ttlSecondsAfterFinished` ≥ 1).
- **Command** — the in-repo `com.example.agentflow.tooling.FlywayMigrate` entry point with the
  same image, the same non-root / read-only-rootfs contract and the same tmpfs mount as the
  Deployments; the `command:` overrides the image entrypoint, so a migration never boots the HTTP
  service. Exit `1` = migration failed (wrong credentials, unreachable database, checksum mismatch);
  exit `2` = missing `FLYWAY_*` connection. Both are visible in the pod log and in
  `kubectl get jobs -n <ns>`.
- **Secret** — `migrations.secretRef` (name-only) wires the Secret carrying `FLYWAY_URL` /
  `FLYWAY_USERNAME` / `FLYWAY_PASSWORD`; leave the key absent and the Job renders with no `envFrom`
  secret and fails loudly at runtime with the missing-key message instead of booting against a
  missing database. The Job is **self-sufficient** (S15-31): the envFrom carries only the
  secret — never the app ConfigMap (which is not guaranteed to exist at `pre-install` time).
- **ServiceAccount hook** — the migrations SA (`<release>-migrations`) is rendered as a
  `pre-install,pre-upgrade` hook (`hook-weight: "-20"`) so the SA exists before the Job
  (`hook-weight: "-10"`) starts — without it the Job would hang the release with
  `ServiceAccount "<release>-migrations" not found`.
- A **failed migration aborts the rollout** — the hook fails and `helm upgrade` fails, the
  Deployments are not updated, and the release stays on its previous revision. Do not bypass it
  (`--skip-hooks`, `migrations.enabled: false` in an override, deleting the Job).

The local overlay (`values-local.yaml`) **enables** the Job (`migrations.enabled: true`) plus the
`agentflow-migrator-credentials` secretRef, wired against the read-write Service with TLS
verification (`AGENTFLOW_DB_TLS_VERIFY_FULL=true`, the read-only CA mount) — the local demo
carries a real database (S15-31). A migration that fails partway is never rolled back — Flyway is
forward-only; a broken release with an already-migrated schema is a **forward fix**, not a rollback
(see the runbook).

## Probes — process-level only

Startup, readiness and liveness are **process-level**, never provider-dependent (S15-08). They hit
the app's availability-probes auto-configuration — the process-level `livenessState`/`readinessState`
indicators — never any external provider, so a transient outage of Redis / Garage / Keycloak never
restarts an otherwise healthy pod:

| Probe | Path | Initial delay | Period | Timeout | Failure threshold |
|---|---|---|---|---|---|
| Startup | `/actuator/health/liveness` | 10 s | 5 s | 3 s | 30 |
| Readiness | `/actuator/health/readiness` | 5 s | 5 s | 3 s | 3 |
| Liveness | `/actuator/health/liveness` | 15 s | 10 s | 3 s | 3 |

The bare `/actuator/health` aggregate and the non-critical `/actuator/health/cache` group
(Redis) are **operator observations**, not pod re-routing signals — they report DOWN while the
probes stay UP.

## Resource budgets

Every role carries a `resources` block (`S15-07` — the schema makes it required and validates the
shape; a role that forgets its budget fails `helm lint`). The budgets are starting envelopes, not
SLOs — re-tune them from real measurements:

| Role | Request | Limit | Notes |
|---|---|---|---|
| `api` | `250m / 512Mi` | `1000m / 1Gi` | Same binary as workflow-worker — measured envelope (S14-14) |
| `workflow-worker` | `250m / 512Mi` | `1000m / 1Gi` | Same envelope |
| `ingestion-worker` | `250m / 768Mi` | `1000m / 1.5Gi` | Headroom — Tika/PDFBox not measured yet |
| migrations Job | `250m / 512Mi` | `1000m / 1Gi` | Same envelope as the api role |

Heap sizing is the image's contract: `-XX:MaxRAMPercentage=50.0` (pinned in `infra/docker/Dockerfile`),
so the heap max tracks the container memory limit — a 1 Gi limit ⇒ 512 MiB heap max; the remaining
~50 % covers the JDK, Tomcat, off-heap buffers, threads and `/app/tmp`.

## Rollout, rollback and upgrade order

The release is a deliberate event, not a `helm status: deployed` read-out. The full operator
procedure — image update, the kind-node image load pitfall, migration ordering, rollback
limitations (it does **not** reverse migrations, restore data or un-sync Argo CD), forward fixes
and the never-do list — is the [deployment/upgrade runbook](../runbooks/deployment.md)
(S15-18, verified live: baseline → tag bump → failed re-roll → rollback).

The order, summarized:

1. **Pre-flight** — the cluster is up (`bash scripts/kind-cluster.sh status`), the image is tagged
   or digest-pinned, the secrets the release needs exist out of band (name only), the smoke gate
   is present (`bash scripts/smoke-k8s.sh --help`).
2. **Image update** — `docker tag` → `kind load docker-image agentflow:<tag> --name agentflow-local`
   (kind only — a host-side retag does not reach the node) → `helm upgrade agentflow infra/helm/agentflow -n agentflow-local -f infra/helm/agentflow/values-local.yaml --set image.tag=<tag>`.
3. **Verify in order** — `kubectl rollout status` on all three Deployments → `bash scripts/smoke-k8s.sh`
   (PASS with zero failed checks). A stale replica set still serving + a green Helm report is a
   **failed release**, never a healthy one — only readiness + the gate discriminate.
4. **Rollback** — only when the release failed and the previous revision is known good:
   `helm rollback agentflow <revision> -n agentflow-local`, then re-verify the same way.
   On an Argo CD-managed release, the correction is a **commit + sync** — Argo CD re-applies the
   desired state and silently reverts an out-of-band rollback.
5. **Forward fix** — when the release is healthy but the schema moved or behaviour is wrong: fix
   the cause → retag → `kind load` → upgrade → rollout status → smoke. Never roll back the schema.

GitOps (S15-14, manifests only): apply order is namespace `argocd` → `agentflow-project.yaml` →
`agentflow-local.yaml` → verify (`kubectl -n argocd get applications agentflow-local -w`). No Argo CD
instance exists in the local demo cluster — the manifests are statically gated
(`bash scripts/check-argocd-gitops.sh`), never live-synced.

## Local URLs

Local `bootRun` (`--spring.profiles.active=local`) and compose profiles:

| Surface | URL / host:port | Notes |
|---|---|---|
| API | `http://localhost:8080` | `bootRun` only — the Compose stack ships no app service; `/api/v1` — authenticated |
| PostgreSQL | `localhost:5432` | `core` profile |
| Redis | `localhost:6379` | `core` profile — cache/rate-limit only |
| Garage S3 API | `localhost:3900` | `core` profile — private bucket (`agentflow`), never a public URL |
| Kafka | `localhost:9092` | `messaging`/`full` — KRaft |
| Keycloak | `http://localhost:8083` | `identity`/`full` — realm `agentflow`, admin console at `/admin` (local dev only) |
| Ollama | `http://localhost:11434` | `ai-local`/`full` |
| Grafana | `http://localhost:3000` | `observability`/`full` — datasources from Git |
| Prometheus | `http://localhost:9090` | `observability`/`full` |
| Loki | `http://localhost:3100` | `observability`/`full` |
| Tempo | `http://localhost:3200` | `observability`/`full` |
| OTLP (collector) | `localhost:4317` (gRPC) / `localhost:4318` (HTTP) | `observability`/`full` — app exports here |

Local kind cluster (`agentflow-local`) — no ingress controller by design, no TLS, plain HTTP:

| Surface | Command | Notes |
|---|---|---|
| API | `kubectl port-forward svc/agentflow-agentflow 8080:8080 -n agentflow-local` → `http://localhost:8080` | Unauthenticated → `401` (the secured chain); authenticated → `403` on a role-less m2m token (the realm-convergence follow-up is documented in the devlog) |
| Keycloak token endpoint | `kubectl port-forward` to the Keycloak Service (S15-21's chart, `infra/helm/keycloak`) | Local demo only — the Keycloak token endpoint is the one documented exception to "only the API"; never an admin console route; the Keycloak chart never renders an Ingress by default (a prod-like profile renders only token/discovery/JWKS) |
| Kafka (in-cluster only) | `agentflow-kafka-kafka-bootstrap.agentflow-kafka.svc:9093` — from inside the cluster | TLS + SCRAM-SHA-512, no external listener — no URL/NodePort by design; the operator diagnostics go through the metrics Service + the committed drill pattern (`../runbooks/kafka-operations.md`) |

## Verification from a clean checkout

Every command in this guide is runnable — the Helm gates and the Compose validation run without a
cluster, and the smoke gate runs against the live cluster:

```bash
# The Helm render gates (no cluster needed) — lint + template + the secret/ingress/SA/networkPolicy/keycloak/garage gates
helm lint infra/helm/agentflow -f infra/helm/agentflow/values-local.yaml
helm template agentflow infra/helm/agentflow -f infra/helm/agentflow/values-local.yaml > /dev/null
bash scripts/check-helm-secrets.sh
bash scripts/check-helm-ingress.sh
bash scripts/check-helm-service-accounts.sh
bash scripts/check-helm-network-policies.sh
helm lint infra/helm/keycloak && bash scripts/check-helm-keycloak.sh
helm lint infra/helm/garage && bash scripts/check-helm-garage.sh

# The Compose validation (no stack needed)
docker compose --file infra/compose/docker-compose.yml --profile core config --quiet

# The live smoke gate (the release's last word) — kubectl + the cluster
bash scripts/smoke-k8s.sh
```

The Compose-side clean-room counterpart — the from-wipe chain (wipe → bring-up → smoke → migrations → seeding → model → app → happy path) — is the S16-07 gate recorded in [`docs/testing/compose-clean-room-report.md`](../testing/compose-clean-room-report.md).

The local kind cluster (`agentflow-local`) is the one live environment: create it with
`bash scripts/kind-cluster.sh up` (S15-04 — single control-plane node, digest-pinned, cgroup v2
required), then the full deploy is the [runbook](../runbooks/deployment.md) path: install the
Secret out of band → `helm upgrade` (the pre-upgrade hook runs the migration Job) → readiness →
smoke.

## Fresh-cluster deployment (clean room)

The first deploy from an EMPTY host — wipe → cluster → data platform → Kafka → infra charts →
image → app release → smoke → diagnostics — is the S16-08 gate: the procedure is the
[Kubernetes clean-room runbook](../runbooks/kubernetes-clean-room.md), the runner is
`scripts/clean-room-k8s.sh` (a strict clean-room run requires `--wipe`), and the live-run
record is `docs/testing/kubernetes-clean-room-report.md`. The Compose-side counterpart is the S16-07 gate above.

## References

- [`../runbooks/deployment.md`](../runbooks/deployment.md) — the deployment/upgrade runbook (S15-18): image update, migration ordering, rollback limitations, forward fixes, never-do list
- [`configuration.md`](configuration.md) — the full configuration reference: required keys, defaults, secret fields, Helm values surface
- [`release.md`](release.md) — the release-tag procedure (S16-16): tag, immutable image build, pinned-trivy SBOM, the manifest record, the build-after-merge sequencing
- [`infra/helm/README.md`](../../infra/helm/README.md) — the chart contract: roles, budgets, probes, secrets, ingress, service accounts, network policies, the migration Job
- [`infra/helm/keycloak/README.md`](../../infra/helm/keycloak/README.md) — the demo-cluster Keycloak chart contract (S15-21): the realm import, the Secret surface, the NetworkPolicy, the prod-like escape hatch
- [`infra/helm/garage/README.md`](../../infra/helm/garage/README.md) — the demo-cluster Garage chart contract (S15-22): the single-node profile, the PVC envelopes, the probes, the Secret-name-only reference, the NetworkPolicy
- [`infra/argocd/README.md`](../../infra/argocd/README.md) — the GitOps manifests (S15-14): pins, apply order, sync safety
- [`infra/postgresql/cluster/README.md`](../../infra/postgresql/cluster/README.md) — the demo-cluster PostgreSQL Cluster contract (S15-27/S15-28): the pinned image, explicit PV/StorageClass/accessMode/size, memory budget, capacity threshold, reclaim/retention
- [`postgresql.md`](postgresql.md) — the app-side connection contract (S15-30): read-write Service DNS, TLS verify-full, the pool budget, liveness/readiness split, reconnect behavior
- [`../runbooks/postgresql-operations.md`](../runbooks/postgresql-operations.md) — the everyday operations surface (S15-35): status, primary/replica, connections, WAL/backup, events, capacity, scale change, maintenance window, restore drill, troubleshooting
- [`../runbooks/postgresql-upgrade.md`](../runbooks/postgresql-upgrade.md) — the changes surface (S15-35): operator upgrade, minor image update, major image update (pre-backup / extension gate / rehearsal / post-upgrade validation / rollback limits + forward fix), the maintenance-window checklist
- [`docs/architecture/postgresql-kubernetes.md`](../architecture/postgresql-kubernetes.md) — the CNPG architecture view (operator, version pinning, storage/resources §9)
- [`../architecture/kafka-kubernetes.md`](../architecture/kafka-kubernetes.md) — the Kafka architecture + operations reference (Strimzi, topologies, the ACL matrix, storage, monitoring, the DR policy, the clean-deployment runbook §11)
- [`../runbooks/kafka-operations.md`](../runbooks/kafka-operations.md) — the Kafka operations runbook (S15-47, extended by S15-53): diagnostics (Compose + Kubernetes), safe commands, lag/rebalance, secret rotation
- [`../runbooks/kafka-recovery.md`](../runbooks/kafka-recovery.md) / [`../runbooks/kafka-upgrade.md`](../runbooks/kafka-upgrade.md) — the Kafka DR and upgrade runbooks (S15-50, S15-51)
- [`infra/compose/README.md`](../../infra/compose/README.md) — per-service compose detail
- [`../runbooks/redis-outage.md`](../runbooks/redis-outage.md), [`../runbooks/workflow-recovery.md`](../runbooks/workflow-recovery.md) — operational runbooks the deployment surface depends on
- [`../storage/garage-s3.md`](../storage/garage-s3.md) — the Garage adapter guide (object storage)
- [`../security/secrets.md`](../security/secrets.md) — the secrets policy and the per-role secret gate
