# AgentFlow

AgentFlow is a platform for building and reliably running AI workflows with
durable state, approved tools, RAG, human approval and observability. Its core
is a small in-house durable workflow engine — it is **not** a chat wrapper
around an LLM.

This file is the entry point and project map. Detailed documentation lives in
[`docs/`](docs/) and the full architecture and 16-week backlog in
[`AGENTFLOW_ARCHITECTURE_AND_PLAN.md`](AGENTFLOW_ARCHITECTURE_AND_PLAN.md).

Start with **Setup**, then **Demo** — together they walk from a clean
checkout to a verified end-to-end run.

## Repository layout

| Path | Contents |
|---|---|
| [`apps/`](apps/) | Spring Boot artifacts (one image, several runtime roles) |
| [`infra/`](infra/) | Docker Compose, the application Dockerfile, Kubernetes/Helm, observability |
| [`contracts/`](contracts/) | OpenAPI, JSON Schema and AsyncAPI contracts |
| [`docs/`](docs/) | Architecture, ADRs, runbooks, threat model |
| [`scripts/`](scripts/) | Local smoke and helper scripts |

## Stack

The stack is fixed by the plan ([`AGENTFLOW_ARCHITECTURE_AND_PLAN.md`](AGENTFLOW_ARCHITECTURE_AND_PLAN.md) §2); versions change only through a PR, and Compose/Kubernetes manifests never carry `latest` tags. The local-stack pins below are cross-checked against [`infra/compose/docker-compose.yml`](infra/compose/docker-compose.yml) — the same images the integration tests run.

| Area | Fixed choice |
|---|---|
| Language / build | Java 25 LTS (the build pins the toolchain); Gradle Wrapper 9.8.1, Kotlin DSL, version catalog, dependency locking |
| Application | Spring Boot 4.1.x · Spring AI 2.0.x (via the official BOM) · Spring Modulith 2.1.x (ArchUnit enforces the module boundaries today; Modulith lands per plan §2 after the compatibility smoke-test) |
| Source of truth | PostgreSQL 18 + pgvector + full-text search (Compose pin `pgvector/pgvector:0.8.6-pg18`) |
| Events | Apache Kafka 4.x, KRaft (Compose pin `apache/kafka:4.3.1`) — at-least-once delivery + idempotency, never exactly-once |
| Cache | Redis 8 (Compose pin `redis:8.10.2`) — cache/rate-limit state only; losing Redis never loses a run |
| Object storage | Garage, S3 API (Compose pin `dxflrs/garage:v2.4.1`) — large payloads; the DB keeps ref + checksum |
| Identity | Keycloak 26.x, OIDC (Compose pin `quay.io/keycloak/keycloak:26.8.2`) |
| AI / document parsing | One cloud model provider + Ollama as the local option (Compose pin `ollama/ollama:0.40.6`); Apache Tika + PDFBox |
| Observability | Micrometer + OpenTelemetry (OTLP) → OTel Collector → Prometheus / Grafana / Loki / Tempo |
| Testing | JUnit 6 (BOM-managed), AssertJ, Mockito, Testcontainers 2.x, ArchUnit / Spring Modulith gates; k6 for load |
| Security | gitleaks + Trivy scans as a blocking gate; dependency locking |
| Runtime / deploy | Docker Compose for local development; Kubernetes via kind (or k3d) for the local production-like profile; Helm 4 + Argo CD GitOps; CloudNativePG for the Kubernetes PostgreSQL lifecycle |
| Contracts | OpenAPI (HTTP) · JSON Schema / AsyncAPI (events) |

The plan §2 records the baseline patches (Spring Boot 4.1.1, Spring AI 2.0.1, PostgreSQL 18.6, Apache Kafka 4.3.x, Redis 8.10.x, Testcontainers 2.0.5); the table shows the version families plus the Compose image pins.

## Diagrams

Two small orientation diagrams. The full set lives in [`docs/architecture/`](docs/architecture/) — the context diagram in full is [`system-context.md`](docs/architecture/system-context.md); the module map (bounded contexts, data ownership, dependency rules) is [`module-map.md`](docs/architecture/module-map.md).

A plain-language caption: *a client authenticates against Keycloak — the only trusted source of tenant and permission scopes — and calls AgentFlow over HTTPS. AgentFlow calls a cost-capped cloud model (an untrusted planner that never changes permissions), stores document originals and large-payload checkpoints in object storage, and invokes allowlisted external tools; every output that crosses the trusted boundary is treated as untrusted.*

