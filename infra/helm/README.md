# `infra/helm/` — Kubernetes deployment

Helm charts for the deployment profiles, rendered from Git and kept reproducible.
This directory holds **four charts** today: **`agentflow/`** — the three role Deployments
(API / workflow-worker / ingestion-worker) and a controlled migration Job from one
image (`S15-05` + `S15-06` + `S15-10`); **`redis/`** — the internal demo-cluster cache,
rendered by its own chart (`S15-20`); **`keycloak/`** — the internal demo-cluster
Keycloak, rendered by its own chart (`S15-21`); and **`garage/`** — the internal
demo-cluster Garage (single-node S3 object store), rendered by its own chart (`S15-22`).

## Chart: `agentflow`

Renders **three role workloads** from one image — one Deployment per enabled role
(`api` / `workflow-worker` / `ingestion-worker`), one ClusterIP Service for the API only,
one ConfigMap (non-secret config), one least-privilege ServiceAccount **per role**
(never shared, token not auto-mounted, no RBAC — S15-12), one NetworkPolicy **per workload**
(fail-closed deny-all ingress, bounded namespace+port egress — S15-13), one controlled migration Job (`pre-install,pre-upgrade` hook,
S15-10) and one Ingress publishing ONLY the API Service (S15-11). The three roles carry the app's `@ConditionalOnProperty` flags as container
env; the API role carries **no** consumer flag, so it never starts a worker. Secrets are
**never** in values, ConfigMap, Git or rendered artifacts: the chart renders per-role
`envFrom: secretRef` entries by **name only**, pointing at a pre-created Secret (S15-09).

```text
Chart.yaml          chart metadata (apiVersion v2)
values.yaml         defaults — per-role flags/replicas/resources/secretRefs, no secrets; the default image tag is the local-dev "local" — a real deploy pins it via --set image.tag / image.digest
values-local.yaml   local kind-cluster overlay (image tag local, one name-only secretRef per role, ingress disabled and migration Job enabled)
                     networkPolicies stay enabled — the local kind cluster carries no ingress controller, so the
                     policies render deny-all ingress exactly like the default render
values.schema.json  JSON schema for the values — helm lint fails on any missing/extra/mistyped key
templates/          sa.yaml, configmap.yaml, service.yaml, deployment.yaml, job.yaml, ingress.yaml, networkpolicy.yaml, _helpers.tpl
```

The chart is **rendered** by the acceptance gate — `helm lint` and `helm template` against
the local overlay, no cluster required — and since S15-15 it is also **deployed live** in the
local kind cluster (`helm install` revision 1 → `helm upgrade` revision 2, both smoke-verified
with readiness 200 and the API answering 401 unauthenticated; a deliberately failed revision 3 is
`failed` in `helm history` and was not counted as success; `helm rollback` revision 4 restored the
good image). It is intentionally narrower
than the full deployment: the **GitOps manifests** in `infra/argocd/` (S15-14) select this
chart — one Argo CD `Application` pinned to a full SHA (`values-local.yaml` as the local
environment overlay), one least-privilege `AppProject` whose whitelist covers exactly the
stateless kinds this chart renders. Argo CD is not live-deployed by this repository — the
manifests are manifest-only and statically gated (`bash scripts/check-argocd-gitops.sh`);
the live rollout/rollback evidence landed in S15-15 and the smoke gate in S15-17, and the
operator procedure for image updates, migration ordering, rollback and forward fixes is the
deployment/upgrade runbook — [`docs/runbooks/deployment.md`](../../docs/runbooks/deployment.md)
(S15-18). The Argo CD install/sync itself remains un-landed — no Argo CD instance exists in the
local demo cluster. Resource requests/limits are
**S15-07** and probes are **S15-08** — both are filled in and enforced by the schema and
the render gate. Do not describe this chart as "the deployment" — it is the base the
deployment is built on.

### The three roles

| Role | Enabling flags (container env) | Consumes | Exposed | Replicas | Resources (request / limit) |
|---|---|---|---|---|---|
| `api` | (none) | nothing — no worker topics | ClusterIP Service (`:8080`) | `roles.api.replicaCount` (default 1) | `250m / 512Mi` / `1000m / 1Gi` |
| `workflow-worker` | `AGENTFLOW_WORKER_LOOP_ENABLED=true` + `AGENTFLOW_WORKER_RECOVERY_ENABLED=true` | `agentflow.orchestration.workflow.requested.v1`, `agentflow.orchestration.step.requested.v1` | no Service (kubelet probes) | `roles.workflow-worker.replicaCount` (default 1) | `250m / 512Mi` / `1000m / 1Gi` |
| `ingestion-worker` | `AGENTFLOW_WORKER_INGESTION_LOOP_ENABLED=true` | `agentflow.document.ingestion-requested.v1` | no Service (kubelet probes) | `roles.ingestion-worker.replicaCount` (default 1) | `250m / 768Mi` / `1000m / 1.5Gi` |

