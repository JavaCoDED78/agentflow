# `infra/helm/` — Kubernetes deployment

Helm charts for the deployment profiles, rendered from Git and kept reproducible.
This directory holds one chart today: **`agentflow/`** — the three role Deployments
(API / workflow-worker / ingestion-worker) from one image (`S15-05` + `S15-06`).

## Chart: `agentflow`

Renders **three role workloads** from one image — one Deployment per enabled role
(`api` / `workflow-worker` / `ingestion-worker`), one ClusterIP Service for the API only,
one ConfigMap (non-secret config), one ServiceAccount (least-privilege, token not
auto-mounted). The three roles carry the app's `@ConditionalOnProperty` flags as container
env; the API role carries **no** consumer flag, so it never starts a worker. Secrets are
**never** in values, ConfigMap, Git or rendered artifacts: the chart renders `envFrom:
secretRef` entries by **name only**, pointing at a pre-created Secret.

```text
Chart.yaml          chart metadata (apiVersion v2)
values.yaml         defaults — per-role flags/replicas/resources, no secrets
values-local.yaml   local kind-cluster overlay (image tag local, one name-only secretRef)
values.schema.json  JSON schema for the values — helm lint fails on any missing/extra/mistyped key
templates/          sa.yaml, configmap.yaml, service.yaml, deployment.yaml, _helpers.tpl
```

The chart is **rendered, not deployed**, by the acceptance gate — `helm lint` and
`helm template` against the local overlay, no cluster required. It is intentionally narrower
than the full deployment: resource requests/limits are `S15-07`, probe tuning is `S15-08`,
the migration Job is `S15-10`, external exposure is `S15-11` (ingress), per-role
least-privilege tightening is `S15-12`, and GitOps in `infra/argocd/` comes after the
deployment lands. Do not describe this chart as "the deployment" — it is the base the
deployment is built on.

### The three roles

| Role | Enabling flags (container env) | Consumes | Exposed | Replicas |
|---|---|---|---|---|
| `api` | (none) | nothing — no worker topics | ClusterIP Service (`:8080`) | `roles.api.replicaCount` (default 1) |
| `workflow-worker` | `AGENTFLOW_WORKER_LOOP_ENABLED=true` + `AGENTFLOW_WORKER_RECOVERY_ENABLED=true` | `agentflow.orchestration.workflow.requested.v1`, `agentflow.orchestration.step.requested.v1` | no Service (kubelet probes) | `roles.workflow-worker.replicaCount` (default 1) |
| `ingestion-worker` | `AGENTFLOW_WORKER_INGESTION_LOOP_ENABLED=true` | `agentflow.document.ingestion-requested.v1` | no Service (kubelet probes) | `roles.ingestion-worker.replicaCount` (default 1) |

One image, one shared ConfigMap, one shared least-privilege ServiceAccount. Workers are
never exposed — no Service, no ingress (S15-11). Scaling one role independently is a
per-role `roles.<role>.replicaCount` override (`--set roles.workflow-worker.replicaCount=3`);
resources per role are deliberately absent until S15-07 fills them. The chart renders each
role at the default scale today (scale-out and autoscaling are later tasks, S15-16).

### Verify

```bash
helm lint infra/helm/agentflow -f infra/helm/agentflow/values-local.yaml
helm template agentflow infra/helm/agentflow -f infra/helm/agentflow/values-local.yaml
```

`helm lint` enforces `values.schema.json`; `helm template` renders the manifests
(ServiceAccount, ConfigMap, Service, 3 Deployments — one per enabled role). Default
`values.yaml` (no override) renders the same chart with no `secretRefs` and a `local` tag —
use `values-local.yaml` for the local kind cluster.

`--set roles.<role>.enabled=false` drops that role entirely (no Deployment, no Service for
the api role). `--set roles.<role>.replicaCount=N` scales that role independently.

### What the app needs at runtime

The chart carries **non-secret** config in the ConfigMap (`SPRING_PROFILES_ACTIVE=kubernetes`,
`AGENTFLOW_DEPLOYMENT_ENVIRONMENT=kubernetes`, and `AGENTFLOW_KEYCLOAK_ISSUER_URI` from the
local overlay). Credentials flow only through `secretRef` entries. The kubernetes profile
then needs, in the Secret (`agentflow-local-secrets` in the local overlay):

| Key | Required | Notes |
|---|---|---|
| `AGENTFLOW_KEYCLOAK_ISSUER_URI` | yes (no default) | Keycloak realm URL. Non-secret, so it lives in the ConfigMap (values-local.yaml), not in the Secret |
| `AGENTFLOW_REDIS_PASSWORD` | yes (no default) | Redis auth; fail-closed when missing — lives in the Secret |
| `spring.datasource.url` / `spring.datasource.username` / `spring.datasource.password` / `spring.datasource.driver-class-name` | no | the app boots and passes readiness without a database (skeleton); required once the migrations Job lands (S15-10) |
| `AGENTFLOW_REDIS_HOST` / `AGENTFLOW_REDIS_PORT` | no | kubernetes defaults: `redis` / `6379` |
| `AGENTFLOW_KAFKA_BOOTSTRAP` | no | kubernetes default: `kafka:9092` |

Create the Secret out of band, e.g. in the local namespace:

```bash
kubectl --namespace agentflow-local create secret generic agentflow-local-secrets \
  --from-literal=AGENTFLOW_REDIS_PASSWORD=<local-redis-password>
```

Never put credential values in values files, ConfigMap, the repository or CI artifacts.
