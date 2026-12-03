# 'infra/helm/garage/' — demo-cluster Garage (S15-22)

> One internal, single-node Garage — the local-demo S3 object store, rendered by its
> own chart, never a sidecar of the app chart.

**Status:** Accepted (S15-22) · **Owner:** engineering · **Task:** S15-22

The chart renders **one StatefulSet + one ClusterIP Service + one least-privilege
ServiceAccount + one ConfigMap + one NetworkPolicy** — the demo-cluster Garage
(S3 API on port 3900). It is deliberately small: one pinned image (tag **and** digest),
one replica, two bounded `volumeClaimTemplates` (`meta` / `data` — the on-disk stores),
no HA, no replication — a local demo profile, never a production one. Garage backup/restore for this chart is a separate, runbook-driven operator procedure (S15-24): `docs/runbooks/garage-backup-restore.md` — metadata snapshot + object-level export, off the PVC, with checksums; the PVC alone is not a backup.

## What it is not

- **Not durable-production storage.** A single-node Garage with `replication_factor = 1`
  is a local demo contract — one node, no replication, no HA, no SLO. Production uses a
  real multi-node Garage (or another S3-compatible store) with explicit layout management,
  which is **not** this chart.
- **Not a published service.** The Service is `ClusterIP`, port 3900 (the S3 API), never
  LoadBalancer or NodePort. No Ingress. No ServiceAccount token. No RBAC. No admin API —
  no `[admin]` section is rendered, so no admin endpoint exists by construction (the admin
  API has no listener at all).
- **Not a dependency or sidecar of the app chart.** The two charts are deployed together
  (same namespace, same local kind cluster) but are independently versioned; the app chart
  does not render, mount or depend on this one (it does not know how to mount a PVC —
  it picks up the Service name, not the chart). The linkage between the two charts is the
  pod labels (`app.kubernetes.io/name` / `app.kubernetes.io/instance` / `app.kubernetes.io/role`)
  and the `appName` / `appReleaseName` values the ingress rule matches against.

## Contract

| Property | Value | Notes |
|---|---|---|
| Image | `dxflrs/garage:v2.4.1` (pinned by digest `sha256:9c96caa2612d3411acc5b0e6701fb238dbfba33e533a6d7d3d811a4b12d0d020`) | Pinned; same immutable tag as the Compose `core` profile (`infra/compose/docker-compose.yml`) — never `latest`. The digest is recorded in values; when set, the tag is ignored. |
| Replicas | 1 | Single node by contract — a restart re-creates the layout on the PVC; the data persists. |
| StatefulSet | one, single replica, `/garage server --single-node --default-bucket` | Two volumeClaimTemplates: `meta` (1Gi) + `data` (5Gi), `ReadWriteOnce`, cluster default storageclass. |
| Service | ClusterIP :3900 | Never published outside the namespace. Never LoadBalancer/NodePort. No admin API listener. |
| Resources | requests `100m`/`256Mi` · limits `500m`/`1Gi` | Starting envelopes, never invented-small; a build against this chart is the re-tune point. |
| Probes | `/garage health` (startup / readiness / liveness) | The image ships no shell — the bundled CLI doubles as the healthcheck. |
| Pod security | non-root (uid 999), `RuntimeDefault` seccomp, no capabilities, read-only rootfs, `fsGroup: 999`, `runAsNonRoot`, `allowPrivilegeEscalation: false` | Same hardening profile as the Redis/Keycloak charts. |
| Secret surface | one Secret reference (`agentflow-garage-secret`) by **name only**, `envFrom` with `optional: false` | Credentials never enter the chart — no value, no inline credential anywhere. |
| NetworkPolicy | deny-all by default, one bounded namespace+port ingress rule per allowed role, deny-all egress | S15-22/S15-13. `appName`/`appReleaseName` name the exact app identity the rule matches; `ingressFrom` is the role allowlist. |
| ServiceAccount | one, `automountServiceAccountToken: false`, no RBAC | S15-12 pattern — Garage needs no Kubernetes identity. |

