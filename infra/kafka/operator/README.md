# Strimzi Kafka Operator — AgentFlow Kubernetes profile (S15-36)

The operator that manages Kafka (KRaft) for the local Kubernetes profile (ADR-030).
**Installed in its own dedicated namespace (`strimzi-system`) — never in the app
namespace** — from the official Helm chart, version-controlled together with the pinned
values in this directory.

This is the **operator**, not the Kafka cluster: the `KafkaNodePool`/`Kafka` custom
resources are separate steps in the `agentflow-kafka` namespace (the node pools landed
with S15-37, the `Kafka` CR lands with S15-38 — see `infra/kafka/cluster/`) and never
precede the operator being Ready. The app chart
(`infra/helm/agentflow`) never renders Kafka resources.

## Pinned versions (stable, never `latest`)

| Component | Pinned value (2026-12-06) | Source |
|---|---|---|
| Operator Helm chart | `strimzi/strimzi-kafka-operator` **1.3.1** (appVersion `1.3.1`, released 2026-11-04) | official chart repository — `strimzi.io/charts` |
| Operator image | `quay.io/strimzi/operator:1.3.1` | chart default (`defaultImageTag`, pinned in `values.yaml`); never a floating tag |
| Chart repository | `https://strimzi.io/charts/` | official upstream repo |
| CRDs installed | 9 `kafka.strimzi.io` CRDs (`kafkas`, `kafkaconnects`, `kafkanodepools`, `kafkatopics`, `kafkausers`, `kafkabridges`, `kafkaconnectors`, `kafkamirrormaker2s`, `kafkarebalances`) + 1 `core.strimzi.io` CRD (`strimzipodsets`) | chart `crds/` directory (Helm CRD-first install) |
| CRD API version | `v1` only — `kafka.strimzi.io/v1`, `core.strimzi.io/v1` (1.3.1 ships **no** `v1beta*` versions) | chart `crds/*.yaml`; future Kafka CRs (S15-38) must use `apiVersion: kafka.strimzi.io/v1` |

The chart supports only the latest minor release of the operator — every upgrade
re-checks the chart and the compatibility matrix (see *Upgrade path*), never a blind
`--version` bump.

**Image digest note (measured 2026-12-06).** ADR-030 §2 records the digests from the
official 1.3.1 release notes (operator `sha256:55f43849…`, Kafka 4.3.1 broker
`sha256:3d3bd432…`) — that record is faithful to its source. However, the current
registry resolution of the pinned tags differs (`docker buildx imagetools inspect`):
`quay.io/strimzi/operator:1.3.1` resolves to index `sha256:55460ee2…` and
`quay.io/strimzi/kafka:1.3.1-kafka-4.3.1` to index `sha256:a15f05b5…`; the
release-notes digests match no child manifest of the current indexes — the tags were
re-pushed after the release. Consequences: (1) the chart's pin surface for the operator
image is **tag-only** (the chart has no digest field), so the operator install pins
chart `1.3.1` + tag `1.3.1`; (2) the broker image pin of S15-38 (landed) decided its
source of truth: the Kafka CR pins the **release-notes digest** — immutable and
officially published, unlike the mutable re-pushed tag — the decision record and the
measured divergence live in `infra/kafka/cluster/README.md`.

## Install

The chart is not vendored — it is installed from the official repository with an explicit
version pin. The pin lives in the command, not in the release name.

**Prerequisite:** the `agentflow-kafka` namespace must exist before the install — the
chart renders watch-scope RBAC (`RoleBinding`s for the watched namespace) into it
(ADR-030 watch scope). Its declarative manifest is `infra/kafka/cluster/namespace.yaml`
(S15-37); for the operator install, create it explicitly:

```bash
kubectl create namespace agentflow-kafka

# 1. Add the official repository (one-time, local to the invoking machine)
helm repo add strimzi https://strimzi.io/charts/
helm repo update strimzi

# 2. Install into the dedicated namespace — never the app namespace.
#    The --version pin and -f .../values.yaml are both mandatory.
helm upgrade --install strimzi \
  --version 1.3.1 \
  --namespace strimzi-system \
  --create-namespace \
  -f infra/kafka/operator/values.yaml \
  strimzi/strimzi-kafka-operator
```

