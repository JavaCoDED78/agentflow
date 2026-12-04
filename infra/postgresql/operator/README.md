# CloudNativePG Operator — AgentFlow Kubernetes profile (S15-26)

The operator that manages the PostgreSQL database for the local Kubernetes profile
(ADR-028). **Installed in its own dedicated namespace (`cnpg-system`) — never in the app
namespace** — from the official Helm chart, version-controlled together with the pinned
values in this directory.

This is the **operator**, not the database: the PostgreSQL `Cluster` resource is a
separate step in the `agentflow-data` namespace (landed with S15-27 — see
`infra/postgresql/cluster/`) and never precedes the operator being Ready. The app chart (`infra/helm/agentflow`) never renders database
resources.

## Pinned versions (stable, never `latest`)

| Component | Pinned value (2026-12-03) | Source |
|---|---|---|
| Operator Helm chart | `cnpg/cloudnative-pg` **0.29.2** (appVersion `1.30.2`) | official chart releases — `cloudnative-pg/charts` |
| Operator image | `ghcr.io/cloudnative-pg/cloudnative-pg:1.30.2` | chart default (`appVersion`); never a floating tag |
| Chart repository | `cloudnative-pg.github.io/charts` | official upstream repo |
| CRDs installed | `clusters.postgresql.cnpg.io` and 10 sibling CRDs (`backups`, `clusterimagecatalogs`, `databaseroles`, `databases`, `failoverquorums`, `imagecatalogs`, `poolers`, `publications`, `scheduledbackups`, `subscriptions`) | chart `crds.create: true`, pinned in `values.yaml` |

The chart supports only the latest minor/patch release of the operator — every upgrade
re-checks the chart and the compatibility matrix (see *Upgrade path*), never a blind
`--version` bump.

## Install

The chart is not vendored — it is installed from the official repository with an explicit
version pin. The pin lives in the command, not in the release name.

```bash
# 1. Add the official repository (one-time, local to the invoking machine)
helm repo add cnpg https://cloudnative-pg.github.io/charts
helm repo update cnpg

# 2. Install into the dedicated namespace — never the app namespace.
#    The --version pin and -f .../values.yaml are both mandatory.
helm upgrade --install cnpg \
  --version 0.29.2 \
  --namespace cnpg-system \
  --create-namespace \
  -f infra/postgresql/operator/values.yaml \
  cnpg/cloudnative-pg
```

Re-applying the exact same command is a no-op: Helm re-applies the same render and
reconciles the release (idempotent `upgrade`) — no duplicate resources, no error. This is
the acceptance check ("повторное применение конфигурации не создаёт дубликаты ресурсов").

## Verify

```bash
# CRD accessible through the API server (the Cluster resource is usable) — 11 CRDs:
kubectl api-resources --api-group=postgresql.cnpg.io
kubectl get crd clusters.postgresql.cnpg.io

# Operator Deployment Ready (operator ImagePull + start):
kubectl -n cnpg-system get deployment cnpg-cloudnative-pg
kubectl -n cnpg-system wait --for=condition=Available --timeout=120s deployment/cnpg-cloudnative-pg

# Webhook configurations exist and are not broken (both fail-closed: failurePolicy: Fail):
kubectl get mutatingwebhookconfigurations cnpg-mutating-webhook-configuration
kubectl get validatingwebhookconfigurations cnpg-validating-webhook-configuration

# The namespace is isolated and the operator is internal-only — no Ingress, no external
# Service type, no NodePort:
kubectl -n cnpg-system get svc -o name
kubectl get ingress --all-namespaces
```

## What the chart renders (and what it never renders)

- **Deployment** `cnpg-cloudnative-pg` (1 replica, non-root, `runAsUser: 10001`, drop-ALL
  capabilities, read-only rootfs, `resources` pinned in `values.yaml`).
- **Service** `cnpg-webhook-service` — ClusterIP, port 443, `webhook-server` targetPort.
  **Internal-only by construction: no Ingress, no LoadBalancer, no NodePort, no hostNetwork.**
- **ServiceAccount** + **ClusterRole** + **ClusterRoleBinding** (cluster-wide, because
  `config.clusterWide: true`) — the operator reconciles Clusters in any namespace, including
  `agentflow-data` (S15-27). Do not narrow the RBAC to the operator namespace; single-namespace
  watch mode would break the separate-database-namespace design (ADR-028).
- **MutatingWebhookConfiguration** + **ValidatingWebhookConfiguration** (`cnpg-*-webhook-configuration`)
  — fail-closed (`failurePolicy: Fail`). The operator serves the cert from the
  `cnpg-webhook-cert` Secret (self-managed, renewed by the operator itself — never created or
  rotated by hand).
- **ConfigMap** `cnpg-controller-manager-config` (`config.secret: false`, `data: {}` — no
  secrets, no keys). Not a Secret.
- **CRDs** — 11 `postgresql.cnpg.io` CRDs, kept on upgrade (`helm.sh/resource-policy: keep`).
- **monitoring disabled** — `monitoring.podMonitorEnabled: false` pinned in `values.yaml`
  (the Prometheus Operator CRDs are not installed; enabling the PodMonitor fails the install).

## CRD-first contract

The CRDs (`clusters.postgresql.cnpg.io` and the rest) are installed **by this chart before
any Cluster resource is applied**. Do not apply a `Cluster` manifest while the operator is
not yet Ready — the webhook is fail-closed and would silently refuse the create. The
sequencing contract (ADR-028):