```mermaid
flowchart LR
    client["Client — browser / CLI"] -->|"HTTPS / REST<br/>tenant from the JWT only"| api["AgentFlow<br/>API + workflow / ingestion workers"]
    client -.->|"OIDC login"| kc["Keycloak — IdP / OIDC"]
    kc -.->|"JWT: tenant + permission scopes"| api
    api -->|"typed plan request, cost-capped"| model["Model provider<br/>(untrusted planner)"]
    api -->|"object bytes, tenant-scoped key + SHA-256"| s3["Garage / S3<br/>documents + checkpoints"]
    api -->|"allowlisted tool calls,<br/>approval-gated side effects"| tools["External tools + MCP servers"]
```

A plain-language caption: *the run journey is database-driven, not event-driven: the API writes the run row and its outbox row in ONE PostgreSQL transaction and answers `202`; the workflow-worker claims runs by DB polling under a lease (fenced by `lease_epoch`), advances the state machine and records `workflow_events` + `outbox_events` in the same transaction; the outbox publisher polls `outbox_events` and publishes to Kafka idempotently by `event_id`. PostgreSQL is the source of truth — the workflow Kafka topics are a declared surface with no in-app consumer ([`kafka-topics.md`](docs/architecture/kafka-topics.md)).*

```mermaid
flowchart LR
    client["Client"] -->|"POST /api/v1/runs,<br/>Idempotency-Key → 202"| api["API role"]
    api -->|"run row + outbox row,<br/>ONE transaction"| pg[("PostgreSQL<br/>source of truth")]
    worker["workflow-worker role<br/>(DB poll: findClaimableRuns)"] -->|"claims under lease + fencing"| pg
    worker -->|"transitions + workflow_events<br/>+ outbox_events, ONE transaction"| pg
    publisher["outbox publisher"] -->|"polls outbox_events"| pg
    publisher -->|"publishes, idempotent by event_id"| kafka["Kafka<br/>declared event surface"]
```

## Prerequisites

- **JDK 25.** The build pins the Java 25 toolchain for every module; the build
  fails explicitly if another JDK is used (see [`build.gradle.kts`](build.gradle.kts),
  plan task `S01-05`).
- **Gradle 9.8.1** via the wrapper. Always run `./gradlew`; do not rely on a
  system Gradle.

- **Docker Desktop / Docker Engine with Compose** — the local stack runs through `docker compose --file infra/compose/docker-compose.yml ...`, and the integration tests run on the same pinned images (Testcontainers).
- **python3** — the helper scripts run on it (`scripts/create-test-users.py`, `scripts/get-user-token.py`).
- **curl** — the smoke/E2E scripts drive HTTP with it.
- **k6** — only for the load-testing scenario below.
- **kind v0.33.0** (pinned) — only for the local Kubernetes cluster path (Setup step 4).

**One-time install of `kind`** — it is not bundled with the repository (the script fails loudly and points here if it is missing). On Windows (PowerShell):

```powershell
curl.exe -Lo kind.exe https://kind.sigs.k8s.io/dl/v0.33.0/kind-windows-amd64
Move-Item .\kind.exe $env:USERPROFILE\bin\kind.exe
```

On macOS/Linux: `curl -Lo ./kind https://kind.sigs.k8s.io/dl/v0.33.0/kind-<platform>-<arch>` (`chmod +x`, move into `$PATH`).

**⚠️ Host prerequisite — cgroup v2.** kind's node image requires cgroup v2. If Docker Desktop reports `Cgroup Version: 1` (check `docker info | grep -i cgroup`), the kubelet refuses to start and cluster creation fails with an unhealthy-kubelet error. The documented remedy is a cgroup v2 WSL2 kernel command line — create `~/.wslconfig` (Windows: `%USERPROFILE%\.wslconfig`) with:

```ini
[wsl2]
kernelCommandLine="cgroup_no_v1=all systemd.unified_cgroup_hierarchy=1"
```

then run `wsl --shutdown` and start Docker Desktop again (`docker desktop start`). This stops every container in the Docker VM and restarts WSL — schedule it accordingly. After the change, `docker info` reports `Cgroup Version: 2`. (Same as `minikube`/`k3d` — any modern local kind node requires cgroup v2.)

