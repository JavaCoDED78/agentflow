# AGENTS.md — `infra/`

Infrastructure as code: local run, images, Kubernetes, GitOps and the observability stack. General rules are in the root `AGENTS.md`.

## Contents

- `compose/` — local environment (Compose profiles: `core`, `messaging`, `identity`, `ai-local`, `observability`, `full`).
- `kafka/` — Kafka in Kubernetes (ADR-030): the Strimzi operator install surface
  (`operator/` — pinned values for `strimzi/strimzi-kafka-operator` 1.3.1 + README:
  dedicated `strimzi-system` namespace, scoped watch namespace `agentflow-kafka`,
  least-privilege RBAC, 10 v1-only CRDs; the GitOps AppProject/Application pair
  lives in the same directory). The cluster stage lives in `kafka/cluster/`: the
  `agentflow-kafka` namespace manifest, the `KafkaNodePool` profiles
  (`node-pools/` — `local`, `ha-test`, `prod-like`, S15-37; gate
  `scripts/check-kafka-node-pools.sh` + CI `kafka-node-pools-gate`), the broker
  storage contract (`storage/` — StorageClass decision, capacity envelope, PVC
  lifecycle with `deleteClaim: false`, expansion procedure, scheduling, S15-39;
  gate `scripts/check-kafka-storage.sh` + CI `kafka-storage-gate`), the
  `Kafka` CR (cluster identity, version/image pins, the internal TLS + SASL
  listener, entity operators, config baseline — S15-38, `kafka.yaml`; gate
  `scripts/check-kafka-cluster.sh` + CI `kafka-cluster-gate`) and the broker
  durability split (S15-40 — `ha-durability-overlay.yaml`, a JSON Merge Patch
  putting the HA RF 3 / min-ISR 2 replication keys on top of that baseline; gate
  `scripts/check-kafka-durability.sh` + CI `kafka-durability-gate`) and the
  declared topic surface (`topics/` — the `KafkaTopic` CRs for the eight
  catalogue topics + the 1:1 DLQ mirror, catalogue mapping in its README,
  S15-41; `auto.create.topics.enable: false` in the CR baseline; gate
  `scripts/check-kafka-topics.sh` + CI `kafka-topics-gate`), the identity
  surface (`users/` — the five `KafkaUser` CRs, one identity per file: the
  access matrix, the Secret contract and the rotation mechanics in its
  README, S15-42; gate `scripts/check-kafka-users.sh` + CI
  `kafka-users-gate`) — never in
  the app namespace; the committed client authentication (S15-43 — the
  listener `scram-sha-512` authentication block, the trust anchor
  distribution and the rotation drill; gate `scripts/check-kafka-auth.sh` +
  CI `kafka-auth-gate`); the GitOps wiring for the cluster stage is S15-52.
  `monitoring/` (S13-24)
  holds the broker-side JMX rule set (`jmx-exporter-kafka.yaml`, closed
  bounded-label set) and the README describing both local exporters (client-side
  `kafka-exporter` for consumer-group lag, broker-side `kafka-jmx-exporter` for
  controller/KRaft/replication). The exporter services themselves live in
  `compose/docker-compose.yml` (`messaging`/`full` profiles).
- `docker/` — the application Dockerfile and auxiliary images.
- `helm/` — chart and values (`local`, `staging`/`demo`).
- `kind/` — local kind cluster manifests (`kind-config.yaml`: single control-plane node, digest-pinned node image). The cluster is created and deleted by `scripts/kind-cluster.sh` (`up` / `down`, S15-04) — never by hand.
- `argocd/` — GitOps manifests (P1).
- `postgresql/` — the PostgreSQL-in-Kubernetes design (ADR-028): the CloudNativePG Operator (pinned chart + values in `operator/`, installed in the dedicated `cnpg-system` namespace) and the local/demo `Cluster` CR (`cluster/`, `agentflow-data` namespace) — never in the app namespace, never the operator namespace.
- `observability/` — local observability stack as one `grafana/otel-lgtm` image (OTel Collector + Prometheus + Loki + Tempo + Grafana). The standalone Collector/Prometheus/Loki/Tempo split is the S13 production target; the lgtm rationale is in `observability/README.md`.

## Rules