```text
1. (S15-26) Operator    →  cnpg-system: CRDs + operator Deployment + webhooks (Ready)
2. (S15-27) Cluster CR   →  agentflow-data: local single-instance profile — Ready and bootstrap complete (landed 2026-12-04; `ha-test` overlay validated, not live-deployed)
3. (S15-31) Flyway Job   →  agentflow-local: migration Job — only after the Cluster is Ready
4. API / Workers        →  agentflow-local: after the migration Job is Complete
```

## GitOps sync-wave contract

The operator and the database live in **two separate namespaces** and must be applied in
**two separate GitOps stages** (ADR-028). Argo CD/GitOps syncs the two stages in this order —
stage 1 (operator) must complete before stage 2 (database Cluster) is allowed to sync:

| Stage | Namespace | Source | Gate |
|---|---|---|---|
| 1 — Operator | `cnpg-system` | this directory (`values.yaml`, pinned chart) | CRD + operator Deployment + webhooks Ready |
| 2 — Database cluster | `agentflow-data` | S15-27 manifests (`infra/postgresql/cluster/` — `cluster-local.yaml`, `cluster-ha-test.yaml`, namespace) | Stage 1 complete |

In a live Argo CD profile this is expressed as two separate Applications (or two sync waves
with the operator wave strictly earlier than the cluster wave). An ordinary app rollback
must never touch the stateful Cluster or the operator — the two namespaces never appear in
the same project/application boundary as the `agentflow-local` app release.

> Note: Argo CD is not live in the local kind cluster today (the `infra/argocd/` manifests
> are statically gated, no Argo CD instance, per `infra/argocd/README.md`). The ordering
> contract above is the design the GitOps wiring must implement; the operator install itself
> is always applied explicitly via the pinned `helm upgrade --install` command above.

## Upgrade path

1. **Verify** the new chart version exists and read the release notes (e.g.
   `helm search repo cnpg/cloudnative-pg --versions` then the official release page).
2. **Check compatibility** — the chart supports only the latest point release of the operator;
   confirm the new chart's `appVersion` is a supported operator version for the database
   topology in use (single-instance local / ha-test), and re-check PostgreSQL major/extension
   support before upgrading an existing cluster.
3. **Re-apply with the new pin** — same command, new `--version`:

   ```bash
   helm upgrade --install cnpg \
     --version <NEW_VERSION> \
     --namespace cnpg-system \
     --create-namespace \
     -f infra/postgresql/operator/values.yaml \
     cnpg/cloudnative-pg
   ```

4. **Verify** the new render — Deployment Ready, CRDs intact (`helm.sh/resource-policy: keep`
   means CRDs survive the upgrade), webhooks Ready, no duplicate resources.
5. **Downgrade** — `helm upgrade --install --version <OLD_VERSION>` is a valid helm rollback
   of the render, but the database objects (Clusters, PVCs) are never deleted by the operator
   upgrade; do not uninstall the chart to roll back — uninstall removes nothing the database
   needs but leaves the CRDs and the running operator in a half state, and the operator
   itself is not removable while a live Cluster exists.

Notable compatibility points from the pinned release (1.30.2):

- **PostgreSQL 18.7** is the new default operand image (`18.7-system-trixie`) — only applied
  to **new** clusters that do not set an image; existing clusters pick it up by changing the
  operand image or `ImageCatalog`.
- **PostgreSQL 14 is no longer supported** (community EOL 2026-11-12). PostgreSQL 15 reaches
  EOL 2027-11-11. Within this chart's scope, stay on the PostgreSQL 18 `standard` image with
  baked pgvector (ADR-028, §4).
- The operator now needs the `delete` permission on `leases` (if RBAC is managed by hand —
  this chart's official RBAC covers it, do not narrow the ClusterRole).
- The pinned chart supports Kubernetes **>= 1.29** — the local kind cluster (v1.37.0) and any
  k3d target in the 1.29+ line are in scope; do not install on a cluster below 1.29.

The operator upgrade is **independent of the database**: upgrading the operator does not
delete, migrate or recreate the database. A database major-version change is a separate,
verified procedure (pre-upgrade backup → child cluster / PITR / rehearsal → post-upgrade
validation), never part of this operator upgrade.

## Compatibility

- **Kubernetes >= 1.29** (chart `kubeVersion: '>=1.29.0-0'`), kind v1.37.0 (`kindest/node:v1.37.0`),
  k3d 1.29+ — verified on kind; k3d is the documented alternative (same chart, same pins).
- **kind** — the single-node local profile is a local/demo environment, not HA (ADR-028);
  the operator is single-instance by design (1 replica).
- **kindnet / k3d NetworkPolicy** — not enforced at the packet level locally; the operator
  is internal-only by construction (no Ingress, no external Service type), which is what the
  acceptance criterion actually proves.

## Not in this directory

- **The database itself** — the `Cluster` CR and the `agentflow-data` namespace landed with
  S15-27 (`infra/postgresql/cluster/`; local single-instance profile verified live);
  PVC/StorageClass/resources landed with S15-28; bootstrap roles/credentials landed with
  S15-29 (`infra/postgresql/bootstrap/`; ADR-029); TLS/NetworkPolicy landed in
  S15-33 (`infra/postgresql/networkpolicy/`; runbook `docs/runbooks/postgresql-security.md`). ADR-028 owns the database design; this directory owns the operator.
- **Backup plugin** — the Barman Cloud Plugin (S15-32) in the `cnpg-system` namespace,
  requiring cert-manager; not installed by this chart (deliberately — the plugin is a separate
  prerequisite with its own verification gate).
- **Argo CD manifests** — the two-stage ordering is a contract documented above; the database
  manifests landed with the cluster task (S15-27), the Argo CD wiring remains a design contract.