**Minimal resources.** The kind node is a plain Docker container with no hard resource cap — it takes host resources; the application pod budgets are per-role in `infra/helm/agentflow/values.yaml` (`S15-07` — see [`infra/helm/README.md`](infra/helm/README.md)). The local cluster is a demo environment, not HA. A single-node demo cluster needs at least **≥ 2 vCPU**, **≥ 4 GiB of free RAM** and **≥ 10 GiB of disk** on the host (the node image pull plus the demo workload); running the core Compose stack alongside it (PostgreSQL + Redis + Garage, ~1.5 GiB RAM, ~0.5 vCPU) wants **≥ 4 vCPU** and **≥ 8 GiB of free RAM**.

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

## Setup

Copy `.env.example` to `.env` for local development. `.env` is ignored by Git;
this file contains only `CHANGEME` placeholders and localhost defaults, and real
secrets are read from the environment or a secret store — never from Git
(`S01-11`).

A **second git-ignored file** feeds the Compose side: `infra/compose/.env` carries the
`KAFKA_CLUSTER_ID` and the port overrides. The two files feed two different readers — the
app vs Compose interpolation — so keep them apart (full reference:
[`infra/compose/README.md`](infra/compose/README.md), "Local env files").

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
service — Kafka, Keycloak, Ollama and the observability stack too. The `messaging` profile needs a one-time `KAFKA_CLUSTER_ID`; the local
`infra/compose/.env` provides it on a configured host — the file is git-ignored
with no committed template, so a fresh checkout generates it first (the
one-liner is in Troubleshooting). Per-service detail and the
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

The container lifecycle test — the SIGTERM / graceful-shutdown gate for the hardened runtime image (API and workflow-worker roles) — is a separate, image-level check: [`scripts/smoke-shutdown.sh`](scripts/smoke-shutdown.sh) (`S15-03`); its commands and behavior are in [`scripts/README.md`](scripts/README.md).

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