Re-applying the exact same command is a no-op: Helm re-applies the same render and
reconciles the release (idempotent `upgrade`) — no duplicate resources, no error. This is
the acceptance check ("повторный sync идемпотентен").

## Verify

```bash
# CRDs accessible through the API server (Kafka resources usable) — 10 CRDs:
kubectl api-resources --api-group=kafka.strimzi.io
kubectl api-resources --api-group=core.strimzi.io
kubectl get crd kafkas.kafka.strimzi.io kafkanodepools.kafka.strimzi.io \
  kafkatopics.kafka.strimzi.io kafkausers.kafka.strimzi.io

# Operator Deployment Ready (image pull + start; leader-election lease acquired):
kubectl -n strimzi-system get deployment strimzi-cluster-operator
kubectl -n strimzi-system wait --for=condition=Available --timeout=180s \
  deployment/strimzi-cluster-operator
kubectl -n strimzi-system get lease strimzi-cluster-operator

# The operator is internal-only — no Ingress anywhere, no Service at all in strimzi-system:
kubectl get ingress --all-namespaces
kubectl -n strimzi-system get svc -o name   # expect: no resources found

# No cluster-admin for the operator or the app identity (least-privilege RBAC, ADR-030 §3):
kubectl get clusterrolebindings -o wide | grep -i cluster-admin
# expect: only the default Kubernetes cluster-admin binding (to the default SA) —
# no binding references cluster-admin for strimzi-cluster-operator, and nothing
# grants the app namespace identity (agentflow-local) any operator permission.
```

## What the chart renders (and what it never renders)

Rendered with the pinned `values.yaml` (verified by `scripts/check-strimzi-operator.sh`):

- **Deployment** `strimzi-cluster-operator` (1 replica, non-root, drop-ALL capabilities,
  read-only rootfs, `automountServiceAccountToken: false` with a projected token,
  `resources` pinned in `values.yaml`, liveness/readiness probes on port 8080,
  `STRIMZI_LEADER_ELECTION_ENABLED: "true"`).
- **ServiceAccount** `strimzi-cluster-operator` + least-privilege RBAC (ADR-030 §3):
  7 ClusterRoles (namespaced CR management, global resources, leader election,
  watched-CR reads, broker/entity-operator delegation, client connection delegation) +
  3 ClusterRoleBindings + 7 RoleBindings. `createAggregateRoles: false` — the
  `strimzi-admin`/`strimzi-view` aggregation roles (which would extend the Kubernetes
  default `admin`/`edit`/`view` roles) are **not** rendered; no binding references
  `cluster-admin`. **The app namespace (`agentflow-local`) is not in the watch scope and
  holds no operator permission.**
- **ConfigMap** `strimzi-cluster-operator` — log4j2 configuration only; no secrets.
- **CRDs** — 10 CRDs from the chart's `crds/` directory (Helm CRD-first install).
- **Watch scope** — `watchNamespaces: [agentflow-kafka]`; the chart always appends the
  release namespace, so the effective `STRIMZI_NAMESPACE` is
  `"agentflow-kafka,strimzi-system"` (the operator's own namespace holds its Lease and
  config). Never `*` (`watchAnyNamespace: false` pinned), never the app namespace.
- **Never renders** (pinned off or absent by construction): Service, Ingress,
  LoadBalancer/NodePort, hostNetwork, StatefulSet, PVC, Secret, Job, DaemonSet,
  PodDisruptionBudget (`enabled: false`), NetworkPolicy (`operatorNetworkPolicy.enabled:
  false` — the Kafka network surface is owned by S15-45, not by this chart), dashboard
  sidecar ConfigMaps (`dashboards.enabled: false` — S15-47 owns the Kafka
  dashboards, as Git-provisioned Grafana configuration, not the Strimzi sidecar).
- The operator holds **no Secret of its own** — KafkaUser credentials (S15-42) are
  generated by the operator as Secrets in the Kafka namespace; nothing credential-like
  lives in this chart or this directory.

