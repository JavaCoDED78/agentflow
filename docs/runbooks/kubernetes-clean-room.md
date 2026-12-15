# Kubernetes clean room — fresh-cluster deployment (S16-08)

> **Status:** Accepted
> **Owner:** engineering
> **Task:** `S16-08`
> **Upstream reference:** `AGENTFLOW_ARCHITECTURE_AND_PLAN.md` (Sprint 16, `S16-08`) ·
> [`docs/deployment/README.md`](../deployment/README.md) ·
> [`../architecture/kafka-kubernetes.md`](../architecture/kafka-kubernetes.md) §11 ·
> [`../../infra/argocd/README.md`](../../infra/argocd/README.md)
> **Purpose:** the single source of truth for the fresh-cluster Kubernetes chain — from an
> EMPTY host (no kind cluster, no pre-existing Secrets, no cached deploy state) to a verified
> deployment, using only the repository's manifests, charts, scripts and the documented local
> inputs. The runner `scripts/clean-room-k8s.sh` encodes this chain; this document is what a
> new deployment is accepted against.

---

## Purpose and acceptance

The task text (verbatim, `AGENTFLOW_ARCHITECTURE_AND_PLAN.md` S16-08):

> Действия: удалить локальный cluster; пересоздать; применить Helm/Argo CD; выполнить
> smoke/E2E и сохранить diagnostics.
> Результат: Kubernetes clean-room report.
> Приёмка: manifests и README достаточны для нового deployment.

Translation of the acceptance line: **"manifests and README are sufficient for a new
deployment."** The fresh-cluster run is the proof: if the procedure had to invent anything not
in Git plus the documented local inputs, the acceptance fails until the docs carry it. Every
hidden-state item is therefore either eliminated (the cluster is wiped), verified (the
preflight), or recorded as a caveat (this document and the report).

The runner is `scripts/clean-room-k8s.sh` (the S16-07 `scripts/clean-room-compose.sh`
precedent: explicit `--wipe`, fail-fast preflight, ordered phases, diagnostics capture,
PASS/FAIL summary). It is the automation of the chain below — the procedure doc is
authoritative for the commands and their order.

## Prerequisites

- **Docker Desktop with cgroup v2** — the `scripts/kind-cluster.sh` contract: the Docker
  daemon must report `Cgroup Version: 2` (a cgroup v1 Docker Desktop host cannot start a
  k8s ≥ 1.35 kubelet; the remedy is the cgroup v2 WSL2 kernel command line in `README.md` §4).
- **Tools** (host-verified 2026-12-15): `kind` v0.33.0, `kubectl` v1.36.1, `helm` v3.12.3,
  Docker 29.10.1. The `argocd` CLI is **not** required — the Argo CD manifests apply via
  `kubectl`; the CLI is only a UI/rollback aid.
- **The git-ignored root `.env`** — the chain needs `AGENTFLOW_SERVICE_CLIENT_SECRET`
  (the m2m client secret): the smoke `--acquire-token` identity path and the Keycloak chart
  Secret both read this same value. Presence checks only — per-key grep/cut, never source,
  never echo, never printed (`.env.example` carries the placeholder shape).
- **Host resources** — the single-node kind cluster needs at least ~2 vCPU and ~4 GiB of free
  RAM (the `scripts/kind-cluster.sh` contract). Resource pressure on the single node is
  diagnosed via the saved diagnostics before any budget is touched — budgets are never
  silently raised.
- **Internet pulls** — the Argo CD install manifest (GitHub raw), the jetstack/CNPG/Strimzi
  chart repositories, every container image (Keycloak 26.8.2, Garage v2.4.1, the CNPG
  operator 1.30.2, cert-manager v1.21.3, the Barman Cloud plugin v0.16.0, Strimzi 1.3.1 +
  brokers, Redis 8.10.2, the kind node image) and the Argo CD
  Application sources (GitHub, at the pinned SHAs). **Cached-image caveat:** earlier drills
  may have left images cached on the host — a cached pull is not a reproducibility proof; the
  report records which steps re-pulled and which were served from cache.
- **The Argo CD live path carries a commit+push prerequisite** — the Applications pull from
  GitHub, so the pinned commit must be PUSHED. The commit+push is an explicit user command at
  that phase, never assumed. The kubectl/helm drill fallback does not need it.

## The chain (ordered phases)