One image, one shared ConfigMap, one least-privilege ServiceAccount per role (S15-12) and one NetworkPolicy per workload (S15-13). Workers are
never exposed — no Service, no ingress (S15-11). The chart renders exactly one externally addressable surface — the API's Ingress (see "External exposure (S15-11)" below). Scaling one role independently is a
per-role `roles.<role>.replicaCount` override (`--set roles.workflow-worker.replicaCount=3`).
The chart renders each role at the default scale today (one replica each). The workflow-worker scale-out has been verified live on the kind cluster (S15-16 — 2 replicas, restart tolerance, the fencing/inbox/uniqueness suite); autoscaling remains the separate, un-landed task.

### Resource budgets (S15-07)

Every role declares `resources` (request/limit) in `values.yaml`; the schema makes
`resources` required and validates the shape, so a role that forgets its budget fails
`helm lint` and `helm template`. The `api` and `workflow-worker` roles run the same
binary and the same measured envelope (S14-14: heap ≤ 80 MB used, ~200 MB committed, process
CPU ≤ 8 %, threads peak ~936), so they share a budget: `250m / 512Mi` request, `1000m / 1Gi`
limit — the `MaxRAMPercentage=50.0` pin (below) leaves the heap at 50 % of the 1 Gi limit.
The `ingestion-worker` role carries headroom rather than an invented-small number: Tika/PDFBox
and the embedding path are not measured yet, so it declares `250m / 768Mi` request and
`1000m / 1.5Gi` limit until the first build against this chart is measured. These are
starting envelopes, not SLOs — re-tune them from real measurements once a live database-backed deployment exists.

Heap sizing is the image's contract, not the chart's: `infra/docker/Dockerfile` pins
`-XX:MaxRAMPercentage=50.0`, so the JVM sizes its heap from the container's memory limit
(the 1 Gi limit ⇒ 512 MiB heap max), never the host's. The remaining ~50 % of the limit is
reserved for the JDK, Tomcat, off-heap buffers, threads and the `/app/tmp` tmpfs.

The container-level proof is `scripts/smoke-resources.sh` (below): it renders the chart
(the budget is read from the rendered manifest, never restated), boots the API and
workflow-worker roles under their declared limits with the limits enforced by Docker,
samples `docker stats` during a hold, and asserts no OOM, no restart loop and bounded
memory (≤ 90 % of the limit) plus a bounded clean exit. The ingestion-worker is verified
at the render level only — it needs the messaging profile to exercise.

### Probes (S15-08)

Startup, readiness and liveness are all **process-level**: they hit
`/actuator/health/liveness` (startup and liveness share that path),
`/actuator/health/readiness` (readiness). The app backs those groups with the
process-level `livenessState`/`readinessState` indicators (Spring Boot's availability-probes
auto-configuration — see the availability-probes block in `application.yml`), deliberately
**not** with any external provider (Redis, Garage, …): a transient provider outage must
never fail a probe and restart an otherwise healthy pod. The bare `/actuator/health`
aggregate and the non-critical `/actuator/health/cache` (in the local/kubernetes profiles,
where the `redis` contributor is grouped) are operator observations, not pod re-routing
signals — they report DOWN while the probes stay UP.

A note on the app config: an explicit `health.group.<name>.include: []` would **not** give
an empty group — Boot's `IncludeExcludeHealthContributorMembership` treats an empty include
set as "all indicators", which would fail the startup/readiness/liveness probes on a
down provider. The probes are therefore left to the availability-probes auto-configuration
(`management.endpoint.health.probes.enabled=true`, `add-additional-paths=false` — no bare
`/livez`/`/readyz` routes; the chart points at the `/actuator/health/<group>` paths).

The container-level proof is `scripts/smoke-probes.sh` (below): it renders the chart
(the probe paths are read from the rendered manifest, never restated), boots the API
container with Redis enabled and healthy, stops Redis for a bounded outage window, asserts
the startup/readiness/liveness paths stay 200 while the aggregate reports the outage
(`503`), the container stays up (no exit, no restart), and that the aggregate returns
`200` again once Redis is back.

### Secrets (S15-09)

Secrets live **outside** the chart, the values files, the ConfigMap and the repository — the chart carries only **per-role** `envFrom: secretRef` entries by name, and each role sees only the Secrets it names. A role with no refs renders no `secretRef` at all (never a phantom pointer at a shared Secret). The ref lives at `roles.<role>.secretRefs[]` in the values (`{name, optional}`), not at the top level — a compromised or mis-scoped role can never see another role's credentials through a chart-wide ref.

The values files and the whole rendered manifest set are gated by `scripts/check-helm-secrets.sh`: no credential-like key, no credential-shaped value, no secret material in the default overlay, the local overlay, the packaged release artifact, `.env.example` or any tracked `.env` — only placeholders (`CHANGEME`, `<...>`, `${...}`) and the pinned `sha256` digest. The local fixture (`values-local.yaml`) renders the same one ref into every role — that is the point of the local overlay, not a production topology; a production profile would give each role its own Secret via its own ref.

### Service account hook (S15-31)

