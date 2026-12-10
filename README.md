# AgentFlow

AgentFlow is a platform for building and reliably running AI workflows with
durable state, approved tools, RAG, human approval and observability. Its core
is a small in-house durable workflow engine — it is **not** a chat wrapper
around an LLM.

This file is the entry point and project map. Detailed documentation lives in
[`docs/`](docs/) and the full architecture and 16-week backlog in
[`AGENTFLOW_ARCHITECTURE_AND_PLAN.md`](AGENTFLOW_ARCHITECTURE_AND_PLAN.md).

## Repository layout

| Path | Contents |
|---|---|
| [`apps/`](apps/) | Spring Boot artifacts (one image, several runtime roles) |
| [`infra/`](infra/) | Docker Compose, the application Dockerfile, Kubernetes/Helm, observability |
| [`contracts/`](contracts/) | OpenAPI, JSON Schema and AsyncAPI contracts |
| [`docs/`](docs/) | Architecture, ADRs, runbooks, threat model |
| [`scripts/`](scripts/) | Local smoke and helper scripts |

## Prerequisites

- **JDK 25.** The build pins the Java 25 toolchain for every module; the build
  fails explicitly if another JDK is used (see [`build.gradle.kts`](build.gradle.kts),
  plan task `S01-05`).
- **Gradle 9.8.1** via the wrapper. Always run `./gradlew`; do not rely on a
  system Gradle.

## Build

```bash
./gradlew help          # validate the build entry point
./gradlew build         # compile with the pinned Java 25 toolchain (once modules exist)
```

Gradle reproducibility (wrapper checksum + dependency locking, `S01-09`): a build
against a different dependency graph fails instead of drifting. Regenerate the
locks after any version change with `./gradlew --write-locks generateLockFiles`
and keep `./gradlew check` green.

## Formatting