The runner executes phases 0–10 in this exact order. Every command below is the committed one
from the cited stage contract — or, for the internet-bound ones (the Argo CD install
manifest, the chart repositories), the documented command of the cited README. The live run
records which steps were exercised and which were served from cache.

| Phase | What it runs |
|---|---|
| 0 preflight | docker daemon; tools (docker/kind/kubectl/helm + versions); `infra/kind/kind-config.yaml` present; the root `.env` required keys (presence per key, never a value); cluster-absent or `--reuse-cluster` — BEFORE the wipe |
| 1 wipe | ONLY with `--wipe`: `kind delete cluster --name agentflow-local` — the cluster IS the state; no docker volume is touched; any broader removal is refused |
| 2 cluster | `bash scripts/kind-cluster.sh up` (node Ready gate) |
| 3 out-of-band Secrets | the consolidated creation commands (phase 3 below) — create-if-missing, values never printed |
| 4 infra charts | redis → keycloak → garage (`helm upgrade --install` per chart) → `scripts/garage-provision-k8s.sh` (the runtime credential) — BEFORE the data platform: the backup provisioning in phase 5 shells into the running Garage StatefulSet |
| 5 data platform | CNPG operator (helm, pinned chart 0.29.2) → Ready → cert-manager (v1.21.3) + the Barman plugin (chart 0.9.0, cnpg-system) → the `agentflow-data` namespace → the backup credential chain (`garage-provision-k8s.sh` backup call + ObjectStore + ScheduledBackup) → `cluster-local.yaml` → `kubectl wait` the Cluster → `scripts/bootstrap-roles.sh --release-namespace agentflow-local` |
| 6 kafka | step-0 namespace → Strimzi operator (helm, pinned 1.3.1) → the kustomize composition → the Kafka CR Ready wait → `scripts/k8s/kafka-smoke.sh` → `scripts/kafka-provision-k8s.sh` |
| 7 image | `docker build -f infra/docker/Dockerfile .` → `kind load docker-image agentflow:<tag> --name agentflow-local` |
| 8 app release | the live Argo CD path (v3.6.4, pin bumps pushed) — or the documented kubectl/helm drill fallback |
| 9 rollout | `kubectl rollout status` on all three role Deployments (label-discovered) + the migrations Job completion wait — the discriminator |
| 10 smoke + diagnostics | `scripts/smoke-k8s.sh --acquire-token` (+ `--workflow <id>` — the runner seeds the tenant row and creates + activates the smoke workflow first); positive diagnostics on success, the smoke script's own collection on failure |

After phase 10 the runner prints the PASS/FAIL **summary** (not a numbered phase): per-phase results + timings, the evidence-log location, the final verdict line.

### Phase 0 — preflight (fail fast; NO secret value printed)

- The Docker daemon is reachable; `docker`, `kind`, `kubectl`, `helm` are on PATH (versions
  per the prerequisites).
- `infra/kind/kind-config.yaml` is present (the cluster definition is Git-owned).
- The root `.env` carries the required keys — presence check per key (grep/cut), never
  source, never echo. `AGENTFLOW_SERVICE_CLIENT_SECRET` must be present (the smoke
  `--acquire-token` identity path).
- The `agentflow-local` cluster is absent, or the run passes `--reuse-cluster`.

### Phase 1 — wipe (`--wipe` only)

```bash
kind delete cluster --name agentflow-local
```

Idempotent (a missing cluster exits 0). The wipe scope is exactly the named kind cluster —
the cluster IS the state; **no docker volume is touched** and any broader removal is
refused. Without `--wipe` the phase refuses and the run is not a strict clean-room run.

### Phase 2 — the cluster

```bash
bash scripts/kind-cluster.sh up
```

Single control-plane node, digest-pinned node image (`infra/kind/kind-config.yaml`), the
node must reach `Ready` before anything else. `status` prints the cluster list without
changing anything.

### Phase 3 — out-of-band Secrets (consolidated; values never printed)

The charts reference their credentials by **name only** — the Secrets are created out of
band, create-if-missing. The commands below are each chart's documented creation command
(cited per Secret); the runner generates the values locally or reads the one `.env` value
per-command, and prints presence/coupling verdicts only — never a value.

