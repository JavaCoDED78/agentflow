# 'infra/helm/keycloak/' — demo-cluster Keycloak (S15-21)

> One internal, non-persistent OIDC identity provider — the in-cluster realm
> imported from Git (byte-identical to the Compose source of truth), the issuer
> the API validates against, and the machine-to-machine token the smoke job and
> the E2E obtain without manual steps.

**Status:** Accepted (S15-21) · **Owner:** engineering · **Task:** S15-21

The chart renders **one Deployment + one ClusterIP Service + one ServiceAccount
+ one NetworkPolicy + one read-only realm ConfigMap** — the demo-cluster
Keycloak. It is deliberately small: one pinned image, one replica, one internal
Service, no PVC, no StatefulSet, no Ingress, no PVC-hosted database, no
admin-console surface. The H2 database is ephemeral (`emptyDir`), so every boot
is a clean re-import of the realm from the in-chart Git file — never a stale one.

## What it is not

- **Not a durable database.** The writable data dir is a bounded `emptyDir` — the
  H2 database is disposable by design and is re-imported at every boot. A
  production profile would give Keycloak its own database (PostgreSQL) and a PVC;
  that topology is out of scope here.
- **Not a published service.** The Service is `ClusterIP`, port 8080, never
  LoadBalancer or NodePort. No Ingress. The default profile renders no Ingress at
  all; the prod-like `ingress` block (off by default) renders only the OIDC
  token endpoint + discovery + JWKS — **never** the admin console.
- **Not a Helm dependency of the app chart.** The two charts are deployed together
  (same namespace, same local kind cluster) but are independently versioned; the
  app chart does not subchart this one. The linkage is the pod labels and the
  `agentflow.keycloak.*` values in `values-local.yaml` (the issuer/audience
  wiring).

## Contract

| Property | Value | Notes |
|---|---|---|
| Image | `quay.io/keycloak/keycloak:26.8.2` | Pinned; same immutable tag as the Compose identity profile (`infra/compose/docker-compose.yml`) — never `latest`. |
| Replicas | 1 | One node, no stateful contract — the H2 database is ephemeral (emptyDir). |
| Service | ClusterIP :8080 | Never published outside the namespace. Never LoadBalancer/NodePort. |
| Resources | requests `250m`/`512Mi` · limits `1000m`/`2Gi` | Starting envelopes, never invented-small. |
| Probe | `/health/ready` (readiness) + `/health/live` (liveness) | Keycloak's own HTTP health endpoints. |
| Pod security | non-root (uid 1000), `RuntimeDefault` seccomp, all capabilities dropped, `fsGroup: 1000` — **not** read-only rootfs (the in-image `start-dev` bytecode build is not rootfs-safe) | The Keycloak default user (uid 1000), the documented same-contract exception the S15-02 read-only contract does not cover (see Self-review). |
| Secret surface | one name-only `secretRef` (`AGENTFLOW_SERVICE_CLIENT_SECRET` + bootstrap password) | Credentials by name only (S15-09) — never in values, ConfigMap, manifests or Git. |
| Realm import | `start-dev --import-realm` from the in-chart ConfigMap | The realm is the canonical `infra/compose/keycloak/realm-agentflow.json`, rendered byte-identical into the read-only ConfigMap — a fresh boot is a clean re-import, never a stale one. |
| NetworkPolicy | ingress from the API role only (`role: api`), deny-all egress | S15-21/S15-13 — workers never get Keycloak access (no JWKS path). |
| ServiceAccount | one, `automountServiceAccountToken: false`, no RBAC | S15-12 pattern. |
| Issuer | `<hostname>/realms/<realm>` (`hostname` = the in-cluster Service) | The API's `AGENTFLOW_KEYCLOAK_ISSUER_URI` is rendered from it — the same contract the Compose profile stamps. |

## Credentials

The Secret is referenced **by name only** (never a value). Create it out of band:

```bash
kubectl --namespace agentflow-local create secret generic agentflow-keycloak-secrets \
  --from-literal=AGENTFLOW_SERVICE_CLIENT_SECRET=<local-m2m-secret> \
  --from-literal=KEYCLOAK_ADMIN_USER=<admin-user> \
  --from-literal=KEYCLOAK_ADMIN_PASSWORD=<admin-password>
```

The realm's `${AGENTFLOW_SERVICE_CLIENT_SECRET}` placeholder resolves from the
Secret-mounted env at `--import-realm` time — the value never reaches the chart,
the ConfigMap or Git.

## Deploy / verify

```bash
# 1. Create the Keycloak Secret out of band (see above)
# 2. helm upgrade (the app chart is a sibling, not a dependency)
helm upgrade agentflow-keycloak infra/helm/keycloak -n agentflow-local
# 3. Verify the rendered manifest against the gate
bash scripts/check-helm-keycloak.sh
# 4. Smoke job — the token is fetched without manual steps
export AGENTFLOW_SERVICE_CLIENT_SECRET=<local-m2m-secret>
bash scripts/smoke-k8s.sh --acquire-token
```

## Values index

| Key | Default | Notes |
|---|---|---|
| `image.repository` / `image.tag` / `image.pullPolicy` | `quay.io/keycloak/keycloak` / `26.8.2` / `IfNotPresent` | Pinned; no `latest`. |
| `replicaCount` | 1 | 1 by contract (see above). |
| `service.type` / `service.port` / `service.targetPort` | `ClusterIP` / 8080 / `http` | `type` is `ClusterIP` only — the schema refuses anything else. |
| `resources.requests` / `resources.limits` | `{cpu: 250m, memory: 512Mi}` / `{cpu: 1000m, memory: 2Gi}` | Boundaries, never invented-small. |
| `hostname` | `http://agentflow-keycloak-agentflow-keycloak:8080` | The issuer host — NOT a secret. |
| `realm.import` / `realm.name` | true / `agentflow` | The realm is imported at boot from the in-chart Git file. |
| `args` | `["start-dev", "--import-realm"]` | kc.sh arguments, not the entrypoint. |
| `mount.data.mountPath` / `mount.data.sizeLimit` | `/opt/keycloak/data` / `512Mi` | Bounded emptyDir; the only writable mount. |
| `secretRef.name` | `agentflow-keycloak-secrets` | Name-only — the Secret is created out of band. |
| `serviceAccount.create` / `serviceAccount.automountServiceAccountToken` | true / false | One SA, token never auto-mounted. |
| `networkPolicy.enabled` | true | Ingress from role=api only, deny-all egress. |
| `ingress.enabled` | false | Prod-like escape hatch only; renders only OIDC token/discovery/JWKS paths, never the admin console. |

## Self-review

- Fail-closed by construction: deny-all ingress (allowlist only, role=api), deny-all egress
  (Keycloak dials nothing out), all capabilities dropped, non-root uid 1000. The root
  filesystem stays writable — Keycloak's in-image `start-dev` bytecode build (`/opt/keycloak/lib/quarkus`) cannot run under `readOnlyRootFilesystem: true`; the honest hardening difference is documented in `values.yaml` and the devlog (the S15-02 read-only-rootfs contract is deliberately NOT applied to the Keycloak chart).
- The Secret surface is name-only — no value, no inline credential anywhere.
- The realm import is a controlled step from Git — byte-verified against the canonical
  Compose source of truth by the gate.
- The render is verified by the gate (`scripts/check-helm-keycloak.sh`) — lint + schema +
  render + self-test. The live deploy is verified by `kubectl` inspection and the smoke
  gate, never by a green report from a gate that never failed.