[`kind`](https://kind.sigs.k8s.io/) (v0.33.0, pinned) is the local Kubernetes tool (`S15-04`) — the smallest option that runs on the existing Docker Desktop / Docker Engine, with no driver plumbing (`minikube` is the heavier alternative, `k3d` the other valid one). The cluster is a single control-plane node — Kubernetes 1.37.0, digest-pinned to `kindest/node:v1.37.0` — named `agentflow-local`, and is created and deleted entirely by the script; there are no imperative commands: The host prerequisites (one-time `kind` install, cgroup v2, minimal resources) are in **Prerequisites** above.

**Deploying and configuring.** The deployment guide — Compose profiles, the one image, the API / workflow-worker / ingestion-worker roles, the secret references, the migration Job, probes, resource budgets, rollout/rollback and local URLs — is [`docs/deployment/README.md`](docs/deployment/README.md); the per-key configuration reference is [`docs/deployment/configuration.md`](docs/deployment/configuration.md). The operator procedure (image update, migration ordering, rollback limitations) is the [deployment/upgrade runbook](docs/runbooks/deployment.md) (S15-18). The database connection contract — the read-write Service, the CA mount and TLS verification, the pool budget vs `max_connections`, the liveness/readiness split, and the pool-vs-secrets reference — is the [PostgreSQL deployment section](docs/deployment/postgresql.md) (S15-30).

```bash
bash scripts/kind-cluster.sh up       # create the cluster and wait for the node to become Ready
bash scripts/kind-cluster.sh status   # print the cluster list and nodes
bash scripts/kind-cluster.sh down     # delete the cluster (idempotent)
```

`up` is idempotent: an existing cluster is left untouched and the command exits 0 (recreate it by running `down` first, then `up`). `down` is idempotent: a missing cluster exits 0. Either way the script does not delete anything it did not create.

**Local cluster only — no public ingress.** The chart renders the Ingress (`S15-11`), but the local kind cluster carries no ingress controller and the local overlay disables it — the API is reached through `kubectl` / port-forward. The API is published through ingress only in a prod-like profile (a placeholder host in the default render). There are no extra worker nodes — the API and the workers deploy from the one application image (`S15-06`).

**Helm charts and gates.** The application chart (`infra/helm/agentflow/`) and the sibling charts (`redis/`, `keycloak/`, `garage/`), the render gates (`helm lint` / `helm template`, `scripts/check-helm-*.sh`, `scripts/check-argocd-gitops.sh`) and the container-level smoke gates (`scripts/smoke-resources.sh`, `scripts/smoke-probes.sh`, `scripts/smoke-k8s.sh`) are documented at their owners: [`infra/helm/README.md`](infra/helm/README.md) (role table, probes, resource budgets, NetworkPolicies, the gate gallery) and [`docs/deployment/README.md`](docs/deployment/README.md) (the deployment path).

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
| Observability (Tempo HTTP API) | 3200 | observability |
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

## Demo

The documented demo path is the E2E happy-path gate against the live local stack: the three
synthetic demo PDFs are uploaded, the ingestion pipeline (extract → chunk → embed → index,
Ollama embeddings) brings them to `INDEXED`, a demo workflow is activated, a run is started
and driven to `SUCCEEDED`, and the tenant-isolation probes run — all over real HTTP with real
Keycloak tokens. The dataset and the expected answers per question are in
[`docs/demo/README.md`](docs/demo/README.md) and
[`docs/demo/expected-results.md`](docs/demo/expected-results.md); the demo accounts are in
[`docs/demo/test-accounts.md`](docs/demo/test-accounts.md).

The prerequisite chain — the exact commands and the full notes are in the header of
[`scripts/e2e-happy-path.sh`](scripts/e2e-happy-path.sh):

1. **The compose stack up** — profiles `core + messaging + identity + ai-local`; the local
   Kafka EXTERNAL listener must be reachable at `localhost:10092`:

```bash
docker compose --file infra/compose/docker-compose.yml \
  --profile core --profile messaging --profile identity --profile ai-local up -d
```

2. **The database schema** — Flyway is an explicit step, never on startup
   (`spring.flyway.enabled=false` by design), so on a fresh stack apply the migrations before
   the test-user seeding (`create-test-users.py` fails with `relation "tenants" does not
   exist` on an unmigrated database). Idempotent — a clean no-op once the schema exists:

```bash
./gradlew flywayMigrate
```

3. **The local realm test users and the two demo tenants** — idempotent; also seeds the
   `tenants`-table rows the tenant gate verifies (local bootstrap only, never a Flyway seed):

```bash
python3 scripts/create-test-users.py
```

   `KEYCLOAK_TEST_PASSWORD` must be set in the git-ignored repo-root `.env` (PROPERTIES-style
   line; the script parses it, it never sources the file and never prints the password).

4. **The app running with the S16-02 demo property set**, from the repo root (the app port is
   8080; override with `APP_BASE_URL` if needed). The booting shell also needs the service
   endpoints from the git-ignored root `.env` exported as environment variables — the parsing
   recipe is in the script header:

```bash
./gradlew :apps:agentflow-app:bootRun --args='--spring.profiles.active=local \
  --agentflow.worker.loop-enabled=true \
  --agentflow.worker.ingestion-loop-enabled=true \
  --agentflow.worker.recovery-enabled=true \
  --agentflow.worker.tenants=11111111-1111-4111-8111-111111111111 \
  --agentflow.storage.enabled=true \
  --agentflow.kafka.producer.bootstrap-servers=localhost:10092 \
  --agentflow.ai.provider.openai.embedding.enabled=true \
  --agentflow.ai.provider.openai.embedding.base-url=http://localhost:11434/v1 \
  --agentflow.ai.provider.openai.embedding.model=nomic-embed-text \
  --agentflow.ai.provider.openai.embedding.api-key=ollama'
```

   Ingestion needs the `nomic-embed-text` embedding model in the Ollama container; after a
   volume wipe it must be pulled again — internet-bound, one-time per wipe (the command is in
   [`infra/compose/README.md`](infra/compose/README.md), "Ollama model (ai-local profile)";
   see **Troubleshooting**).

5. **The happy path itself** (the stack + app must already be up):

```bash
bash scripts/e2e-happy-path.sh
```

**Expected result** — the S16-07 clean-room run-3 record
([`docs/devlog/sprint-16-e2e-documentation-release-candidate.md`](docs/devlog/sprint-16-e2e-documentation-release-candidate.md)):
3 documents `INDEXED`, the workflow `ACTIVATED`, the run `SUCCEEDED` with the calculator
result **4200** and grounded retrieve citations, and the tenant-isolation probes `PASS`. The
phase-by-phase expectations live in [`scripts/README.md`](scripts/README.md)
(§`e2e-happy-path.sh`, S16-02).

The sibling E2E gates — `scripts/e2e-approval.sh` (S16-03), `scripts/e2e-recovery.sh`
(S16-04), `scripts/e2e-tenant-isolation.sh` (S16-05) and `scripts/e2e-trace.sh` (S16-06) —
cover the approval lifecycle, recovery, tenant isolation and the trace journey (see
**Tests** below).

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

The E2E gates run against the live local stack (the prerequisite chain is in **Demo** above): `scripts/e2e-happy-path.sh` (S16-02 — the documented demo path), `scripts/e2e-approval.sh` (S16-03), `scripts/e2e-recovery.sh` (S16-04), `scripts/e2e-tenant-isolation.sh` (S16-05) and `scripts/e2e-trace.sh` (S16-06) — phase structure and prerequisites in [`scripts/README.md`](scripts/README.md). The clean-room gates reproduce the stack from a wiped state: `scripts/clean-room-compose.sh` (S16-07 — report [`docs/testing/compose-clean-room-report.md`](docs/testing/compose-clean-room-report.md)) and `scripts/clean-room-k8s.sh` (S16-08 — report [`docs/testing/kubernetes-clean-room-report.md`](docs/testing/kubernetes-clean-room-report.md)).

## API

The `/api/v1` REST API is documented in full in
[`docs/architecture/api-conventions.md`](docs/architecture/api-conventions.md):
endpoints, pagination, RFC 9457 Problem Details, optimistic locking, the
tenant-scoped lookup policy and the procedure for changing the contract. The
machine-readable contract is generated deterministically and checked by the local `check` gate (CI verifies its shape) — see
[`contracts/openapi/README.md`](contracts/openapi/README.md).

## Observability

The observability stack runs under the `observability` Compose profile (the `full` profile
includes it too):

```bash
docker compose --file infra/compose/docker-compose.yml --profile observability up -d
```

The app exports telemetry to the OTLP endpoint (the local default is
`http://localhost:4318`). With the stack up, the local URLs are:

- **Grafana UI:** `http://localhost:3000` (admin / local default GF_ADMIN_PASSWORD, default "admin")
- **Prometheus UI:** `http://localhost:9090/targets`
- **Loki:** `http://localhost:3100`
- **Tempo HTTP API:** `localhost:3200` (search: `GET localhost:3200/api/search?tags=service.name=agentflow-smoke`)
- **OTel Collector health:** `localhost:13133` (`GET localhost:13133/ready`)
- **OTLP endpoints:** `4317` (gRPC) / `4318` (HTTP) — the collector ingress

These are a subset of the **Ports** table in Setup. The full reference — the metric catalogue,
the dashboards and alert rules, the SLOs and the stack-recovery check order — is
[`docs/observability/README.md`](docs/observability/README.md); the clean-start proof is
`bash scripts/observability-clean-start-test.sh`.

## Troubleshooting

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
  modern kind nodes require cgroup v2 — apply the remedy in **Prerequisites** (host
  prerequisite — cgroup v2). See also the same `.wslconfig` note for `minikube`/`k3d`.

- **Ingestion fails at `INDEXED` with a misleading error** — the `nomic-embed-text` model is
  missing from the Ollama container: the pull is internet-bound (~274 MB after EVERY wipe of
  the `agentflow-ollama` volume) and a missing model fails the happy path at INDEXED. Pull it
  once per wipe:
  ```bash
  docker exec agentflow-ollama ollama list                    # presence check
  docker exec agentflow-ollama ollama pull nomic-embed-text  # ~274 MB, once per wipe
  ```
- **A Compose port is taken (Windows)** — 9092/9090 can be Hyper-V/WSL-reserved; the
  clean-room runner's phase-0 preflight cross-checks `netsh interface ipv4 show excludedportrange protocol=tcp`
  and the free-port state before the wipe (a port fight discovered after wiping wastes the
  run). Host-specific overrides live in the git-ignored `infra/compose/.env` — this verification host
  runs `KAFKA_PORT=10091` with the EXTERNAL listener at `10092`
  (the port the E2E scripts expect).
- **The two env files get confused** — the root `.env` carries the app keys;
  `infra/compose/.env` carries the compose side (`KAFKA_CLUSTER_ID` + port overrides). A
  custom `AGENTFLOW_SERVICE_CLIENT_SECRET` must be set in BOTH files (the dual-read is
  clarified in `.env.example`). Reference: [`infra/compose/README.md`](infra/compose/README.md)
  "Local env files".
- **The smoke step tears down the stack the next steps need** — when chaining the smoke test
  into a manual bring-up (or the clean-room runner), pass `--keep` to `smoke-local.sh`; the
  default smoke teardown removes the stack (the runner's phase 3 runs the core-profile smoke
  with `--keep`).
- **The Prometheus `agentflow-api` target shows down (scrape returns 401)** — the
  `/actuator/prometheus` endpoint sits behind the default-deny secured chain, so the scrape
  must carry a short-lived bearer token. Mint one, then wait one scrape interval (15 s) for
  `up{job="agentflow-api"} = 1`:
  ```bash
  bash scripts/mint-scrape-token.sh   # one token (~5 min of scraping); --watch refreshes it
  ```
  The minted token file is git-ignored — never commit it. Details: the stack-recovery
  section of [`docs/observability/README.md`](docs/observability/README.md).

The from-wipe procedure and its recorded caveats: [`scripts/clean-room-compose.sh`](scripts/clean-room-compose.sh)
(S16-07) and the report [`docs/testing/compose-clean-room-report.md`](docs/testing/compose-clean-room-report.md).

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

Large document payloads and artifacts are stored in the S3-compatible Garage bucket and
addressed by a server-generated, tenant-scoped `object_key`
(`documents/<tenantId>/<documentId>[.<ext>]`; checkpoints use
`checkpoints/<tenantId>/<runId>/<stepRunId>[.<ext>]`) — generated from the server-issued
identifiers, never from the client filename. The bucket is **private**: an object is addressed
only through the app, which owns the S3 credentials and re-checks the tenant on every access.
Two consumers share this one contract: `knowledgebase` (document originals) and
`workflowexecution` (large-payload checkpoints) — both go through the provider-neutral
`ObjectStoragePort`, never the adapter. Upload is object-then-metadata-row (the row is
committed, with the outbox record, only after the object is stored and verified); delete is
object-then-terminal; orphan objects are reconciled by a scheduled operator-visible sweep,
never blind deletion, and retention is consumer-owned.

The rules every object flow obeys are fixed in
[`ADR-024`](docs/adr/ADR-024-object-storage.md); the contract, the adapter's operation
semantics and the failure taxonomy are in
[`docs/architecture/object-storage.md`](docs/architecture/object-storage.md); the
operator/developer guide — local run, configuration, stream ownership, error/retry mapping,
integration tests and troubleshooting — is [`docs/storage/garage-s3.md`](docs/storage/garage-s3.md).
The bucket is provisioned idempotently by
[`scripts/garage-provision-bucket.sh`](scripts/garage-provision-bucket.sh) (`S10-02A`).
Configuration is the typed `agentflow.storage.*` group — **opt-in** (`enabled` defaults to
`false`; nothing in the group is required while disabled); the S3 credentials
(`AGENTFLOW_OBJECT_STORAGE_ACCESS_KEY` / `AGENTFLOW_OBJECT_STORAGE_SECRET_KEY`) come from the
environment only, never from configuration, properties or source.

## Load testing

The create-run/status-polling k6 scenario (`S14-12`) measures the API path — `POST /api/v1/runs` (202) and `GET /api/v1/runs/{runId}` (200) until a run reaches a terminal state or the polling horizon elapses — with a fixed dataset (one pinned workflow id, a fixed payload, unique per-run idempotency keys) and a machine-readable `--summary-export` JSON. It calls no LLM.

Prerequisite: the API running (`./gradlew :apps:agentflow-app:bootRun --args='--spring.profiles.active=local'`) with an **active workflow** in the local database (the shipped seed pattern: `POST /api/v1/workflows` → `POST .../{workflowId}/versions` → `POST .../versions/{versionId}/activate` — `scripts/e2e-happy-path.sh` phase 3 exercises exactly this path) and a local `tenant-a-member` token (local dev is authenticated; the token is minted with `scripts/get-user-token.py` and passed through the environment — see [`docs/load-tests/README.md`](docs/load-tests/README.md) "Get a token").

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
