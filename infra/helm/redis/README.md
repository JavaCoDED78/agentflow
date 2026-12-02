# 'infra/helm/redis/' — demo-cluster Redis (S15-20)

> One internal, stateless Redis — the backing store for the distributed rate limiter
> (S12-19) and the non-critical cache health indicator (S12-17).

**Status:** Accepted (S15-20) · **Owner:** engineering · **Task:** S15-20

The chart renders **one Deployment + one ClusterIP Service + one least-privilege
ServiceAccount + one NetworkPolicy** — the demo-cluster Redis. It is deliberately small:
one pinned image, one replica, no PVC, no StatefulSet, no migration step, no persistence.
A Pod restart resets the fixed rate-limit window; the app fails open to the in-memory
limiter in the same window (ADR-021), so the worst case is a bounded per-JVM throttle —
never an error, never an unhandled outage.

## What it is not

- **Not durable persistence.** A Redis that survives restarts would need a PVC/AOF. This
  chart is the demo cache — disposable by design, mirroring the compose core profile's
  behavior (a `redis:8.10.2` service whose data is discarded on every restart).
- **Not a published service.** The Service is `ClusterIP`, port 6379, never LoadBalancer
  or NodePort. No Ingress. No ServiceAccount token. No RBAC. Nothing is published to the
  ingress controller.
- **Not a Helm dependency of the app chart.** The two charts are deployed together
  (same namespace, same local kind cluster) but are independently versioned; the app
  chart does not subchart this one (it does not know how to mount a Service). The linkage
  between the two charts is the pod labels
  (`app.kubernetes.io/name` / `app.kubernetes.io/instance` / `app.kubernetes.io/role`)
  and the `appName` / `appReleaseName` values the ingress rule matches against.

## Contract

| Property | Value | Notes |
|---|---|---|
| Image | `redis:8.10.2` | Pinned; same immutable tag as the Compose core profile (`infra/compose/docker-compose.yml`) — never `latest`. A sha256 digest pin is supported via `image.digest`; when set, the tag is ignored. |
| Replicas | 1 | One node, no stateful contract — a restart resets the rate-limit window (fail-open by construction). |
| Service | ClusterIP :6379 | Never published outside the namespace. Never LoadBalancer/NodePort. |
| Resources | requests `100m`/`64Mi` · limits `500m`/`256Mi` | Starting envelopes, never invented-small; a build against this chart is the re-tune point. |
| Probe | `tcpSocket` 6379 | Readiness = 3s delay / 5s period / 3s timeout / 3 failures; liveness = 10s delay / 10s period / 3s timeout / 3 failures. |
| Pod security | non-root (uid 999), `RuntimeDefault` seccomp, no capabilities, read-only rootfs, `fsGroup: 999` | The official image drops privileges itself when run as root — with a non-root pod it skips the drop entirely and runs `redis-server` as uid 999, the hardening-first path. |
| Secret surface | one `redis.conf` file mounted read-only from a pre-created Secret | Credentials by name only (S15-09). **No secret material in this chart** — no password in values, ConfigMap, manifests, or Git. |
| NetworkPolicy | deny-all by default, one bounded namespace+port ingress rule per allowed role, deny-all egress | S15-20/S15-13. The `appName`/`appReleaseName` values name the exact app identity the rule matches; `ingressFrom` is the allowlist of roles (`api`, `workflow-worker`, `ingestion-worker`). |
| ServiceAccount | one, `automountServiceAccountToken: false`, no RBAC | S15-12 pattern — Redis needs no Kubernetes identity. |

## Credentials

The official Redis image does **not** consume `REDIS_PASSWORD` — the password arrives as
a config file. The chart mounts a `redis.conf` from a pre-created Secret read-only at
`/etc/redis`. Create it out of band (local demo example):

```bash
kubectl --namespace agentflow-local create secret generic agentflow-redis-secret \
  --from-file=redis.conf=<local-redis-conf>
```

where `<local-redis-conf>` carries:

```
bind *
protected-mode no
requirepass <local-redis-password>
appendonly no
save ""
```

The demo password here matches `AGENTFLOW_REDIS_PASSWORD` in the app's pre-created Secret
(both are the same local-demo password, kept out of Git). A production profile gives Redis
its own Secret and its own local password; the two surfaces are intentionally separate —
never a value in this chart.

## Deploy / verify

```bash
# 1. Create the redis Secret out of band (see above)
# 2. helm install/upgrade (the app chart is a sibling, not a dependency)
helm upgrade agentflow-redis infra/helm/redis -n agentflow-local
# 3. Verify the rendered manifest against the gate
bash scripts/check-helm-redis.sh
```

The live kind smoke (`scripts/smoke-k8s.sh`) is the app chart's gate; the redis chart's
gate (`scripts/check-helm-redis.sh`) asserts the chart's own contract.

## Values index

| Key | Default | Notes |
|---|---|---|
| `image.repository` / `image.tag` / `image.digest` / `image.pullPolicy` | `redis` / `8.10.2` / `""` / `IfNotPresent` | `image.digest`, when set, pins by digest. |
| `replicaCount` | 1 | 1 by contract (see above). |
| `service.type` / `service.port` / `service.targetPort` | `ClusterIP` / 6379 / `redis` | `type` is `ClusterIP` only — the schema refuses anything else. |
| `resources.requests` / `resources.limits` | `{cpu: 100m, memory: 64Mi}` / `{cpu: 500m, memory: 256Mi}` | Boundaries, never invented-small. |
| `secretRef.name` / `secretRef.key` | `agentflow-redis-secret` / `redis.conf` | Names only — the chart never creates the Secret. |
| `probes.readiness` / `probes.liveness` | tcpSocket 6379 | See the contract table. |
| `podSecurityContext` / `containerSecurityContext` | non-root 999 / `RuntimeDefault`, read-only rootfs, no caps | Never defaults to root. |
| `appName` / `appReleaseName` | `agentflow` / `agentflow` | The app chart's pod labels (the ingress rule's contract). |
| `serviceAccount.create` | true | One SA, token never auto-mounted. |
| `networkPolicy.enabled` / `networkPolicy.ingressFrom` | true / `[api, workflow-worker, ingestion-worker]` | `ingressFrom` is the role allowlist — an empty list yields deny-all ingress (fail-closed default). |

## Self-review

- Fail-closed by construction: deny-all ingress (allowlist only), deny-all egress (redis
  dials nothing out), `readOnlyRootFilesystem`, no capabilities, non-root uid 999.
- The Secret surface is name-only — no value, no inline credential anywhere.
- The render is verified by the gate (`scripts/check-helm-redis.sh`) — lint + schema +
  render + self-test. The live deploy is verified by `kubectl` inspection, never by a
  green report from a gate that never failed.