## Credentials

The bootstrap (`--default-bucket` + the bucket/access/secret/RPC-secret env) arrives via a
**pre-created Secret** (`agentflow-garage-secret`) — names only, never values:

```bash
kubectl --namespace agentflow-local create secret generic agentflow-garage-secret \
  --from-file=GARAGE_DEFAULT_ACCESS_KEY=<local-access-key> \
  --from-file=GARAGE_DEFAULT_SECRET_KEY=<local-secret-key> \
  --from-file=GARAGE_RPC_SECRET=<local-rpc-secret>
```

where the demo values match what the local kind cluster is verified with — never a value
committed to Git. The `garage.toml` (rendered by the chart) carries **no** secrets. The
`GARAGE_DEFAULT_BUCKET` value (`agentflow`) lives in the chart's non-secret `values.yaml`
— it is not a credential.

The runtime-credential provisioning (a least-privilege, non-default key for the app's
storage role) landed with S15-23 — this chart deliberately does not create it.

## Deploy / verify

```bash
# 1. Create the Garage Secret out of band (see above)
# 2. helm install/upgrade (the app chart is a sibling, not a dependency)
helm upgrade agentflow-garage infra/helm/garage -n agentflow-local
# 3. Verify the rendered manifest against the gate
bash scripts/check-helm-garage.sh
```

The live kind smoke (`scripts/smoke-k8s.sh`) is the **app** chart's gate; the Garage
chart's gate (`scripts/check-helm-garage.sh`) asserts the Garage contract itself.

## Values index

| Key | Default | Notes |
|---|---|---|
| `image.repository` / `image.tag` / `image.digest` / `image.pullPolicy` | `dxflrs/garage` / `v2.4.1` / `sha256:9c96...` / `IfNotPresent` | `image.digest` pins the digest; the tag is ignored when the digest is set. |
| `replicaCount` | 1 | 1 by contract (single node). |
| `defaultBucket` | `agentflow` | Non-secret — the bucket the bootstrap creates. |
| `metaStorage` / `dataStorage` | `1Gi` / `5Gi` | Bounded, not SLO-guaranteed. |
| `service.type` / `service.port` / `service.targetPort` | `ClusterIP` / 3900 / 3900 | `type` is `ClusterIP` only — the schema refuses anything else. |
| `resources.requests` / `resources.limits` | `{cpu: 100m, memory: 256Mi}` / `{cpu: 500m, memory: 1Gi}` | Boundaries, never invented-small. |
| `secretRef.name` / `secretRef.optional` | `agentflow-garage-secret` / `false` | Names only — the chart never creates the Secret. |
| `podSecurityContext` / `containerSecurityContext` | non-root 999 / `RuntimeDefault`, read-only rootfs, no caps | Never defaults to root. |
| `appName` / `appReleaseName` | `agentflow` / `agentflow` | The app chart's pod labels (the ingress rule's contract). |
| `networkPolicy.enabled` / `networkPolicy.ingressFrom` | true / `[api, workflow-worker, ingestion-worker]` | `ingressFrom` is the role allowlist — an empty list yields deny-all ingress (fail-closed default). |

## Self-review

- Fail-closed by construction: deny-all ingress (allowlist only), deny-all egress (Garage
  dials nothing out), `readOnlyRootFilesystem`, no capabilities, non-root uid 999,
  `runAsNonRoot`.
- The Secret surface is name-only — no value, no inline credential anywhere.
- The `garage.toml` is rendered with no `[admin]` section and no `rpc_secret`, so no
  admin API and no credential material exist in the render.
- The render is verified by the gate (`scripts/check-helm-garage.sh`) — lint + schema +
  render + self-test. The live deploy is verified by `kubectl` inspection, never by a
  green report from a gate that never failed.
