# AgentFlow configuration reference

> **Status:** Accepted
> **Owner:** engineering
> **Task:** `S15-19`
> **Upstream reference:** `AGENTFLOW_ARCHITECTURE_AND_PLAN.md` (Sprint 15, `S15-19`) ·
> `infra/helm/README.md` · `infra/helm/agentflow/values.yaml` · `infra/helm/agentflow/values.schema.json` ·
> `infra/compose/docker-compose.yml` · `.env.example` · `apps/agentflow-app/src/main/resources/application.yml` /
> `application-kubernetes.yml` / `application-local.yml`
> **Purpose:** every configuration key the deployment surface reads — required vs optional, where it lives
> (ConfigMap / Secret / environment), what the safe default is, and what fails boot when it is missing.
> The Helm chart's schema-validated values surface is the enforcement boundary: a missing, extra or
> mistyped key fails `helm lint`/`helm template` **before** the pod ever starts.

---

## Kubernetes / Helm — what the chart renders

The chart (`infra/helm/agentflow/`) renders, per enablement: three role Deployments + one
ClusterIP Service (API only) + one ConfigMap + one least-privilege ServiceAccount per role + one
NetworkPolicy per workload + one migration Job + one Ingress (API only). The chart never renders a
`PersistentVolumeClaim`, a `StatefulSet` or any data plane — PostgreSQL, Kafka, Redis, Garage and
Keycloak are external to the chart and are never rendered by it.

### ConfigMap (chart-rendered, non-secret)

`infra/helm/agentflow/templates/configmap.yaml` — the app reads these **env vars** through `envFrom`
(the app reads `AGENTFLOW_KEYCLOAK_ISSUER_URI` as an explicit `${...}` placeholder; `AGENTFLOW_KAFKA_PRODUCER_ENABLED` is
relaxed-bound onto the typed `agentflow.kafka.producer` — both arrive via the same `envFrom`). Values live in `values.yaml` (`configMap.data`), overridden by the overlay;
the schema makes `configMap.data` an object of string values and the default is exactly two keys.

| Key | Default (`values.yaml`) | Overlay (`values-local.yaml`) | Required | Notes |
|---|---|---|---|---|
| `SPRING_PROFILES_ACTIVE` | `kubernetes` | (unchanged) | **yes** | Selects the `kubernetes` profile — never `local`, never `prod`-like |
| `AGENTFLOW_DEPLOYMENT_ENVIRONMENT` | `kubernetes` | (unchanged) | **yes** | Deployment tagging / telemetry environment |
| `AGENTFLOW_KEYCLOAK_ISSUER_URI` | (absent — the kubernetes profile renders it via the overlay, or nowhere) | `http://localhost:8083/realms/agentflow` | **yes — no default in the kubernetes profile** | The realm URL that signs tokens; missing → **boot fails loudly**, for every deployment, not just the local demo |
| `AGENTFLOW_KAFKA_PRODUCER_ENABLED` | (absent — the kubernetes profile defaults the producer to `true`) | `"false"` | no | Relaxed binding on the typed `agentflow.kafka.producer.enabled` — the local demo render keeps the publisher off (the kind cluster runs the broker stack; the render proves the pod contract, never a live message flow), so the overlay disables the publisher bean; **a real deployment never sets this** |