## CRD-first contract

The CRDs are installed **by this chart before any Kafka resource is applied**. Do not
apply a `KafkaNodePool`/`Kafka` manifest while the operator is not Ready. The sequencing
contract (ADR-030):

```text
1. (S15-36) Operator    →  strimzi-system: CRDs + operator Deployment + RBAC (Ready)
2. (S15-37) Node pools  →  agentflow-kafka: KafkaNodePool (local/ha-test/prod-like)
3. (S15-38) Kafka CR    →  agentflow-kafka: Kafka cluster, internal listeners only —
                          Ready before any KafkaTopic/KafkaUser is applied
4. (S15-41) Topics      →  agentflow-kafka: KafkaTopic CRs from the §7 catalogue
5. (S15-42) Users/ACLs  →  agentflow-kafka: KafkaUser CRs + access matrix
6. API / Workers        →  agentflow-local: only after the cluster is Ready and the
                          credentials are provisioned
```

## CRD lifecycle (chart `crds/` directory)

The plan requires checking the chart's CRD lifecycle and never relying on CRD deletion
at uninstall (S15-36):

- The chart ships the CRDs in its `crds/` directory: Helm installs them **on install
  only**, **never upgrades** them on `helm upgrade`, and **never deletes** them on
  `helm uninstall` (Helm CRD semantics; ADR-030 §4). The acceptance criterion
  "не полагаться на удаление CRD при uninstall" is satisfied by construction — an
  uninstall leaves the CRDs and any running Kafka cluster intact.
- **Upgrade consequence:** a chart bump does **not** update the CRDs. After upgrading
  the operator, apply the new chart's CRDs manually (from the new chart's `crds/`
  directory) before relying on new fields — see *Upgrade path*.
- `helm template --include-crds` renders them for review; the gate does exactly that.

## GitOps Application (stage 1)

The operator stage is expressed as a GitOps Application under `infra/argocd/`
(`kafka-operator-app.yaml` + `kafka-operator-project.yaml` — moved there in S15-52 so
all Argo CD manifests live together), following the S15-14 conventions
(pinned source, `prune: false`, least-privilege project):

| Stage | Namespace(s) | Source | Gate |
|---|---|---|---|
| 1 — Operator (S15-36) | `strimzi-system` (+ watch-scope RBAC in `agentflow-kafka`) | `infra/argocd/kafka-operator-app.yaml` (chart `strimzi-kafka-operator` 1.3.1 from `strimzi.io/charts`, values `values.yaml` from the pinned git SHA) | CRDs + operator Deployment Ready |
| 2 — Kafka cluster (S15-37/S15-38) | `agentflow-kafka` | `infra/kafka/cluster/` manifests via the composition root `infra/kafka/kustomization.yaml` (S15-52) | Stage 1 complete |
| 3 — Topics/users/monitoring (S15-41/S15-42/S15-46) | `agentflow-kafka` + `monitoring` | `infra/kafka/topics/`, `infra/kafka/users/`, `infra/kafka/monitoring/` via the same composition (S15-52) | Stage 2 complete |

Design notes (honest scope):

- The `agentflow` AppProject (`infra/argocd/agentflow-project.yaml`) deliberately cannot
  host the operator — it permits one namespace, stateless kinds only, no RBAC/CRD. The
  operator gets its own project (`agentflow-kafka-operator`) scoped to `strimzi-system` +
  `agentflow-kafka` and exactly the kinds the chart renders.
- The chart renders watch-scope `RoleBinding`s into `agentflow-kafka`, so the
  stage-1 sync requires that namespace to exist (its declarative manifest is
  `infra/kafka/cluster/namespace.yaml`, S15-37; the explicit install above creates it first).
- The git source pins a full commit SHA; **bootstrap condition:** the pin is `main` at
  authoring time (re-pinned by S15-52) — the release PR that merges a change bumps it to
  the merge commit so the Application references the values file it ships (same
  deliberate-release convention as `infra/argocd/agentflow-local.yaml`).