```bash
# 1. The app's redis password — the per-role secretRef reader
#    (infra/helm/agentflow/values-local.yaml, infra/helm/README.md "What the app needs at runtime")
kubectl --namespace agentflow-local create secret generic agentflow-local-secrets \
  --from-literal=AGENTFLOW_REDIS_PASSWORD=<local-redis-password>

# 2. The redis chart's config — the redis Deployment mounts redis.conf from this Secret
#    (infra/helm/redis/README.md "Credentials"; requirepass must equal AGENTFLOW_REDIS_PASSWORD)
kubectl --namespace agentflow-local create secret generic agentflow-redis-secret \
  --from-file=redis.conf=<local-redis-conf>

# 3. The garage bootstrap key — the Garage chart envFrom reader
#    (infra/helm/garage/README.md "Credentials")
kubectl --namespace agentflow-local create secret generic agentflow-garage-secret \
  --from-file=GARAGE_DEFAULT_ACCESS_KEY=<local-access-key> \
  --from-file=GARAGE_DEFAULT_SECRET_KEY=<local-secret-key> \
  --from-file=GARAGE_RPC_SECRET=<local-rpc-secret>

# 4. The Keycloak chart Secret — the realm's ${...} placeholder resolves from it at
#    --import-realm time; the m2m secret equals the root .env value
#    (infra/helm/keycloak/README.md "Credentials")
kubectl --namespace agentflow-local create secret generic agentflow-keycloak-secret \
  --from-literal=AGENTFLOW_SERVICE_CLIENT_SECRET=<local-m2m-secret> \
  --from-literal=KEYCLOAK_ADMIN_USER=<admin-user> \
  --from-literal=KEYCLOAK_ADMIN_PASSWORD=<admin-password>
```

The remaining Secrets are **self-creating** in later phases — they are NOT part of phase 3:
the CNPG role Secrets (`agentflow-app-credentials`, `agentflow-migrator-credentials`) and the
CA mirror are created by `scripts/bootstrap-roles.sh` (phase 5); `agentflow-garage-runtime-secret`
is created by `scripts/garage-provision-k8s.sh` (phase 4); `agentflow-backup-credentials` is
created by the same provisioner's backup call (phase 5); the Kafka mirrors are created by
`scripts/kafka-provision-k8s.sh` (phase 6). A presence check over the release namespace
(names only, never values) is the verification shape:

```bash
kubectl get secrets -n agentflow-local
```

### Phase 4 — the infra charts + storage provisioning

```bash
helm upgrade --install agentflow-redis infra/helm/redis -n agentflow-local
helm upgrade --install agentflow-keycloak infra/helm/keycloak -n agentflow-local
helm upgrade --install agentflow-garage infra/helm/garage -n agentflow-local

# The bucket + the least-privilege runtime key + the runtime Secret
# (agentflow-garage-runtime-secret — a REQUIRED secretRef of the release)
bash scripts/garage-provision-k8s.sh
```

The chart READMEs carry `helm upgrade <release> infra/helm/<chart> -n agentflow-local` as
their deploy command; on a fresh cluster the release does not exist yet, so the fresh-cluster
form adds `--install` (same chart, same values — the version pins ride in each chart's own
`values.yaml`, digest-pinned images). Each chart's Secret must exist before its install (the
`envFrom` refs are `optional: false`). The garage provisioning runs BEFORE the app release —
the release's storage roles read the runtime Secret the provisioner writes — and BEFORE
the data platform (phase 5): the backup provisioning there shells into the same
StatefulSet (the bucket + key + Secret chain).

### Phase 5 — the data platform (CNPG + the backup chain)