The migration Job's SA (`<release>-migrations`) is rendered as a **Helm
`pre-install,pre-upgrade` hook** (`hook-weight: "-20"` — the SA exists before the
migration Job, which is `hook-weight: "-10"`, starts). Without this ordering, a Job
referenced by its SA would be created before the SA existed and would hang the release
with `ServiceAccount "<release>-migrations" not found`; the hook guarantees the SA
exists first. The migrations SA is rendered as a hook only — never as a normal release
document — so the SA and the Job are created together at hook weight and the normal
release never carries a duplicate. The Deployments reference their own SAs by name (plain
release documents, created by the release itself) — the app never uses the hook.
The SA is `automountServiceAccountToken: false` (token never auto-mounted) and carries no
RBAC (S15-12).

### Migration Job (S15-10)

One **controlled** migration step per release — never a per-replica concern and never
on application startup. `templates/job.yaml` renders a `batch/v1` Job (name
`<release>-migrations`) carrying the same image, the same non-root pod contract and the
same tmpfs mount as the Deployments; it `command:`-overrides the image entrypoint with the
in-repo `com.example.agentflow.tooling.FlywayMigrate` entry point (`java -cp /app/agentflow-app.jar
-Dloader.main=... org.springframework.boot.loader.launch.PropertiesLauncher`), which applies
the forward-only migrations from `classpath:migrations` with the Flyway line the app itself
uses. Migrations must never run concurrently: the Job is a Helm `pre-install,pre-upgrade`
hook with `hook-weight: "-10"` (it runs before any Deployment is created or updated) and
`hook-delete-policy: before-hook-creation` (the old Job is deleted before the new one is
created, so upgrades never leave stale finished Jobs behind). The app itself never migrates
(`spring.flyway.enabled=false`) and never ships migration init-containers.

The Job is **bounded**: `backoffLimit` (failed-attempt budget), `activeDeadlineSeconds`
(wall-clock budget — a broken migration fails loudly fast, never hangs a release), and
`ttlSecondsAfterFinished` (retention window keeping the finished Job and its pod logs
inspectable, then cleaned up). All three are schema-validated (backoffLimit 0–10,
activeDeadlineSeconds 1–3600, ttlSecondsAfterFinished ≥ 1). A migration that fails — wrong
credentials, unreachable database, checksum mismatch — exits `1` and the Job fails; a
missing `FLYWAY_*` connection exits `2` with the exact missing-key message (both are
visible in the pod log and the `kubectl get jobs` state).

The Job gets no `secretRef` unless one is declared: `migrations.secretRef` (optional,
`{name, optional}` — name-only, never a value) wires the Secret carrying the three
`FLYWAY_*` variables (`FLYWAY_URL` / `FLYWAY_USERNAME` / `FLYWAY_PASSWORD` — the contract
`FlywayMigrate` reads from the environment; the Gradle task passes the same three as `-D`
flags). Leave the key absent and the Job renders with no `envFrom` secret — it then fails
loudly at runtime with the exact missing-key message instead of booting against a missing
database. The Job carries **only** the `migrations.secretRef` envFrom (name only) — it is
self-sufficient by construction: it never reads the app ConfigMap (which is not guaranteed
to exist when a `pre-install` hook runs) and never renders a value. A value in the chart is
rejected by schema and forbidden by the gate.

The local overlay (`values-local.yaml`) **enables** the Job (`migrations.enabled: true`) plus
the `agentflow-migrator-credentials` secretRef, wired against the read-write Service with
TLS verification (`AGENTFLOW_DB_TLS_VERIFY_FULL=true`, the read-only CA mount — see
`infra/postgresql/cluster/cluster-local.yaml`). The local demo is the release artifact's
normal path: the migration Job runs against the same CloudNativePG read-write Service the
app connects to, before any Deployment is created or updated.

### External exposure (S15-11)

The chart publishes **exactly one external surface — the API's Ingress** (`templates/ingress.yaml`). Nothing else is exposed:

- **Workers** carry no Service and no ingress — no external address, only kubelet probes.
- **Infrastructure services** (PostgreSQL, Kafka, Redis, Garage, Keycloak) are never rendered by this chart — there is no Service, no Deployment and no Ingress to reach them, so they are unreachable from outside regardless of the cluster topology. Keycloak is the exception in a **different** sense: it is deployed by its **own** independently rendered chart (`infra/helm/keycloak`, S15-21 — see below), not by this chart.
- **The Keycloak admin console** is never published by any profile — the Keycloak chart renders no Ingress at all by default (the prod-like `ingress` block, off here, renders only the OIDC token endpoint + discovery + JWKS). The **Keycloak token endpoint** is the one documented exception to "only the API": for the local demo it is reached through a documented `kubectl port-forward` (below); a prod-like profile would publish it as a **separate ingress host owned by the Keycloak chart (S15-21)**, never by this chart.
- The Ingress routes **only** the API Service (`agentflow-agentflow`, port 8080 — the api role's ClusterIP Service) — one host, one path (`/`, Prefix). No worker path, no healthz, no actuator surface.

TLS handling is per-profile:

- **Local / demo** — plain HTTP. The local overlay (`values-local.yaml`) disables the Ingress entirely (`ingress.enabled: false`): the local kind cluster carries no ingress controller, so nothing could be published through one anyway. The local demo is reached through `kubectl port-forward` — the API (`kubectl port-forward svc/<release>-agentflow 8080:8080`) and the Keycloak token endpoint (`kubectl port-forward` to the Keycloak Service — never an admin console route).
- **Prod-like** — `ingress.enabled: true` + `ingress.tls.enabled: true` + `ingress.tls.secretRef.name: <cert-manager Secret — name only, never a value>`. TLS is terminated at the ingress controller by cert-manager issuing the certificate into the named Secret; this chart only references it by name (never renders the certificate material), and the cert must cover every host in `hosts`. A prod-like profile also sets the real host and `className` (e.g. `nginx` / `traefik` / `envoy`) — the default renders a placeholder host (`agentflow.example.com`) so the render gate exercises the Ingress. The app serves plain HTTP behind the terminator.

The schema enforces the TLS contract: `ingress.tls.enabled: true` without a `tls.secretRef` **fails `helm lint`/`helm template`** — a prod-like deploy can never ship a TLS block with no cert Secret. The default renders the Ingress (placeholder host) so the gate exercises it; a prod-like profile replaces the host.

The whole surface is gated by `scripts/check-helm-ingress.sh` (below): lint, one-Ingress/one-host/one-path, the backend Service and port match the API Service (no worker Service, no infra host anywhere in the rendered docs), the prod-like TLS render carries the TLS block with the named Secret (and a missing secretRef fails loudly), the local overlay renders **no** Ingress, and a self-test proves the gate fails on a planted Keycloak admin host.

### Service accounts (S15-12)

One **least-privilege ServiceAccount per role** — never a shared account — and **never** a
cluster-admin identity. The app holds no Kubernetes API token (it is a Spring Boot
service, not a controller), so:

- **one SA per enabled role** — `<fullname>-api`, `<fullname>-workflow-worker`,
  `<fullname>-ingestion-worker`, each named after its Deployment; the migration Job carries its
  own `<fullname>-migrations` SA (the Job is rendered only when `migrations.enabled`, and its
  SA only with it);
- **the SA token is never auto-mounted** — `automountServiceAccountToken: false` is
  rendered literally (no knob, no override — fail-closed by construction) on every SA
  object and every workload pod spec;
- **no RBAC is rendered at all** — no `Role` / `ClusterRole` / `RoleBinding` /
  `ClusterRoleBinding` anywhere in the render, so no workload ever carries the
  cluster-admin identity or any other permissions; the S15-12 gate asserts the full
  rendered set carries zero RBAC kinds and no `cluster-admin` string;
- `serviceAccount.create: false` is the only switch — the chart then renders no SA
  manifests and the workloads reference the (pre-created, external) per-role names.

The per-role name is `<fullname>-<role>` (truncated to fit the 63-character ServiceAccount
name limit, suffix preserved) — there is no name override and no shared escape hatch. The
name never rides in a values file or a ConfigMap; it is derived by `templates/sa.yaml`.

The whole policy is gated by `scripts/check-helm-service-accounts.sh` (below): lint, one SA
per enabled role with a matching role label, own SA per workload and Job, token never
auto-mounted, zero RBAC kinds and no cluster-admin anywhere in the render, the local
overlay renders no migrations Job/SA, and a self-test proves the gate fails on a planted
ClusterRoleBinding and a planted `automountServiceAccountToken: true`.

### Network policies (S15-13)

One **NetworkPolicy per workload** — the API, the workflow-worker, the ingestion-worker and the migration Job — and **neither** is a hand-rolled stub: every policy the chart renders denies all traffic by default and then opens exactly the ports the workload needs, fail-closed by construction.

**Ingress is deny-all by default.** The default render (and the local overlay) carries **no** ingress rule in any workload's policy — no webhooks, no health probes from the outside, no admin surface. A prod-like profile may declare exactly ONE ingress rule on the **API** policy, from one declared controller identity (`networkPolicy.ingress.allowedFrom.namespaceSelector.matchLabels.kubernetes.io/metadata.name`, optionally scoped to one pod selector, e.g. the ingress-nginx controller), at the API service port. Workers always stay deny-all — an ingress rule in a worker is a leak by construction and is rejected by the schema and the gate.

**Egress is bounded to (namespace, ports).** Every egress rule is a namespace selector with a port set — never a CIDR, never a host, never an external destination:

- every policy egresses to **CoreDNS** (`kube-system`, UDP/TCP 53);
- the API egresses to postgres (5432), redis (6379), Kafka (9093), Keycloak (8080) and the Garage S3 API (3900) in the release namespace;
- the workers egress to postgres (5432), redis (6379), Kafka (9093) and the Garage S3 API (3900) — never Keycloak;
- the migration Job egresses to postgres (5432) only — never the rest.

`networkPolicy.egress.destinations` is the only knob — `{name, namespace, ports}` — and is **additive**: the default set is always rendered, so a profile that needs egress to another in-namespace service (e.g. an internal S3/Garage endpoint) declares the extra destination explicitly; nothing is rendered beyond what the values declare. `networkPolicy.egress.namespace` defaults to the release namespace and may be overridden — a prod profile whose infrastructure services live in another namespace sets it once.

The ingress rule exists only when `networkPolicy.ingress.allowedFrom` is set — the default (and the local overlay) carries `allowedFrom: null`, so every policy is deny-all ingress by construction. `allowedFrom` requires a namespaceSelector AND a podSelector (the schema refuses a half-declared rule). There is no separate `ingress.enabled` toggle — the mere presence of `allowedFrom` is the gate.

The whole surface is gated by `scripts/check-helm-network-policies.sh` (below): lint, one policy per workload + the migrations Job, deny-all ingress by default, bounded namespace+port egress (no ipBlock/host/external; the API carries the full default set, the workers carry no Keycloak, the Job carries only postgres), the prod-like `allowedFrom` render carries exactly ONE api ingress rule from the declared identity (workers stay deny-all), the local overlay stays deny-all, and self-tests prove the gate fails on a planted ipBlock rule and a planted worker ingress rule.

### Release smoke gate (S15-17)

One live-cluster gate that proves a deployed release actually works — the last check before a release is allowed to proceed. `scripts/smoke-k8s.sh` (executable) is the deliverable; it is **not** a CI job in this repo (the release pipeline does not exist yet — a CI wiring would be an unverifiable file, so the script stands alone). It checks, in order:

- **gate (always):** the release exists and is deployed (`helm status`); **every role Deployment is Ready** (`kubectl rollout status`, bounded by `--timeout`); the **API serves the process-level probes** (readiness and liveness → 200, via a bounded port-forward); the **API answers through the secured chain** (`401` unauthenticated); every **worker pod is up and past the application startup marker** (`Started AgentflowApplication` in the logs — `poll loop started` when present); and a **migration Job** (when the release carries one) completed (`kubectl wait --for=condition=complete`; absent → SKIP — reported, never faked).
- **evidence (only with a database and a bearer token):** **DB access** (authenticated `GET /api/v1/workflows` → 200) and a **simple deterministic workflow** (create → 202, drive to a terminal state within a bounded budget, end SUCCEEDED). Both are skipped honestly unless `AGENTFLOW_SMOKE_TOKEN` and `AGENTFLOW_SMOKE_WORKFLOW_ID` are set — the local demo cluster (no database by design) reports exactly those skips; the token wiring is S15-21's contract.

On any failure the script collects the failing workload's pod logs (current and `--previous`), pod state and namespace events, prints them, and exits 1. A deployment that is not ready within the timeout is a **failed release** — the service/pod-level checks for that role are skipped, never fake-passed: a stale ReplicaSet may still be serving (helm does not roll a revision back by itself), so their result would be misleading about the new release. The deployment-readiness check is the discriminator; everything else is supporting evidence.

### Redis chart (S15-20)

The local demo cluster carries an internal Redis — an **independently rendered** Helm
chart at `infra/helm/redis`, the **same rendering discipline** as the app chart (pinned
image, non-root Pod, Secret-mounted `redis.conf`, health probe, no PVC, no external
exposure) but its own render. It is **not** a sidecar: the app never carries an embedded
Redis, and production never uses the demo Redis.

What it renders (one Deployment, one Service, one ServiceAccount, one NetworkPolicy):

- **Deployment** — `redis:8.10.2`, 1 replica, non-root (`uid 999`), `runAsNonRoot`,
  `readOnlyRootFilesystem`, `drop: ["ALL"]`, `no-priv-escalation`, `command` overriding the
  entrypoint to pass a Secret-mounted `/etc/redis/redis.conf` (mode 0640). No PVC — the
  demo cache is stateless by design (a run never depends on Redis — ADR-021). No hostname
  overrides, no TLS, no Ingress.
- **Service** — `ClusterIP` only, port 6379, `targetPort: redis`. Never a LoadBalancer
  or NodePort.
- **ServiceAccount** — the Pod's, never auto-mounted (`automountServiceAccountToken: false`).
  The Redis never dials out and holds no token.
- **NetworkPolicy** — ingress-only from the API/worker pods (release namespace + matching
  `app.kubernetes.io/role`) on port 6379, deny-all egress.

Credentials are referenced **by name only**: `secretRef.name` + `secretRef.key`. The
Secret is created out of band and is never rendered here — the credentials never live in
`values.yaml`, `values.schema.json` or Git. A missing key or an unknown key in `secretRef`
fails `helm lint` — the failure is visible at render time. No credential material in the
render.

**Health contract**: the app's readiness is process-level and does not consult Redis — a
Redis outage leaves the Pod ready (graceful degradation — the rate limiter fails open, the
app stays up). `/actuator/health/cache` is the non-critical group carrying the Redis
contributor and reports the outage honestly (503) — an operator observation, never a
re-route signal. The `cache` group is reachable via `/actuator/health/cache`.

**Shared across replicas**: the API and each worker point at
`agentflow-redis-agentflow-redis:6379`. Two API replicas share one Redis — the shared
rate-limit counter — by design (the acceptance criterion of S15-20).

### Keycloak chart (S15-21)

The local demo cluster carries an internal Keycloak — an **independently rendered** Helm
chart at `infra/helm/keycloak`, the same rendering discipline as the Redis chart (pinned
image, non-root Pod, HTTP health probes, no PVC, no external exposure) but its own render.
It is **not** a sidecar of the app chart and **not** a Helm dependency: the two charts are
deployed together (same namespace, same local kind cluster) but are independently versioned.

What it renders (one Deployment, one Service, one ServiceAccount, one NetworkPolicy, one
read-only realm ConfigMap):

- **Deployment** — `quay.io/keycloak/keycloak:26.8.2` (pinned), 1 replica, `runAsUser: 1000`
  / `runAsGroup: 1000` / `fsGroup: 1000`, `runAsNonRoot`, `allowPrivilegeEscalation: false`,
  `drop: ["ALL"]`, `seccompProfile: RuntimeDefault`, `args: ["start-dev", "--import-realm"]`
  (the entrypoint is `/opt/keycloak/bin/kc.sh` — the Kubernetes command field would override
  it). The root filesystem stays writable — Keycloak's in-image `start-dev` bytecode build
  (`/opt/keycloak/lib/quarkus`) cannot run under `readOnlyRootFilesystem: true` — the
  hardening difference is documented in `values.yaml` and the devlog. No PVC — the H2
  database is ephemeral (`emptyDir`, bounded 512Mi), so every boot is a clean re-import of
  the realm from the in-chart Git file.
- **Service** — `ClusterIP` only, port 8080, `targetPort: http`. Never LoadBalancer/NodePort.
- **ServiceAccount** — the Pod's, never auto-mounted (`automountServiceAccountToken: false`).
  Keycloak dials no Kubernetes API.
- **NetworkPolicy** — ingress-only from the API role (`app.kubernetes.io/role: api`, release
  namespace selector, port 8080), deny-all egress. Workers never get Keycloak access — they
  have no JWKS path.
- **ConfigMap (realm)** — the canonical `infra/compose/keycloak/realm-agentflow.json` (the Git
  single source of truth) rendered byte-identical into a read-only ConfigMap and mounted at
  `/opt/keycloak/data/import` — the realm is imported at boot, not edited at rest. The realm
  carries only the `${AGENTFLOW_SERVICE_CLIENT_SECRET}` placeholder — the value reaches
  Keycloak through the Secret-mounted env at `--import-realm` time.

**Credentials are name-only**: `secretRef.name` + `secretRef.key`. The Secret is created out
of band (never in Git, never in values) and never rendered by the chart. The default render
carries no Ingress at all; the prod-like `ingress` block (off — the ingress block is the one
prod-like escape hatch) renders only the OIDC token endpoint + discovery + JWKS paths — never
the admin console. The admin console is never published by any profile.

**Issuer wiring**: the app chart's ConfigMap renders `AGENTFLOW_KEYCLOAK_ISSUER_URI` from
`infra/helm/agentflow/values-local.yaml`'s `keycloak.issuerUri` block (the in-cluster realm
URL — `<hostname>/realms/<realm>`), and `AGENTFLOW_SECURITY_AUDIENCE` from `keycloak.audience`
(the realm's fixed-audience contract, `agentflow-api`). The API validates the in-cluster
Keycloak's tokens — signature, issuer, audience, expiry — against the same `agentflow-api`
audience.

**Smoke job token** — `scripts/get-service-token.sh` (the machine-to-machine client
`agentflow-service`) port-forwards the Keycloak Service, posts the `client_credentials`
grant with `AGENTFLOW_SERVICE_CLIENT_SECRET` from the environment (never from kubectl, never
from Git), and prints the token to stdout for callers to capture — the smoke gate's
`--acquire-token` flag uses it. The token carries `aud=agentflow-api` and the in-cluster
issuer, exactly what the API's kubernetes profile validates. The secret is never printed.

**Honest limitation**: the local kind cluster (`kindnet` CNI) does **not** enforce
NetworkPolicy at the packet level — the ingress rules are rendered and applied but not
enforced by kindnet. The NetworkPolicy is the correct contract for the local demo and the
CI gate (it fails closed on any managed cluster with a policy-enforcing CNI); the local
kind cluster cannot prove enforcement by itself. Migrating to a policy-enforcing CNI
(Cilium/Calico) is the upgrade path and is **not** done by this task.

### Garage chart (S15-22)

The local demo cluster carries an internal Garage — an **independently rendered** Helm
chart at `infra/helm/garage`, the same rendering discipline as the Redis/Keycloak charts
(pinned image, non-root Pod, bounded resource budget, internal Service only, Secret-name-only
references) but its **own chart**, deliberately not a sidecar of the app chart: the app renders
no embedded Garage and production never uses the demo Garage. It is a **single-node** profile
(`replication_factor = 1`, one replica) — a local demo contract, never a HA claim.

What it renders (one StatefulSet, one Service, one ServiceAccount, one ConfigMap, one
NetworkPolicy):

- **StatefulSet** — 1 replica, `dxflrs/garage:v2.4.1` pinned by tag **and** digest
  (`sha256:9c96caa2612d3411acc5b0e6701fb238dbfba33e533a6d7d3d811a4b12d0d020`, the same image the
  Compose `core` profile runs), `/garage server --single-node --default-bucket`, two
  `volumeClaimTemplates` (`meta` / `data` — the on-disk stores, 1Gi / 5Gi, `ReadWriteOnce`,
  cluster default storageclass), non-root `uid/gid 999`, `runAsNonRoot`, `readOnlyRootFilesystem`,
  `allowPrivilegeEscalation: false`, `drop: ["ALL"]`, `fsGroup: 999`,
  `seccompProfile: RuntimeDefault`, `checksum/config` pod-template annotation (a config change
  forces a rollout), startup/readiness/liveness probes via the bundled CLI (`/garage health` —
  the image ships no shell). The bootstrap `--default-bucket` creates the `agentflow` bucket and a
  default access key from the pre-created Secret at first boot — the same boot contract as the
  Compose `core` profile (the runtime-credential provisioning is wired by the app chart's storage block (S15-23)).
- **Service** — `ClusterIP` only, port 3900 (the S3 API), `targetPort: 3900`. Never
  LoadBalancer/NodePort. The admin API is **not bound** (no `[admin]` section in the rendered
  `garage.toml`) — no admin endpoint exists by construction.
- **ServiceAccount** — the Pod's, never auto-mounted (`automountServiceAccountToken: false`),
  no RBAC. Garage dials no Kubernetes API.
- **ConfigMap** — the non-secret `garage.toml`, mounted read-only at `/etc/garage.toml` (no
  `rpc_secret`, no `[admin]` section). The RPC secret arrives via `envFrom: secretRef` — by name only.
- **NetworkPolicy** — ingress-only from the API/worker pods (release namespace + matching
  `app.kubernetes.io/role`) on port 3900, deny-all egress (`egress: []`). No ipBlock, no host, no external.

**Credentials are name-only**: `secretRef.name` (`agentflow-garage-secret`) + `optional: false`.
The Secret is created out of band and is never rendered here — the RPC secret and the demo
bootstrap access key/secret never live in `values.yaml`, the ConfigMap or Git. A missing Secret
or a missing key fails `helm lint`/the boot loudly — by design.

The **app-side wiring** is the app chart's storage block (S15-23): one shared `storage` values
block (`enabled`, `endpoint` — required when `enabled`, `bucket`, `region`) rendered as
`AGENTFLOW_OBJECT_STORAGE_*` ConfigMap entries, plus one name-only `envFrom: secretRef` per
storage role (api / workflow-worker / ingestion-worker) pointing at the runtime Secret
(`agentflow-garage-runtime-secret` by default — **distinct** from the bootstrap Secret above,
never the same object). The runtime key is least-privilege (read+write on the bucket, never
`--owner`, never `--create-bucket`) and is provisioned idempotently by
`scripts/garage-provision-k8s.sh` — it shells into the Garage pod (admin path, `ADR-024` rule 5),
never through the app, and never prints credential material. The local overlay renders the
storage wiring (`storage.enabled: true`, an in-cluster endpoint) so a local deploy works against
the demo Garage; the default render leaves storage off.

Three roles carry the runtime Secret: the API (document upload/finalize), the workflow-worker
(large-payload checkpoints) and the ingestion-worker (document payload read) — the same three
roles whose NetworkPolicy egress opens port 3900 to the Garage Service. A missing runtime Secret
is a **boot failure** (`optional: false` — fail loud, never silently empty). The default render
leaves `storage` off and no runtime Secret is referenced, so a storage-less deploy keeps the
S15-15/S15-17 live evidence shapes unchanged.

### Verify

```bash
helm lint infra/helm/agentflow -f infra/helm/agentflow/values-local.yaml
helm template agentflow infra/helm/agentflow -f infra/helm/agentflow/values-local.yaml

# The secret-safe gate (S15-09): values files, rendered manifests, the packaged
# release artifact, .env.example and the tracked .env files carry no credential
# material (placeholders and the pinned sha256 digest only).
bash scripts/check-helm-secrets.sh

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

# The Redis chart gate (S15-20): lint, schema negatives (out-of-range port, secret-bearing
# unknown key, missing required key), one Service/Deployment/ServiceAccount/NetworkPolicy of the
# expected shape, no credential material in the render, no external exposure, and two self-tests
# proving the gate fails on a planted LoadBalancer Service and a planted credential material.
bash scripts/check-helm-redis.sh

# The Keycloak chart gate (S15-21): lint, schema negatives (out-of-range port, hostname
# without a scheme, missing required secretRef.name, unknown key — all refused), the default
# render (one ConfigMap realm byte-identical to the canonical Git file, one Service ClusterIP,
# one Deployment non-root pinned image emptyDir-only data mount, one ServiceAccount no token,
# one NetworkPolicy ingress from role=api only), no credential material in the render or the
# chart, no external exposure (no Ingress/LoadBalancer/NodePort/TLS/admin-console), and
# self-tests proving the gate fails on a planted LoadBalancer Service, a planted credential
# material and a planted admin-console Ingress.
bash scripts/check-helm-keycloak.sh
bash scripts/check-helm-garage.sh

# The network-policies gate (S15-13): lint, one NetworkPolicy per workload + the
# migration Job, deny-all ingress by default, bounded namespace+port egress (no ipBlock,
# no host, no external), the prod-like allowedFrom render carries exactly ONE api ingress
# rule (workers stay deny-all), the local overlay stays deny-all, and self-tests prove
# the gate fails on a planted ipBlock rule and a planted worker ingress rule.
bash scripts/check-helm-network-policies.sh

# The container-level resource-budget probe (S15-07):
# builds the image, boots api + workflow-worker under the declared limits,
# and asserts bounded memory, no OOM and a clean exit.
bash scripts/smoke-resources.sh

# The migration Job (S15-10) — rendered by the chart, read from the template:
helm template agentflow infra/helm/agentflow | grep -A12 "kind: Job"

# The container-level probe-robustness proof (S15-08):
# builds the image, boots the api container with Redis enabled, stops Redis for a bounded
# outage window, asserts the probes stay 200 while the aggregate reports the outage
# (503), the container stays up, and the aggregate recovers to 200 once Redis is back.
bash scripts/smoke-probes.sh

# The live release smoke gate (S15-17) — the last word before a release proceeds:
# verifies a deployed release (helm status, every role Deployment Ready, API probes,
# the secured chain, worker startup markers, the migration Job when present, DB access
# and a deterministic workflow when the environment carries a database + bearer token).
# On failure it prints the failing workload's pod logs/state/events and exits 1.
bash scripts/smoke-k8s.sh
```

`helm lint` enforces `values.schema.json`; `helm template` renders the manifests
(one least-privilege ServiceAccount per role — never shared — plus the migration
Job's own SA, the ConfigMap, the Service, the Ingress, the 3 Deployments — one per
enabled role, the migration Job, and the 4 NetworkPolicies). Default
`values.yaml` (no override) renders the same chart with no `secretRefs` and a `local` tag —
use `values-local.yaml` for the local kind cluster.

`--set roles.<role>.enabled=false` drops that role entirely (no Deployment, no Service for
the api role). `--set roles.<role>.replicaCount=N` scales that role independently.

### What the app needs at runtime

The chart carries **non-secret** config in the ConfigMap (`SPRING_PROFILES_ACTIVE=kubernetes`,
`AGENTFLOW_DEPLOYMENT_ENVIRONMENT=kubernetes`, and `AGENTFLOW_KEYCLOAK_ISSUER_URI` +
`AGENTFLOW_WORKER_TENANTS` from the local overlay). Credentials flow only through the per-role `secretRef` entries — each role sees
exactly the Secrets listed in `roles.<role>.secretRefs` (S15-09). The kubernetes profile
then needs, in the Secret (`agentflow-local-secrets` in the local overlay):

| Key | Required | Notes |
|---|---|---|
| `AGENTFLOW_KEYCLOAK_ISSUER_URI` | yes (no default) | Keycloak realm URL. Non-secret, so it lives in the ConfigMap (values-local.yaml), not in the Secret |
| `AGENTFLOW_REDIS_PASSWORD` | yes (no default) | Redis auth; fail-closed when missing — lives in the Secret |
| `FLYWAY_URL` / `FLYWAY_USERNAME` / `FLYWAY_PASSWORD` | the migration Job | the three values the Job's `envFrom` (name-only, via `migrations.secretRef`) injects for the migration step; a missing one makes the Job fail loudly (exit 2) |
| `AGENTFLOW_DB_HOST` / `AGENTFLOW_DB_PORT` / `AGENTFLOW_DB_NAME` / `AGENTFLOW_DB_USERNAME` / `AGENTFLOW_DB_PASSWORD` | no (skeleton) | the typed PostgreSQL contract — `enabled` defaults off, so the app boots and passes readiness with no database; the migrations job carries the same credentials via its `envFrom` Secret |
| `AGENTFLOW_REDIS_HOST` / `AGENTFLOW_REDIS_PORT` | no | kubernetes defaults: `redis` / `6379` |
| `AGENTFLOW_KAFKA_BOOTSTRAP` | no | empty by design (S15-44): set the cluster's internal bootstrap Service DNS (the `tls` listener, port 9093) — the kubernetes profile binds no default, so an unwired deploy fails loudly instead of dialling a placeholder |
| `AGENTFLOW_WORKER_TENANTS` | no (skeleton) | the workflow-worker poll loop's tenant set (`agentflow.worker.tenants`, comma-separated UUIDs) — an operator-set start-up set, never a trust anchor (invariant 1). The kubernetes profile binds no default: an empty list serves nothing, so with the producer OFF (the demo posture drives runs by DB polling, S16-26) every run would stay QUEUED. The local overlay sets the single demo tenant |

Create the Secret out of band, e.g. in the local namespace:

```bash
kubectl --namespace agentflow-local create secret generic agentflow-local-secrets \
  --from-literal=AGENTFLOW_REDIS_PASSWORD=<local-redis-password>
```

Never put credential values in values files, ConfigMap, the repository or CI artifacts.
