# `infra/argocd/` — GitOps manifests

Argo CD manifests for the AgentFlow local kind-cluster profile (S15-14). The desired state is **owned by Git**: the chart
(`infra/helm/agentflow`) plus per-environment values selected by the Application. Nothing is applied by hand — the cluster
is reconciled from this directory, never edited in the UI.

This directory is **manifests only** — Argo CD is not installed in the local kind cluster and nothing is rendered
live here; the manifests are statically gated. The gate (`scripts/check-argocd-gitops.sh`) statically verifies the
manifests: the source pin, the sync-safety contract, the resource whitelist, the version pins and the absence
of secrets.

## Pinned versions (stable, never `latest`)

| Component | Version | Notes |
|---|---|---|
| **Argo CD** | `v3.6.4` | Latest stable line (3.6.x), released 2026-12-02. The install command is the documented release-tag install: `kubectl apply -n argocd --server-side --force-conflicts -f https://raw.githubusercontent.com/argoproj/argo-cd/v3.6.4/manifests/install.yaml` (namespace `argocd` created first). Container images are signed by cosign (SLSA L3) — see the release page. |
| **Helm** | `v4.3.2` | What Argo CD 3.6.x renders with: Argo CD 3.5+ renders charts with **Helm v4 only** (`spec.source.helm.version` is ignored decoration since Helm 2 EOL). Helm v3 is EOL upstream (bug fixes ended 2026-07-08, security fixes ended 2026-11-11). The chart is verified to render identically under local Helm 3.12.3 and Helm 4.3.2 (parsed-YAML comparison of the default and local-overlay renders — identical), and all four helm gates pass under Helm 4.3.2. |

The CI render/lint gates (`helm-secret-gate`, `helm-ingress-gate`, `helm-service-accounts-gate`, `helm-network-policies-gate`)
pin the same Helm v4 line (`HELM_VERSION: "4.3.2"` in `.github/workflows/security.yml`).

## Layout

```text
agentflow-project.yaml      AppProject — namespaced to one repo, one namespace, stateless kinds only
agentflow-local.yaml        Application — the local kind-cluster profile (this is the only environment today)
kafka-operator-project.yaml AppProject — the Kafka operator stage (S15-36; moved here from
                           infra/kafka/operator/ in S15-52)
kafka-operator-app.yaml     Application — the Strimzi operator Helm release (chart 1.3.1 +
                           the pinned repo values; S15-36; moved here in S15-52)
kafka-cluster-project.yaml  AppProject — the Kafka cluster stage (S15-52): agentflow-kafka +
                           monitoring only, never the app namespace
kafka-cluster-app.yaml      Application — the Kafka platform stack from the GitOps composition
                           root infra/kafka (S15-52)
README.md                   this file
```

The Kafka stage manifests live here (with the other Argo CD applications) since S15-52; the
stage manifests they reference live under `infra/kafka/` (the composition root — see below).

## The Application (`agentflow-local.yaml`)

- **project** `agentflow` (see below) — a least-privilege boundary, not the permissive `default` project.
- **source**: `https://github.com/JavaCoDED78/agentflow.git`, path `infra/helm/agentflow`, `targetRevision` pinned to a
  **full commit SHA** of `main` — never a branch, tag or `HEAD`. A release is a deliberate PR that bumps this SHA; the
  desired state moves, never before. (The alternative — `targetRevision: main` with automated sync — would float the
  deployment on every merge, which is exactly what "versions pinned" excludes.)
- **helm**: `releaseName: agentflow` (keeps the rendered resource names identical to the render gates — the chart's fullname
  is `<release>-agentflow`, e.g. `agentflow-agentflow`; Argo CD would otherwise default the release name to the
  Application name and rename every resource). `valueFiles: [values-local.yaml]` — the **local environment values** live
  in the chart's overlay files (one per environment), selected explicitly here in the Application, never by an in-place
  edit of the chart's defaults. A production-like profile ships its own Application (`agentflow-<env>.yaml`) selecting
  its own overlay — the environment lives in the Application, not inside the chart.
- **destination**: the in-cluster API server (`https://kubernetes.default.svc`), namespace `agentflow-local`.
- **sync policy** (`spec.syncPolicy`):
  - `automated.enabled: true`, `selfHeal: true` — reconcile to the Git-defined state and revert drift.
  - `prune: false` — **the explicit S15-14 safety decision**: Argo CD never deletes resources automatically. The chart
    renders only stateless workloads today, but a future chart touching a stateful resource (StatefulSet, PVC, PV — e.g.
    Garage in S15-22) must never be pruned by an auto-sync; enabling prune is a deliberate, recorded decision (PR +
    devlog), never a silent toggle.
  - `allowEmpty: false` — an auto-sync may never delete every resource.
  - `syncOptions: [CreateNamespace=true]` — create the `agentflow-local` namespace on first sync (the demo cluster has none).