```bash
# 1. The operator — pinned chart, dedicated namespace, version-controlled values
helm repo add cnpg https://cloudnative-pg.github.io/charts
helm repo update cnpg
helm upgrade --install cnpg \
  --version 0.29.2 \
  --namespace cnpg-system \
  --create-namespace \
  -f infra/postgresql/operator/values.yaml \
  cnpg/cloudnative-pg

# 2. Operator Ready BEFORE any Cluster CR (the CRD-first contract — the webhook is
#    fail-closed and would silently refuse the create)
kubectl -n cnpg-system wait --for=condition=Available --timeout=120s deployment/cnpg-cloudnative-pg

# 3. The Barman plugin prerequisites — cert-manager (the plugin's serving certificates)
#    + the plugin itself (deployed in cnpg-system). The Cluster CR's plugins[] block is
#    fail-closed: an undeployed plugin stalls reconciliation ("unknown plugin" — the
#    S16-08 live-run finding). Pins: infra/postgresql/backup/README.md.
helm repo add jetstack https://charts.jetstack.io
helm repo update jetstack
helm upgrade --install cert-manager jetstack/cert-manager \
  --namespace cert-manager \
  --create-namespace \
  --version v1.21.3 \
  --set crds.enabled=true
kubectl -n cert-manager wait --for=condition=Available --timeout=180s deployment/cert-manager

helm upgrade --install plugin-barman-cloud cnpg/plugin-barman-cloud \
  --version 0.9.0 \
  --namespace cnpg-system
kubectl -n cnpg-system wait --for=condition=Available --timeout=180s deployment/plugin-barman-cloud

# 4. The agentflow-data namespace — before anything writes a Secret into it
kubectl apply -f infra/postgresql/cluster/namespace.yaml

# 5. The backup credential chain (infra/postgresql/backup/README.md): the private bucket
#    + the least-privilege key + the Secret the ObjectStore references (needs the running
#    Garage StatefulSet — phase 4)
bash scripts/garage-provision-k8s.sh \
  --namespace agentflow-local \
  --bucket agentflow-backups \
  --key agentflow-backup \
  --secret agentflow-backup-credentials \
  --secret-namespace agentflow-data

# 6. The ObjectStore + the weekly schedule — BEFORE the Cluster (the plugin resolves
#    barmanObjectName through the ObjectStore)
kubectl apply -f infra/postgresql/backup/objectstore.yaml
kubectl apply -f infra/postgresql/backup/scheduled-backup.yaml

# 7. The single-instance local profile (never apply the ha-test profile in parallel)
kubectl apply -f infra/postgresql/cluster/cluster-local.yaml

# 8. The Cluster becomes Ready (the runner's gates — the CR condition is the stronger
#    one; the cluster README "Verify" adds the cnpg-status shape)
kubectl get cluster agentflow -n agentflow-data        # -> "Cluster in healthy state"
kubectl wait --for=condition=Ready cluster/agentflow -n agentflow-data --timeout=300s
kubectl -n agentflow-data rollout status statefulset/agentflow --timeout=300s

# 9. The bootstrap — roles, credentials, grants; with --release-namespace it also creates
#    the role Secrets + the CA mirror + the three release-namespace mirrors itself
#    (random passwords, never printed; idempotent)
bash scripts/bootstrap-roles.sh --release-namespace agentflow-local
```

Wait-budget note: the timeouts above are the stage contracts' illustrative values
(120s operator, 180s cert-manager/plugin). The runner's actual gates use the
`WAIT_CNPG_SECS` budget (default 300s, `clean-room-k8s.sh:123`) for all three — more
generous than the contracts, same command shape.

The ordering is the ADR-028 sequencing contract
(`infra/postgresql/operator/README.md`) extended by the S15-32 backup chain: operator Ready →
cert-manager + plugin Ready → backup prerequisites (namespace, bucket/key/Secret,
ObjectStore, schedule) → Cluster CR → bootstrap → migration Job (phase 8) → API/workers.
The release-namespace mirror path of `bootstrap-roles.sh` is designed to run BEFORE the
release deploy, never after it.

### Phase 6 — Kafka (the Strimzi stack, per §11)

The Kafka stage follows the clean-deployment runbook in
[`../architecture/kafka-kubernetes.md`](../architecture/kafka-kubernetes.md) §11 — the
commands below are that section's committed commands, consolidated into the chain:

```bash
# 1. The step-0 namespace — BEFORE the operator: the chart renders the watch-scope
#    RoleBindings into it; a namespace loss destroys them and the operator then
#    answers 403 on watch (the S15-50 finding — the operator-first order is real)
kubectl apply -f infra/kafka/cluster/namespace.yaml

# 2. The operator — pinned chart, dedicated namespace, version-controlled values
helm repo add strimzi https://strimzi.io/charts/
helm repo update strimzi
helm upgrade --install strimzi \
  --version 1.3.1 \
  --namespace strimzi-system \
  --create-namespace \
  -f infra/kafka/operator/values.yaml \
  strimzi/strimzi-kafka-operator

# 3. Operator Ready BEFORE any Kafka CR (the CRD-first contract)
kubectl -n strimzi-system wait --for=condition=Available --timeout=180s \
  deployment/strimzi-cluster-operator

# 4. The whole stack from the composition root (waves 10 -> 50; Strimzi reconciles
#    the CRs with retries until Ready — convergence is the documented behavior)
kubectl kustomize infra/kafka | kubectl apply -f -

# 5. Convergence (Strimzi 1.3.1 reports no Ready condition on a KafkaNodePool —
#    gate on the Kafka CR instead)
kubectl -n agentflow-kafka wait --for=condition=Ready kafka/agentflow-kafka --timeout=10m

# 6. The promotion gate — readiness (Gate A) + the publish/consume correlation
#    round-trip over TLS+SASL (Gate B)
bash scripts/k8s/kafka-smoke.sh

# 7. The release-namespace credential/trust mirrors — REQUIRED before the release
#    deploy: the kafka block in values-local.yaml (D2=1) wires the clients to the
#    TLS listener and the chart renders the name-only secretRefs for all three
#    roles (a missing mirror fails the pod), and the ingestion-worker builds its
#    consumer eagerly — the mirrors serve the consumer side (SASL_SSL + the
#    truststore; validate() fails loud on incomplete wiring). The producer stays
#    OFF; opting it in is the §11 procedure, not part of this chain.
bash scripts/kafka-provision-k8s.sh
```

**Producer posture (demo):** the app-side publisher stays OFF
(`infra/helm/agentflow/values-local.yaml`: `AGENTFLOW_KAFKA_PRODUCER_ENABLED: "false"`) —
the demo render proves the pod contract and the rollout procedure, never a live message
flow. The smoke checks do not need Kafka: runs are driven by DB polling. Wiring a producer
on is the opt-in values-overlay procedure (§11 step 8 +
[`../deployment/configuration.md`](../deployment/configuration.md) "Kafka client wiring") —
not part of this chain.

### Phase 7 — the image (build + load)

```bash
docker build -f infra/docker/Dockerfile . -t agentflow:<tag>
kind load docker-image agentflow:<tag> --name agentflow-local
```

The default tag is `local` (the runner's `--app-tag` default; `values-local.yaml` pins
`image.tag: "local"`). **A host-side build or retag alone never reaches the kind node** —
the chart's `pullPolicy` is `IfNotPresent`, so the image must be loaded into the node's
containerd BEFORE the release; the symptom of skipping this is `ImagePullBackOff` while the
old ReplicaSet keeps serving (the documented kind pitfall —
[`deployment.md`](deployment.md) "Image update").

### Phase 8 — the app release (live Argo CD; kubectl/helm drill fallback)

**Primary path — live Argo CD v3.6.4** (the documented install command from
[`../../infra/argocd/README.md`](../../infra/argocd/README.md) "Apply order"):

1. **Prerequisite (orchestrator-owned):** the changeset is committed and PUSHED — the
   Applications pull from GitHub, so the pinned commit must exist there. Both stale pins
   (`agentflow-local.yaml`, `kafka-cluster-app.yaml`) are bumped to the pushed SHA in the
   same changeset — the deliberate-release convention of `infra/argocd/README.md`: a release
   is a deliberate PR that bumps the SHA; the desired state moves, never before. The app pin
   predates the DB/migrations/storage/Keycloak wiring and the kafka-cluster pin predates the
   composition root its Application points at — a sync at those pins deploys the wrong state
   or fails. An explicit user command is requested at this phase, never assumed.
2. **Install Argo CD** (namespace first) — a manual prerequisite: the runner's live path
   does NOT install Argo CD (it requires it pre-installed; when absent the runner takes the
   drill fallback, `clean-room-k8s.sh` phase-8 gating):

   ```bash
   kubectl create namespace argocd
   kubectl apply -n argocd --server-side --force-conflicts \
     -f https://raw.githubusercontent.com/argoproj/argo-cd/v3.6.4/manifests/install.yaml
   ```

3. **Apply the project first** — the Application references it and cannot sync without it —
   then the Application (the kafka projects/Applications follow the same project → Application
   pattern per the confirmed decisions):

   ```bash
   kubectl apply -n argocd -f infra/argocd/agentflow-project.yaml
   kubectl apply -n argocd -f infra/argocd/agentflow-local.yaml
   ```

4. **Verify the sync:**

   ```bash
   kubectl -n argocd get applications agentflow-local -w    # -> Healthy/Synced
   ```