Java sources are standardized with one formatter —
[Google Java Format](https://github.com/google/google-java-format), wired into
the build through the [Spotless](https://diffplug.github.io/spotless/) Gradle
plugin (`S01-10`). The `spotlessCheck` task is part of `./gradlew check`, so a
formatting violation fails the build:

```bash
./gradlew spotlessApply   # auto-format every Java source under src/ (S01-10)
./gradlew spotlessCheck   # fail the build if any source is not formatted
./gradlew check           # compile + tests + formatting gate
```

`googleJavaFormat()` enforces Google Java style — 2-space indentation, braces,
spacing and import order — and combined with
[`.editorconfig`](.editorconfig) (LF line endings, no trailing whitespace,
final newline) it standardizes indentation, imports, whitespace and line
endings. The target is every Java source under `src/` (main + test).

## Quickstart

Copy `.env.example` to `.env` for local development. `.env` is ignored by Git;
this file contains only `CHANGEME` placeholders and localhost defaults, and real
secrets are read from the environment or a secret store — never from Git
(`S01-11`).

```bash
cp .env.example .env
```

### 1. Start the base stack

The minimum runtime stack is the `core` Compose profile: PostgreSQL (+ pgvector,
FTS), Redis and Garage (S3-compatible object storage). Run it from the repo root:

```bash
docker compose --file infra/compose/docker-compose.yml --profile core up -d
```

Tear it down with `docker compose --file infra/compose/docker-compose.yml --profile core down`
(add `-v` to drop the volumes). The `full` profile (`--profile full`) starts every
service — Kafka, Keycloak, Ollama and the observability stack too. The `messaging`
profile needs a one-time `KAFKA_CLUSTER_ID`; the local `infra/compose/.env`
provides it, so `messaging`/`full` work out of the box. Per-service detail and the
remaining profiles are in [`infra/compose/README.md`](infra/compose/README.md).

### 2. Verify with the smoke test

[`scripts/smoke-local.sh`](scripts/smoke-local.sh) (`S01-20`) starts a profile,
waits for every service to become `healthy` through its compose healthcheck,
probes the Garage S3 endpoint from the Compose network (for profiles that run
Garage), prints a per-service summary and tears the stack down. It is the Sprint 1
smoke test — run it from a clean checkout:

```bash
bash scripts/smoke-local.sh                       # core, then down
bash scripts/smoke-local.sh --profile full        # all services, then down
bash scripts/smoke-local.sh --keep                # leave the stack running
bash scripts/smoke-local.sh --help
```

The container lifecycle test — the SIGTERM / graceful-shutdown gate for the hardened runtime image (API and workflow-worker roles) — is a separate, image-level check:

```bash
bash scripts/smoke-shutdown.sh                      # build + test both roles
bash scripts/smoke-shutdown.sh --image agentflow:s15-03   # reuse an image
bash scripts/smoke-shutdown.sh --help
```

### 3. Run the API

Logs are structured JSON on stdout (S01-19): every event carries
`@timestamp`, `level`, `message`, `logger_name`, `thread_name` and the `service` /
`environment` MDC values, and secret-like values (Bearer tokens, API keys,
passwords, AWS key IDs) are masked to `***`. Run the API locally with the `local`
profile for `DEBUG` logging:

```bash
./gradlew :apps:agentflow-app:bootRun --args='--spring.profiles.active=local'
```

### 4. Local Kubernetes cluster (kind)

[`kind`](https://kind.sigs.k8s.io/) (v0.33.0, pinned) is the local Kubernetes tool (`S15-04`) — the smallest option that runs on the existing Docker Desktop / Docker Engine, with no driver plumbing (`minikube` is the heavier alternative, `k3d` the other valid one). The cluster is a single control-plane node — Kubernetes 1.37.0, digest-pinned to `kindest/node:v1.37.0` — named `agentflow-local`, and is created and deleted entirely by the script; there are no imperative commands:

**Deploying and configuring.** The deployment guide — Compose profiles, the one image, the API / workflow-worker / ingestion-worker roles, the secret references, the migration Job, probes, resource budgets, rollout/rollback and local URLs — is [`docs/deployment/README.md`](docs/deployment/README.md); the per-key configuration reference is [`docs/deployment/configuration.md`](docs/deployment/configuration.md). The operator procedure (image update, migration ordering, rollback limitations) is the [deployment/upgrade runbook](docs/runbooks/deployment.md) (S15-18). The database connection contract — the read-write Service, the CA mount and TLS verification, the pool budget vs `max_connections`, the liveness/readiness split, and the pool-vs-secrets reference — is the [PostgreSQL deployment section](docs/deployment/postgresql.md) (S15-30).

```bash
bash scripts/kind-cluster.sh up       # create the cluster and wait for the node to become Ready
bash scripts/kind-cluster.sh status   # print the cluster list and nodes
bash scripts/kind-cluster.sh down     # delete the cluster (idempotent)
```

`up` is idempotent: an existing cluster is left untouched and the command exits 0 (recreate it by running `down` first, then `up`). `down` is idempotent: a missing cluster exits 0. Either way the script does not delete anything it did not create.

**Minimal resources.** The kind node is a plain Docker container with no hard resource cap — it takes host resources; the application pod budgets are per-role in `infra/helm/agentflow/values.yaml` (`S15-07`, see the Helm chart paragraph below). The local cluster is a demo environment, not HA. A single-node demo cluster needs at least **≥ 2 vCPU**, **≥ 4 GiB of free RAM** and **≥ 10 GiB of disk** on the host (the node image pull plus the demo workload); running the core Compose stack alongside it (PostgreSQL + Redis + Garage, ~1.5 GiB RAM, ~0.5 vCPU) wants **≥ 4 vCPU** and **≥ 8 GiB of free RAM**.

**⚠️ Host prerequisite — cgroup v2.** kind's node image requires cgroup v2. If Docker Desktop reports `Cgroup Version: 1` (check `docker info | grep -i cgroup`), the kubelet refuses to start and cluster creation fails with an unhealthy-kubelet error. The documented remedy is a cgroup v2 WSL2 kernel command line — create `~/.wslconfig` (Windows: `%USERPROFILE%\.wslconfig`) with:

```ini
[wsl2]
kernelCommandLine="cgroup_no_v1=all systemd.unified_cgroup_hierarchy=1"
```

then run `wsl --shutdown` and start Docker Desktop again (`docker desktop start`). This stops every container in the Docker VM and restarts WSL — schedule it accordingly. After the change, `docker info` reports `Cgroup Version: 2`. (Same as `minikube`/`k3d` — any modern local kind node requires cgroup v2.)

**Local cluster only — no public ingress.** The chart renders the Ingress (`S15-11`), but the local kind cluster carries no ingress controller and the local overlay disables it — the API is reached through `kubectl` / port-forward. The API is published through ingress only in a prod-like profile (a placeholder host in the default render). There are no extra worker nodes — the API and the workers deploy from the one application image (`S15-06`).

**One-time install of `kind`** — it is not bundled with the repository (the script fails loudly and points here if it is missing). On Windows (PowerShell):

```powershell
curl.exe -Lo kind.exe https://kind.sigs.k8s.io/dl/v0.33.0/kind-windows-amd64
Move-Item .\kind.exe $env:USERPROFILE\bin\kind.exe
```

On macOS/Linux: `curl -Lo ./kind https://kind.sigs.k8s.io/dl/v0.33.0/kind-<platform>-<arch>` (`chmod +x`, move into `$PATH`).

**Helm chart — `infra/helm/agentflow/` (S15-05 + S15-06 + S15-09 + S15-10 + S15-11 + S15-12 + S15-13), rendered by Helm v4.3.2 (Argo CD 3.6.x).** The chart renders the three role workloads — `api`, `workflow-worker` and `ingestion-worker` — from ONE image (non-root image, `readOnlyRootFilesystem` + emptyDir `/app/tmp`, startup/readiness/liveness probes on the actuator health groups), one ClusterIP Service for the API only, one ConfigMap (non-secret config only), one least-privilege ServiceAccount per role with the token never auto-mounted (S15-12 — never shared, no RBAC, no cluster-admin), one NetworkPolicy per workload (S15-13 — fail-closed deny-all ingress, bounded namespace+port egress to CoreDNS/postgres/redis/Kafka/Keycloak, no ipBlock/host/external), one controlled migration Job and the API-only Ingress. The roles carry the app's `@ConditionalOnProperty` flags as container env; the API role carries none (it never consumes worker topics), `workflow-worker` sets the `AGENTFLOW_WORKER_LOOP_ENABLED` + `AGENTFLOW_WORKER_RECOVERY_ENABLED` flags, and `ingestion-worker` sets the `AGENTFLOW_WORKER_INGESTION_LOOP_ENABLED` flag. Roles scale independently (`--set roles.<role>.replicaCount=N`). Secrets never live in the chart — only per-role `envFrom` `secretRef` entries by **name**, pointing at a pre-created Secret; the values files, the rendered manifests, the packaged release artifact and `.env.example` carry no credential material (the S15-09 gate — `bash scripts/check-helm-secrets.sh` — enforces this, including the artifact and the placeholders convention). Values are validated by `values.schema.json` (`helm lint` fails on a missing/extra/mistyped key); the local overlay (`values-local.yaml`) renders the same chart with a `local` image tag and one name-only secretRef per role, disabling the Ingress and the migration Job.

Every role carries a **resource budget** (`resources.{requests,limits}`, `S15-07`) — the api and workflow-worker roles share one measured envelope (`250m / 512Mi` request, `1000m / 1Gi` limit; S14-14: heap ≤ 80 MB used, ~200 MB committed, CPU ≤ 8 %), while the ingestion-worker carries deliberate headroom (`250m / 768Mi` request, `1000m / 1.5Gi` limit) until Tika/PDFBox is measured. The schema makes `resources` required and validates the shape. The heap sizing is the image's contract, not the chart's: `infra/docker/Dockerfile` pins `-XX:MaxRAMPercentage=50.0`, so the JVM sizes its heap from the container's memory limit (never the host's) — a 1 Gi limit yields a 512 MiB heap max, the remaining headroom covering the JDK, Tomcat, off-heap buffers, threads and `/app/tmp`. These are starting envelopes, not SLOs — re-tune from a measured build once a live database-backed deployment exists.

**Redis chart — `infra/helm/redis/` (S15-20), rendered by the same Helm.** The local demo cluster carries its own internal Redis — an independently rendered Helm chart at `infra/helm/redis` (pinned `redis:8.10.2` image, non-root Pod `runAsUser: 999`, `readOnlyRootFilesystem`, `drop: ["ALL"]` capabilities, `no-priv-escalation`, a `command` overriding the entrypoint to pass a Secret-mounted `/etc/redis/redis.conf` (mode 0640)), 1 `ClusterIP` Service (never LoadBalancer/NodePort), one least-privilege ServiceAccount whose token is never auto-mounted (the Pod dials nothing out — no RBAC), 1 non-critical `livenessProbe`, and one NetworkPolicy (ingress-only from the API/worker pods on port 6379, deny-all egress). No PVC — the demo cache is stateless by design (a run never depends on Redis — ADR-021). Credentials are referenced **by name only** (`secretRef.name` + `secretRef.key`) — a pre-created Secret carries the `redis.conf`; the credentials never live in `values.yaml`, `values.schema.json` or Git. Two API replicas share one Redis (the shared rate limiter — Redis is the backing store of the `RateLimiter`), and the app's `/actuator/health/readiness` stays process-level (redis outage ⇒ readiness stays UP, the limiter fails open). Honest limitation: the local kind cluster's `kindnet` CNI does **not** enforce NetworkPolicy at the packet level — the ingress rules are rendered and applied but not enforced by kindnet (verified: a pod with a different identity still reaches the Service). The NetworkPolicy is the correct contract for the local demo and any managed cluster with a policy-enforcing CNI; migrating to one is out of scope for this task.

**Probes** (`S15-08`): startup, readiness and liveness are all **process-level** — the startup and liveness probes hit `/actuator/health/liveness`, readiness hits `/actuator/health/readiness`, and both are backed by the app's availability-probes auto-configuration (the process-level `livenessState`/`readinessState` indicators), never by an external provider. A transient provider outage therefore never fails a probe and never restarts an otherwise healthy pod; the bare `/actuator/health` aggregate and the non-critical `/actuator/health/cache` group are operator observations (they report DOWN while the probes stay UP). The app ships the probes explicitly (`management.endpoint.health.probes.enabled=true`, `add-additional-paths=false`) rather than via a hand-rolled `health.group.<name>.include: []` — Boot treats an empty include set as "all indicators", which would fail the probes on a down provider.

```bash
helm lint infra/helm/agentflow -f infra/helm/agentflow/values-local.yaml
helm template agentflow infra/helm/agentflow -f infra/helm/agentflow/values-local.yaml

# The secret-safe gate (S15-09): values files, rendered manifests, the packaged
# release artifact, .env.example and the tracked .env files carry no credential
# material (placeholders and the pinned sha256 digest only).
bash scripts/check-helm-secrets.sh

# The redis chart gate (S15-20): schema negatives (out-of-range port, secret-bearing
# unknown key, missing required key), one Service/Deployment/ServiceAccount/NetworkPolicy of
# the expected shape, no credential material in the render, no external exposure, and
# self-tests proving the gate fails on a planted LoadBalancer Service and a planted
# credential material.
bash scripts/check-helm-redis.sh

# The service-account policy gate (S15-12): lint, one SA per role + the migration Job,
# own SA per workload, token never auto-mounted, zero RBAC and no cluster-admin, the
# local overlay renders no migrations Job/SA, and self-tests prove the gate fails on a
# planted ClusterRoleBinding and a planted automountServiceAccountToken: true.
bash scripts/check-helm-service-accounts.sh

# The ingress-exposure gate (S15-11): lint, one Ingress routed to the API Service only
# (one host, one path, no worker Service, no infra host), the prod-like TLS render
# carries the tls block with the named Secret (and a missing secretRef fails loudly),
# the local overlay renders no Ingress, and a self-test proves the gate fails on a
# planted Keycloak admin host.
bash scripts/check-helm-ingress.sh

# The network-policies gate (S15-13): lint, one NetworkPolicy per workload + the
# migration Job, deny-all ingress by default, bounded namespace+port egress (no ipBlock,
# no host, no external), the prod-like allowedFrom render carries exactly ONE api ingress
# rule (workers stay deny-all), the local overlay stays deny-all, and self-tests prove
# the gate fails on a planted ipBlock rule and a planted worker ingress rule.
bash scripts/check-helm-network-policies.sh

# The GitOps (Argo CD) gate (S15-14): manifest shape, the pinned source SHA (a full
# 40-hex commit that resolves in the repo), the sync-safety contract (selfHeal on,
# prune/allowEmpty explicitly off, CreateNamespace only), the whitelist coverage
# (every kind the chart renders in both overlays is whitelisted, and nothing outside
# the stateless set is), the pinned versions (Argo CD v3.6.4 + Helm v4.3.2), no
# secrets rendered anywhere, and self-tests prove the gate fails on a planted
# prune: true, a planted branch targetRevision and a planted stateful whitelist kind.
bash scripts/check-argocd-gitops.sh

# The container-level resource-budget probe (S15-07):
# builds the image, boots the api + workflow-worker roles under their declared
# limits and asserts bounded memory, no OOM and a clean exit.
bash scripts/smoke-resources.sh

# The container-level probe-robustness proof (S15-08):
# builds the image, boots the api container with Redis enabled, stops Redis for a
# bounded outage window, asserts the probes stay 200 while the aggregate reports
# the outage (503), the container stays up, and the aggregate recovers to 200.
bash scripts/smoke-probes.sh

# The live Kubernetes release smoke gate (S15-17):
# verifies a deployed release (helm status, every role Deployment Ready, API
# probes, the secured chain, worker startup markers, the migration Job when
# present, DB access and a deterministic workflow when the environment carries
# a database + bearer token). Fails with the failing workload's pod logs/events.
bash scripts/smoke-k8s.sh
```

The chart renders the **three roles** (the API pods carry no consumer env — they never consume worker topics, which is what the `api` role enforces at the render side) **and the migration Job** (S15-10 — one controlled `pre-install,pre-upgrade` step: the in-repo `FlywayMigrate` entry point over `classpath:migrations`, never on application startup, never per-replica) **and the API-only Ingress** (S15-11 — one host, one path, routed to the API Service only; the local overlay disables it) **and the NetworkPolicies** (S15-13 — one per workload, fail-closed deny-all ingress, bounded namespace+port egress). Scale-out of the worker role is verified live on the kind cluster (S15-16 — pod scale-out, restart tolerance and the fencing/inbox/uniqueness suite); autoscaling remains a separate task and is not described as done. The live release smoke gate (S15-17 — `scripts/smoke-k8s.sh`) proves a deployed release actually works — API/role readiness, probes, the secured chain, worker startup markers, the migration Job, DB access and a deterministic workflow — and blocks the release with diagnostics when it does not; the DB access and deterministic-workflow checks are skipped honestly in the local demo cluster (no database by design) and activate with `AGENTFLOW_SMOKE_TOKEN` + `AGENTFLOW_SMOKE_WORKFLOW_ID`. The live rollout/rollback procedure — image update, migration ordering, rollback limitations and forward fixes — is the deployment/upgrade runbook, [`docs/runbooks/deployment.md`](docs/runbooks/deployment.md) (S15-18 — verified on a live test rollout: baseline → tag bump → rollback). S15-12 (per-role least-privilege ServiceAccounts, no RBAC, no cluster-admin), S15-13 (fail-closed network restrictions, bounded namespace+port egress, no ipBlock/host/external) and S15-14 (Argo CD GitOps — the least-privilege project, the pinned Application, the sync-safety contract) are landed as manifests, statically gated — see [`infra/helm/README.md`](infra/helm/README.md) for the role table, the resource budgets, the probe contract, the render gate, the secret gate, the ingress gate, the service-account gate and the network-policies gate, and [`infra/argocd/README.md`](infra/argocd/README.md) for the GitOps manifests, the version pins and the apply order.

### Ports

| Service | Port | Profile |
|---|---|---|
| PostgreSQL (+ pgvector) | 5432 | core |
| Redis | 6379 | core |
| Garage (S3 API) | 3900 | core |
| Kafka | 9092 | messaging |
| Keycloak (OIDC) | 8083 | identity |
| Ollama (local LLM) | 11434 | ai-local |
| Observability (Grafana) | 3000 | observability |
| Observability (Prometheus) | 9090 | observability |
| Observability (Loki) | 3100 | observability |
| Observability (OTLP gRPC / HTTP, otel-collector ingress) | 4317 / 4318 | observability |
| Observability (collector health check) | 13133 | observability |

Ports are configurable through `POSTGRES_PORT`, `REDIS_PORT`, `GARAGE_S3_API_PORT`,
`KAFKA_PORT`, `KEYCLOAK_PORT` and `OLLAMA_PORT` in a local `.env` (defaults above).
The rest of the placeholders are in [`.env.example`](.env.example).

### Environment variables

Spring Boot reads `.env` as environment variables / system properties through
typed `@ConfigurationProperties` with validation: a missing required value fails
startup explicitly (`S01-17`). The app connects to the compose services over
`localhost` (datasource, Redis, Kafka, Garage, Keycloak issuer) and exports
telemetry to the observability profile's OTLP endpoint. The Kafka KRaft
`KAFKA_CLUSTER_ID` is the only value that must be generated once; full reference
and the local-only defaults are in [`.env.example`](.env.example). The Redis
helper (rate-limit state, S12-19) has its full reference — applications, key
format + TTL, failure policy, config and metrics — in
[`docs/architecture/redis-usage.md`](docs/architecture/redis-usage.md) and its
operational runbook in [`docs/runbooks/redis-outage.md`](docs/runbooks/redis-outage.md).

### Troubleshooting

- **`docker compose config` fails** — pin Compose images to immutable tags (never
  `latest`) and check for an unmerged change; the smoke test validates the file.
- **`KAFKA_CLUSTER_ID` is undefined** — the `messaging`/`full` profiles format a
  KRaft cluster on first start. Generate a cluster id once into
  `infra/compose/.env`:
  ```bash
  KAFKA_CLUSTER_ID=$(docker run --rm apache/kafka:4.3.1 /opt/kafka/bin/kafka-storage.sh random-uuid)
  ```
- **The API fails to start** — it expects the base stack up and the required
  values in `.env`; start the `core` profile first and read the logs (structured
  JSON, secrets masked).
- **`kind-cluster.sh up` fails with an unhealthy-kubelet error** — the Docker
  daemon exposes cgroup v1 (`docker info | grep -i cgroup` → `Cgroup Version: 1`);
  modern kind nodes require cgroup v2 — apply the remedy in §4. Local Kubernetes
  cluster (kind). See also the same `.wslconfig` note for `minikube`/`k3d`.

## API

The `/api/v1` REST API is documented in full in
[`docs/architecture/api-conventions.md`](docs/architecture/api-conventions.md):
endpoints, pagination, RFC 9457 Problem Details, optimistic locking, the
tenant-scoped lookup policy and the procedure for changing the contract. The
machine-readable contract is generated deterministically and checked in CI — see
[`contracts/openapi/README.md`](contracts/openapi/README.md).

## Database

AgentFlow runs on PostgreSQL 18 (+ pgvector). The single persistence approach is
Spring Data JDBC with explicit, tenant-filtered SQL (no JPA + jOOQ side by
side); column, table, index and versioning conventions are in
[`docs/architecture/database-conventions.md`](docs/architecture/database-conventions.md).

The typed connection contract (`agentflow.database.*` — host/port/name/username,
a bounded pool, and the `AGENTFLOW_DB_*` environment variables) lives in
[`docs/architecture/database-configuration.md`](docs/architecture/database-configuration.md);
it is **disabled by default** and activates when `agentflow.database.enabled=true`. The
credentials never live in Git — the password is supplied through the environment only.

## Migrations

Schema changes are forward-only Flyway SQL under `classpath:migrations`, applied
as one controlled step — never on startup (`spring.flyway.enabled=false`):

```bash
./gradlew flywayMigrate          # apply classpath:migrations to the configured DB
```

The rules and the single process (forward-only, expand/contract, one owning
module per migration) are in
[`docs/architecture/database-migrations.md`](docs/architecture/database-migrations.md).

## Object storage

Large document payloads and artifacts are stored in the S3-compatible Garage
bucket and addressed by a server-generated, tenant-scoped `object_key`
(`documents/<tenantId>/<documentId>[.<ext>]`; checkpoints use
`checkpoints/<tenantId>/<runId>/<stepRunId>[.<ext>]`, `S07-07`). The key is
generated from the server-issued identifiers by
`com.example.agentflow.knowledgebase.domain.DocumentObjectKey` — never from the
client filename, and always namespaced by tenant. The bucket is **private**
(`S10-02`): an object is addressed only through the app, which owns the S3
credentials and re-checks the tenant on every access (invariants 1 and 8).
Two consumers share this one contract: `knowledgebase` (document originals) and
`workflowexecution` (large-payload checkpoints) — both go through the
provider-neutral `ObjectStoragePort`, never the adapter (see
[`docs/architecture/object-storage.md`](docs/architecture/object-storage.md)).
[`docs/storage/garage-s3.md`](docs/storage/garage-s3.md) is the operator/developer
guide — local run, configuration, the contract in practice, stream ownership,
error/retry mapping, integration tests and troubleshooting.
The bucket is provisioned idempotently by
[`scripts/garage-provision-bucket.sh`](scripts/garage-provision-bucket.sh) (`S10-02A`):
create-or-verify through the container-local admin path (never the app's runtime
credential), refuse a public bucket with a non-zero exit, re-runnable at any time
— and the storage integration suite (`GarageS3AdapterIT`) pre-checks the bucket's
existence and privacy before any test runs.

The document-originals upload path is in code (`S10-02B`):
`com.example.agentflow.knowledgebase.application.DocumentObjectStorageService` — the storage
service on top of the contract. It takes the verified tenant, the server-issued `documentId`, the
optimistic-lock `version` of the `documents` row and the streamed payload (never a bucket, key or
client filename), validates the inputs, generates the tenant-scoped key through the
`DocumentObjectKey` builder, transfers the stream to the `ObjectStoragePort` (never the adapter)
and returns the verified `ObjectReference` — bucket, key, content type, size and the computed
SHA-256 of the stored bytes. The declared checksum is verified against that computed digest before
the reference is returned; stream ownership stays caller-owned; failures propagate as the typed
`ObjectStorageException` taxonomy.
The contract is in code (`S07-06B`): `ObjectStoragePort` and the value types
(`ObjectReference`, `ObjectMetadata`, `CreateObjectRequest`, `OpenedObject`,
`ObjectListPage`, `DeleteResult`) plus the `ObjectStorageException` +
`ObjectStorageErrorCode` failure taxonomy, in `com.example.agentflow.storage`;
the Garage adapter's `put`, `get`, `head`, `list` and `delete` paths are in code
(`S07-06C`/`S07-06D`/`S07-06E`): `GarageS3Adapter` (`com.example.agentflow.storage.adapter`, bound to
the configured bucket) streams the caller's stream through a bounded, checksum-verified reader,
carries the computed `sha256` + actual size in the returned reference and stamps the declared
checksum on the object as `checksum-sha256` metadata, deterministically overwriting the
same key on repeat `put`; `get` hands the SDK's lazy body stream to the caller (never buffers it),
builds the metadata from the eagerly-parsed headers — requiring the stored `checksum-sha256` — and
releases the stream on success/failure/cancellation; `head` reports presence without throwing
(a missing key yields `Optional.empty()`) with the same stored-checksum anchor; `list` pages over a
server-side prefix (1–100 per page, cursor passed through to the provider) with one `listObjectsV2`
call plus one bounded per-item `headObject` — the only honest source of the reference's
`contentType`/`sha256` — and requires a strictly ascending page; `delete` is idempotent
(`DELETED` on a present object, `ALREADY_ABSENT` on a missing one, never a failure, never opens
content). Every operation classifies failures through one shared `mapFailure` mapper (`S07-06F`) —
a deterministic rejection, a typed miss, an SDK timeout, a throttling/`429`/`5xx`, a `401`/`403`,
a model-level `400`, a `408`/`504` or a transport fault; only `UNAVAILABLE`/`TIMEOUT` are retryable
(the retry loop itself lives in the bounded wired client, `StandardRetryStrategy` with
`max-retry-attempts + 1` attempts, bounded connect/socket timeouts — never in the adapter) and the
provider's request/correlation id, when supplied, is preserved on the exception
(`ObjectStorageException.requestId()`), never fabricated. The §9-equivalent
integration/contract suite is in code (`S07-06H`): `GarageS3AdapterIT` runs the
full contract scenario set — put/get/head/list/delete paths, streaming, metadata, a
missing object, repeat operations, different-content replace, stream-ownership on
success and failure, invalid credentials (never a canary that leaks), the
network-timeout classification — against the real pinned Garage image (the same one
the Compose stack runs), with a best-effort sweep of every `it/` prefix after the
run.

The observability wiring lands with `S07-06I`:

- `GarageS3Adapter` wraps every contract operation in a bounded metering
  wrapper — `agentflow.storage.operation.total` (counter, `operation` closed set +
  `result` closed set), `agentflow.storage.operation.errors.total` (counter,
  `operation`) and `agentflow.storage.operation.latency.seconds` (timer,
  `operation` + `result`, percentiles-histogram opt-in via `application.yml`) —
  registered on the shared meter registry, with bounded labels only (no tenant /
  key / filename / identifier, never a secret). A missing object (`head` →
  `Optional.empty()`, `delete` → `ALREADY_ABSENT`) is a successful outcome — it
  never increments the errors counter. A `null` registry (the no-observability /
  standby path) makes the metering a silent no-op.
- `StorageHealthIndicator` probes the Garage endpoint with a bounded single-key
  list request (`maxKeys=1`, no prefix, no content read) and reports `UP` / `DOWN`
  with a fixed safe detail (never the endpoint, bucket, request id or exception
  class). Like the Redis `cache` group, it is deliberately excluded from the
  readiness/liveness probes — a down Garage is an operator observation on
  `/health`, never a pod re-routing signal. Both sides of the wiring are gated on
  the same opt-in condition as the adapter (`agentflow.storage.enabled=true`) and
  carry no credential field.
- **Runtime roles that reach Garage:** the API deployment (document catalog/metadata
  over `/api/v1`), the ingestion-worker deployment (document payloads via the
  `DocumentPayloadStore` path) and the workflow-worker deployment (checkpoint
  payloads) — all three drive consumers of `storage` (`knowledgebase → storage`,
  `workflowexecution → storage`). The `agentflow-mcp-lab` service never reaches
  Garage (read-only fixture, no JDBC/driver), and this is the same set the `S15-25`
  NetworkPolicy gates.

The rules every object flow obeys (fixed in
[`ADR-024`](docs/adr/ADR-024-object-storage.md)):

- **Key generation is server-side.** Keys are generated from server-issued
  identifiers (`documents/<tenantId>/<documentId>[.<ext>]`,
  `checkpoints/<tenantId>/<runId>/<stepRunId>[.<ext>]`); the extension is a
  content-type hint from a closed whitelist, never a path segment; a
  client-supplied key is a contract violation.
- **Tenant authorization stays in the owning module.** `storage` never derives
  or checks tenant scope — the consuming application service authorizes against
  its PostgreSQL row (`(tenantId, resourceId)`) before the port is called; the
  adapter only moves bytes. The adapter is not a tenant-authorization mechanism —
  it never sees or checks `tenantId`.
- **Credentials and public access.** The runtime credential
  (`AGENTFLOW_OBJECT_STORAGE_ACCESS_KEY` / `_SECRET_KEY`) is least-privilege —
  read/write/head/list/delete on the configured bucket only — and is never used
  for administrative operations (bucket/key creation, rotation, policies —
  those are operator-driven, out of the app). It never reaches object metadata,
  logs, traces or Kafka; no public-access knob exists in the config, so public
  access can never be opted in. See
  [`docs/architecture/object-storage.md`](docs/architecture/object-storage.md) §11.2 and
  [ADR-024](docs/adr/ADR-024-object-storage.md) rule 4/5.
- **Checksum verification.** Every `put` verifies the declared `sha256` and
  `contentLength` against the actual bytes (`INVALID_REQUEST` on mismatch); a
  consumer re-verifies the checksum at read before trusting the content. The
  checksum + size live in the metadata row, never in the object.
- **Streaming, never heap.** `put` consumes a caller stream (bounded chunks,
  never `readAllBytes()`); `get` returns a caller-owned stream; `head`/`list`/
  `delete` never open content. Bounded-memory is a contract requirement.
- **Never logged.** Credentials, object content, document text, prompts and
  unrestricted keys are forbidden in logs, metrics, traces and responses —
  logs/metrics stay on bounded labels (no `tenantId`, `documentId`, object key).

Upload is object-then-metadata-row (the row is committed, with the outbox
record, only after the object is stored and verified) and delete is
object-then-terminal (`DELETED` is entered only after a successful object
delete) — see [`ADR-024`](docs/adr/ADR-024-object-storage.md) for the full
consistency/security/lifecycle policy. Orphan objects are reconciled by a
scheduled operator-visible sweep (`S10-02F`), never blind deletion;
retention is consumer-owned.

The configuration is the typed `agentflow.storage.*` group — `@Validated`
`@ConfigurationProperties` in `StorageProps` (bound at startup):

- `enabled` — default `false`. The client is **opt-in**: with the storage profile
 /role disabled, nothing in the group is required and no S3 client is wired.
- `endpoint` — environment-specific; supplied per profile (local / kubernetes),
  never hardcoded. Required **only when enabled**; the S3 client (built in
  `S07-06A`, wired as a singleton by `StorageClientConfiguration`) is created
  from this group.
- `bucket` — default `agentflow`, matching the Garage bucket in `infra/compose`.
- `region` — default `garage` (Garage serves on region `garage`).
- `path-style-addressing` — default `true` (path-style SigV4, the Garage default).
- `connection-timeout-seconds` / `request-timeout-seconds` — default 5 / 30,
  both `>= 1`.
- `max-retry-attempts` — default 3, `>= 0`.
- Public access is not configurable — the group carries no public-access
  knob; the bucket is private and an object is never addressable through a
  public or anonymous URL (an unknown `agentflow.storage.*` key is ignored,
  so the bucket stays private).

The S3 credentials (`AGENTFLOW_OBJECT_STORAGE_ACCESS_KEY` /
`AGENTFLOW_OBJECT_STORAGE_SECRET_KEY`) come from the environment only, never
from configuration, properties or source (invariant 8); nothing in the typed
group carries a credential field, so a secret can never be bound into config,
logged or dumped by a properties export. A missing credential while the profile
is enabled fails startup with a clear `IllegalStateException` (never a silent
run). The git-ignored local `.env` provides the localhost defaults — see
[`.env.example`](.env.example).

## Tests

The [`docs/testing/README.md`](docs/testing/README.md) is the test strategy: the levels
(unit / module / contract / Testcontainers / E2E / failure / security / load), the gate commands,
the fixture rules and the fake provider — the map, anchored to what runs today.

- `./gradlew check` — unit tests, the module-boundary and no-cycles architecture gates, the formatting gate (`spotlessCheck`) and the OpenAPI contract gate. Runs without Docker.
- `./gradlew integrationTest` — Testcontainers suites on the real PostgreSQL/pgvector, Kafka, Redis, Keycloak and Garage images (the same images the Compose profiles pin) — the Garage suite (`GarageS3AdapterIT`) runs the §9-equivalent contract suite against the pinned Garage image. The identity security suite is two tiers: `SecurityFilterChainTest` (fast, `src/test`, locally-signed JWT) proves the HTTP boundary, while `KeycloakRealmContractTest` and `RealJwtDecoderTest` (`src/integrationTest`, real Keycloak) prove the realm contract and the production JWT decoder — see `docs/security/authentication-authorization.md`.

The unit/integration split is explicit: `integrationTest` runs a separate source set (`src/integrationTest`), and the fast `test` gate additionally excludes `*IT` classes so a test class is one tier and never both. The integration tier is designed for stability, not first-minute luck:

- **Per-class containers** — every integration-test class declares its own container (via `@Container` + `@Testcontainers`, or a manual `@BeforeAll`/`@AfterAll` pair), so no class shares a container lifecycle with another.
- **Per-test isolation, no flat sleeps** — tests seed only the rows/keys they need: rows tagged by per-test random UUIDs, or (benchmarks, Redis suites) rows/keys that are deleted or flushed in `@AfterEach`/`@AfterAll`; pool connections are closed in `@AfterEach` rather than steered through a key-scoped reset.
- **Readiness over sleeps** — waiting for an asynchronous condition is expressed as an explicit poll with a deadline and a real assertion (a bounded loop that fails with the state it saw), not a flat sleep with a hoped-for wait.
- **Data isolation** — Kafka topics are freshly created per test (or per class) and message/outbox assertions are made against freshly seeded identifiers, never against a shared broker state.

## Load testing

The create-run/status-polling k6 scenario (`S14-12`) measures the API path — `POST /api/v1/runs` (202) and `GET /api/v1/runs/{runId}` (200) until a run reaches a terminal state or the polling horizon elapses — with a fixed dataset (one pinned workflow id, a fixed payload, unique per-run idempotency keys) and a machine-readable `--summary-export` JSON. It calls no LLM.

Prerequisite: the API running (`./gradlew :apps:agentflow-app:bootRun --args='--spring.profiles.active=local'`) with an **active workflow** in the local database (the HTTP API has no version-create endpoint — a draft is created through the service layer or an integration test) and a local `tenant-a-member` token (local dev is authenticated; the token is minted with `scripts/get-user-token.py` and passed through the environment — see [`docs/load-tests/README.md`](docs/load-tests/README.md) "Get a token").

```bash
mkdir -p docs/load-tests/results
TOKEN=$(python3 scripts/get-user-token.py tenant-a-member)   # fresh token per run
TOKEN=$TOKEN k6 run \
  -e BASE_URL=http://localhost:8080 \
  -e WORKFLOW_ID=<fixed workflow UUID> \
  --summary-export=docs/load-tests/results/create-run-status.summary.json \
  docs/load-tests/create-run-status.k6.js
```

The [`docs/performance/benchmarking.md`](docs/performance/benchmarking.md) is the benchmarking methodology: the k6 profile, the frozen environment, warm-up, duration, metrics and the comparison method — every measurement points at the reports that carry the numbers. The full scenario documentation, configuration reference and output-metric catalogue live in [`docs/load-tests/README.md`](docs/load-tests/README.md). The baseline environment (`S14-13`) is measured — [`docs/load-tests/s14-13-baseline-environment.md`](docs/load-tests/s14-13-baseline-environment.md) freezes the environment, the 5-run variability and the known gaps; the p50/p95/p99 measurement is `S14-14` and is measured — [`docs/load-tests/s14-14-saturation-report.md`](docs/load-tests/s14-14-saturation-report.md); the create-run bottleneck fix is `S14-15` — [`docs/load-tests/s14-15-create-run-burst.md`](docs/load-tests/s14-15-create-run-burst.md); the SLO check is `S14-16` — [`docs/load-tests/s14-16-slo-assessment.md`](docs/load-tests/s14-16-slo-assessment.md), which walks the section 12.3 targets against the measured results: three PASS on recorded evidence (the HTTP acceptance and read-path targets), one test-backed (the worker-kill 60 s target), and two PASS test-backed via the S14-16 follow-up (the 20-events/sec commit→publish target — 20.0 events/sec, p95 = 241–280 ms vs the 2 s budget — and the 100-duplicate target — 100 copies through the production inbox, one transition + one record); the `GET /runs/{id}` cache decision is `S14-18` — [`docs/load-tests/s14-18-cache-decision.md`](docs/load-tests/s14-18-cache-decision.md), which records that the cache is **not needed** (the uncached read path meets the target with ~6.3× headroom; the vacuous "warm cache" caveat is removed from section 12.3). This scenario remains a smoke/shape tool, not a performance baseline.

## Security

The platform ships a blocking security gate that runs on every pull request and
on pushes to `main` (`.github/workflows/security.yml`, `S14-11`): a **secret
scan** (gitleaks over the full git history), a **dependency vulnerability scan**
(Trivy over the dependency lockfiles) and a **container image scan** (Trivy over
the application image, built from the repository — `infra/docker/Dockerfile`, a
multi-stage build that runs as a dedicated non-root user on a read-only rootfs
when mounted with a writable `/app/tmp`).
CRITICAL and HIGH findings fail
the build unless they are covered by an unexpired, justified waiver in
`security/waivers.json`; secret findings are never waived.

```bash
bash scripts/security/run-local-scans.sh   # local equivalent of the gate
```

The full policy (blocking severity, waiver registry schema, expiry semantics,
tool versions) is in
[`docs/security/scan-policy.md`](docs/security/scan-policy.md).

## Documentation map

- General rules: [`AGENTS.md`](AGENTS.md)
- Documentation index: [`docs/README.md`](docs/README.md) — where every topic lives (current and `planned`)
- Demo dataset: [`docs/demo/README.md`](docs/demo/README.md) — synthetic sample documents, expected results, tool fixtures and the demo account map (S16-01)
- Module docs: [`docs/AGENTS.md`](docs/AGENTS.md), [`apps/agentflow-app/AGENTS.md`](apps/agentflow-app/AGENTS.md)
- Product boundaries: [`docs/product-scope.md`](docs/product-scope.md)
- Contracts: [`contracts/`](contracts/) — OpenAPI, event schemas, AsyncAPI
- Changelog: [`CHANGELOG.md`](CHANGELOG.md)