- **Everything from Git.** Dashboards, alerts and datasources are provisioning files; manual edits in the Grafana UI do not count as a change. The observability stack must come up from a clean state with no manual setup.
- **Pinned versions:** stable tags or digests, never `latest`. Upgrades are separate PRs with verification, not automatic edits of production manifests.
- **Secrets** never in Git, in `values`, in build args or in logs. The repository holds only `.env.example` with placeholders; in Kubernetes — references to a Secret/external secret store. Default credentials are allowed only in `local` and are clearly marked.
- **Compose:** a healthcheck on every service; `core` starts without the other profiles; `docker compose config` passes; the PostgreSQL image with pgvector is the same one Testcontainers uses. The Keycloak realm is a declarative import from Git.
- **Docker image:** multi-stage, non-root, correct SIGTERM handling (graceful shutdown); image security scan and SBOM in CI; the artifact is built from the same commit that passed the tests.
- **PostgreSQL (CloudNativePG):** the operator is installed from the pinned chart in `postgresql/operator/` with the dedicated `cnpg-system` namespace, and the database `Cluster` CR lives in `postgresql/cluster/` (`agentflow-data` namespace) — never in the app namespace, never a floating tag, CRDs before any Cluster resource. PVC/StorageClass/resources are fixed in the manifest (S15-28); bootstrap roles/credentials are declared in `postgresql/bootstrap/` (S15-29 — database + 2 roles, out-of-band grants, Secret-referenced credentials — ADR-029); TLS/NetworkPolicy landed in `postgresql/networkpolicy/` (S15-33 — ingress contract: only the chart's workload identities + monitoring scraper reach the CNPG pods on 5432/9187; verify-full TLS; runbook in `docs/runbooks/postgresql-security.md`; the Garage-side sidecar admission is still open — see `infra/postgresql/backup/README.md`).
- **Kafka (Strimzi, S15-36):** the operator is installed from the pinned chart
  (`strimzi/strimzi-kafka-operator` 1.3.1, app 1.3.1) in `kafka/operator/` with the
  dedicated `strimzi-system` namespace and the scoped watch namespace
  `agentflow-kafka`; its RBAC is least-privilege (no admin aggregation, no
  `cluster-admin`), external exposure is off by construction, and the Argo CD
  sync is never allowed to prune (CRDs are cluster-scoped and out of the
  AppProject's namespace scope). The Kafka `Kafka` CR (cluster stage, `kafka/cluster/kafka.yaml`,
  `agentflow-kafka` namespace) landed with S15-38 — never in the app namespace, never a
  floating tag (the broker image is digest-pinned), CRDs before any Kafka resource; its Argo CD
  wiring is S15-52.
- **Helm / Kubernetes:** separate Deployments for API, workflow-worker and ingestion-worker from one image; the API does not start consumers, workers are not exposed through ingress; only the API is reachable from outside. Startup/readiness/liveness probes, requests/limits, least-privilege ServiceAccount. Migrations run as one controlled Job, not from every replica. HPA only after measurements; NetworkPolicy is P1.
- **Actuator and ops endpoints** (metrics, DLQ) are not published externally without authorization and network restrictions.
- **Observability configs:** Collector with a memory limit, batching and attribute filtering (prompts, documents and secrets are not exported); alerts with `for`, severity and a runbook link in `docs/runbooks/`; metric and Loki labels are bounded (`service`, `environment`), no IDs. Keep metric names consistent with the `observability` module.
- Argo CD (P1): the GitOps manifests in `argocd/` (S15-14) are the desired state — one least-privilege AppProject (stateless kinds only, one repo, one namespace) + one Application pinned to a full SHA with explicit sync safety (`prune: false`, `allowEmpty: false`). Helm 4 is the render line (Argo CD 3.5+ renders with Helm 4 — `HELM_VERSION` in the security workflow is pinned to 4.3.2); the rollback / forward-fix procedure is documented in `docs/runbooks/deployment.md` (S15-18 — verified on a live test rollout).

## Verifying changes

- Run from a clean environment; `scripts/smoke-local.sh` passes; for Kubernetes — a smoke run on a local cluster (rollout, rollback, worker scale-out).
- A new dependency or port → update the deployment guide, configuration reference and `CHANGELOG.md`.
- An alert/dashboard change → check that a runbook exists and that the metric exists in `observability.metrics`.