**The ordering is a contract, not a suggestion:** the out-of-band Secrets (phase 3), the
role mirrors (phase 5), the runtime storage Secret (phase 4) and the loaded image (phase 7)
must exist BEFORE the sync — `selfHeal` reverts out-of-band changes by design, so any
kubectl mutation during the sync is reverted, and the pods cannot become Ready without the
Secrets and the image. The CNPG operator stays helm-installed (it is NOT Argo CD-managed).

**Fallback path — the documented kubectl/helm drill** (recorded honestly either way — which
path ran is part of the report):

```bash
helm upgrade --install agentflow infra/helm/agentflow -n agentflow-local \
  -f infra/helm/agentflow/values-local.yaml
```

The pre-install hooks run the migrations ServiceAccount (`hook-weight: "-20"`) and the
migrations Job (`hook-weight: "-10"`) before any Deployment is created or updated; the
release fails loudly if a Secret is missing (the required `secretRef`s).

### Phase 9 — the rollout gate (both release paths)

The discriminator: a stale ReplicaSet serving + a green Helm report is a FAILED release,
never a healthy one. The runner discovers each role's Deployment by its
`app.kubernetes.io/role` label, waits on it with the `WAIT_ROLLOUT_SECS` budget
(default 300s), then waits for the migrations Job to complete. The Job's rendered name
is `agentflow-agentflow-migrations` (fullname = release `agentflow` + chart
`agentflow`); the runner discovers it by the `app.kubernetes.io/role=migrations` label
(`clean-room-k8s.sh:839`). The commands below mirror the runner's actual shape — the
hardcoded names are the chart's rendered names, verbatim-follower-safe:

```bash
kubectl rollout status deploy/agentflow-agentflow-api -n agentflow-local --timeout=300s
kubectl rollout status deploy/agentflow-agentflow-workflow-worker -n agentflow-local --timeout=300s
kubectl rollout status deploy/agentflow-agentflow-ingestion-worker -n agentflow-local --timeout=300s
kubectl -n agentflow-local wait --for=condition=complete job/agentflow-agentflow-migrations --timeout=300s
```

### Phase 10 — smoke + diagnostics

```bash
# The smoke gate — the release's last word
bash scripts/smoke-k8s.sh --acquire-token
# (+ --workflow <id> for check 8 — the runner creates + activates the smoke workflow through the API first)
```

`--acquire-token` fetches the m2m token from the in-cluster Keycloak via
`scripts/get-service-token.sh` before any check — `AGENTFLOW_SERVICE_CLIENT_SECRET` comes
from the environment (never from kubectl, never from Git). The token is never printed; the
run header reports only present/absent.

Check semantics that matter for this chain:

- **Check 7 — DB access:** the authenticated `GET /api/v1/workflows` answers 200 — the
  evidence that the CNPG cluster, the role mirrors and the TLS contract are wired.
- **Check 8 — deterministic workflow:** with a bearer token and a pinned workflow id — the
  run is created (202), driven to a terminal state within a bounded budget and ends
  SUCCEEDED.
- Both are **honestly SKIPped, never faked**, when the token/workflow id is absent or the
  identity path is not in effect. The identity path that lets checks 7/8 pass (the realm
  convergence, D1=1(a) — a `users[]` entry for the `agentflow-service` service account plus
  the `subject-sub` mapper) is in effect: the runner seeds the tenant row, creates + activates
  the smoke workflow through the API, and the smoke gate passes 12/12 with checks 7/8. Without
  it in effect, the checks SKIP with the reason recorded.

### Summary (after phase 10)

The PASS/FAIL table with phase timings; a non-zero exit at the failing phase; the evidence-log
location printed (the native path — the runner tees every phase into a log under the native
temp dir).

## Why the stage ordering (the contract)

- **Namespace before operator** — the Strimzi chart renders the watch-scope RoleBindings INTO
  `agentflow-kafka`; the `agentflow-data` namespace must exist before the Cluster CR. A
  namespace loss destroys the bindings with it — the operator then answers 403 on watch and
  no CR reconciles (the S15-50 finding; the operator-first order is real, not decorative).
- **Operator Ready before CRs** — the CRD-first contract: the CNPG webhook is fail-closed and
  would silently refuse a Cluster create before the operator is Ready; Kafka CRs applied
  before the CRDs/operator exist fail to reconcile. Never skip the operator-Ready gate.
- **Infra charts before the data platform** — the backup provisioning (phase 5) shells into
  the running Garage StatefulSet (the bucket + key + Secret chain); Garage must be up first.
