# `infra/helm/` — Kubernetes deployment

Helm charts for the deployment profiles, rendered from Git and kept reproducible.
This directory holds one chart today: **`agentflow/`** (the API workload, `S15-05`).

## Chart: `agentflow`

Renders the **API workload** only — one Deployment (image + non-root pod settings + probes +
env), one ClusterIP Service, one ConfigMap (non-secret config) and one ServiceAccount
(least-privilege, token not auto-mounted). Secrets are **never** in values, ConfigMap, Git or
rendered artifacts: the chart renders `envFrom: secretRef` entries by **name only**, pointing
at a pre-created Secret.

```text
Chart.yaml          chart metadata (apiVersion v2)
values.yaml         defaults — no secrets, no hardened values that would leak into production
values-local.yaml   local kind-cluster overlay (image tag local, one name-only secretRef)
values.schema.json  JSON schema for the values — helm lint fails on any missing/extra/mistyped key
templates/          sa.yaml, configmap.yaml, service.yaml, deployment.yaml, _helpers.tpl
```

The chart is **rendered, not deployed**, by the acceptance gate — `helm lint` and
`helm template` against the local overlay, no cluster required. It is intentionally narrower
than the full deployment: the three role Deployments (API / workflow-worker / ingestion-worker)
are `S15-06`, resource requests/limits are `S15-07`, probe tuning is `S15-08`, the migration Job
is `S15-10`, external exposure is `S15-11` (ingress), and GitOps in `infra/argocd/` comes after
the deployment lands. Do not describe this chart as "the deployment" — it is the base the
deployment is built on.

### Verify

```bash
helm lint infra/helm/agentflow -f infra/helm/agentflow/values-local.yaml
helm template agentflow infra/helm/agentflow -f infra/helm/agentflow/values-local.yaml
```

`helm lint` enforces `values.schema.json`; `helm template` renders the four manifests
(ServiceAccount, ConfigMap, Service, Deployment). Default `values.yaml` (no override) renders
the same chart with no `secretRefs` and a `local` tag — use `values-local.yaml` for the local
kind cluster.

### What the app needs at runtime

The chart carries **non-secret** config in the ConfigMap (`SPRING_PROFILES_ACTIVE=kubernetes`,
`AGENTFLOW_DEPLOYMENT_ENVIRONMENT=kubernetes`, and `AGENTFLOW_KEYCLOAK_ISSUER_URI` from the
local overlay). Credentials flow only through `secretRef` entries. The kubernetes profile
then needs, in the Secret (`agentflow-local-secrets` in the local overlay):

| Key | Required | Notes |
|---|---|---|
| `AGENTFLOW_KEYCLOAK_ISSUER_URI` | yes (no default) | Keycloak realm URL. Non-secret, so it lives in the ConfigMap (values-local.yaml), not in the Secret |
| `AGENTFLOW_REDIS_PASSWORD` | yes (no default) | Redis auth; fail-closed when missing — lives in the Secret |
| `spring.datasource.url` / `spring.datasource.username` / `spring.datasource.password` / `spring.datasource.driver-class-name` | no | the app boots and passes readiness without a database (skeleton); required once the worker roles / migrations Job land (S15-06/S15-10) |
| `AGENTFLOW_REDIS_HOST` / `AGENTFLOW_REDIS_PORT` | no | kubernetes defaults: `redis` / `6379` |
| `AGENTFLOW_KAFKA_BOOTSTRAP` | no | kubernetes default: `kafka:9092` |

Create the Secret out of band, e.g. in the local namespace:

```bash
kubectl --namespace agentflow-local create secret generic agentflow-local-secrets \
  --from-literal=AGENTFLOW_REDIS_PASSWORD=<local-redis-password>
```

Never put credential values in values files, ConfigMap, the repository or CI artifacts.
