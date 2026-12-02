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
agentflow-project.yaml   AppProject — namespaced to one repo, one namespace, stateless kinds only
agentflow-local.yaml     Application — the local kind-cluster profile (this is the only environment today)
README.md                this file
```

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

## What is NOT here (honest scope)

- No live Argo CD instance is installed or synced in this change — the manifests are statically verified (the gate) and
  the whitelist is derived from the chart render. The live rollout/rollback evidence landed with the
  deployment/upgrade runbook (S15-18, [`docs/runbooks/deployment.md`](../../docs/runbooks/deployment.md)); the
  Argo CD install/sync itself remains un-landed and un-exercised — no Argo CD instance exists in the local kind cluster.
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
```