- **cert-manager + the Barman plugin before the Cluster CR** — the CR's `plugins[]` block is
  fail-closed: an undeployed plugin stalls reconciliation ("Cluster cannot proceed to
  reconciliation due to an unknown plugin being required" — the S16-08 live-run finding).
  cert-manager issues the plugin's serving certificates (its documented prerequisite).
- **The backup Secret + the ObjectStore before the Cluster** — the plugin resolves
  `barmanObjectName` through the ObjectStore and the instance sidecar injects the Secret
  reference; both must exist when the Cluster reconciles.
- **Secrets + image BEFORE the Argo CD sync** — `selfHeal` reverts out-of-band changes; the
  sync deploys from Git and the pods carry required `secretRef`s (a missing mirror leaves a
  pod in `CreateContainerConfigError` — fail-loud) and the image must already be in the
  node's containerd.
- **Migrations pre-install hook before the Deployments** — the migrations SA
  (`hook-weight: "-20"`) exists before the Job (`hook-weight: "-10"`); a failed migration
  aborts the rollout by design (Flyway is forward-only — a broken release with an
  already-migrated schema is a forward fix, never a rollback, and never a bypass).
- **Bootstrap + garage provisioning before the release** — the release-namespace role
  mirrors and the runtime storage Secret are REQUIRED refs of the release; the mirror path
  is designed to run before the release deploy, never after it.
- **Wipe before everything** — the clean room starts from zero; a pre-existing cluster or
  Secret would mask an ordering bug that a fresh cluster would expose.

## Port-forward access (the demo has no ingress)

The local overlay disables ingress (the kind cluster carries no ingress controller by
design) — the demo is reached through `kubectl port-forward`, plain HTTP, no TLS:

| Surface | Command | Notes |
|---|---|---|
| API | `kubectl port-forward svc/agentflow-agentflow 8080:8080 -n agentflow-local` → `http://localhost:8080` | Unauthenticated → `401` (the secured chain); the `/api/v1` prefix; authenticated access needs a role-carrying token (the identity path) |
| Keycloak token endpoint | the `scripts/get-service-token.sh` pattern: `kubectl port-forward svc/agentflow-keycloak-agentflow-keycloak 18443:8080 -n agentflow-local`, then POST the `client_credentials` grant to `/realms/agentflow/protocol/openid-connect/token` | The one documented exception to "only the API"; the token is printed to stdout for the caller to capture — never logged, never echoed; the admin console is never published |
| Kafka (in-cluster only) | `agentflow-kafka-kafka-bootstrap.agentflow-kafka.svc:9093` — from inside the cluster | TLS + SCRAM-SHA-512, no external listener/NodePort/LoadBalancer by design — no URL by design |

## Diagnostics inventory

The task names "сохранить diagnostics" — save the diagnostics. What is collected, by whom:

| Artifact | Collected by | When |
|---|---|---|
| Failing workload's pod logs (current + `--previous`), pod state, namespace events | `scripts/smoke-k8s.sh` (its own collection) | ANY smoke failure |
| Kafka CR `status.conditions`, node-pool status, pod state, recent events, the smoke pod's logs (redaction: names/keys and the marker only — never credential values) | `scripts/k8s/kafka-smoke.sh` | ANY kafka-smoke failure |
| Positive diagnostics: `kubectl get pods -A`, `helm list -A` (all releases), `kubectl get cluster,pods,pvc -n agentflow-data`, `kubectl get kafka,kafkanodepools,kafkatopic,kafkauser -n agentflow-kafka`, the migrations Job tail (`kubectl logs job/<migrations-job> --tail=10`), `kubectl get events -n agentflow-local --sort-by=.lastTimestamp | tail -20` | the runner (phase 10) | on success too — the evidence a green run is not vacuous |
| The full phase-by-phase run log | the runner's evidence log (tee) | every run; the location is printed (the native path) |

Everything lands under the native temp dir; the report records where each artifact was saved.

## Honest caveats

- **A single-host kind gate — never a production claim.** No HA, no durability, no
  multi-node claims; the local profile is single-instance/single-node by design (ADR-028,
  ADR-030).
- **kindnet does not enforce NetworkPolicy at the packet level** — the rendered policies are
  gate-validated (`scripts/check-helm-network-policies.sh`,
  `scripts/check-kafka-network-policy.sh`), never asserted live here (the S15-20/21/22
  precedent). A CNI with NetworkPolicy enforcement is the upgrade path.
- **The producer-OFF posture** — the Kafka stack is deployed and the transport is proven
  (`scripts/k8s/kafka-smoke.sh` Gate B), but the app never publishes; runs are driven by DB
  polling. The report records the producer-off honesty.
- **The happy path (RAG/indexing) is a registered follow-up** — no in-cluster embedding
  provider exists (no Ollama chart; the fake provider is forbidden in kubernetes profiles).
  The reachable K8s "E2E" is the smoke gate's DB-backed checks (7/8 — no embeddings needed).
  The follow-up is registered, never silently dropped.
- **Cached vs re-pulled images** — the report records which steps re-pulled and which were
  served from the host cache; a cached pull is not a reproducibility proof.
- **The identity path (checks 7/8)** — the realm state that made the m2m token role-less
  (an honest 403 on every role-gated surface — the S15-21 evidence) is addressed by the
  realm convergence in this change set (a `users[]` entry for the `agentflow-service` service
  account — `realmRoles: [workflow:read, workflow:write, workflow:activate, run:execute]`, the
  `tenant_id` mapper and the `subject-sub` mapper; additive, compose-safe). Round 6
  (2026-12-15) recorded checks 7/8 PASS — 12/12, 0 skipped. Without it in effect, checks
  7/8 honestly SKIP.
- **Single-node kind resource pressure** — the pinned resource budgets are envelopes; a
  pressure failure is diagnosed via the saved diagnostics (events/describe) before any
  budget is touched — budgets are never silently raised.
- **Host-specific state** — Docker Desktop + cgroup v2; no ingress controller (the demo is
  port-forward reached); the local helm 3.12.3 vs the Argo CD Helm-4 render line (the
  `infra/argocd/README.md` records identical renders; the CI gates pin 4.3.2); Windows
  port-forward/exec quirks. All recorded as host caveats, not product gaps.
- **The Argo CD live path is internet-bound** — the install manifest and the Application
  sources come from GitHub at the pinned SHAs; the commit+push prerequisite is an explicit
  user command at that phase. The kubectl/helm drill fallback works without it.

## How to re-run

```bash
bash scripts/clean-room-k8s.sh --wipe
```

The runner is idempotent per phase (`helm upgrade --install`, `bootstrap-roles.sh` and the
provision scripts are idempotent); a FULL re-run is required after every fix-forward patch
before any number is recorded. The evidence log lands under the native temp dir (the runner
prints the location). The live-run record — the consolidated procedure as executed, the
phase timings, the smoke check table, the diagnostics inventory and the hidden-state
enumeration — is the report `docs/testing/kubernetes-clean-room-report.md` (round 6,
2026-12-15 — CLEAN-ROOM KUBERNETES: PASS, 12/12 checks, 0 skipped; every number taken from the
evidence logs, never from memory).

## Related

- [`deployment.md`](deployment.md) — the deployment/upgrade runbook (S15-18): the rollout/
  upgrade order, the kind-node image-load pitfall, the migration Job contract, rollback
  limitations, forward fixes — the procedure for an EXISTING release; this runbook is the
  FIRST deploy from an empty host.
- [`../deployment/README.md`](../deployment/README.md) — the deployment guide (the entry
  point; the values surface, the required keys, the rollout order).
- [`../architecture/kafka-kubernetes.md`](../architecture/kafka-kubernetes.md) — the Kafka
  architecture + the §11 clean-deployment runbook (the Kafka stage's source contract).
- [`../../infra/argocd/README.md`](../../infra/argocd/README.md) — the GitOps manifests: the
  pins, the apply order, the deliberate-release convention, the kubectl drill path.
- [`../../infra/postgresql/operator/README.md`](../../infra/postgresql/operator/README.md) /
  [`../../infra/postgresql/cluster/README.md`](../../infra/postgresql/cluster/README.md) —
  the CNPG operator + Cluster contracts (the ADR-028 sequencing).
- [`../../infra/helm/README.md`](../../infra/helm/README.md) — the app chart contract; the
  per-chart READMEs (`redis`, `keycloak`, `garage`) carry each chart's install + Secret
  surface.
- [`../testing/compose-clean-room-report.md`](../testing/compose-clean-room-report.md) — the
  S16-07 Compose clean-room report (the structural precedent).