- Argo CD is not live in the local kind cluster today (the `infra/argocd/` manifests are
  statically gated, no Argo CD instance, per `infra/argocd/README.md`). The live sync
  ordering, health checks and prune protection for the Kafka stages are wired by S15-52
  (`infra/argocd/kafka-operator-app.yaml`, `kafka-cluster-app.yaml`, the composition root
  `infra/kafka/kustomization.yaml`); the local drill path (kubectl, no Argo CD) is
  documented in `infra/argocd/README.md`. Until an Argo CD instance exists, the operator
  install is always applied explicitly via the pinned `helm upgrade --install`
  command above.

## Upgrade path

1. **Verify** the new chart version exists and read the release notes
   (`helm search repo strimzi/strimzi-kafka-operator --versions`, then the official
   release page).
2. **Check compatibility** — Kubernetes ≥ 1.32 (release notes; kind v1.37.0 in scope),
   the Kafka image versions the new operator provides, and the CRD API versions (1.3.1
   serves `v1` only).
3. **Re-apply with the new pin** — same command, new `--version`.
4. **Update the CRDs manually** (the `crds/` directory is install-only):

   ```bash
   helm pull strimzi/strimzi-kafka-operator --version <NEW_VERSION> --untar --untardir /tmp/strimzi-new
   kubectl apply -f /tmp/strimzi-new/strimzi-kafka-operator/crds/
   ```

5. **Verify** the new render — Deployment Ready, lease held, CRDs intact, no duplicate
   resources.
6. **Downgrade** — `helm upgrade --install --version <OLD_VERSION>` is a valid helm
   rollback of the render; do not uninstall to roll back — uninstall removes the operator
   but leaves the CRDs and the running Kafka cluster in a half state (the CRDs are never
   deleted by uninstall anyway).

The operator upgrade is **independent of the Kafka brokers**: upgrading the operator does
not restart, migrate or recreate brokers. Broker/Kafka version upgrades, rolling restarts
and reconciliation procedures are owned by `docs/runbooks/kafka-upgrade.md` (S15-51) /
`docs/runbooks/kafka-operations.md` (S15-47) / `docs/runbooks/kafka-recovery.md` (S15-50),
never by this operator upgrade.

## Compatibility

- **Kubernetes ≥ 1.32** (release notes, verified 2026-12-06; ADR-030), kind v1.37.0
  (`kindest/node:v1.37.0`), k3d 1.32+ — verified on kind; k3d is the documented
  alternative (same chart, same pins).
- **KRaft only** — no ZooKeeper (the plan forbids deploying one; ADR-030).
- **Kafka images** — operator 1.3.1 provides broker images for Kafka 4.2.0–4.3.2
  (`quay.io/strimzi/kafka:1.3.1-kafka-4.3.x`); ADR-030 §2 pins the 4.3.1 broker image
  for S15-38 (see the digest note above).
- **kind/k3d NetworkPolicy** — not enforced at the packet level locally; the operator is
  internal-only by construction (no Ingress, no Service at all), which is what the
  acceptance criterion actually proves.

## Not in this directory

- **The Kafka cluster itself** — the `KafkaNodePool` profiles (S15-37 — landed in
  `infra/kafka/cluster/node-pools/`), the `Kafka` CR with internal listeners (S15-38),
  broker storage (S15-39 — landed in `infra/kafka/cluster/storage/`),
  durability/replication (S15-40) live in
  `infra/kafka/cluster/`; topics in `infra/kafka/topics/` (S15-41); users/ACLs in
  `infra/kafka/users/` (S15-42). ADR-030 owns the Kafka design; this directory owns the
  operator.
- **NetworkPolicy / TLS / mDNS** — S15-45 (`infra/kafka/security/`).
- **Monitoring** — S15-46/S15-47 (`infra/observability/`); the operator chart's dashboard
  sidecars stay off.
- **Argo CD wiring** — the stage contracts above are design artifacts; the live Argo CD
  Applications for the Kafka stages land with S15-52.
- **Operations runbooks** — `docs/runbooks/kafka-operations.md` (created by
  S15-47, extended by the S15-53 operations guide) / `kafka-recovery.md`
  (S15-50) / `kafka-upgrade.md` (S15-51).