Secrets never ride in a ConfigMap. They arrive via `envFrom` secretRef (see [Secrets](#secrets-envfrom-secretref--name-only)). When `kafka.enabled=true` the ConfigMap additionally renders four non-secret Kafka wiring keys (`AGENTFLOW_KAFKA_BOOTSTRAP` / `_SECURITY_PROTOCOL` / `_SASL_MECHANISM` / `_SSL_TRUSTSTORE_LOCATION`) — see [Kafka client wiring](#kafka-client-wiring--the-chart--app-connection-s15-44).

### Secrets (envFrom secretRef — name only)

The chart wires secrets **name-only** — no credential field is ever committed, rendered or logged:

| Secret | Rendered where | Contents it is expected to carry | Never committed |
|---|---|---|---|
| `roles.<role>.secretRefs[]` | each role Deployment's `envFrom` | `AGENTFLOW_REDIS_PASSWORD` (required — no default), and anything else the role needs | values, ConfigMap, Git, logs, metrics, traces |
| `migrations.secretRef` | the migration Job's `envFrom` | `FLYWAY_URL` / `FLYWAY_USERNAME` / `FLYWAY_PASSWORD` — all three required by the Job | same |
| `kafka.security.secrets.*` (when `kafka.enabled`) | each role Deployment's `envFrom` (REQUIRED refs — a missing mirror leaves the pod in `CreateContainerConfigError`) | the per-role `AGENTFLOW_KAFKA_SASL_JAAS_CONFIG` (the mirrored KafkaUser credential) + the shared `AGENTFLOW_KAFKA_TRUSTSTORE_PASSWORD` — see [Kafka client wiring](#kafka-client-wiring--the-chart--app-connection-s15-44) | same |

The local overlay renders `agentflow-local-secrets` into **every** role — the local-only demo idiom;
a production profile gives each role its **own** secret (name only), never a shared one. A role that
declares no `secretRefs` renders no `envFrom` block at all — the workload boots against the ConfigMap
and a default.

| SecretRef | Shape | Notes |
|---|---|---|
| `roles.<role>.secretRefs[]` | `{name, optional}` (string, `optional?` default `false`) | Per-role — additive, no shared scope. An absent `secretRefs` list = no `envFrom` |
| `migrations.secretRef` | string (name only) — `optional` | The Job's secret — absence renders no `envFrom` and the Job fails loudly at runtime with the exact missing-key message |

### Migrations Job — the Kubernetes contract

The controlled, one-shot migration step (`templates/job.yaml`) — the single source of
truth for schema migrations (S15-31): the app never migrates (`spring.flyway.enabled=false`)
and no workload starts before the Job completes. Its bound block:

| Value | Default | Validation (schema) |
|---|---|---|
| `migrations.enabled` | `true` | boolean — the local overlay also enables it (S15-31 — the migration Job is the release step, not a per-replica concern) |
| `migrations.secretRef` | `null` (name only) | string — no reference to a secret file path |
| `migrations.ttlSecondsAfterFinished` | `86400` | integer, ≥ 1 — measured in seconds (the schema rejects `-1` with a misleading message, so it is bounded) |
| `migrations.backoffLimit` | `2` | integer, 0–10 |
| `migrations.activeDeadlineSeconds` | `600` | integer, 1–3600 — a bound in minutes, never an ever-running Job |
| `migrations.resources` | `250m / 512Mi` request, `1000m / 1Gi` limit | required shape (`requests`/`limits`, millicores or `"1000m"`, memory `Mi"`/`Gi"`) — the schema rejects a typo like `1000Gi` |

The Job is `batch/v1`, `pre-install,pre-upgrade` hook, `hook-weight: "-10"` (runs **before** any
Deployment is created or updated), `hook-delete-policy: before-hook-creation`, wired to the in-repo
`com.example.agentflow.tooling.FlywayMigrate` entry point. It exits `1` on a failed migration or `2`
on a missing `FLYWAY_*` connection — both are visible in the pod log and in `kubectl get jobs -n <ns>`.

### Helm values surface (schema-validated)

`values.schema.json` is an **additionalProperties: false** contract — a missing, extra or mistyped
key **fails `helm lint` / `helm template`**, before the pod ever starts. The gate is the lint, not a
runtime check: the chart knows nothing about your values at `helm lint` time.

| Value | Required | Default | What it does |
|---|---|---|---|
| `image.repository` | **required** | — | The OCI image (the one AgentFlow artifact — no per-role image) |
| `image.tag` | **required** | — | The image tag — pin it or **the digest** (`image.digest` — wins over the tag), never `latest`. The chart default is the local-dev tag `local`; override it for any real deployment |
| `image.digest` | optional | `""` | sha256 pin — preferred for production |
| `image.pullPolicy` | optional | `IfNotPresent` | never `Always` in production (no extra pulls per rollout) |
| `image.pullSecrets` | optional | `[]` | e.g. private-registry credentials — **names only, never bodies** |
| `nameOverride` / `fullnameOverride` | optional | `""` (→ deterministic `fullname`) | Name-override knobs — empty means no override |
| `serviceAccount.create` | optional | `true` | One least-privilege SA per role (+ one for the Job). With `false`, no SA manifests render and workloads reference the pre-created per-role names — the missing-ServiceAccount fail-fast check (`check-helm-service-accounts.sh`) reports `SA(<role>)` loud, never a pod stuck in `ContainerCreating` |
| `roles.<role>` | **required** (validated — `replicaCount` ≥ 1, `resources` shape) | see [the default `values.yaml`](../../infra/helm/agentflow/values.yaml) | `enabled`, `replicaCount` (1–50), `env` (the role flags — additive), `secretRefs` (per-role), `resources` (required) |
| `podAnnotations` | optional | `{}` | e.g. a CI stamp — labels never carry tenant/user/run ids |
| `podSecurityContext` | optional | `runAsNonRoot`, uid 10001, `fsGroup` 10001, `seccompProfile: RuntimeDefault` | Never `runAsUser: 0`, never `privileged: true` |
| `containerSecurityContext` | optional | `allowPrivilegeEscalation: false`, `readOnlyRootFilesystem: true`, `capabilities.drop: [ALL]` | Never `needsPrivileges`/`allowPrivilegeEscalation: true` |
| `service` | optional | `port: 8080`, `targetPort: http` | The API's ClusterIP Service — `type: ClusterIP`, never `LoadBalancer` |
| `configMap` | optional | `create: true` + the two defaults | `create` (default `true`), `name` (override), `data` (the two defaults) |
| `probes` | optional | see the [deployment guide](README.md#probes--process-level-only) | `startup` / `readiness` / `liveness` — `httpGet` at the actuator health groups |
| `migrations` | see [above](#migrations-job--the-kubernetes-contract) | `enabled: true` | The migration Job block |
| `ingress` | optional | `enabled: true` (`className: kubernetes.io/ingress-nginx`, placeholder host, TLS disabled) | One Ingress — API only — `enabled`, `className`, `annotations`, `hosts[]` (required), `tls` (`enabled` + `secret` — name only) |
| `networkPolicy` | optional | `enabled: true`; `dns: true` (a single flat DNS egress block); `ingress.allowedFrom: null` (deny-all ingress); `egress.destinations[]` (additive — default: postgres + redis + kafka + keycloak) | `enabled`, `dns` (boolean), `ingress.allowedFrom` (null = deny-all ingress; a `{namespaceSelector, podSelector}` pair to permit), `egress.destinations[]` (`{name, ports, roles, podSelector?}` — additive) |
| `kafka` | optional | `enabled: false`; `bootstrapServers: ""`; `security.protocol: "SASL_SSL"`, `security.mechanism: "SCRAM-SHA-512"` (schema-pinned — a plaintext or foreign-mechanism render is refused); `security.secrets.{credentialsSecretPrefix, truststoreSecretRef, truststorePasswordSecretRef}` (names only) | The Kafka client wiring — see [Kafka client wiring](#kafka-client-wiring--the-chart--app-connection-s15-44). `enabled: true` requires a non-empty `bootstrapServers` (the internal bootstrap Service DNS — never a hardcoded broker address) |
| `emptyDirSizeLimit` | optional | `"200Mi"` | The bounded `/app/tmp` tmpfs — never unbounded |
| `nodeSelector` / `tolerations` / `affinity` | optional | `{}` / `[]` / `{}` | Per-role scheduling — never secrets, never node pinning in values |
| `podSecurityContext.fsGroup` / `runAsUser` | optional | — | Carried from the pod template — never mutating the default |

### Resource budgets — the fixed contract

Every role carries `resources` (required — the schema rejects a missing one). `api` and
`workflow-worker` share `250m / 512Mi` → `1000m / 1Gi`; `ingestion-worker` carries the headroom
`250m / 768Mi` → `1000m / 1.5Gi` (Tika/PDFBox not measured yet). The Job shares the api envelope
(`250m / 512Mi` → `1000m / 1Gi`). The heap contract is `-XX:MaxRAMPercentage=50.0` in
`infra/docker/Dockerfile` — the heap max **tracks the limit**, so a 1 Gi limit ⇒ 512 MiB heap max.

### Probes — the fixed contract

Process-level, **never provider-dependent** (S15-08): a transient Redis/Garage/Keycloak outage never
restarts an otherwise healthy pod.

| Probe | Path | Delay / period / timeout / failureThreshold |
|---|---|---|
| Startup | `/actuator/health/liveness` | 10 s / 5 s / 3 s / 30 |
| Readiness | `/actuator/health/readiness` | 5 s / 5 s / 3 s / 3 |
| Liveness | `/actuator/health/liveness` | 15 s / 10 s / 3 s / 3 |

The full per-probe table is in the [deployment guide](README.md#probes--process-level-only). The chart
defaults are the fixed envelope in `values.yaml` — change them only with a measurement.

## Local development — bootRun + Compose profile

`bootRun --spring.profiles.active=local` (or the Compose `full` profile) reads the local profile
(`application-local.yml`) — active local-development defaults for everything. The git-ignored
`.env` (copied from `.env.example`) is the developer's input, never the repo's.

| Key | Required | Local default | Notes |
|---|---|---|---|
| `SPRING_PROFILES_ACTIVE` | **yes** | `local` | Set by `bootRun`/compose, never committed |
| `AGENTFLOW_DB_HOST` / `AGENTFLOW_DB_PORT` / `AGENTFLOW_DB_NAME` / `AGENTFLOW_DB_USERNAME` | **yes — the local profile** | `localhost` / `5432` / `agentflow` / `agentflow` | The typed PostgreSQL contract — the local profile sets the non-secret four; the URL is composed by the app, host/port/name never leave it |
| `AGENTFLOW_DB_PASSWORD` | **yes — the local profile** | — | Fail-fast when missing. Never committed — local defaults live only in the git-ignored `.env` |
| `AGENTFLOW_KEYCLOAK_ISSUER_URI` | no | `http://localhost:8083/realms/agentflow` | The local Keycloak realm (identity profile) |
| `AGENTFLOW_SERVICE_CLIENT_SECRET` | **yes** — only for an M2M worker path (the `ServiceAccountClientSecret` adapter, the role assigner) | — | The M2M client secret — never in Git, the image, logs or telemetry |
| `AGENTFLOW_KAFKA_BOOTSTRAP` | no | `localhost:9092` | The local broker (messaging/full profile) — bound by the `agentflow.kafka.producer.bootstrap-servers` key |
| `agentflow.outbox.publisher.poll-interval-ms` | no | `1000` (floor `100`) | The outbox publisher poll-loop cadence (S06-07): the driver `messaging.worker.OutboxPublisherLifecycle` sleeps this long between `pollOnce` passes; the loop is gated by `agentflow.kafka.producer.enabled` + `agentflow.database.enabled` (both off by default — the local profile turns the producer on and wires the database, so the loop runs there) |
| `AGENTFLOW_REDIS_HOST` / `AGENTFLOW_REDIS_PORT` | no | `localhost` / `6379` | The local Redis service |
| `AGENTFLOW_REDIS_PASSWORD` | no | (empty) | The local profile ignores a missing password — production always sets it |
| `AGENTFLOW_OBJECT_STORAGE_ENDPOINT` | no | `http://localhost:3900` | The local Garage S3 API |
| `AGENTFLOW_OBJECT_STORAGE_BUCKET` | no | `agentflow` | The private bucket |
| `AGENTFLOW_OBJECT_STORAGE_REGION` | no | `garage` | The Garage region |
| `AGENTFLOW_OBJECT_STORAGE_ACCESS_KEY` / `AGENTFLOW_OBJECT_STORAGE_SECRET_KEY` | **yes** — only when a storage consumer is wired (`agentflow.storage.enabled=true`) | — | Environment-only credentials, never bound by the typed `agentflow.storage.*` group (it carries no credential field) |
| `AGENTFLOW_OTLP_ENDPOINT` | no | `http://localhost:4318` | The local collector HTTP port (OTLP gRPC at 4317) |
| `agentflow.ai.provider` | no | unset = no provider | `fake` for the CI/local-demo idiom; `openai` for the real provider — **never** in production with `fake` |
| `agentflow.ai.provider.openai.api-key` | required for `openai` | (unset) | or the `OPENAI_API_KEY` env var — never committed |
| `agentflow.ai.provider.openai.model` / `.base-url` | no | `gpt-4o-mini` / OpenAI public endpoint | The `openai` provider's model and endpoint |
| `agentflow.ai.provider.openai.embedding.enabled` / `.api-key` / `.base-url` / `.model` | no | unset = off | The opt-in embedding provider (S16-02) — `.model` default `text-embedding-3-small`, a fallback: the per-request knowledge-base pin wins; local Ollama example: `base-url: http://localhost:11434/v1`, `model: nomic-embed-text` (`docs/ai/provider-configuration.md`) |
| `agentflow.ai.provider.fake.mode` | no | `valid-plan` | The fake fixture's behaviour — local/CI only, never a production provider |

**`.env` placeholder ≠ a value to copy.** `.env.example` is a **template** — every value is a
placeholder (`CHANGEME`, `<...>`), never a working credential. `.env` itself is git-ignored and never
committed (`.gitignore`). Every key the template carries is one the app actually reads — verified
against `application-local.yml` / `application-kubernetes.yml` / `application.yml` and the
`agentflow.*` property groups:

- `AGENTFLOW_KAFKA_BOOTSTRAP` — the local profile binds it onto
  `agentflow.kafka.producer.bootstrap-servers` (nothing reads `spring.kafka.bootstrap-servers`);
- `AGENTFLOW_KEYCLOAK_ISSUER_URI` — bound onto `agentflow.security.issuer-uri` (no default in the
  kubernetes profile) — nothing reads `cloak.issuer` / `cloak.audience`;
- `agentflow.ai.provider` / `agentflow.ai.provider.openai.{model|base-url}` + `OPENAI_API_KEY` — the
  AI provider wiring (`fake` local/CI | `openai` production) — nothing reads `ai.provider` /
  `ai.chat.model` / `ai.api.key`;
- `AGENTFLOW_REDIS_HOST` / `AGENTFLOW_REDIS_PORT` / `AGENTFLOW_REDIS_PASSWORD`,
  `AGENTFLOW_OBJECT_STORAGE_*`, `AGENTFLOW_SERVICE_CLIENT_SECRET`, `AGENTFLOW_OTLP_ENDPOINT` — the
  local-profile values (the local profile and the S3 client read them directly);
- `AGENTFLOW_DB_HOST` / `AGENTFLOW_DB_PORT` / `AGENTFLOW_DB_NAME` / `AGENTFLOW_DB_USERNAME` — the local
  profile sets the non-secret four (localhost/5432/agentflow/agentflow), `AGENTFLOW_DB_PASSWORD` —
  the local profile relies on the git-ignored `.env`; the app composes the URL and wires the pool
  (`agentflow.database.enabled=true`), and fails startup with the exact missing-key message when a
  value is absent.

## Local demo-cluster Redis — `infra/helm/redis` (S15-20)

The Kubernetes demo cluster carries its own internal Redis — **not** a sidecar, not a hosted
service: an independently rendered Helm chart at `infra/helm/redis` in the same shape as the
app chart (pinned image, non-root Pod, health probe, no PVC, no external exposure).

### What it renders

| Resource | What it is |
|---|---|
| `Deployment` (1 replica) | `redis:8.10.2`, non-root (`uid 999`), `runAsNonRoot`, `readOnlyRootFilesystem`, `drop: ["ALL"]`, `no-priv-escalation`, a `command` overriding the entrypoint to pass a Secret-mounted `/etc/redis/redis.conf` (mode 0640) to `redis-server` |
| `Service` (`ClusterIP`, port 6379) | the only Service — no Ingress, no LoadBalancer/NodePort, no TLS, no cert-manager |
| `ServiceAccount` | the Pod's, never auto-mounted (`automountServiceAccountToken: false`) — the Redis never dials out and holds no token |
| `NetworkPolicy` | `ingress-only` from the API/worker pods (release namespace + matching `app.kubernetes.io/role`) on port 6379, deny-all egress |

No PVC — the demo cache is stateless by design (a run never depends on Redis, ADR-021). No
Ingress — Redis is internal-only by construction. No `ServiceAccount` token is mounted.

### Secrets

The chart references the credentials Secret **by name only**: `secretRef.name` + `secretRef.key`.
The Secret is created out of band and never rendered here:

```bash
kubectl create secret generic agentflow-redis-secret   --from-file=redis.conf=<local redis.conf>   # demo/local only — the file is not committed
```

A missing key or an unknown key in `secretRef` fails `helm lint` (the schema refuses it) —
the failure is visible at render time, never a runtime-only surprise. No password value
lives in `values.yaml`, in `values.schema.json` or in Git — the Secret carries the
credentials from the operator's `.env` or a real secret store (S15-21).

### Readiness — redis down is not "not ready"

`/actuator/health/readiness` is process-level (liveness requires the JVM to answer) —
it does **not** consult Redis. A Redis outage leaves the Pod ready and the rate
limiter degrades gracefully (Redis-backed limiter fails **open**, the app stays up and
ably serves). `/actuator/health/cache` is the non-critical group that carries the Redis
contributor and is honest about the outage when Redis is down (`503`) — an operator
observation, never a re-route signal.

### Shared across replicas

The API (and each worker) points at `agentflow-redis-agentflow-redis:6379`. Two API replicas
share one Redis — a shared rate-limit counter is the acceptance criterion (the
documented two-replica scale-out test; see the devlog). The health indicator is per-replica
and per-pod (`connected_clients` in Redis is evidence that both replicas are attached).

### Honest limitation — NetworkPolicy enforcement

The local kind cluster (`kindnet` CNI) does **not** enforce NetworkPolicy — the ingress
rules are rendered and applied but not enforced at the packet level (verified: a pod with a
label-different identity still reaches the Service). The NetworkPolicy is the correct
**contract** for the local demo and the CI gate — it fails closed on any managed cluster
with a policy-enforcing CNI — but the local kind cluster cannot prove the enforcement
by itself. A policy-enforcing CNI (Cilium/Calico) is the upgrade path; changing it is a
cluster operation and is **not** done by this task.

### The gate

```bash
bash scripts/check-helm-redis.sh
```

Verifies: schema negatives (bad port, unknown key with a secret-bearing field, missing
required key — all refused), one Service/Deployment/ServiceAccount/NetworkPolicy of the
expected shape, no credential material in the render, no external exposure, and two
self-tests (a planted LoadBalancer Service and a planted credential material — the gate
must fail on both).

## Local demo-cluster Keycloak — `infra/helm/keycloak` (S15-21)

The Kubernetes demo cluster carries its own internal Keycloak — **not** a sidecar, not a
Helm subchart of the app chart: an independently rendered Helm chart at
`infra/helm/keycloak` in the same shape as the app chart (pinned image, non-root Pod, HTTP
health probes, no PVC, no external exposure).

### What it renders

| Resource | What it is |
|---|---|
| `Deployment` (1 replica) | `quay.io/keycloak/keycloak:26.8.2`, non-root (`uid 1000`), **not** read-only rootfs (the in-image `start-dev` bytecode build requires a writable `/opt/keycloak/lib/quarkus`), `drop: ["ALL"]`, `seccompProfile: RuntimeDefault`, `args: ["start-dev", "--import-realm"]` — the H2 database is ephemeral (`emptyDir`, bounded 512Mi), so every boot re-imports the realm from the in-chart Git file |
| `Service` (`ClusterIP`, port 8080) | the only Service — no Ingress, no LoadBalancer/NodePort, no TLS |
| `ServiceAccount` | the Pod's, never auto-mounted (`automountServiceAccountToken: false`) — Keycloak dials no Kubernetes API |
| `NetworkPolicy` | `ingress-only` from the API role (`app.kubernetes.io/role: api`, release namespace selector, port 8080), deny-all egress |
| `ConfigMap` (realm) | the canonical `infra/compose/keycloak/realm-agentflow.json` (Git single source of truth) rendered **byte-identical** and mounted read-only at `/opt/keycloak/data/import` — the realm is imported at boot, never edited at rest |

### Issuer/audience wiring

The app chart's ConfigMap renders `AGENTFLOW_KEYCLOAK_ISSUER_URI` (`<hostname>/realms/agentflow` —
the in-cluster realm URL, `values-local.yaml`'s `keycloak.issuerUri`) and
`AGENTFLOW_SECURITY_AUDIENCE` (`agentflow-api` — the realm's fixed-audience contract). The API
validates the in-cluster Keycloak's tokens — signature, issuer, audience, expiry — against the
same `agentflow-api` audience.

### Secrets

The chart references the Secret **by name only**: `secretRef.name` + `secretRef.key`. The
Secret is created out of band (never in Git) and never rendered here:

```bash
kubectl --namespace agentflow-local create secret generic agentflow-keycloak-secret   --from-literal=AGENTFLOW_SERVICE_CLIENT_SECRET=<local-m2m-secret>   --from-literal=KEYCLOAK_ADMIN_PASSWORD=<admin-password>
```

The realm carries only the `${AGENTFLOW_SERVICE_CLIENT_SECRET}` placeholder — the value
resolves from the Secret-mounted env at `--import-realm` time, never in the chart, the
ConfigMap or Git.

### Smoke-job token

`scripts/get-service-token.sh` port-forwards the Keycloak Service, posts the `client_credentials`
grant with the m2m secret from the environment (`AGENTFLOW_SERVICE_CLIENT_SECRET`), decodes
the token's `iss`/`aud` to the stderr log, and prints the token to stdout for callers to
capture. `scripts/smoke-k8s.sh --acquire-token` uses it — the token is never printed.

### The gate

```bash
bash scripts/check-helm-keycloak.sh
```

Verifies: lint, schema negatives (out-of-range port, hostname without a scheme, missing
required `secretRef.name`, unknown key), the default render (one ConfigMap realm
byte-identical to the Git file, one Service ClusterIP, one Deployment non-root pinned image
emptyDir-only data mount, one ServiceAccount no token, one NetworkPolicy ingress from the API
role only), no credential material in the render or the chart, no external exposure (no
Ingress / LoadBalancer / NodePort / TLS / admin-console path), and self-tests (a planted
LoadBalancer Service, a planted credential material, a planted admin-console Ingress).

### Honest limits

- The realm's service account (`agentflow-service`) carries **no catalogue roles** — the realm
  convergence is an acknowledged S04-04 follow-up. A token still validates (the API validates
  signature, issuer, audience, expiry) but holds no `workflow:read`/`ops:*` claims, so an
  authenticated call returns an honest **403** at the controller layer. The authenticated
  CRUD half of the acceptance is blocked until the realm is converged.
- The local kind cluster cannot enforce NetworkPolicy at the packet level (kindnet CNI) — the
  ingress rules are rendered and applied but not enforced locally (same honest limitation as
  the Redis chart).
- The demo cluster has a **cloud-native PostgreSQL** — the smoke gate's migration-Job
  check runs against the release (default and local overlays); the DB-access and
  deterministic-workflow checks skip honestly without a bearer token / pinned workflow id.

## Local demo-cluster Garage — `infra/helm/garage` (S15-22)

The Kubernetes demo cluster carries its own internal Garage — **not** a sidecar, not a
Helm subchart of the app chart: an independently rendered Helm chart at `infra/helm/garage`
in the same shape as the app chart (pinned image, non-root Pod, health probes, two PVC
envelopes, no external exposure). It is a **single-node** profile (`replication_factor = 1`,
one replica, no HA) — a local demo contract, never a production S3 claim.

### What it renders

| Resource | What it is |
|---|---|
| `StatefulSet` (1 replica) | `dxflrs/garage:v2.4.1` (pinned by digest), non-root (`uid 999`), `readOnlyRootFilesystem`, `drop: ["ALL"]`, `fsGroup: 999`, `checksum/config` annotation, startup/readiness/liveness probes via `/garage health` (the image ships no shell) |
| `Service` (`ClusterIP`, port 3900) | the S3 API — no Ingress, no LoadBalancer/NodePort, no TLS; **no admin API** (no `[admin]` section rendered) |
| `ServiceAccount` | the Pod's, never auto-mounted (`automountServiceAccountToken: false`) — Garage dials no Kubernetes API |
| `ConfigMap` (`garage.toml`) | the non-secret `garage.toml`, mounted read-only at `/etc/garage.toml` — `rpc_secret` is **never** here |
| `NetworkPolicy` | `ingress-only` from the API/worker roles (`app.kubernetes.io/role` matching `api`/`workflow-worker`/`ingestion-worker`, release namespace selector, port 3900), deny-all egress |
| `volumeClaimTemplates` | `meta` (1Gi) + `data` (5Gi), `ReadWriteOnce`, cluster default storageclass |

### Bootstrap

At first boot the chart passes `--single-node --default-bucket` with
`GARAGE_DEFAULT_BUCKET=agentflow` (non-secret, in `values.yaml`) and the Secret-provided
`GARAGE_DEFAULT_ACCESS_KEY` / `GARAGE_DEFAULT_SECRET_KEY` / `GARAGE_RPC_SECRET` — the same
boot contract as the Compose `core` profile. The bootstrap creates the bucket and a default
access key — **demo-only**; the runtime-credential provisioning (a least-privilege,
non-default key for the app's storage role) is the **app chart's** storage block and
`scripts/garage-provision-k8s.sh` (S15-23).

### Secrets

The chart references the Secret **by name only**: `secretRef.name` + `secretRef.optional`
(`false` by default — a missing Secret fails the render/boot loudly, never silently empty).
The Secret is created out of band (never in Git) and never rendered here:

```bash
kubectl --namespace agentflow-local create secret generic agentflow-garage-secret   --from-file=GARAGE_DEFAULT_ACCESS_KEY=<local-access-key>   --from-file=GARAGE_DEFAULT_SECRET_KEY=<local-secret-key>   --from-file=GARAGE_RPC_SECRET=<local-rpc-secret>
```

### The gate

```bash
bash scripts/check-helm-garage.sh
```

Verifies: lint, schema negatives (out-of-range port, secret-bearing unknown key inside
`secretRef`, missing required key), the rendered shape (one StatefulSet — 1 replica, meta+data
volumeClaimTemplates, pinned digest, `--single-node` args, non-root, read-only rootfs, checksum
annotation, `envFrom` by name only, probes; one Service ClusterIP 3900; one ServiceAccount no
token; one ConfigMap with no secrets; one NetworkPolicy ingress-only from the API/worker roles),
no credential material in the render or the chart, **no external exposure** (no Ingress /
LoadBalancer / NodePort / TLS / cert-manager / admin API), and self-tests (a planted
LoadBalancer Service and planted `rpc_secret` material must both be rejected).

### App-side storage wiring (S15-23)

The app chart carries the storage wiring in a dedicated `storage` block (`values.yaml`):

```yaml
storage:
  enabled: false                    # the default render leaves storage off
  endpoint: ""                      # required when enabled: true — no default, never a localhost default
  bucket: "agentflow"
  region: "garage"
```

The values schema enforces the contract: `enabled: true` requires a non-empty `endpoint`
(`pattern: ^https?://.+` — no localhost default anywhere), while `enabled: false` leaves
`endpoint` absent by construction. When `enabled`, the chart renders the non-secret `AGENTFLOW_OBJECT_STORAGE_*`
entries (`ENABLED=true`, `ENDPOINT`, `BUCKET`, `REGION`) into the ConfigMap (`AGENTFLOW_OBJECT_STORAGE_ENABLED`,
`AGENTFLOW_OBJECT_STORAGE_ENDPOINT`, ... — camelCase canonical keys, never values) and, for the
three storage roles (`api` / `workflow-worker` / `ingestion-worker`), one name-only
`envFrom: secretRef` entry per role pointing at the runtime Secret
(`agentflow-garage-runtime-secret` by default). The runtime Secret carries the two credential
keys (`AGENTFLOW_OBJECT_STORAGE_ACCESS_KEY` / `AGENTFLOW_OBJECT_STORAGE_SECRET_KEY`) and is
**distinct** from the bootstrap Secret (`agentflow-garage-secret`) — different Secret references,
never the same object.

The `enabled: false` default (the schema enforces the endpoint rule only when enabled) keeps the
default render storage-less — no runtime Secret reference, no storage ConfigMap entries, no 3900
egress beyond the keycloak/postgres/redis/kafka destinations. The local overlay flips storage on
with the in-cluster endpoint (`http://agentflow-garage-agentflow-garage:3900`) and one
`secretRef` per storage role, so a local deploy works against the demo Garage without any value
carrying a credential.

The runtime key is least-privilege: read+write on the bucket, never `--owner`, never
`--create-bucket` — provisioned by [`garage-provision-k8s.sh`](../../scripts/garage-provision-k8s.sh),
which shells into the Garage pod (admin path, `ADR-024` rule 5) and never prints credential material:

```bash
bash scripts/garage-provision-k8s.sh                       # bucket + runtime key + Secret (idempotent)
bash scripts/garage-provision-k8s.sh --new-key <new>       # rotation: re-point the runtime Secret at a NEW key
```

The credential is only available at creation time — the script never re-writes the Secret when
the key already exists, and never prints it. The bootstrap key (demo contract) is never reused as
the runtime credential.

### Honest limits

- The local kind cluster cannot enforce NetworkPolicy at the packet level (kindnet CNI) — the
  ingress rules are rendered and applied but not enforced locally (same honest limitation as
  the Redis/Keycloak charts).
- The app's egress to Garage (port 3900) is wired by the **app chart's** storage block
  (S15-23) — the three storage roles egress to the Garage Service, and the app reads
  `AGENTFLOW_OBJECT_STORAGE_*` from the app chart's ConfigMap + the runtime Secret.
- The single-node profile is a demo contract — no replication, no HA, no SLO. It **is**
  backed up: WAL archiving + daily base backups + 30d retention + a verified PITR drill
  via the Barman Cloud Plugin (S15-32, 2026-12-04; see
  `infra/postgresql/backup/README.md` and `docs/runbooks/postgresql-backup-restore.md`).
  The `meta`/`data` envelopes (1Gi/5Gi) are starting envelopes, never guarantees.

## Local demo-cluster PostgreSQL — `infra/postgresql/cluster` (S15-27/S15-28)

The demo cluster's database is a CloudNativePG `Cluster` in the dedicated `agentflow-data`
namespace — not a Helm chart and never rendered by the app chart: the operator
(`infra/postgresql/operator/`, S15-26) manages instances and Services, the namespace is
Git-owned (`kubectl apply`), and the app chart renders none of it. The contract owner is
[`infra/postgresql/cluster/README.md`](../../infra/postgresql/cluster/README.md); the
architecture view is [`postgresql-kubernetes.md`](../architecture/postgresql-kubernetes.md).

| Setting | Value (local profile) | Source |
|---|---|---|
| Instance count | 1 (`ha-test` overlay: 3, opt-in) | the manifest |
| Image | `ghcr.io/cloudnative-pg/postgresql:18-standard-trixie@sha256:642f8994614f9cd395c59d29092d2c4b6e8d36694b27c76f16a3a5fecfb0343d` | the manifest (S15-27) |
| StorageClass | `standard` (kind default, `rancher.io/local-path`) — **explicit** | `spec.storage.storageClass` (S15-28) |
| Access mode | `ReadWriteOnce` — **explicit** | `spec.storage.pvcTemplate.accessModes` (S15-28) |
| PVC size | `10Gi` per instance — **explicit; cannot be decreased; not in-place expandable** (`allowVolumeExpansion: false`) | `spec.storage.size` (S15-28) |
| Resources | requests `250m`/`512Mi`, limits `1000m`/`1Gi` | `spec.resources` (S15-28) |
| Capacity guard | human-checked: warn **8 Gi** (80%), critical **9 Gi** (90%) — `du -sh /var/lib/postgresql/data` in-pod; no enforcement (verified: a 512 Mi PVC written 1 Gi) | the cluster README |
| Reclaim | `Delete` (PV deleted with the PVC) — the PVC is **not** a backup; off-cluster retention lives in the `agentflow-backups` object store (WAL archive + daily base backup, 30d, verified drill — S15-32); a production-like profile still needs a Retain-reclaim StorageClass or a snapshot path | the StorageClass + the README + the runbook |
| Backup (S15-32) | Barman Cloud Plugin (`barman-cloud.cloudnative-pg.io`, `isWALArchiver: true`) — WAL archiving + `ScheduledBackup/agentflow-backup` (`method: plugin`, daily 04:00 UTC) + `ObjectStore/agentflow-backups` (path-style, 30d retention, gzip); credential Secret `agentflow-backup-credentials` held out of band; restore is `recovery` bootstrap into a **separate** Cluster — never in place on the primary | `infra/postgresql/backup/` + `docs/runbooks/postgresql-backup-restore.md` |

No WAL separation (`spec.walStorage` unset — no measured justification). The PVC is not a
recovery point — the off-cluster backup path (S15-32) is the recovery point, and the PVC
reclaim stays `Delete` on this demo profile. The PVC size is an accounting envelope, not
an enforced quota — kind local-path does not enforce it at the filesystem level.

### PostgreSQL parameters — `spec.postgresql.parameters`

The demo profile sets (verbatim from the manifest — the `ha-test` overlay carries the same set):

| Parameter | Value | Why |
|---|---|---|
| `timezone` | `UTC` | Deterministic, timezone-independent timestamps (ADR-028) |
| `max_connections` | `100` | The shared cap the API/Worker pools (S15-30) must respect — never raise without re-deriving the per-role pool budget |
| `shared_buffers` | `256MB` | Fixed base sized against the memory budget (the README's capacity table) |
| `work_mem` | `8MB` | Burst memory; not 800MB — 100 connections are a cap, not a simultaneous-sort baseline |
| `maintenance_work_mem` | `128MB` | VACUUM/ANALYZE headroom |
| `effective_cache_size` | `1GB` | Honest hint, not an allocation |
| `wal_buffers` | `16MB` | Fixed base |

The WAL-archiver plugin (S15-32) sets `archive_mode` and related parameters at reconcile
time — the defaults above are deliberately not overridden.

### Day-to-day and upgrade procedures

The PostgreSQL operational surface is split between two runbooks:

- **Everyday operation** — status, primary/replica, connections, WAL/backup, events,
  capacity, scale change, maintenance window, restore drill, troubleshooting:
  [`docs/runbooks/postgresql-operations.md`](../runbooks/postgresql-operations.md)
  (S15-35).
- **Changes** — operator upgrade, minor image update, major image update (pre-backup /
  extension gate / rehearsal / post-upgrade validation / rollback limits + forward fix):
  [`docs/runbooks/postgresql-upgrade.md`](../runbooks/postgresql-upgrade.md)
  (S15-35).

The backup/PITR procedure stays in
[`docs/runbooks/postgresql-backup-restore.md`](../runbooks/postgresql-backup-restore.md) —
the ops runbook points at it rather than duplicating it.

## App-side connectivity — the chart → app wiring (S15-30)

The app-side connection contract lives in [`postgresql.md`](postgresql.md) — this section is the
summary. The chart renders, from the dedicated `postgresql` block (schema-enforced, required
when enabled), the non-secret wiring the kubernetes profile reads:

| Setting | Value (local profile) | Source |
|---|---|---|
| `postgresql.enabled` | `true` (local overlay) / `false` (default — the schema fails `helm lint`/`helm template` without `name`/`username`, and without `host` when enabled) | the overlay |
| `postgresql.host` | `agentflow-rw` — the CNPG read-write Service DNS, never Pod names or IPs | the overlay |
| `postgresql.port` | `5432` | the overlay |
| `postgresql.name` | `agentflow` | the overlay |
| `postgresql.username` | `agentflow_app` — the least-privilege runtime role (ADR-029) | the overlay |
| `postgresql.tls.enabled` | `true` — plain HTTP is not a supported shape | the overlay |
| `postgresql.tls.caSecretRef` | `agentflow-postgresql-ca-secret` — the operator-generated CA Secret (a name, never the material) | the overlay |

The password never rides in the ConfigMap — it arrives via `envFrom` per-role `secretRefs`
(`roles.<role>.secretRefs[]` — one name-only ref per role carrying the single key
`AGENTFLOW_DB_PASSWORD`, the release-namespace mirror provisioned by
`scripts/bootstrap-roles.sh --release-namespace <release>`). The app composes the JDBC URL
(`sslmode=verify-full&sslcert=/etc/agentflow/db-ca/ca.crt`) and fails boot loudly on a missing
host / name / username / password. The pool defaults (`max-size: 10`, `min-idle: 2`,
`max-lifetime-seconds: 1800`, `connection-timeout-seconds: 30`, `validation-timeout-seconds: 5`)
are the S03-18 starting values, reconciled against `max_connections: 100` and the replica
count in the budget table (see [`../architecture/database-configuration.md`](../architecture/database-configuration.md)).
Liveness stays process-level; the database contributor is added to the readiness group at runtime
by `DatabaseReadinessGroupPostProcessor` — a short database outage removes the pod from readiness
without restarting it.

## Kafka client wiring — the chart → app connection (S15-44)

The cluster lives in the dedicated `agentflow-kafka` namespace (Strimzi, ADR-030 §7 — the
architecture view is
[`kafka-kubernetes.md`](../architecture/kafka-kubernetes.md)); the app chart renders the
**client** side only. The chart carries the wiring in a dedicated `kafka` block
(`values.yaml`):

```yaml
kafka:
  enabled: false             # the default render leaves the Kafka wiring off
  bootstrapServers: ""       # required when enabled: true — the internal bootstrap
                             # Service DNS, never a hardcoded broker address or Pod IP
  security:
    protocol: "SASL_SSL"          # schema-pinned — a plaintext render is refused
    mechanism: "SCRAM-SHA-512"    # schema-pinned — a foreign mechanism is refused
    secrets:                      # names only — never values (invariant 8)
      credentialsSecretPrefix: "agentflow-kafka"
      truststoreSecretRef: "agentflow-kafka-truststore"
      truststorePasswordSecretRef: "agentflow-kafka-truststore-password"
```

When `enabled: true`, for every runtime role the chart renders:

| Surface | What it carries |
|---|---|
| ConfigMap | the four non-secret keys the kubernetes profile reads: `AGENTFLOW_KAFKA_BOOTSTRAP`, `AGENTFLOW_KAFKA_SECURITY_PROTOCOL`, `AGENTFLOW_KAFKA_SASL_MECHANISM`, `AGENTFLOW_KAFKA_SSL_TRUSTSTORE_LOCATION` (`/etc/agentflow/kafka-ca/ca.p12`) |
| Deployment `env` | `AGENTFLOW_KAFKA_CLIENT_ID` = `agentflow-<role>` — the KafkaUser identity name, per role, never shared (broker-side attribution matches the SCRAM identity and the audit trail) |
| Deployment `envFrom` | two REQUIRED name-only refs per role: `<credentialsSecretPrefix>-<role>-credentials` (the mirrored KafkaUser Secret — key `AGENTFLOW_KAFKA_SASL_JAAS_CONFIG`, the ready-made SCRAM JAAS config) and `truststorePasswordSecretRef` (the truststore integrity password — public CA material, not a Kafka credential) |
| Deployment `volumes` | `kafka-ca` — the `truststoreSecretRef` Secret projected read-only (`ca.p12` → `/etc/agentflow/kafka-ca/ca.p12`); only the file is projected, the password arrives via `envFrom` |
| Deployment `args` | The per-role publisher-off Spring arg (`--agentflow.kafka.producer.enabled=false`) for the worker roles — the single-publisher wiring (S16-27): the outbox claim is topic-agnostic, so a kafka-wired deploy runs exactly ONE publisher (the api role, which keeps the kubernetes profile default); command-line args outrank the env/yml property sources, so the profile needs no edit and no `AGENTFLOW_KAFKA_*` key is added (every such key is gate-bound — `check-helm-kafka.sh` Gate 6). Rendered only when `kafka.enabled` — the default render carries no Kafka wiring |

The mirrors are created in the release namespace by
[`kafka-provision-k8s.sh`](../../scripts/kafka-provision-k8s.sh) (the S15-29 mirror pattern —
names and keys only, values never decoded or printed):

```bash
bash scripts/kafka-provision-k8s.sh --namespace <release>   # idempotent mirror provisioning
```

The script mirrors only the three runtime roles (never the operations/smoke
identities), never decodes a value (the base64 payload is copied verbatim — rename
only), and FOLLOWS the source on rotation drift (a frozen mirror would lock the app
out after a SCRAM rotation — the drift is then completed by a rollout restart).

`enabled: true` means the mirrors exist — the refs are REQUIRED, so a missing mirror leaves the
pod in `CreateContainerConfigError` (the fail-loud posture for a persistent config error, never
a silent fallback). The local overlay (`values-local.yaml`) deploys the Strimzi stack (`kafka.enabled: true`,
the S16-08 clean-room contract) but keeps every publisher off — the
`AGENTFLOW_KAFKA_PRODUCER_ENABLED: "false"` key governs the api role and the chart's per-role
publisher-off args govern the worker roles — so the local kind demo render proves the probes
and the pod contract, never a live message flow. Under the single-publisher wiring (S16-27)
the api role is the only role whose outbox publisher runs in a kafka-wired deploy — the
[`kafka-kubernetes.md`](../architecture/kafka-kubernetes.md) §5 matrix carries the full
identity story.

The app-side contract (`application-kubernetes.yml`, bound onto the typed
`agentflow.kafka.*`):

| Env var | Default in the profile | Notes |
|---|---|---|
| `AGENTFLOW_KAFKA_CLIENT_ID` | (empty) | the per-role client identity; empty leaves the id to the broker |
| `AGENTFLOW_KAFKA_SECURITY_PROTOCOL` | `PLAINTEXT` | the development posture (the local overlay / dev box boots without credentials); the cluster rendering is `SASL_SSL` |
| `AGENTFLOW_KAFKA_SASL_MECHANISM` | `SCRAM-SHA-512` | the only mechanism the cluster's listener accepts |
| `AGENTFLOW_KAFKA_SASL_JAAS_CONFIG` | (empty) | the mirrored credential — arrives via `envFrom`, never a value in Git/values/logs |
| `AGENTFLOW_KAFKA_SSL_TRUSTSTORE_LOCATION` / `_TYPE` / `_PASSWORD` | `/etc/agentflow/kafka-ca/ca.p12` / `PKCS12` / (empty) | the truststore file is projected read-only; the password is integrity material for the public CA |
| `AGENTFLOW_KAFKA_MAX_POLL_INTERVAL_MS` / `_SESSION_TIMEOUT_MS` / `_HEARTBEAT_INTERVAL_MS` | `300000` / `45000` / `3000` | the consumer group-protocol tuning; the ingestion worker checks its long-poll timeout against `max.poll.interval.ms` at construction |
| `AGENTFLOW_KAFKA_BOOTSTRAP` | **none — no default on purpose** | a cluster deploy without the variable binds an empty value and the enabled producer fails loudly at construction instead of dialling a placeholder |

An incomplete credential or truststore wiring fails the startup loudly (`validate()` before the
client is built); a broker-rejected credential (SASL/SCRAM `AuthenticationException`) is
classified **permanent** — the event is held terminal for the DLQ (visible, never dropped)
instead of burning the publisher's bounded retries on a secret that can never succeed.

The gate is [`check-helm-kafka.sh`](../../scripts/check-helm-kafka.sh) (CI `helm-kafka-gate`):
the schema negatives (enabled without a bootstrap server, a PLAINTEXT protocol, a foreign
mechanism, a credential-shaped key and an unknown key inside `kafka.security.secrets`), the
default render carries zero Kafka wiring, the local overlay (D2=1 clean-room contract) carries
the wiring with the cluster values and keeps the publisher OFF, the
enabled render carries exactly the keys and name-only refs above, every rendered env key is
bound in the kubernetes profile (no hardcoded broker address), the provisioning script matches
the chart's names without decoding a value — plus self-tests against planted tampering (a
planted PLAINTEXT protocol, a planted JAAS credential value, a shared client id and a
planted publisher-on flag).

## Required vs optional — the summary

| Surface | Required at boot | Required at migrate | Optional (with a safe default) |
|---|---|---|---|
| Kubernetes (chart) | `image.repository`, `image.tag` (or `image.digest`); `SPRING_PROFILES_ACTIVE`, `AGENTFLOW_DEPLOYMENT_ENVIRONMENT`; `AGENTFLOW_KEYCLOAK_ISSUER_URI` (no default — every deployment); the Kafka mirrors + truststore (when `kafka.enabled` — REQUIRED refs, see the Kafka client wiring above) | `migrations.secretRef` + `FLYWAY_URL` / `FLYWAY_USERNAME` / `FLYWAY_PASSWORD` in the referenced Secret; the runtime Secret + its two credential keys (when storage is enabled — see the storage wiring below) | `image.digest`, `image.pullSecrets`, `image.pullPolicy`; `service*`; `probes`; `networkPolicy`; `ingress`; `emptyDirSizeLimit`; `nodeSelector`/`tolerations`/`affinity`; `podAnnotations`; the `storage` block (default: off — the three storage roles need it when storage is enabled); the `kafka` block (default: off) |
| Local (bootRun + Compose) | `SPRING_PROFILES_ACTIVE`; `AGENTFLOW_DB_*` | (none — Flyway is never run by bootRun) | `AGENTFLOW_KEYCLOAK_ISSUER_URI`, `AGENTFLOW_KAFKA_BOOTSTRAP`, `AGENTFLOW_REDIS_*`, `AGENTFLOW_OBJECT_STORAGE_*`, `AGENTFLOW_OTLP_ENDPOINT`, `agentflow.ai.provider` + `agentflow.ai.provider.openai.*`, `agentflow.outbox.publisher.poll-interval-ms` |

> **Never committed:** `FLYWAY_PASSWORD`, `AGENTFLOW_REDIS_PASSWORD`, `AGENTFLOW_SERVICE_CLIENT_SECRET`,
> `AGENTFLOW_OBJECT_STORAGE_ACCESS_KEY` / `..._SECRET_KEY`, the Kafka SCRAM JAAS config
> (`AGENTFLOW_KAFKA_SASL_JAAS_CONFIG` — the mirrored KafkaUser credential) and the truststore
> integrity password, Keycloak realm credentials, any
> Garage/Keycloak/admin credentials. The chart renders secret references by name only; a secret
> that is missing is a **runtime**, not a **render**, failure — the Pod is created with no
> `envFrom` and fails with the exact missing-key message, never booting against a missing database.
> (The Kafka refs are REQUIRED when `kafka.enabled` — a missing mirror leaves the pod in
> `CreateContainerConfigError`, the fail-loud posture.)

## References

- [`README.md`](README.md) — the deployment guide: Compose profiles, roles, budgets, rollout/rollback, local URLs, verification
- [`../runbooks/deployment.md`](../runbooks/deployment.md) — the operator procedure for deploying and rolling back (S15-18)
- `infra/helm/README.md` — the chart contract
- `infra/helm/agentflow/values.yaml` — the defaults (schema-validated)
- `.env.example` — the local `.env` template
- `docs/security/secrets.md` — the secrets policy and the per-role secret gate
- `docs/storage/garage-s3.md` — the Garage adapter guide (object storage credentials)
- `docs/runbooks/deployment.md` — deploy/upgrade/rollback runbook (S15-18)
- `infra/postgresql/cluster/README.md` — the PostgreSQL Cluster contract (S15-27/S15-28): explicit PVC/StorageClass/accessMode/size, capacity threshold, memory budget, reclaim/retention
- `postgresql.md` — the app-side connection contract (S15-30): read-write Service DNS, TLS verify-full, the pool budget, liveness/readiness split, reconnect behavior
- `docs/architecture/postgresql-kubernetes.md` — the CNPG architecture view (operator, topology, versions, storage/resources §9)
- [`../architecture/kafka-kubernetes.md`](../architecture/kafka-kubernetes.md) — the Kafka architecture + operations reference (Strimzi, the `tls` listener + SCRAM-SHA-512, the ACL matrix, the client wiring §5, the clean-deployment runbook §11)
- [`../runbooks/kafka-operations.md`](../runbooks/kafka-operations.md) — the Kafka operations runbook (S15-47, extended by S15-53): diagnostics (Compose + Kubernetes), safe commands, lag/rebalance, secret rotation
- [`../runbooks/kafka-recovery.md`](../runbooks/kafka-recovery.md) / [`../runbooks/kafka-upgrade.md`](../runbooks/kafka-upgrade.md) — the Kafka DR and upgrade runbooks (S15-50, S15-51)