- The chart renders **no Secrets** — credentials flow through `envFrom: secretRef` by name only (S15-09); Argo CD, like
  Helm, never renders them, and the project whitelist excludes any Secret kind by construction.

## The project (`agentflow-project.yaml`)

One project, one repo, one namespace, one cluster:

- `sourceRepos`: only `https://github.com/JavaCoDED78/agentflow.git`.
- `destinations`: only `https://kubernetes.default.svc`, namespace `agentflow-local`.
- `clusterResourceWhitelist`: `Namespace` only (for `CreateNamespace=true`).
- `namespaceResourceWhitelist`: **exactly the stateless kinds the chart renders** — `ConfigMap`, `ServiceAccount`,
  `Service`, `Deployment` (apps/v1), `Job` (batch/v1), `Ingress`, `NetworkPolicy` (networking.k8s.io/v1). Every other kind
  is denied by construction — no StatefulSet, DaemonSet, PVC, PV, RBAC, CRD, Secret or any other stateful/sensitive kind.
  A future stateful workload requires an explicit decision **and** a whitelist change in the same PR — never a silent
  one. The gate asserts this: every kind the chart renders is whitelisted, and no stateful kind is.

The project carries the `resources-finalizer.argocd.argoproj.io` finalizer, so it is never deleted while any Application
still references it.

## The Kafka stack Applications (S15-52)

The Kafka platform stack rides the same GitOps lifecycle, as two dedicated Applications with their own
least-privilege projects — the agentflow application lifecycle stays **independent** of the Kafka lifecycle
(an application rollback can never create or delete Kafka resources):

- **`kafka-operator-app.yaml`** (S15-36) — the Strimzi operator stage: multi-source (the chart
  `strimzi-kafka-operator` 1.3.1 from `strimzi.io/charts` + the repo values at a pinned full SHA),
  destination `strimzi-system`, the same sync-safety contract. Its project (`kafka-operator-project.yaml`)
  is scoped to `strimzi-system` + `agentflow-kafka` and whitelists exactly the kinds the chart renders.
- **`kafka-cluster-app.yaml`** (S15-52) — the cluster stage: a **single source** at the GitOps
  composition root `infra/kafka` (a kustomize composition — see below), destination `agentflow-kafka`,
  the same sync-safety contract (`prune` explicitly `false`, `allowEmpty: false`,
  `CreateNamespace=true`). Its project (`kafka-cluster-project.yaml`) is scoped to `agentflow-kafka` +
  `monitoring` (never `agentflow-local`) and whitelists exactly the composition's kinds — the four
  Strimzi CR kinds plus the stateless kinds; no Secret, no PVC/PV/StatefulSet/CRD (the operator-generated
  surfaces are never Git-tracked — denied by construction).
- **The composition root is `infra/kafka/kustomization.yaml`**, not a sub-directory overlay: kustomize v5
  requires every resource to be in or below the kustomization's directory (root containment), and the
  stage manifests live in sibling directories (`cluster/`, `topics/`, `users/`, `monitoring/`,
  `security/`). The composition selects exactly the **local-profile** resource set (17 files — the
  mutually exclusive HA profiles, the Compose twin and the step-0 namespace are excluded) and stamps
  the stage order with sync waves: **10** cluster prerequisites (JMX ConfigMap + NetworkPolicies) →
  **20** pool + `Kafka` CR → **30** topics → **40** users → **50** monitoring. Every Strimzi CR wave
  carries `SkipHealthCheck=true` (CR health is version-dependent at the wave gate; the real health gate
  is the readiness of the operator-managed StatefulSets, verified by the drills, never by a wave).
- **Inter-stage ordering** (operator Ready before any Kafka CR) is structural: the cluster Application
  is only synced after the operator Application is healthy — the same rule the drills follow
  (`scripts/k8s/kafka-*.sh` wait for the operator before applying CRs).

The pins: both Applications pin their source to a full commit SHA (never a branch/tag/`HEAD`). The
cluster Application's source ships **with** this change, so the merge/release PR must bump its
`targetRevision` to a commit at which the composition exists (the same deliberate-release convention as
`agentflow-local.yaml` and `kafka-operator-app.yaml`); until that bump the cluster stage is applied
through the documented kubectl procedure below.

### The cluster stage without Argo CD (the local drill path)

Argo CD is not live in the local kind cluster (honest scope — see below), so the local drill applies the
same composition through kubectl, in the documented order:

```bash
# 0. Prerequisites (idempotent), in this exact order:
#    a. the step-0 namespace — it must exist BEFORE the operator stage, because the
#       chart renders the watch-scope RBAC into it:
kubectl apply -f infra/kafka/cluster/namespace.yaml
#    b. the operator stage Ready — the pinned `helm upgrade --install` command from
#       ../kafka/operator/README.md. A total namespace loss destroys the chart-rendered
#       watch-scope RoleBindings inside agentflow-kafka with it (S15-50 finding #2):
#       the operator answers 403 on watch and no CR reconciles until this step
#       re-renders them — the operator-first order is real, not decorative.
#    Pool-level readiness: Strimzi 1.3.1 reports no `Ready` condition on a
#    KafkaNodePool — gate on the StrimziPodSet ready pods + the Kafka CR instead
#    (`kubectl wait --for=condition=Ready kafka/...`).

# 1. The whole stack from the composition root — kustomize emits the resources and the
#    wave annotations; kubectl applies them in order (Strimzi reconciles the CRs with retries
#    until the pool/CR are Ready — the convergence is the documented behavior):
kubectl kustomize infra/kafka | kubectl apply -f -

# 2. Verify convergence + idempotency (a re-apply reports no change):
kubectl -n agentflow-kafka wait --for=condition=Ready kafka/agentflow-kafka --timeout=10m
kubectl kustomize infra/kafka | kubectl diff -f -   # expect empty (idempotent)

# 3. The committed smoke gate (correlation round-trip on :9093):
bash scripts/k8s/kafka-smoke.sh
```

## Apply order (the local demo)

```bash
# 1. Install Argo CD (pinned — see the versions table). Namespace first:
kubectl create namespace argocd
kubectl apply -n argocd --server-side --force-conflicts \
  -f https://raw.githubusercontent.com/argoproj/argo-cd/v3.6.4/manifests/install.yaml

# 2. Apply the project first — the Application references it and cannot sync without it.
kubectl apply -n argocd -f infra/argocd/agentflow-project.yaml

# 3. Apply the Application.
kubectl apply -n argocd -f infra/argocd/agentflow-local.yaml

# 4. Verify (the cluster is reconciled from Git):
kubectl -n argocd get applications agentflow-local -w
```

Prerequisites: a running kind cluster (`bash scripts/kind-cluster.sh up` — S15-04), Argo CD installed as above, and
the out-of-band local Secret (`agentflow-local-secrets` — see `infra/helm/README.md`) created **before** the first sync.

The Kafka stack follows the same pattern (project → Application), with the stage order in
[`infra/kafka/operator/README.md`](../kafka/operator/README.md) / [`infra/kafka/cluster/README.md`](../kafka/cluster/README.md)
and the local drill path in the section above.

## What is NOT here (honest scope)

- No live Argo CD instance is installed or synced in this change — the manifests are statically verified (the gate) and
  the whitelist is derived from the chart render. The live rollout/rollback evidence landed with the
  deployment/upgrade runbook (S15-18, [`docs/runbooks/deployment.md`](../../docs/runbooks/deployment.md)); the
  Argo CD install/sync itself remains un-landed and un-exercised — no Argo CD instance exists in the local kind cluster.
  S15-52 integrated the Kafka stack into the GitOps lifecycle **as manifests + gates + a kubectl drill path**
  (`scripts/check-kafka-gitops.sh`, the S15-52 drill on kind) — the Argo CD sync of the Kafka Applications is
  verified structurally (shape, pins, waves, project scoping), not live.
- An Argo CD RBAC role for developers is intentionally absent — the local demo runs on a single-tenant kind cluster;
  adding project roles is a hardening step for a non-demo topology.
- A separate `agentflow-staging` / `agentflow-demo` Application is intentionally absent — the chart has one overlay
  today (`values-local.yaml`); adding environments is adding `agentflow-<env>.yaml` + `values-<env>.yaml` pairs.
- The rollback / forward-fix procedure is documented in `docs/runbooks/deployment.md` (S15-18) — Argo CD's `argocd app rollback`
  remains a manual operator action; never an automatic one.

## Verify

```bash
# The GitOps acceptance gate (S15-14): the manifests parse, the source is pinned,
# the sync-safety contract holds, the whitelist matches the chart render exactly,
# no secrets anywhere, the README pins the exact versions — and self-tests prove
# the gate fails on a planted forbidden pattern.
bash scripts/check-argocd-gitops.sh

# The Kafka GitOps acceptance gate (S15-52): the cluster Application/project shape
# and pins, the composition root (17-file local-profile set, ordered waves,
# SkipHealthCheck on CR waves), the real kubectl kustomize build, the cross-app
# lifecycle-independence invariants, credential hygiene — and self-tests prove the
# gate fails on planted tampering.
bash scripts/check-kafka-gitops.sh
```
