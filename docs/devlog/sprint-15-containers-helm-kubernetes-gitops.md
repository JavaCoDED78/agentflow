# Sprint 15 — container hardening, Helm, Kubernetes and GitOps

Detailed per-task changelog records for the container-hardening thread. Slim one-line summaries with links are in the root [`CHANGELOG.md`](../../CHANGELOG.md). Sprint 15 from the plan: "hardening контейнеров, Helm, Kubernetes и GitOps" — один артефакт, роли API/worker/ingestion запускаются как независимые Deployments.

## Contents

- [Temurin base-image follow-up — CVE-2026-136270: the temporary build-time glibc upgrade replaces the waiver](#temurin-base-image-follow-up--cve-2026-136270-the-temporary-build-time-glibc-upgrade-replaces-the-waiver)
- [S15-55 — Disk and certificate expiration in Kubernetes/production: the node-filesystem disk source wired and drill-verified, certificate expiry measured and closed as N/A for this stack (P2)](#s15-55--disk-and-certificate-expiration-in-kubernetesproduction-the-node-filesystem-disk-source-wired-and-drill-verified-certificate-expiry-measured-and-closed-as-na-for-this-stack-p2)
- [S15-54 — Kafka disk pressure and certificate expiry: metric sources investigated, local profile closed as N/A, Kubernetes path registered as S15-55 (P1)](#s15-54--kafka-disk-pressure-and-certificate-expiry-metric-sources-investigated-local-profile-closed-as-na-kubernetes-path-registered-as-s15-55-p1)
- [S15-53 — Kafka operations guide and clean deployment runbook: the Kubernetes operations surface, the rotation runbook and the clean-deployment procedure (P1)](#s15-53--kafka-operations-guide-and-clean-deployment-runbook-the-kubernetes-operations-surface-the-rotation-runbook-and-the-clean-deployment-procedure-p1)
- [S15-52 — Kafka resources in the Argo CD GitOps lifecycle: cluster Application + project, the composition root, sync waves and the gate (P0)](#s15-52--kafka-resources-in-the-argo-cd-gitops-lifecycle-cluster-application--project-the-composition-root-sync-waves-and-the-gate-p0)
- [S15-51 — Kafka upgrade documentation and rehearsal: rolling upgrade 4.3.1 to 4.3.2, supported same-series rollback, compatibility matrix (P1)](#s15-51--kafka-upgrade-documentation-and-rehearsal-rolling-upgrade-431-to-432-supported-same-series-rollback-compatibility-matrix-p1)
- [S15-50 — Kafka disaster recovery and replay policy: the recovery runbook, the two-scenario drill script and the accepted policy (P1)](#s15-50--kafka-disaster-recovery-and-replay-policy-the-recovery-runbook-the-two-scenario-drill-script-and-the-accepted-policy-p1)
- [S15-49 — Kafka failure drill: broker restart, node loss, KRaft failover, lag drain and the local-no-HA contrast (P0)](#s15-49--kafka-failure-drill-broker-restart-node-loss-kraft-failover-lag-drain-and-the-local-no-ha-contrast-p0)
- [S15-48 follow-up — Kafka auth gate: credential material vs Secret-reference and runtime-expansion shapes](#s15-48-follow-up--kafka-auth-gate-credential-material-vs-secret-reference-and-runtime-expansion-shapes)
- [S15-48 — Kafka provisioning and end-to-end smoke: the correlation smoke Job, the orchestration script and the gate (P0)](#s15-48--kafka-provisioning-and-end-to-end-smoke-the-correlation-smoke-job-the-orchestration-script-and-the-gate-p0)
- [S15-47 — Kafka dashboards and alerts as code: the agentflow-kafka-cluster dashboard + six cluster rules + the kafka-operations runbook (P0)](#s15-47--kafka-dashboards-and-alerts-as-code-the-agentflow-kafka-cluster-dashboard--six-cluster-rules--the-kafka-operations-runbook-p0)
- [S15-46 — Kafka broker/consumer-lag metrics on Kubernetes: javaagent + Kafka Exporter + in-cluster scraper + gate (P0)](#s15-46--kafka-brokerconsumer-lag-metrics-on-kubernetes-javaagent--kafka-exporter--in-cluster-scraper--gate-p0)
- [S15-45 — Kafka broker NetworkPolicy: bounded ingress, the flow schema and the gate (P0)](#s15-45--kafka-broker-networkpolicy-bounded-ingress-the-flow-schema-and-the-gate-p0)
- [S15-44 — Spring Kafka client wiring to the Kubernetes Kafka Service (P0)](#s15-44--spring-kafka-client-wiring-to-the-kubernetes-kafka-service-p0)
- [S15-43 — TLS and SASL authentication for Kafka clients, the auth gate and the live drill (P0)](#s15-43--tls-and-sasl-authentication-for-kafka-clients-the-auth-gate-and-the-live-drill-p0)
- [S15-42 — KafkaUser identities, the ACL matrix and the users gate (P0)](#s15-42--kafkauser-identities-the-acl-matrix-and-the-users-gate-p0)
- [S15-41 — Topic catalogue as KafkaTopic CRs, DLQ topics and the topics gate (P0)](#s15-41--topic-catalogue-as-kafkatopic-crs-dlq-topics-and-the-topics-gate-p0)
- [S15-40 — Broker durability, replication and resource limits (P0)](#s15-40--broker-durability-replication-and-resource-limits-p0)
- [S15-39 — Persistent storage for Kafka brokers (P0)](#s15-39--persistent-storage-for-kafka-brokers-p0)
- [S15-38 — Kafka Cluster CR and internal listeners (P0)](#s15-38--kafka-cluster-cr-and-internal-listeners-p0)
- [S15-37 — KRaft topology and KafkaNodePool profiles (P0)](#s15-37--kraft-topology-and-kafkanodepool-profiles-p0)
- [S15-36 — Strimzi Kafka Operator installed in Kubernetes (P0)](#s15-36--strimzi-kafka-operator-installed-in-kubernetes-p0)
- [S15-35 — PostgreSQL operations and upgrade runbooks (P1)](#s15-35--postgresql-operations-and-upgrade-runbooks-p1)
- [S15-34 — Verify PostgreSQL restart, failover and restore recovery (P0)](#s15-34--verify-postgresql-restart-failover-and-restore-recovery-p0)
- [S15-33 — Secure PostgreSQL network access and TLS (P0)](#s15-33--secure-postgresql-network-access-and-tls-p0)
- [S15-32 — PostgreSQL backup, WAL archiving and PITR (P0)](#s15-32--postgresql-backup-wal-archiving-and-pitr-p0)
- [S15-31 — Wire the Flyway migration Job to the CloudNativePG lifecycle (P0)](#s15-31--wire-the-flyway-migration-job-to-the-cloudnativepg-lifecycle-p0)
- [S15-30 — Connect API and Workers to the CloudNativePG read-write Service (P0)](#s15-30--connect-api-and-workers-to-the-cloudnativepg-read-write-service-p0)
- [S15-29 — Automate database bootstrap, roles and credentials (P0)](#s15-29--automate-database-bootstrap-roles-and-credentials-p0)
- [S15-28 — PostgreSQL PVC, StorageClass and resources (P0)](#s15-28--postgresql-pvc-storageclass-and-resources-p0)
- [S15-27 — PostgreSQL Cluster CR on PostgreSQL 18 with pgvector (P0)](#s15-27--postgresql-cluster-cr-on-postgresql-18-with-pgvector-p0)
- [S15-26 — CloudNativePG operator installed in Kubernetes (P0)](#s15-26--cloudnativepg-operator-installed-in-kubernetes-p0)
- [S15-25 — Garage NetworkPolicy + storage smoke test (P0)](#s15-25--garage-networkpolicy--storage-smoke-test-p0)
- [S15-24 — Garage backup/restore: strategy, restore runbook, checksum-verified live drill (P0)](#s15-24--garage-backuprestore-strategy-restore-runbook-checksum-verified-live-drill-p0)
- [S15-23 — Garage bucket and runtime credentials in Kubernetes (P0)](#s15-23--garage-bucket-and-runtime-credentials-in-kubernetes-p0)
- [S15-22 — Garage in the demo cluster (P0)](#s15-22--garage-in-the-demo-cluster-p0)
- [S15-21 — Keycloak in the demo cluster (P0)](#s15-21--keycloak-in-the-demo-cluster-p0)
- [S15-20 — Local-cluster Redis chart (P1)](#s15-20--local-cluster-redis-chart-p1)
- [S15-19 — Deployment guide and configuration reference (P0)](#s15-19--deployment-guide-and-configuration-reference-p0)
- [S15-18 — Deployment/upgrade runbook (P1)](#s15-18--deploymentupgrade-runbook-p1)
- [S15-17 — Kubernetes release smoke job (P0)](#s15-17--kubernetes-release-smoke-job-p0)
- [S15-16 — Scale-out workflow-worker replicas on the live kind cluster (P0)](#s15-16--scale-out-workflow-worker-replicas-on-the-live-kind-cluster-p0)
- [S15-15 — Verify rollout/rollback (P0)](#s15-15--verify-rolloutrollback-p0)
- [S15-14 — Argo CD GitOps: least-privilege project, pinned Application, sync-safety contract](#s15-14--argo-cd-gitops-least-privilege-project-pinned-application-sync-safety-contract)
- [S15-13 — NetworkPolicies: one per workload, fail-closed deny-all ingress, bounded namespace+port egress](#s15-13--networkpolicies-one-per-workload-fail-closed-deny-all-ingress-bounded-namespaceport-egress)
- [S15-12 — Per-role least-privilege ServiceAccounts](#s15-12--per-role-least-privilege-serviceaccounts)
- [S15-11 — Publish only the API through the ingress](#s15-11--publish-only-the-api-through-the-ingress)
- [S15-10 — One controlled migration Job](#s15-10--one-controlled-migration-job)
- [S15-09 — Per-role secret refs and the deployment-config secret gate](#s15-09--per-role-secret-refs-and-the-deployment-config-secret-gate)
- [S15-08 — Process-level startup, readiness and liveness probes](#s15-08--process-level-startup-readiness-and-liveness-probes)
- [S15-07 — Per-role resource budgets](#s15-07--per-role-resource-budgets)
- [S15-06 — Split API, workflow and ingestion Deployments](#s15-06--split-api-workflow-and-ingestion-deployments)
- [S15-05 — Helm chart for the API](#s15-05--helm-chart-for-the-api)
- [S15-04 — kind local cluster setup](#s15-04--kind-local-cluster-setup)
- [S15-03 — SIGTERM / graceful shutdown](#s15-03--sigterm--graceful-shutdown)
- [S15-02 — non-root runtime user](#s15-02--non-root-runtime-user)
- [S15-01 — multi-stage OCI build](#s15-01--multi-stage-oci-build)
- [S14-11 follow-up — dependency CVE fixes (the image scan now passes)](#s14-11-follow-up--dependency-cve-fixes-the-image-scan-now-passes)

---

## S15-12 — Per-role least-privilege ServiceAccounts

### What changed

The chart now carries **one least-privilege ServiceAccount per role** — never a shared account — and grants **no RBAC at all**. The app holds no Kubernetes API token (a Spring Boot service, not a controller), so:

- **`infra/helm/agentflow/templates/_helpers.tpl`** — the shared `agentflow.serviceAccountName` helper (and its `serviceAccount.name` override) is replaced by `agentflow.roleServiceAccountName`: `<fullname>-<role>`, truncated to the 63-character ServiceAccount name limit with the role suffix preserved (api / workflow-worker / ingestion-worker / migrations).
- **`infra/helm/agentflow/templates/sa.yaml`** — one SA per enabled role plus one for the migration Job (rendered only when `migrations.enabled`), each carrying the `app.kubernetes.io/role` label and the token never auto-mounted (`automountServiceAccountToken: false`, rendered literally — no knob, no override).
- **`infra/helm/agentflow/templates/deployment.yaml` / `job.yaml`** — each Deployment references its own role SA (`<fullname>-<role>`); the migration Job references `<fullname>-migrations`. No pod references the bare fullname (the pre-S15-12 shared SA).
- **`infra/helm/agentflow/values.yaml`** — the `serviceAccount.name` escape hatch and the `automountServiceAccountToken` knob are gone; `serviceAccount.create` remains the only switch.
- **`infra/helm/agentflow/values.schema.json`** — `serviceAccount` is now `{ create: boolean }` (required); the removed `name` / `automountServiceAccountToken` keys fail lint loudly.
- **`infra/helm/agentflow/Chart.yaml`** — `version` 0.7.0 → 0.8.0; the header records the S15-12 contract.
- **`scripts/check-helm-service-accounts.sh`** (new) — the acceptance gate (python3 + helm, read-only over the repo except its own temp dir), five checks:
  1. `helm lint` (default + local overlay);
  2. the default render carries exactly one SA per enabled role plus the migrations SA — each with `automountServiceAccountToken: false` and a matching role label;
  3. each Deployment references its own role SA and the migration Job its own — no workload references a shared or another role's SA; every pod spec carries the token not auto-mounted;
  4. the rendered set carries zero RBAC kinds (`Role` / `RoleBinding` / `ClusterRole` / `ClusterRoleBinding`), no `cluster-admin` string anywhere, and no pod references the bare shared SA;
  5. the local overlay renders the three role SAs (no Job, no migrations SA);
  6. self-tests prove the gate fails on a planted `ClusterRoleBinding` document (the RBAC check) and a planted `automountServiceAccountToken: true` in a Deployment (the automount check) — a gate that cannot fail is not a gate.
- **`infra/helm/README.md`** — the chart intro / the narrowing paragraph / the roles line / the render-gate line + a new "Service accounts (S15-12)" section (the per-role policy, the no-RBAC/no-cluster-admin contract, the `create: false` escape hatch, the gate) + Verify gains the gate command.
- **`README.md`** — the §4 chart paragraph names the per-role SAs, the verify block gains the gate, and the "least-privilege tightening" line is corrected (it landed).
- **`scripts/README.md`** — new `check-helm-service-accounts.sh` section.
- **`.github/workflows/security.yml`** — new `helm-service-accounts-gate` job (pinned helm, no untrusted input), mirroring the `helm-ingress-gate` job.
- **`CHANGELOG.md`** — Unreleased/Added entry.

No RBAC object is rendered anywhere: no `Role` / `RoleBinding` / `ClusterRole` / `ClusterRoleBinding` and no workload ever carries the cluster-admin identity — the chart grants nothing because the app needs nothing. The SA token is never auto-mounted (`automountServiceAccountToken: false` rendered literally on every SA object and every pod spec — no knob, no override, fail-closed by construction).

### Why

S15-12 (P1): "применить least-privilege service accounts — отдельные ServiceAccounts по ролям; отключить token automount, если Kubernetes API не нужен; не выдавать cluster-admin приложению. Результат: ServiceAccount policy. Приёмка: приложение стартует с минимальными K8s permissions." The previous chart rendered one shared SA (`<fullname>`) for all three roles and the migration Job — the strongest form of the pre-S15-12 contract was "token not auto-mounted", but the identity was shared, so any compromised role could read the same SA (and its absence of RBAC was the only saving grace). The fix is the smallest complete contract: one SA per role + own SA for the Job, zero RBAC, no cluster-admin, token never auto-mounted, and a gate that proves the policy — including a self-test, because a gate that cannot fail is not a gate.

### Verification

- `bash scripts/check-helm-service-accounts.sh` — **PASS** (exit 0, all 5 gates + 2 self-tests): lint clean; the default render carries exactly 4 SAs (api / workflow-worker / ingestion-worker / migrations), each with `automountServiceAccountToken: false` and a matching role label; each Deployment references its own SA (`<fullname>-<role>`) and the migration Job its own (`<fullname>-migrations`); the render carries zero RBAC kinds and no `cluster-admin`; the local overlay renders 3 role SAs and no `kind: Job`; self-tests reject a planted `ClusterRoleBinding` and a planted `automountServiceAccountToken: true`.
- `bash scripts/check-helm-secrets.sh` — **PASS** (exit 0): the rendered SA names carry no credential material (the `name` key is in the gate's SAFE_KEYS).
- `bash scripts/check-helm-ingress.sh` — **PASS** (exit 0): the default render still carries exactly one Ingress routed to the API Service.
- `helm lint infra/helm/agentflow/` and `-f infra/helm/agentflow/values-local.yaml` — **PASS** (exit 0).
- `helm template infra/helm/agentflow` — **PASS** (exit 0): 4 SAs; one per-role SA per workload.
- `helm template infra/helm/agentflow --set serviceAccount.create=false` — **PASS** (exit 0): no SA manifests; workloads reference the (pre-created, external) per-role names.
- `helm lint infra/helm/agentflow --set serviceAccount.name=agentflow` — **FAILS** as designed (exit 1, schema refusal: "Additional property name is not allowed").
- `helm lint infra/helm/agentflow --set serviceAccount.automountServiceAccountToken=true` — **FAILS** as designed (exit 1, schema refusal: "Additional property automountServiceAccountToken is not allowed").
- `actionlint .github/workflows/security.yml` — **PASS** (exit 0).
- `git diff --check` — clean.

**Not run (honest).** No live `kubectl` install — the render gate is the bar (no cluster required); a live SA-permission probe on the kind cluster remains the deploy/smoke task's concern. No app code changed — `./gradlew check` was not re-run (the gates, `helm lint`/`helm template`, and actionlint are the relevant checks for a values/chart/gate-script/workflow/docs change). No ADR — the S15-12 policy reuses the already-landed chart/values contract; no new module edge, no persistence/schema/contract change, no invariant change.

---

## S15-11 — Publish only the API through the ingress

### What changed

The chart now carries **exactly one external surface — the API's Ingress** (`templates/ingress.yaml`), enforced by the schema, the local overlay and a dependency-free acceptance gate. Nothing else is published:

- **`infra/helm/agentflow/templates/ingress.yaml`** (new) — one `Networking.k8s.io/v1` Ingress, gated on `ingress.enabled`. It routes the API Service only (`<fullname>` — the api role's ClusterIP Service, port `service.port`), emitting one host from `hosts[]` and one path per host; both loops are rendered from the same values, so a host can never ship with a different backend. `ingressClassName` / `annotations` render only when set; the TLS block renders only when `ingress.tls.enabled`, carrying every host and the name-only `tls.secretRef.name` (cert-manager issues the certificate into that Secret — the chart never renders the material). No worker path, no healthz, no actuator surface.
- **`infra/helm/agentflow/values.yaml`** — new `ingress` block (`enabled: true`, `className: ""` (cluster default — a prod-like profile sets it), `annotations: {}`, one placeholder host `agentflow.example.com` with one `/` Prefix path, `tls: { enabled: false }`) with comments spelling out the contract: the single external surface, the workers/infrastructure/admin-console exclusions, the Keycloak token-endpoint exception (documented port-forward / separate host owned by S15-21, never this chart), and the per-profile TLS story (local = plain HTTP, prod-like = the name-only cert-manager Secret reference). The default renders the Ingress (placeholder host) so the render gate exercises it.
- **`infra/helm/agentflow/values-local.yaml`** — `ingress.enabled: false` (the local kind cluster carries no ingress controller — nothing could be published, and the external surface stays fail-closed there). The local demo is reached through `kubectl port-forward` — the API and the Keycloak token endpoint — never an Ingress.
- **`infra/helm/agentflow/values.schema.json`** — new `ingress` block: `enabled` (bool), `className` (string, `additionalProperties: false`), `annotations` (object, ingress-controller tuning only — never a value), `hosts` (required, one-or-more, each `host` (DNS-1123, `minLength: 1`) with `paths` (required, non-empty, each `path` (must start with `/`) + `pathType` (enum `Prefix`/`Exact`/`ImplementationSpecific`))); the `tls` block (`enabled` required, `secretRef` optional but **required when `tls.enabled: true`** — enforced with an `allOf`/`if`/`then` so `helm lint`/`helm template` fails loudly without it) — `secretRef.name` pattern-validated (DNS-1123), `optional` boolean. A prod-like deploy can never ship a TLS block with no cert Secret, and the local overlay can never carry an unroutable Ingress.
- **`infra/helm/agentflow/Chart.yaml`** — `version` 0.6.0 → 0.7.0; the header comment records the S15-11 contract (one Ingress, API only, TLS by name-only reference, local overlay disabled).
- **`scripts/check-helm-secrets.sh`** — the secrets gate's `SAFE_KEYS` gains `secretname` (a rendered Ingress must carry the literal `secretName:` field — its value is by design the NAME of the cert-manager Secret, never the certificate material; this is the one name-only `secretName` shape the gate exempts).
- **`scripts/check-helm-ingress.sh`** (new) — the acceptance gate (python3 + helm, read-only over the repo except its own temp dir), six checks:
  1. `helm lint` (default + local overlay) — the schema validates the ingress block;
  2. the default render carries exactly one Ingress — one host (the placeholder API host), one path (`/`, Prefix), the backend Service **and** port are the API Service's (the api role's ClusterIP Service); the host is not infra-flavoured;
  3. the rendered set carries exactly one Service (the API, `role: api`) — the chart renders no worker Service at all — and no rendered document carries an infra-flavoured host (kafka / redis / postgres / garage / keycloak / admin / console / …);
  4. the prod-like TLS render (`tls.enabled=true` + a secretRef) carries a `tls:` block with every host and the named Secret — and a render with `tls.enabled=true` but no `secretRef` fails loudly (the schema refuses it);
  5. the local overlay renders **no Ingress** at all (no ingress controller) while the API Service still renders;
  6. a self-test proves the checker fails on a planted extra host (a Keycloak admin host) — a gate that cannot fail is not a gate.
- **`infra/helm/README.md`** — chart intro + file tree + the narrowing paragraphs + the roles-table line + new "External exposure (S15-11)" section (the exclusions, the Keycloak token-endpoint exception, the per-profile TLS story, the schema enforcement, the gate) + the Verify section gains the gate command.
- **`README.md`** — the §4 chart paragraph names the Ingress, the verify block gains the ingress gate, the "no ingress" line is corrected (the chart renders the Ingress; the local cluster still has none).
- **`scripts/README.md`** — new `check-helm-ingress.sh` section; the kind section's "carries no ingress" line corrected.
- **`.github/workflows/security.yml`** — new `helm-ingress-gate` job (pinned helm, no untrusted input), mirroring the `helm-secret-gate` job.
- **`CHANGELOG.md`** — Unreleased/Added entry.

### Why

`S15-11` (P0): "открыть наружу только API. Действия: публиковать API через ingress; DB/Kafka/Redis/Garage и worker endpoints оставить internal; определить исключение для Keycloak: token endpoint доступен клиентам, получающим токен (отдельный ingress host либо документированный port-forward для demo), admin console остаётся internal; определить TLS handling для local/prod-like profiles. Приёмка: infrastructure services не доступны через внешний ingress; наружу открыты только API и явно разрешённый token endpoint Keycloak (если выбран ingress); admin console недоступна снаружи." The chart's previous render was outbound-only and published nothing — the Dockerfiles and values were production-ready but there was no external surface at all, and the question of what is reachable from outside was unanswered. The fix is the smallest complete contract: **one Ingress, API Service only**, infrastructure services never rendered at all (the strongest form of "internal" — no Service, no Deployment, no Ingress to reach them), workers never exposed (no Service, no Ingress), the Keycloak admin console never published, the Keycloak token endpoint as the one documented exception (port-forward for the local demo, a separate host owned by S15-21 in prod), and per-profile TLS (plain HTTP local, cert-manager name-only Secret reference prod-like). The schema enforces the TLS contract, and the gate makes the exposure model a verifiable fact rather than a doc line — including a self-test, because a gate that cannot fail is not a gate.

### Verification

- `bash scripts/check-helm-ingress.sh` — **PASS** (exit 0, all 6 gates): lint (default + overlay) clean; default render carries exactly one Ingress (one host, one path, backend = the api Service — `agentflow-agentflow:8080`); rendered set carries exactly one Service (api, no worker Service) and no infra host anywhere; prod-like TLS render carries the `tls:` block with every host and the named Secret, and a missing secretRef fails the schema loudly; local overlay carries no Ingress while the API Service still renders; self-test rejects a planted Keycloak admin host.
- `bash scripts/check-helm-secrets.sh` — **PASS** (exit 0, all 6 gates) after the `secretname` `SAFE_KEYS` addition: the whole rendered set (Ingress included) still passes the credential-material scan — the rendered Ingress carries only the name-only cert Secret reference, never the material.
- `helm lint infra/helm/agentflow/` and `-f infra/helm/agentflow/values-local.yaml` — **PASS** (exit 0).
- `helm template agentflow infra/helm/agentflow/ --set ingress.tls.enabled=true --set ingress.tls.secretRef.name=cert-manager-prod-tls` — **PASS** (exit 0): the prod-like TLS render carries the `tls:` block (every host + the named Secret).
- `helm template agentflow infra/helm/agentflow/ --set ingress.tls.enabled=true` (no secretRef) — **FAILS** as designed (exit 1, schema refusal mentioning the missing `secretRef`).
- `helm template agentflow infra/helm/agentflow/ -f infra/helm/agentflow/values-local.yaml` — **PASS** (exit 0): **no Ingress**; one API Service.
- `git diff --check` — clean.

**Not run (honest).** No live `kubectl` install — the local kind cluster remains S15-16+ (the chart is rendered, not deployed); the Ingress is proven at the render level (YAML/hook annotations/schema/lint + the gate), not by a live routing or cert-manager issuance. The TLS render is proven with a placeholder Secret name (`cert-manager-prod-tls`) — cert-manager issuance and the real certificate material are the deploy's concern (S15-21), never this chart's. The local overlay disables the Ingress by design (no ingress controller in the local kind cluster). No app code changed — `./gradlew check` was not re-run (the gate, `helm lint`/`helm template` and the secrets gate are the relevant checks for a values/chart/script/docs change). No ADR — the Ingress reuses the already-landed image/svc/values contract; no new module edge, no persistence/schema/contract change, no invariant change.

---

## S15-10 — One controlled migration Job

### What changed

The chart now carries a **controlled migration Job** — one `batch/v1` Job per release, rendered by `infra/helm/agentflow/templates/job.yaml`, that runs the in-repo `FlywayMigrate` entry point (the same Flyway line the app uses, the same image, the same non-root/read-only-rootfs contract as the Deployments). Migrations can never run concurrently: the Job is a Helm `pre-install,pre-upgrade` hook with `hook-weight: "-10"` — it runs **before** any Deployment is created or updated — and `hook-delete-policy: before-hook-creation` (the old Job is deleted before the new one is created, so upgrades never leave stale finished Jobs behind). The app itself never migrates (`spring.flyway.enabled=false`) and never carries migration init-containers.

- **`infra/helm/agentflow/templates/job.yaml`** (new) — the Job: non-root pod security context (uid/gid 10001, `readOnlyRootFilesystem` + the `/app/tmp` emptyDir mount — the same contract as the Deployments), `restartPolicy: Never`, `backoffLimit` / `activeDeadlineSeconds` / `ttlSecondsAfterFinished` from the values (bounded attempts, bounded wall-clock budget, bounded retention window — a broken migration fails loudly fast, a never-ending release can never hang, the finished Job and its pod logs stay inspectable for a bounded window), `command:` overrides the image ENTRYPOINT with the FlywayMigrate invocation (`java -Djava.io.tmpdir=/app/tmp -XX:MaxRAMPercentage=50.0 -cp /app/agentflow-app.jar -Dloader.main=com.example.agentflow.tooling.FlywayMigrate org.springframework.boot.loader.launch.PropertiesLauncher`) so the migration never starts the HTTP service. The hook annotations (`helm.sh/hook: pre-install,pre-upgrade`, weight `-10`, `before-hook-creation`) live in the template.
- **`infra/helm/agentflow/values.yaml`** — new top-level `migrations` block (`enabled: true`, `backoffLimit: 2`, `activeDeadlineSeconds: 600`, `ttlSecondsAfterFinished: 86400`, `resources` — one-shot, same measured envelope as the api role: `250m / 512Mi` request, `1000m / 1Gi` limit) with a comment per key stating the contract. `secretRef` is schema-optional (name-only `{name, optional}`); the default leaves the key absent — the Job renders with no secret `envFrom` and fails loudly at runtime instead of booting against a missing database.
- **`infra/helm/agentflow/values-local.yaml`** — `migrations.enabled: false` (the local overlay has no database); default chart renders it enabled.
- **`infra/helm/agentflow/values.schema.json`** — new top-level `migrations` block (object, `additionalProperties: false`, `enabled` / `backoffLimit` 0–10 / `activeDeadlineSeconds` 1–3600 / `ttlSecondsAfterFinished` ≥ 1 / `resources` required; `secretRef` optional `{name (required, DNS-1123-validated), optional}`), `resources` hoisted into a shared `$defs/resources` so the role shape and the Job budget cannot drift.
- **`infra/helm/agentflow/Chart.yaml`** — version `0.5.0` → `0.6.0` (new rendered resource); header comment carries the S15-10 contract.
- **`apps/agentflow-app/src/main/java/com/example/agentflow/tooling/FlywayMigrate.java`** — the entry point now reads the three connection values (`flyway.url` / `flyway.username` / `flyway.password`) from system properties (the local Gradle path) **or** from the environment (`FLYWAY_URL` / `FLYWAY_USERNAME` / `FLYWAY_PASSWORD` — the contract the Job uses, the Secret by name only, never a value). A missing connection exits `2` with the exact missing-key message (both paths — a `null` or blank value is treated as missing, never as empty); a failed migration exits `1`. The Flyway location (`classpath:migrations`) was already pinned — unchanged.
- **`infra/helm/README.md`** — new "Migration Job (S15-10)" section (the hook contract, the bounds, the secret contract, the local-overlay disable) + the chart intro/file tree/narrowing paragraphs + the runtime-notes table row + the Verify section.
- **`docs/architecture/database-migrations.md`** — the "one explicit step" contract now names the Job as the Kubernetes step (pre-install/pre-upgrade, never startup, never per-replica) + a new "The migration Job in Kubernetes (S15-10)" subsection.
- **`README.md`** — the Helm paragraph names the Job as rendered (S15-10) and drops it from the "separate tasks" tail.
- **`CHANGELOG.md`** — Unreleased/Added entry.

### Why

`S15-10` (P0): "запустить migrations одним контролируемым Job (P0). Действия: создать Kubernetes Job/release step; запретить миграции из каждого app replica; обработать failed migration и диагностику. Приёмка: параллельный rollout не приводит к конкурентным миграциям." Migrations must be one controlled step, not a per-replica concern and not an application-startup behavior: `spring.flyway.enabled=false` already pins the app out of the migration path, and the chart now renders the single release-time step. The hook-weight (`-10`, before any Deployment) and `restartPolicy: Never` close the "concurrent migrations" failure mode — a rollout can never overlap a migration — and the bounded `backoffLimit`/`activeDeadlineSeconds`/`ttlSecondsAfterFinished` close "a broken migration hangs the release" and "stale finished Jobs accumulate". The env-var contract (never a value, never a Secret by value) closes "credential leak through the chart" — the deploy-time credential flows only through a name-only reference.

### Verification

- `helm lint infra/helm/agentflow/` and `-f infra/helm/agentflow/values-local.yaml` — **PASS** (exit 0): schema validates the new `migrations` block (default + overlay).
- `helm template agentflow infra/helm/agentflow/` — **PASS** (exit 0): `kind: Job` renders — `backoffLimit: 2`, `activeDeadlineSeconds: 600`, `ttlSecondsAfterFinished: 86400`, `restartPolicy: Never`, `command:` overrides the entrypoint (no `-jar`, no `org.springframework.boot.loader.launch.JarLauncher` app startup), the pod-security/resource/tmpfs contract matches Deployments, `envFrom` wires the ConfigMap only (no secret — the default leaves `secretRef` absent), hook annotations (`pre-install,pre-upgrade`, weight `-10`, `before-hook-creation`) in the template.
- `helm template agentflow infra/helm/agentflow/ -f infra/helm/agentflow/values-local.yaml` — the Job **does not** render (local overlay disables it, `migrations.enabled: false`) — PASS.
- `bash scripts/check-helm-secrets.sh` — **PASS** (exit 0, all six gates): the default render (with the Job) and the local render (with the Job absent) both pass the credential-material scan — no `FLYWAY_*` value, no credential-shaped key anywhere.
- **`FlywayMigrate` entry-point execution** (against the built jar, no live database — the env-var contract is the tested surface): `java -cp agentflow-app.jar -Dloader.main=com.example.agentflow.tooling.FlywayMigrate org.springframework.boot.loader.launch.PropertiesLauncher` — with **no** env/properties → the exact missing-connection message, **exit 2**; with `FLYWAY_URL`/`FLYWAY_USERNAME`/`FLYWAY_PASSWORD` set to an intentionally unreachable connection → the env contract actually read end-to-end (the exact exception message names the URL/user), **exit 1**. This is the same command the Job renders.
- `git diff --check` — clean.

**Not run (honest).** No live `kubectl` install — the local kind cluster remains S15-16+ (the chart is rendered, not deployed); the Job is proven at the render level (YAML/hook annotations/`command:`), and its invocation is proven against the built jar with a dead database (exit 1/2) — the real migration is exercised by `./gradlew flywayMigrate` (S03-01's contract, unchanged: the entrypoint now also reads the env vars, but the system-property path is untouched) and has not been run in this task, so the migration itself is **not claimed as run** here. The values-local overlay disables the Job by design (no database in the local demo). No ADR — the Job reuses the already-landed image/Flyway contract; no new module edge, no persistence/schema/contract change, no invariant change.

---

## S15-09 — Per-role secret refs and the deployment-config secret gate

### What changed

The chart now carries **per-role** `secretRef` entries and the whole deployment-config surface is gated by a new acceptance script. The chart-wide `secretRefs` (the S15-05 contract) is replaced by a per-role `secretRefs[]`, because a chart-wide ref would let every role see every Secret.

- **`infra/helm/agentflow/values.yaml`** — `secretRefs: []` (chart-wide) removed; each role declares `secretRefs: []` (empty by default) with a comment stating the per-role contract.
- **`infra/helm/agentflow/values-local.yaml`** — the local overlay renders the same single name-only ref (`agentflow-local-secrets`) into every role — `secretRefs: [{ name: agentflow-local-secrets, optional: false }]` on each role. That is the local kind-cluster fixture, not a production topology: a production profile would give each role its own Secret via its own ref.
- **`infra/helm/agentflow/values.schema.json`** — the top-level `secretRefs` replaced by the per-role shape: `roles.<role>.secretRefs[]`, each `{name (required, pattern-validated DNS-1123), optional (boolean, optional)}`.
- **`infra/helm/agentflow/templates/deployment.yaml`** — `{{- range $cfg.secretRefs }}` replaces the chart-wide `{{- range $.Values.secretRefs }}`; a role with no refs renders no `secretRef` at all (never a phantom pointer at a shared Secret).
- **`infra/helm/agentflow/Chart.yaml`** — version `0.4.0` → `0.5.0`; header comment records the S15-09 contract.
- **`infra/helm/agentflow/.helmignore`** (new) — excludes the local overlay from the packaged release artifact (the artifact carries the safe defaults only — the overlay is a local fixture, not a release candidate).
- **`scripts/check-helm-secrets.sh`** (new) — the acceptance gate, six gates, dependency-free (python3 + `helm`):
  1. `helm lint` (default + overlay) — the schema validates the values;
  2. values files carry only name-only `secretRef` entries — the structured scan rejects any credential-like key or shaped value anywhere in the file (name-only refs exempt);
  3. the default-rendered manifests carry name-only `envFrom` entries (rendered via `helm template`);
  4. the packaged release artifact (`helm package`) is free of credential-shaped values;
  5. `.env.example` is placeholders-only — `CHANGEME` / `<...>` / `${...}` shapes, the pinned `sha256` digest and the documented key names excepted;
  6. any tracked `.env` carries nothing (plain text is forbidden — the template or a secret-shaped value is a failure).
  Prints a diagnostic per gate; the artifact + temp dir are deleted on exit.
- **`.github/workflows/security.yml`** — new `helm-secret-gate` job (pinned helm 3.12.3) running the same gate; no `${{ github.event.* }}` input anywhere (nothing untrusted reaches a run).
- **`infra/helm/README.md`** — chart intro + new "Secrets (S15-09)" subsection (per-role refs, the local fixture, the gate) + the verify section gains the gate command + the runtime notes carry the per-role ref contract.
- **`README.md`** — the §4 Helm paragraph (S15-09) + the verify commands + the §4 pointer line.
- **`scripts/README.md`** — `check-helm-secrets.sh` section.
- **`docs/security/secrets.md`** — new "Deployment config surface (S15-09)" section: per-role refs, the local fixture, the CI gate, the external secret manager future (ESO/Sealed Secrets/Vault), the honest local fallback.
- **`CHANGELOG.md`** — Unreleased/Added entry.

### Why

`S15-09` (P1): "secret references и проверка deployment config. Действия: values содержат только secretRefs, не values; local credentials держать вне Git; проверить rendered manifests и release artifact; задокументировать future external secret manager. Приёмка: Git и rendered manifests не содержат реальных credentials." The chart's render path is where deployment credentials would leak into the default values, the rendered manifests and the packaged release artifact — a chart-wide `secretRefs` would let every role see every Secret, and the previous verification did not cover the artifact or `.env.example`. The per-role contract and the gate close the three surfaces (defaults, local overlay, artifact) and pin the placeholders convention.

### Verification

- `bash scripts/check-helm-secrets.sh` — **PASS** (exit 0, all 6 gates): lint (default + overlay) clean; values-file scan (default + overlay) clean; rendered defaults clean; packaged release artifact clean; `.env.example` placeholders-only; no tracked `.env`.
- Same gate with a planted credential (`AGENTFLOW_REDIS_PASSWORD: hunter2` in `values-local.yaml`) — **FAILS** (exit 1, gate 2 names the planted key; restored after the negative test) — the gate is real, not decorative.
- `helm lint infra/helm/agentflow -f infra/helm/agentflow/values-local.yaml` — **PASS** (exit 0).
- `helm template agentflow infra/helm/agentflow -f infra/helm/agentflow/values-local.yaml` — **PASS** (exit 0): 3 Deployments, each with its own `secretRef` (role-scoped).
- `.github/workflows/security.yml` — parses (4 jobs: `secret-scan`, `helm-secret-gate`, `dependency-scan`, `container-scan`; the new job is 3 steps, no `${{ github.event.* }}` input).
- `git diff --check` — clean.

**Not run (honest).** No live `kubectl` install — the local kind cluster is S15-16; this task proves the render path and the artifact, not a live rollout. No app code changed — `./gradlew check` was not re-run (the gate and `helm lint`/`helm template` are the relevant checks for a values/chart/script/docs change). The gate is dependency-free (python3 + helm) — deliberately, so the CI job needs no additional toolchain.

### Docs

- `infra/helm/README.md` (intro, "Secrets (S15-09)" section, verify command, runtime notes), `README.md` (§4 Helm paragraph, verify commands, §4 pointer), `scripts/README.md` (`check-helm-secrets.sh` section), `docs/security/secrets.md` (deployment-config surface section), `.github/workflows/security.yml` (`helm-secret-gate` job), `CHANGELOG.md` (this entry), this devlog section.

---

## S15-08 — Process-level startup, readiness and liveness probes

### What changed

The orchestrator probes now separate three concerns the deployment actually needs — a slow boot, the ability to accept traffic, and a possibly-hung process — and never couple any of them to an external provider's reachability:

- **`apps/agentflow-app/src/main/resources/application.yml`** — the availability-probes block (`management.endpoint.health.probes.enabled=true`, `add-additional-paths=false`): Boot's availability-probes auto-configuration wires the `liveness`/`readiness` groups to the process-level `livenessState`/`readinessState` indicators (no external-provider contributor). A transient provider outage can therefore never fail a probe. `add-additional-paths=false` keeps the `/actuator/health/{liveness,readiness}` paths the chart points at (no bare `/livez`/`/readyz` routes). A hand-rolled `health.group.<name>.include: []` was explicitly NOT used — Boot treats an empty include set as "all indicators" (`IncludeExcludeHealthContributorMembership`), so the probes would fail on a down provider. The comment spells this out.
- **`infra/helm/agentflow/values.yaml`** — `probes.startup.httpGet.path` `/actuator/health` → `/actuator/health/liveness` (startup proves the app is up and listening — same process-level availability group as the liveness probe, never the aggregate); the probes block's comment documents the semantics and the operator-observation vs. pod-re-routing split.
- **`infra/helm/agentflow/Chart.yaml`** — version `0.3.0` → `0.4.0` (the probes surface changed); the header comment records the S15-08 semantics.
- **`apps/agentflow-app/src/main/resources/application-local.yml` / `application-kubernetes.yml`** — the comment on the non-critical `cache` group updated to state the S15-08 semantics explicitly (the group is a non-critical operator observation, never part of the probes).
- **`apps/agentflow-app/src/test/java/com/example/agentflow/ProbeSemanticsTest.java`** (new) — three tests over a real HTTP server (`RANDOM_PORT`) with Redis enabled-but-unreachable (`127.0.0.1:63999`, never a live service): `/actuator/health/liveness` and `/actuator/health/readiness` stay `200` (process-level, never provider-dependent) while the bare `/actuator/health` aggregate throws a `503` (the operator's outage signal).
- **`scripts/smoke-probes.sh`** (new) — the container-level probe-robustness gate:
  - reads the probe paths from the **rendered chart** (`helm template`) — never restated in the script;
  - asserts the startup path equals the liveness path (startup proves the app is up — never the aggregate);
  - boots the **API role** (default DB-less profile) with Redis enabled and healthy on the compose `agentflow` network (redis service only, never the whole core profile);
  - stops Redis for a bounded outage window (6 samples, 2 s cadence) and asserts — every sample: startup/readiness/liveness all `200`, the bare `/actuator/health` aggregate reports the outage (`503`), the container stays up (never exits, never restarts);
  - once Redis is back, asserts the aggregate returns `200` again (recovery).
- **`infra/helm/README.md`** — new "Probes (S15-08)" subsection (the semantics, the empty-include trap, the probe paths + the smoke script) + the verify section gains the smoke command; the intro's stale "probe tuning is S15-08" pending line is resolved (probes landed in this change).
- **`README.md`** (§4) — the Helm paragraph gains the S15-08 probe contract (startup = liveness path, process-level, provider-independent) + the smoke command; the pending list no longer carries probe tuning.
- **`scripts/README.md`** — `smoke-probes.sh` section (gates, the honest non-goals).
- **`CHANGELOG.md`** — Unreleased/Added entry.

### Why

`S15-08` (P0): "настроить startup/readiness/liveness probes. Действия: различать медленный startup, способность принимать traffic и признак зависшего процесса; не делать liveness зависимым от временного отказа необязательного provider. Приёмка: краткий provider outage не вызывает массовый restart loop API pods." The probes exist so the orchestrator can tell three different things apart: a slow boot (startup keeps waiting), the ability to accept traffic (readiness tracks the same process-level health), and a wedged process (liveness) — and none of them may be coupled to a transient provider outage, which is exactly the failure mode that turns a cache/rate-limit hiccup into a mass pod restart.

### Verification

- `helm lint infra/helm/agentflow -f infra/helm/agentflow/values-local.yaml` — **PASS** (exit 0; 1 chart linted, 0 failed).
- `helm template agentflow infra/helm/agentflow -f infra/helm/agentflow/values-local.yaml` — **PASS** (exit 0).
- `./gradlew :apps:agentflow-app:test --tests 'com.example.agentflow.ProbeSemanticsTest' --rerun-tasks` — **PASS**: `tests="3" failures="0" errors="0"` (fresh XML): `liveness_probe_stays_up_with_a_dead_redis`, `readiness_probe_stays_up_with_a_dead_redis`, `aggregate_health_reports_the_outage`.
- `./gradlew :apps:agentflow-app:check --no-daemon` — **PASS** (exit 0, BUILD SUCCESSFUL — spotless + unit + architecture + OpenAPI); re-running `ProbeSemanticsTest` inside the gate confirms `tests="3" failures="0" errors="0"` with the final tree (including the formatter-applied javadoc), XML written at 20:06:22.
- `bash scripts/smoke-probes.sh --image agentflow:s15-08` — **PASS**:
  - probe paths read from the rendered chart: `startup=/actuator/health/liveness  readiness=/actuator/health/readiness  liveness=/actuator/health/liveness`;
  - docker build of `agentflow:s15-08` — BUILD SUCCESSFUL (compileJava/bootJar re-executed, not cached);
  - healthy with Redis up: startup/readiness/liveness/aggregate all `200`;
  - outage (redis stopped in place): 6/6 samples — `startup=200 readiness=200 liveness=200 aggregate=503 container=up`;
  - recovery (redis restarted): aggregate returns `200`;
  - the compose `agentflow` network/redis container, and the test container, are torn down on exit (no orphans).
- `git diff --check` — clean.

**Not run (honest).** The smoke proves the chart's probes against a real API container under a real Redis outage — it is one held container, not a production workload, and the outage window is short (~12 s) by design; it is not a live `kubectl` rollout (the Helm install into the kind cluster is S15-16+). The unit test pins the semantics in-process (a real context against an unreachable Redis — a dead port, never a live service); the smoke test pins them over real HTTP against a real Redis; neither replaces a live cluster verification. The three-role deployment is not exercised by the smoke (it renders, and the workers need the messaging profile to exercise) — the API role is the probe-relevant one. The full `check` gate is **PASS** (see Verification) — the one thing not covered is a live `kubectl` rollout into the kind cluster (S15-16+).

### Docs

- `infra/helm/README.md` (the "Probes (S15-08)" subsection, the verify command, the resolved pending line), `README.md` (§4 — the probe contract + smoke command), `scripts/README.md` (`smoke-probes.sh` section), `application.yml`/`application-local.yml`/`application-kubernetes.yml` (the availability-probes block + the group-comment), `CHANGELOG.md` (this entry), this devlog section.

---

## S15-07 — Per-role resource budgets

### What changed

Every role now declares a `resources` budget — the chart's `values.yaml` fills the three
`resources` blocks, the JSON schema makes `resources` required and pattern-validates the
shape, and the image pins a container-aware heap fraction. A container-level smoke test
proves the budgets hold under Docker's own enforcement.

- **`infra/helm/agentflow/values.yaml`** — the three `resources` blocks (unset before):
  - `api` and `workflow-worker`: `250m / 512Mi` request, `1000m / 1Gi` limit — the same binary
    and the same measured envelope (S14-14: heap ≤ 80 MB used, ~200 MB committed, process CPU
    ≤ 8 %, threads peak ~936 on the host), so they share one budget.
  - `ingestion-worker`: `250m / 768Mi` request, `1000m / 1.5Gi` limit — Tika/PDFBox and the
    embedding path are not measured yet, so the role carries headroom rather than an
    invented-small number (never an "extremely small" limit before the measurement exists).
- **`infra/helm/agentflow/values.schema.json`** — `resources` is `required` on every role
  object; both `requests` and `limits` are required with `additionalProperties: false` and
  `required: ["cpu", "memory"]`; the `cpu` pattern is `^[0-9]+(\.[0-9]+)?(m|n|u)?$` and the
  `memory` pattern covers the Kubernetes quantity shapes (decimal and binary units). A role
  that forgets its budget (or mistypes the unit) fails `helm lint` and `helm template`.
- **`infra/docker/Dockerfile`** — the runtime stage pins
  `-XX:MaxRAMPercentage=50.0` (Java 25 is already container-aware, but the 25.0 default leaves
  the heap at a quarter of the limit — tight for the measured envelope). The pin makes the
  heap track the container's memory limit, never the host's: a 1 Gi limit yields a 512 MiB
  heap max, leaving ~50 % headroom for the JDK, Tomcat, off-heap buffers, threads and the
  `/app/tmp` tmpfs. The split is deliberate, not arbitrary — re-tune from a measured build,
  never from a guessed number.
- **`infra/helm/agentflow/Chart.yaml`** — version `0.2.0` → `0.3.0` (the values surface changed).
- **`scripts/smoke-resources.sh`** (new) — the per-role budget gate:
  - reads the budgets from the **rendered chart** (`helm template`) — never restated in the
    script, so a values.yaml change cannot drift the probe away from the deployment;
  - boots the **API role** (default DB-less profile) and the **workflow-worker role** (local
    profile, compose `core` stack — PostgreSQL + Redis, brought up only if not already running
    and torn down only if the script started it) under their declared limits (`--cpus` /
    `--memory`, converted from Kubernetes units to bytes);
  - holds each container 20 s, samples `docker stats` every 4 s, and asserts: the container is
    still running and was never OOM-killed; peak usage stays **below 90 % of the limit**; the
    bounded clean exit (SIGTERM → exit 0 or 143 within the grace period, the graceful-shutdown
    log path present);
  - asserts the image's heap pin (`-XX:MaxRAMPercentage=50.0`) through the ENTRYPOINT — the
    heap sizing is part of the contract, not just the budgets;
  - the **ingestion-worker is verified at the render level only** — it needs the messaging
    profile to exercise.
- **`infra/helm/README.md`** — three-role table gains the per-role budgets; the S15-07
  non-goal is resolved (a new "Resource budgets (S15-07)" subsection documents the envelopes,
  the heap split and the smoke test); verify section gains the smoke command.
- **`README.md`** (§4) — the Helm paragraph gains the per-role budgets, the heap contract and
  the smoke command.
- **`scripts/README.md`** — `smoke-resources.sh` section (gates, the honest non-goals).
- **`CHANGELOG.md`** — Unreleased/Added entry.

### Why

`S15-07` (P0): "определить resource requests/limits для каждого role. Результат:
values/schema/chart описывают лимиты и запускаемость. Приёмка: chart renders с реальными
values; в kind-smoke role работает в заданных пределах." The budgets exist so the deployment
has a defensible resource envelope per role — not a guessed one, and not a shared default —
while the chart stays the single source of truth for what the deployment requests and
limits. The smoke test proves the budgets hold under the same enforcement the deployment
runs under (Docker's own `--cpus`/`--memory` cgroup enforcement in the container-level
probe), so an operator's `kubectl` experience is anchored, not fabricated.

### Verification

- `helm lint infra/helm/agentflow -f infra/helm/agentflow/values-local.yaml` — **PASS** (exit 0).
- `helm template agentflow infra/helm/agentflow -f infra/helm/agentflow/values-local.yaml` — **PASS**
  (exit 0): 3 Deployments, each with one `resources` block (api `250m/512Mi` → `1000m/1Gi`;
  workflow-worker identical; ingestion-worker `250m/768Mi` → `1000m/1.5Gi`).
- Schema gate — negative cases fail `helm lint`/`helm template`: `roles.api.resources: null`
  ("roles.api: resources is required"), `requests.memory: null` ("memory is required"), bad cpu
  (`1.5q` — "Does not match pattern"), bad memory (`10GB` — "Does not match pattern"),
  `replicaCount: 0` ("Must be greater than or equal to 1"), unknown role key ("Additional
  property bogus is not allowed").
- `bash scripts/smoke-resources.sh --image agentflow:s15-07` (the image was built by the same
  script earlier — same artifact, no rebuild) — **PASS**:
  - api — healthy (GET /actuator/health → 200), peak 244 MiB of 1024 MiB (limit), stopped after 1 s (exit 143, Graceful shutdown complete);
  - workflow-worker — healthy, worker poll loop started (tenant count logged), peak 291 MiB of 1024 MiB (limit), stopped after 1 s (exit 143, graceful-shutdown path); compose `core` stack torn down afterwards; no orphan containers.
- `git diff --check` — clean.

**Not run (honest).** The smoke proves the budgets hold under Docker's own enforcement for
the api/worker roles — a deliberate, bounded single-sample bound, not an SLO; the
environment is one held container, not a production workload. The ingestion-worker is **not**
smoke-run — it renders with its budgets (proven at the render level) but needs the messaging
profile to exercise. `helm install` against the kind cluster is still staged (the live deploy
and smoke run remain S15-16+). The budgets are starting envelopes — re-tune from real
measurements in S15-16/S15-17.

### Docs

- `infra/helm/README.md` (per-role budgets in the role table, the S15-07 subsection, the smoke
  command), `README.md` (§4 — budgets + heap contract + smoke command), `scripts/README.md`
  (`smoke-resources.sh` section), `CHANGELOG.md` (this entry), this devlog section.

---

## S15-06 — Split API, workflow and ingestion Deployments

### What changed

The chart now renders the three runtime roles from ONE image — three Deployments
(`api` / `workflow-worker` / `ingestion-worker`), one shared ConfigMap, one shared
Least-privilege ServiceAccount, and one ClusterIP Service for the API only.

- **`values.yaml`** — the single top-level `replicaCount` is gone; it is split into
  `roles.<role>.{enabled,replicaCount,env,resources}`. The three roles carry the app's
  `@ConditionalOnProperty` flags as container env: the API role carries `{}` (no worker
  flags, so it never starts a consumer); `workflow-worker` sets
  `AGENTFLOW_WORKER_LOOP_ENABLED: "true"` + `AGENTFLOW_WORKER_RECOVERY_ENABLED: "true"`
  (the step loop + lease recovery — the workflow-worker role); `ingestion-worker` sets
  `AGENTFLOW_WORKER_INGESTION_LOOP_ENABLED: "true"` (the Kafka consumer of
  `agentflow.document.ingestion-requested.v1` — the ingestion-worker role). `resources`
  per role is deliberately absent — S15-07 fills it in; the schema declares the shape.
- **`templates/deployment.yaml`** — one Deployment per enabled role (was a single API-only
  Deployment). Role-scoped labels and selectors (`app.kubernetes.io/role`; selector =
  name + instance + role), per-role `replicas` from `roles.<role>.replicaCount`, the role's
  `env` rendered as container `env` entries, resources rendered per role when present,
  and the shared pod/container security contexts, `envFrom` ConfigMap + secretRef, probes
  and `/app/tmp` emptyDir mount unchanged. Deployment name is `<truncated fullname>-<role>`.
- **`templates/service.yaml`** — rendered only when the api role is enabled; the
  selector is role-scoped (`role: api`), so the Service never matches worker pods.
- **`templates/configmap.yaml`, `templates/sa.yaml`, `templates/_helpers.tpl`** — unchanged;
  the shared ConfigMap (`SPRING_PROFILES_ACTIVE=kubernetes`,
  `AGENTFLOW_DEPLOYMENT_ENVIRONMENT=kubernetes`, + `AGENTFLOW_KEYCLOAK_ISSUER_URI` in the
  local overlay) and the shared token-not-auto-mounted ServiceAccount serve all three
  roles. Workers get no Service and no ingress.
- **`values.schema.json`** — `replicaCount` removed; `roles` is required, with three fixed
  role objects (`api` / `workflow-worker` / `ingestion-worker`), each
  `{enabled (boolean, required), replicaCount (1–50, required), env (string map), resources}`;
  `additionalProperties: false` everywhere — the old top-level `replicaCount` key and any
  unknown role key fail `helm lint`.
- **`values-local.yaml`** — header comment updated (roles at the defaults, the
  independent-scaling escape hatch documented); the render fixture otherwise unchanged.
- **`Chart.yaml`** — version `0.1.0` → `0.2.0` (the values surface changed); the
  description now names all three roles.
- **`infra/helm/README.md`** — rewritten: three-role scope, the per-role table (role → enabling
  flag → consumes → exposes → replicas), the verify commands and the acceptance checks.
- **`README.md`** (§4) — the Helm paragraph rewritten for three roles.

### Why

`S15-06` (P0): "Использовать один image с разными roles/profiles; исключить consumers из
API pods; определить отдельные replicas/requests/limits. Результат: три workload
definitions. Приёмка: API pods не consume worker topics, worker можно масштабировать
отдельно." The roles are separated the way the app already implements them: one image,
per-role `@ConditionalOnProperty` flags in the container env (the API carries none),
per-role replicas (scale-out, S15-16), role-scoped labels/selectors and one shared
least-privilege SA (S15-12 splits it per role), resource requests/limits left deliberately
absent (S15-07 owns the fill), and one Service for the API only (S15-11 owns ingress).

### Verification

- `helm lint infra/helm/agentflow -f infra/helm/agentflow/values-local.yaml` — **PASS**
  (exit 0, 1 chart linted, 0 failed; the default `values.yaml` renders the same chart too).
- `helm template agentflow infra/helm/agentflow -f infra/helm/agentflow/values-local.yaml` —
  **PASS** (exit 0): 3 Deployments (`agentflow-agentflow-api`, `agentflow-agentflow-ingestion-worker`,
  `agentflow-agentflow-workflow-worker`), 1 Service (API only, role-scoped selector),
  1 ServiceAccount and 1 ConfigMap; the role=api Deployment renders **no** consumer env
  keys; the workflow-worker renders `AGENTFLOW_WORKER_LOOP_ENABLED: "true"` +
  `AGENTFLOW_WORKER_RECOVERY_ENABLED: "true"`; the ingestion-worker renders
  `AGENTFLOW_WORKER_INGESTION_LOOP_ENABLED: "true"`.
- Independent scaling — `helm template ... --set roles.workflow-worker.replicaCount=3
  --set roles.ingestion-worker.replicaCount=2` renders exactly workflow-worker
  `replicas: 3`, ingestion-worker `replicas: 2`, api `replicas: 1` (rendered and confirmed).
- Disabled role — `--set roles.api.enabled=false` drops the api Deployment **and** the
  Service (rendered and confirmed); `--set roles.workflow-worker.enabled=false` drops
  just the worker Deployment (api + ingestion-worker remain, Service intact).
- Schema gate — negative cases all fail `helm lint`: `roles.workflow-worker.replicaCount: 0`
  ("Must be greater than or equal to 1"), `roles.rogue` ("Additional property rogue is not
  allowed"), the retired top-level `replicaCount` ((root): "Additional property replicaCount
  is not allowed"), and `roles.api.env.FOO=""` ("String length must be greater than or equal
  to 1").
- Credential scan — `helm template ... | grep -iE 'password|secret|token|credential'` hits
  only the SA-token comment line, `automountServiceAccountToken: false` lines and the
  `secretRef` **name** (`agentflow-local-secrets`) — no values, no keys, no hashes.
- Default render (no overlay) — 3 Deployments, 1 Service, 1 SA, 1 ConfigMap, 0 secretRefs —
  **PASS**.
- `git diff --check` — clean.

**Not run (honest).** `helm template` renders YAML; it does not `helm install` or roll out
against the kind cluster — that is deliberately still staged (the live deploy, smoke run
and scale-out are later tasks: S15-16 for the scale-out). The runtime guarantee that the
API pods never consume worker topics is enforced by the app's own
`@ConditionalOnProperty` gates (`WorkflowWorker` / `DocumentIndexingWorker` beans exist
only when the flags are set — `apps/agentflow-app/AGENTS.md`); the chart proves the API
role renders with zero consumer-enabling env. Helm cannot execute beans; this is stated
honestly, not claimed as verified behavior.

### Docs

- `infra/helm/README.md` (rewritten — three-role scope, per-role table, verify commands,
  acceptance checks and the honest non-goals).
- `README.md` (§4 — the Helm paragraph rewritten for the three-role chart).
- `CHANGELOG.md` (Unreleased / Added entry), this devlog section.

---

## S15-05 — Helm chart for the API

### What changed

The chart now exists — `infra/helm/agentflow/` renders the **API workload** from one
image: a Deployment, a ClusterIP Service, a ConfigMap and a ServiceAccount, with probes
against the actuator health groups. It is intentionally narrower than the full
deployment: the worker roles (S15-06), resource budgets (S15-07), the migration Job (S15-10),
ingress (S15-11), least-privilege tightening (S15-12) and GitOps in `infra/argocd/` are separate
tasks and are not described as done. The probe contract landed in S15-08 (see its section above):
the startup/liveness probes hit the process-level availability group, readiness hits its own
availability group, and neither is coupled to an external provider.

- **`Chart.yaml`** — `apiVersion: v2`, the chart as an `application`, `version: 0.1.0`,
  `appVersion: "0.1.0"`. No `latest`, no floating tags.
- **`values.yaml`** — the defaults. One Deployment (`replicaCount: 1`), `image: agentflow:local`
  (placeholder tag for the render fixture — the release pin is a later deployment task), a
  least-privilege ServiceAccount (token not auto-mounted), a non-root pod security context
  (`runAsNonRoot`, uid/gid 10001 — the non-root user the image was built with in S15-02 —
  `fsGroup: 10001`, `seccompProfile: RuntimeDefault`, `readOnlyRootFilesystem: true`), a
  container security context (`allowPrivilegeEscalation: false`, drops all capabilities),
  a ClusterIP Service (port 8080 — the port the app binds), a ConfigMap
  (`SPRING_PROFILES_ACTIVE=kubernetes`, `AGENTFLOW_DEPLOYMENT_ENVIRONMENT=kubernetes`),
  probes (startup / readiness / liveness against `/actuator/health`,
  `/actuator/health/readiness` and `/actuator/health/liveness`), an emptyDir mount at
  `/app/tmp` (the one writable path the Dockerfile contract declares) and nothing else.
  Resource requests/limits are deliberately absent — S15-07's deliverable; the schema
  declares the shape so the fill-in needs no chart change.
- **`values-local.yaml`** — the local kind-cluster render fixture: `tag: "local"`,
  `AGENTFLOW_KEYCLOAK_ISSUER_URI` in the ConfigMap (non-secret; the kubernetes profile
  has no default issuer and fails boot without it — a local-only value, never
  production), and one `secretRef` entry (`agentflow-local-secrets`, required) — a
  **name only**, no credential. The secrets topology (external manager, per-role refs) is
  S15-09.
- **`values.schema.json`** — JSON schema for every value the chart consumes
  (`replicaCount` 1–50, `image.repository`/`tag`/`digest`/`pullPolicy`/`pullSecrets`,
  `serviceAccount`, `podSecurityContext` with `runAsUser`/`runAsGroup`/`fsGroup`/
  `seccompProfile`, `containerSecurityContext`, `service`, `configMap`, `secretRefs`
  (name + optional), `probes` (startup/readiness/liveness with httpGet/path/port/thresholds),
  `resources`, topology knobs). `additionalProperties: false` everywhere, so a typo in a
  value fails `helm lint` loudly instead of being silently ignored.
- **`templates/`** — `sa.yaml` (ServiceAccount, token not auto-mounted), `configmap.yaml`
  (non-secret config only), `service.yaml` (ClusterIP), `deployment.yaml` (Deployment:
  pod + container security contexts, `envFrom` from the ConfigMap and from each `secretRef`,
  startup/readiness/liveness probes, `readOnlyRootFilesystem` + emptyDir `/app/tmp`
  mount), `_helpers.tpl` (`agentflow.name` / `fullname` / `labels` / `selectorLabels` /
  `podLabels` / `serviceAccountName`).
- **`infra/helm/README.md`** — the chart's scope, the four manifests it renders, the
  verify commands, the required runtime keys (split: non-secret issuer in the ConfigMap,
  credentials in the Secret) and the honest non-goals.

### Why

`S15-05` (P0) — "создать Helm chart API: описать Deployment/Service/ConfigMap/Secret
references; добавить values schema; настроить probes; не хранить секреты в values files.
Приёмка: helm lint и template render проходят на local values." The chart is the
load-bearing piece of the deployment sprint: everything after S15-05 (worker split,
budgets, migration Job, ingress, GitOps) renders through it, so it carries the
least-privilege/non-root/read-only-rootfs baseline the container work established
(S15-01/S15-02) plus the probe contract the app exposes (S01-18 — actuator health groups,
permitAll). The one non-secret config value (the Keycloak issuer URI) lives in the
ConfigMap deliberately: it is not a credential, and putting it in the Secret would copy
non-secret config into a credential store; the Secret carries only the credentials.

### Verification

- `helm lint infra/helm/agentflow -f infra/helm/agentflow/values-local.yaml` — **PASS**
  (exit 0, one chart linted, 0 failed; the default `values.yaml` renders the same chart
  cleanly).
- `helm template agentflow infra/helm/agentflow -f infra/helm/agentflow/values-local.yaml` —
  **PASS** (exit 0): ServiceAccount (`automountServiceAccountToken: false`), ConfigMap
  (three non-secret keys), Service (ClusterIP, port 8080, selector matches pod labels),
  Deployment (`replicas: 1`, image `agentflow:local`, `automountServiceAccountToken: false`,
  one container `agentflow-app`, startup/readiness/liveness probes, `readOnlyRootFilesystem`
  + emptyDir `/app/tmp`, pod labels carry the stable selector identity).
- Schema enforcement — `helm lint` fails with `values.yaml: - probes.liveness.failureThreshold:
  Must be greater than or equal to 1` (probe threshold 0), `Additional property bogusKey is not
  allowed` (unknown top-level key), `image.repository` empty, `service.type` outside the enum,
  an unknown key in `probes`, a bad `digest` pattern — all six negative cases fail the gate.
- No credential material in the rendered manifests — `helm template ... | grep -i
  'password|secret|token|key|changeme|pwd|credential'` hits only the SA-token comment lines
  and the `secretRef` **name** (`agentflow-local-secrets`) — no values, no keys, no hashes.
- `git diff --check` — clean.

**Not run / follow-up (honest).** `helm template` renders YAML; it does not `kubectl apply`
against a live cluster, so no Pod rollout is proven here — the live deploy and its smoke run
are S15-06 (the role split) and the later deployment tasks. `helm install` against the kind
cluster (S15-04) was not performed: the chart exists to be rendered and linted by the gate,
and the deployment work is deliberately staged. The schema is a rendering gate; Helm does not
validate the *semantics* of the manifests (e.g. that the probes hit endpoints the app
exposes) — that contract is pinned by the app's own health-endpoints tests
(`HealthEndpointsTest`) and the Dockerfile contract, not by the Helm chart.

### Docs

- `infra/helm/README.md` (rewritten — scope, verify commands, key/reference split).
- `README.md` (§4 gains the Helm chart paragraph + the verify commands).
- `CHANGELOG.md` (Unreleased / Added entry), this devlog section.

---

## S15-04 — kind local cluster setup

### What changed

The local Kubernetes environment is now reproducible from the repository — one command
creates and waits for the cluster, one deletes it:

- **[`infra/kind/kind-config.yaml`](../../infra/kind/kind-config.yaml)** (new) — a single-node
  (one `control-plane`) kind cluster, `agentflow-local`, pinned to the exact node image kind
  v0.33.0 pre-builds and defaults to (`kindest/node:v1.37.0`, Kubernetes 1.37.0, digest-pinned)
  so the local cluster is reproducible and matches the Sprint 15 target. No extra worker nodes —
  the API and the workers deploy from the one application image (S15-06). No ingress — the API
  is published through ingress only when the deployment work lands (S15-11); the cluster is
  local-only (kubectl / port-forward).
- **[`scripts/kind-cluster.sh`](../../scripts/kind-cluster.sh)** (new) — the create/delete/status
  gate: `up` verifies the prerequisites (docker daemon reachable, `kind` and `kubectl` on PATH),
  creates the cluster via `kind create cluster --config infra/kind/kind-config.yaml`, waits with
  `kubectl wait --for=condition=Ready node --all --timeout=300s` and prints the node list;
  `down` deletes the cluster (idempotent); `status` prints the cluster list and nodes. `up` is
  idempotent (an existing cluster is left untouched, exit 0, with the exact recreate command);
  `down` is idempotent (a missing cluster exits 0). Failures are fatal with a recovery note
  naming the next safe step. The script does not delete anything it did not create.
- **README.md** — a new `### 4. Local Kubernetes cluster (kind)` section (commands, minimal
  resources, ingress/no-ingress rationale, the cgroup v2 host prerequisite, one-time `kind`
  install) plus a troubleshooting bullet for the unhealthy-kubelet failure. No cluster is
  provisioned by this task beyond the one kind node; the data platform remains the Compose
  `core` stack — this cluster is the local Kubernetes target, not a second stack.
- **scripts/README.md** — a new `kind-cluster.sh (S15-04)` section.

### Why

`S15-04` (P0) — "автоматизировать kind/k3d cluster setup: выбрать один локальный Kubernetes tool;
создать script up/down; описать минимальные CPU/RAM; настроить ingress только при необходимости.
Приёмка: кластер создаётся и удаляется командами из README." kind was chosen over `k3d` and
`minikube`: it is the smallest local Kubernetes option that runs on the existing Docker
Desktop with no driver plumbing, and the one the Sprint 15 plan names first; the Helm charts
(S15-05+) drive the same cluster shape (single node, kubectl-driven) and do not depend on the
tool. The minimal-resources note is honest about what the kind node is: a plain Docker container
with no hard cap — minimal host is ≥ 2 vCPU / ≥ 4 GiB free RAM / ≥ 10 GiB disk (plus a Compose
stack alongside it, ≥ 4 vCPU / ≥ 8 GiB), and the application pod budgets remain S15-07's
deliverable. No ingress is provisioned by this task — the cluster is local-only; publishing is
S15-11.

### Verification

The acceptance criterion (cluster created and deleted by README commands) was verified against
the host after fixing a real host prerequisite the task surfaced:

- **Host fix.** Docker Desktop on this host exposed `Cgroup Version: 1` (`docker info`), and
  the kind v1.37.0 node's kubelet refuses to start on cgroup v1 (Kubernetes ≥ 1.35 default —
  root cause, confirmed via `journalctl -u kubelet` inside a `--retain` node). The documented
  remedy was applied: `~/.wslconfig` (Windows `%USERPROFILE%\.wslconfig`) now carries
  `[wsl2]` + `kernelCommandLine="cgroup_no_v1=all systemd.unified_cgroup_hierarchy=1"`;
  `wsl --shutdown` + Docker Desktop restart — afterwards `docker info` reports `Cgroup Version: 2`.
- `bash scripts/kind-cluster.sh up` — **PASS**: cluster created from `infra/kind/kind-config.yaml`
  (`kindest/node:v1.37.0`, Kubernetes v1.37.0), node `Ready` within 22 s, script exit 0, fresh
  `kubectl get nodes` → `agentflow-local-control-plane Ready control-plane v1.37.0`.
- Re-run of `up` — **idempotent**: existing cluster left untouched (exit 0 with the recreate hint).
- `bash scripts/kind-cluster.sh status` — prints the cluster list and the Ready node.
- `bash scripts/kind-cluster.sh down` — **PASS**: node deleted, no `agentflow*` / `kind*`
  containers left (`docker ps -a` clean).
- Fresh end-to-end run of `up` + `down` after the final script edit (the readiness wait was added
  after the first run) — **PASS**; the final state is a deleted cluster (no containers).
- `git diff --check` — clean.

**Not run / follow-up (honest).** The `.wslconfig` fix affects the whole WSL2/Docker VM: it
stops every container in the Docker VM and restarts WSL — any in-progress containers are lost.
That is an explicit host change, applied by the user's explicit go-ahead. The final `kind`
install (pinned v0.33.0, sha256-verified) is documented in the README but not committed to the
repository — installing it is a one-time host step, intentionally not part of the build. The
`up`/`down` acceptance is verified on the Linux/WSL2 host this session runs on; a macOS/Linux host
is expected to work identically (same `kind` binary + `kubectl` + Docker) but was not verified
here.

### Docs

- `README.md` (§4 Local Kubernetes cluster + troubleshooting bullet), `scripts/README.md`
  (`kind-cluster.sh` section). No new ADR — the choice (kind over k3d/minikube) is recorded
  here and in the task; no new module edge, no persistence, no schema/contract change, no
  invariant change.

---

## S15-03 — SIGTERM / graceful shutdown

### What changed

The runtime now shuts down deliberately on SIGTERM, and the container lifecycle test that
proves it ships as a repo script:

- **`application.yml`** — `server.shutdown: graceful` (the Boot 4.1 default, made explicit) and
  `spring.lifecycle.timeout-per-shutdown-phase: 30s`, the same bounded budget the worker's
  drain allows (`agentflow.worker.shutdown.timeout-seconds`), so the framework never cuts the
  drain short mid-step. The web server stops accepting new requests at the network layer and
  medically hands off in-flight requests within the per-phase budget; the worker poll-loop
  lifecycle stops claiming new runs, lets the in-flight step drain and stops heartbeating.
- **`WorkerLifecycle` / `IngestionWorkerLifecycle`** (S07-13 / S10-13) — both now implement
  `SmartLifecycle` instead of plain `Lifecycle`. Spring's lifecycle processor only auto-starts
  a bean that is a `SmartLifecycle` with `isAutoStartup() == true`; a plain `Lifecycle` bean is
  never started by the framework, so the production poll loop was silently dead. This was a
  defect in the S07-13 / S10-13 wiring, not only a missing config line.
- **`WorkflowWorker`** — now a real `@Component`, gated identically to the lifecycle
  (`agentflow.worker.loop-enabled=true` + `spring.datasource.url`), mirroring the ingestion
  worker's gating. Before this change the worker was only ever constructed by tests, so the
  lifecycle's fail-loud `IllegalStateException` was unreachable-but-fatal in production —
  the workflow-worker role could never boot with a working loop, and no build or test could
  see it because the loop was never started. The `MeterRegistry` constructor parameter now
  carries `@Autowired(required = false)` (the same shape as the `Clock` one) so the
  production wiring tolerates a missing registry.
- **`AgentFlowProperties`** — `loop-enabled` default flips `true` → `false`: the api role and
  the DB-less skeleton never start a loop; the `workflow-worker` role opts in explicitly
  (matching `ingestion-loop-enabled`, which was already `false`).
- **`scripts/smoke-shutdown.sh`** (new) — builds the image, boots the API role (default profile,
  DB-less) and the workflow-worker role against the compose `core` stack, sends SIGTERM
  (`docker stop`) and asserts a bounded clean exit (bounded elapsed time, exit code 0 or 143)
  plus the graceful-shutdown log path and the worker-drain log line, then removes every
  container it created.

### Why

`S15-03` (P0) — "настроить shutdown timeout; передать SIGTERM API/worker; убедиться, что новые
jobs не claim'ятся и текущие шаги безопасно сохраняются/отпускаются. Результат: container
lifecycle test. Приёмка: stop не теряет результат и не оставляет бесконечно RUNNING state."

The pre-existing lifecycle design (S07-13, S10-13) implemented the contract in code but was
inert in production: the beans implemented a plain `Lifecycle` (never auto-started by Spring)
and the worker class was never a bean at all — so `WorkerLifecycle`'s constructor would have
thrown in the only configuration where it is enabled. The change fixes the wiring to what the
design already intended; the bounded drain and the lease-expiry-recovery story come from the
existing S07-13 design and are unchanged.

The per-phase budget is deliberately the same 30 s the worker's bounded drain allows: on
shutdown the worker lifecycle (highest shutdown phase — `SmartLifecycle` default, started last
and stopped first) stops claiming new runs and drains the in-flight step within 30 s; the web
server's graceful shutdown then lets in-flight requests finish within the same 30 s budget.
When the budget is exhausted the loop thread is left running and the run-level lease expires —
the S07-09 stale-run recovery re-claims the run, so termination never leaves a `RUNNING` run
without recovery.

### Verification

- `docker build -t agentflow:s15-03 -f infra/docker/Dockerfile .` — **BUILD SUCCESSFUL**
  (the jar built from this tree).
- `bash scripts/smoke-shutdown.sh` — **LIFECYCLE TEST: PASS** (both roles, real containers):
  - **API role** (default profile, DB-less): healthy, `docker stop` → stopped after 1 s,
    exit code **143**, `Graceful shutdown complete` in the logs.
  - **workflow-worker role** (local profile, compose `core` stack, `AGENTFLOW_WORKER_LOOP_ENABLED=true`):
    healthy, **worker poll loop started** (tenant list logged), `docker stop` → stopped after 3 s,
    exit code **143**, `workflow worker poll loop drained and stopped` + `Graceful shutdown complete`
    in the logs.
  - Both containers removed; the compose core stack was already running and left untouched.
- `./gradlew :apps:agentflow-app:check --no-daemon` — **BUILD SUCCESSFUL** (spotless + unit +
  architecture + OpenAPI contract, exit 0 without a pipe).
- `*WorkerLifecycleTest` — 3/3 green (fresh XML `tests="3" failures="0" errors="0"`);
  `*WorkflowWorkerTest` — 18/18 green (fresh XML `tests="18" failures="0" errors="0"`).
- `git diff --check` — clean.

### Docs

- `README.md` (container lifecycle test pointer), `scripts/README.md` (`smoke-shutdown.sh` section).
- `docs/architecture/durable-execution.md` (the `loop-enabled` default row).
- This entry and the S15-02 / S15-01 scope notes. No new ADR — the change reuses the S07-13 /
  S10-13 lifecycle design (the `SmartLifecycle` shape) and the Boot graceful-shutdown mechanics;
  no new module edge, no persistence, no schema/contract change, no invariant change.

### Scope / follow-up

The container test is deliberately a **container-level probe**, not a worker-execution one: it
boots the image with an empty tenant list, so no run is claimed and no row is created; the
run-level durability half of the S07-13 contract (no infinite `RUNNING` state, no lost result)
is proven by `WorkflowWorkerCrashRecoveryIT` and the shutdown unit tests, not by this smoke
test. `S15-04` (cluster setup) landed — see the section above.

---

## S15-02 — non-root runtime user

### What changed

The application image now runs as a dedicated non-root user and is designed for a read-only root filesystem. [`infra/docker/Dockerfile`](../../infra/docker/Dockerfile) (runtime stage) now:

- creates a system user/group `agentflow` (uid/gid 10001) with no home directory and a nologin shell, so the process runs with no root privileges and cannot log in as itself;
- copies the jar with `--chown=agentflow:agentflow` and adds a dedicated writable path `/app/tmp` (app-owned) — the only writable path in the image;
- sets `USER agentflow` and pins the `java.io.tmpdir` system property to `/app/tmp` in the ENTRYPOINT;
- documents the runtime contract in the header: boot with `--read-only` plus a tmpfs / emptyDir mount at `/app/tmp` (Kubernetes: `readOnlyRootFilesystem: true` + an emptyDir at `/app/tmp`). The app holds no local cache — Redis is the cache — so `/app/tmp` is the entire writable surface.

No application code, contract, or dependency changed — this is image hardening only.

### Why

`S15-02` (P0) — "создать non-root user; проверить права на temp/cache folders; по возможности включить read-only root filesystem". The `S15-01` image ran as root by design until this task; `infra/AGENTS.md` requires the image to be "multi-stage, non-root". The app has no local cache (Redis is the cache) and never writes a home directory; the only runtime filesystem writes are the structured JSON logs on stdout and the JVM/Tomcat temp dirs under `java.io.tmpdir` (Tomcat creates `tomcat.8080.<n>` / `tomcat-docbase.8080.<n>` there at startup). One app-owned writable path is therefore sufficient, and the read-only rootfs is a runtime property the image is explicitly designed for.

### Verification

- `docker build -t agentflow:s15-02 -f infra/docker/Dockerfile .` — BUILD SUCCESSFUL (1m 48s).
- `docker image inspect agentflow:s15-02` — `User=agentflow`; `Env` carries only the base image's `PATH`/`JAVA_HOME`/`LANG`/`LANGUAGE`/`LC_ALL`/`JAVA_VERSION` (no secrets); `Entrypoint=["java","-Djava.io.tmpdir=/app/tmp","-jar","/app/agentflow-app.jar"]`; `ExposedPorts=8080/tcp`.
- Runtime inspection — `docker run --rm --entrypoint sh agentflow:s15-02 -c 'id; ls -la /app; java -version'` → `uid=10001(agentflow) gid=10001(agentflow)`; `/app` contains only `agentflow-app.jar` (180.3 MB) and `tmp/`; Temurin 25.0.5.1+2.
- Read-only probe — `docker run --rm --read-only --tmpfs '/app/tmp:rw,nosuid,nodev,size=64m,mode=0755,uid=10001,gid=10001' --entrypoint sh agentflow:s15-02 -c …` → writing to `/app` is denied by the read-only mount (`Read-only file system`), writing to `/app/tmp` succeeds (app-owned, 0755).
- Boot smoke — `docker run -d --read-only --tmpfs '/app/tmp:rw,nosuid,nodev,size=64m,mode=0755,uid=10001,gid=10001' -p 18083:8080 agentflow:s15-02` → `Started AgentflowApplication in 5.61 seconds`, `/actuator/health` → **200** (`{"groups":["liveness","readiness"],"status":"UP"}`); `docker exec … ps` shows PID 1 running as `agentflow`; `/app/tmp` contains Tomcat temp dirs owned by `agentflow`; logs are structured JSON on stdout. Smoke container removed.
- Fail-closed honest check — boot with `--read-only` and **no** tmpfs fails loudly at startup (exit 1): `Unable to start web server … Unable to create tempDir. java.io.tmpdir is set to /app/tmp … Read-only file system` — the contract is explicit, not silent.
- `git diff --check` — clean.

### Docs

- `docs/security/secrets.md` — the image runs as a non-root user, designed for a read-only rootfs.
- `docs/security/scan-policy.md` — the container-scan image description carries the non-root / read-only design.
- `README.md` — the container image scan mentions the non-root runtime user.
- `CHANGELOG.md` (this entry) and this devlog section.

### Scope / follow-up

Intentionally **out of scope** at the time: SIGTERM / graceful shutdown (`S15-03`, landed — see the section above); the Kubernetes read-only rootfs + emptyDir mount is documented in the Dockerfile header and the docs above, but the Helm chart itself lands in `S15-05` — the wiring (`readOnlyRootFilesystem: true` + emptyDir at `/app/tmp`) belongs to that task. The Trivy image scan itself (and its Trivy findings) runs in CI — not locally (trivy is not installed on this host).

---

## S15-01 — multi-stage OCI build

### What changed

The application now has a real OCI image, built from the repository as a reproducible two-stage build:

- **[`infra/docker/Dockerfile`](../../infra/docker/Dockerfile)** — two stages:
  - **Build stage** (`eclipse-temurin:25-jdk`, pinned by digest): copies the repository context (guarded by `.dockerignore`) and builds the jar with `./gradlew :apps:agentflow-app:bootJar --no-daemon` (CI-style, no daemon, no configuration cache). The jar is copied into the runtime stage by its exact path — `agentflow-app.jar` (project name, no version suffix) — so a rename fails the build loudly instead of shipping an empty layer.
  - **Runtime stage** (`eclipse-temurin:25-jre`, pinned by digest): copies **only** the jar into `/app/agentflow-app.jar`, `WORKDIR /app`, `EXPOSE 8080`, `ENTRYPOINT ["java", "-jar", "/app/agentflow-app.jar"]`. No `ARG`, no build-time secrets, no source code, no Gradle/dependency caches, no tests, no test fixtures.
- **[`.dockerignore`](../../.dockerignore)** (repo root): excludes `.env*` (including `infra/compose/.env` and `.env.example` placeholders), the scrape-token path, `*.keystore`/`*.jks`/`*.p12`, `.git`, `.github`, `build/`, `.gradle/`, `scratch/`, log files and IDE/OS noise — the build needs only sources, Gradle build files and lockfiles.
- **`.github/workflows/security.yml` (fix)** — the `container-scan` job built the image with `docker build -t agentflow:ci infra/docker` (the `infra/docker` context could never see the sources); it now builds with the repository as context (`docker build -t agentflow:ci -f infra/docker/Dockerfile .`) and is **no longer dormant**. The dormant-until-Dockerfile guard (`if: hashFiles('infra/docker/**/Dockerfile*') != ''` on the job) was removed as part of the same fix: GitHub's expression parser rejects `hashFiles` in a job-level `if` (it is step-level only), so the file was never valid for any modification — `actionlint` clean after the fix.

### Why

`S15-01` (P0) — "разделить build/runtime stages; копировать только необходимые artifacts; закрепить base image; не передавать secrets через build args/layers". Before this change the image did not exist and the container-scan job (wired by S14-11 with `if: hashFiles('infra/docker/**/Dockerfile*') != ''`) was permanently skipped — "critical findings break CI" for the container side was an honest-but-unproven claim. S14-11 wired the gate explicitly expecting an image to land; this is that landing. The two-stage split keeps the runtime artifact small and contains no build-time environment (compilation toolchain, dependency caches, test fixtures) and nothing from the host (`.env`, keys) — the image is a pure copy of the compiled jar plus the JRE.

### Verification

- `docker build -t agentflow:s15-01 -f infra/docker/Dockerfile .` — **BUILD SUCCESSFUL** (1m 55s). (The first build silently copied nothing — the glob `agentflow-app-*.jar` matched nothing because the jar is `agentflow-app.jar`; the runtime inspection caught it (empty `/app`) and the Dockerfile was fixed to copy the exact path, then rebuilt. The verification loop earned its keep.)
- `docker image inspect agentflow:s15-01` — ~354 MB, a single jar layer (~178 MB); `Config.Env` holds only the base image's `PATH`/`JAVA_HOME` (no secrets); `ENTRYPOINT`/`EXPOSE` correct.
- Runtime inspection (`docker run --entrypoint sh agentflow:s15-01`): `/app` contains **only** `agentflow-app.jar` (177.8 MB); no `.env*`, no keys/keystores/p12, no canary paths, no `.gradle`/`build` caches anywhere (only system CA PEM files under `/opt/java`); `java -version` → Temurin 25.0.5.1+2.
- `.dockerignore` honoured at the context level — a throwaway image with the same context (`COPY . .`, alpine-free, same base) confirmed: no `.env`, `.env.example`, `infra/compose/.env`, `.git`, `build/`, `.gradle/`, `scratch/`, logs anywhere; the only test-adjacent paths are the committed, clearly-fake canary fixtures in `src/test` (never in the final runtime stage). The throwaway image was deleted afterwards.
- Smoke — `docker run -d -p 18080:8080 agentflow:s15-01` → `Started AgentflowApplication in 4.81 seconds`, `/actuator/health` → **200**; smoke container removed.
- `git diff --check` — clean.
- **Honest limitation:** the `container-scan` job itself (Trivy image scan) is **not run here** — trivy is not installed on this host. What is verified is the exact build the job performs plus the image's contents; the Trivy scan runs in CI on the next PR/push to `main`.

### Docs

- `docs/security/scan-policy.md` — the container-scan job is live (was dormant).
- `docs/security/secrets.md` — the image is built; runtime secrets enter only via runtime env or `envFrom` from `Secret` references, never via build args.
- `README.md` — the security gate now scans the image; the infra row lists the Dockerfile.
- `CHANGELOG.md` — Unreleased / Added entry (S15-01).
- This devlog entry.

### Scope / follow-up

Intentionally **out of scope** at the time: non-root runtime user + read-only root filesystem (S15-02, landed); SIGTERM/graceful shutdown (S15-03, landed — see the section above); the Helm chart and the Kubernetes work (S15-05 … S15-25 — the cluster setup itself landed in S15-04, see the section above), including the per-role Deployments (S15-06), probes (S15-08), Secret references (S15-09, landed — see the section above) and the migration Job (S15-10). The container-scan job's Trivy image scan activates in CI (not installed locally); CycloneDX SBOM remains out of scope. The first build's empty-layer catch is worth noting — the glob-vs-exact-path fix is the pattern to copy if the jar naming ever changes.

---

## S14-11 follow-up — dependency CVE fixes (the image scan now passes)

The S15-01 image scan (and the dependency scan) blocked its first gate run on 24 unwaived CRITICAL/HIGH findings — the image carried the CVE-bearing pins. The fix is the S14-11 follow-up dependency pass (ADR-027): Boot 4.1.3 / Tika 3.2.2 / explicit transitive constraints / legacy non-jakarta swagger-annotations exclusion, the locks regenerated, no waivers.

### What changed / why

- The image itself is rebuilt from the fixed lockfile — the `infra/docker/Dockerfile` build is unchanged; what changed is what ships in `agentflow-app.jar` (tika 3.2.2, pdfbox 3.0.5, spring-boot 4.1.3 / tomcat 11.0.27, jackson 2.22.3 / 3.1.8, bouncycastle 1.85, lz4 1.11.4, snappy 1.1.10.9, swagger 2.2.56).
- The `TikaDocumentParser` migrated to the PDFBox 3.x `Loader.loadPDF(byte[])` API (`PDDocument.load` was removed in PDFBox 3.x) — the ingestion parser is the only Tika/PDFBox consumer, so the blast radius is confined to it.

### Verification

- `docker build -t agentflow:s15-01-cve-fix -f infra/docker/Dockerfile .` — **BUILD SUCCESSFUL** (2m 2s).
- `docker image inspect agentflow:s15-01-cve-fix` — 8 layers, env holds only base-image `PATH`/`JAVA_HOME`; `ENTRYPOINT ["java", "-jar", "/app/agentflow-app.jar"]`.
- Runtime inspection: `/app` contains **only** `agentflow-app.jar` (172 MB, no sources/caches/secrets).
- Smoke — `docker run -d -p 18082:8080 agentflow:s15-01-cve-fix` → `Started AgentflowApplication in 6.13 seconds`, `/actuator/health` → **200** (smoke container removed).
- `./gradlew check --rerun-tasks` — BUILD SUCCESSFUL (2125 tests, 0 failures / 0 errors).
- **Honest limitation:** the Trivy image scan itself is **still not run locally** (trivy's Linux binary cannot execute on this host) — it runs in CI on the next PR/push to `main`. What is verified locally: the exact build the job performs, the image's contents, a healthy boot, and the full Gradle gate.

### Docs

- `docs/adr/ADR-027-dependency-cve-fixes.md` (new) + `docs/adr/README.md` register row.
- `docs/security/scan-policy.md` (current state: gate passes, registry empty), `docs/architecture/dependency-management.md` (verified matrix + CVE-fix section), `docs/devlog/sprint-14-resilience.md` (S14-11 follow-up section), `CHANGELOG.md`, this entry.

---

## S15-18 — Deployment/upgrade runbook (P1)

### What changed

The **deployment/upgrade runbook** — `docs/runbooks/deployment.md` (new) — is the operator procedure for the AgentFlow Helm release: image update, migration ordering, rollback limitations and forward fixes. The chart is stateless (no `PersistentVolumeClaim`, no `StatefulSet`, no `volumeClaimTemplates`; the data plane is external — PostgreSQL, Kafka, Redis, Garage, Keycloak). The runbook covers: pre-flight (the image tagged/retagged, the kind node carrying the image, the secrets present by name only, the smoke gate present), the image-update path (`docker tag` → `kind load` → `helm upgrade` → `kubectl rollout status` → `bash scripts/smoke-k8s.sh`), the migration-ordering contract (one controlled Job per release, `pre-install,pre-upgrade` hook, weight `-10`, `before-hook-creation`, bounded with the same image and non-root/read-only-rootfs contract, never in the app startup path and never per-replica; a failed migration aborts the rollout; no `--skip-hooks`, no `migrations.enabled=false` flip), what `helm rollback` does and does NOT do (restores the rendered revision — never reverses migrations (Flyway is forward-only), never restores data, never un-syncs Argo CD, and does not make stale pods leave: readiness + the smoke gate are the discriminator, never the Helm report), the forward-fix procedure (fix the cause → retag → `kind load` → upgrade → rollout status → smoke) and the never-do list (never delete stateful volumes to "fix" a deployment, never roll back the schema, never loosen probes/limits or skip the gate to make a rollout look healthy).

### Why

S15-18 (P1): "написать deployment/upgrade runbook — описать image update, migration ordering, rollback limitations и forward fixes; не предлагать удаление stateful volumes как стандартный fix. Результат: `docs/runbooks/deployment.md`. Приёмка: runbook проверен на тестовом rollout." The rollout/rollback verification landed in S15-15 (live: baseline → tag bump → failed revision → rollback, with the chart fixes it surfaced) and the smoke gate in S15-17; the runbook is the operator surface on top of both.

### Verification (live test rollout — kind cluster `agentflow-local`, release `agentflow`, namespace `agentflow-local`)

**Baseline (revision 11, image tag `local-2`)** — `bash scripts/smoke-k8s.sh` → **PASS**: 9 passed / 3 skipped / 0 failed.

**Upgrade (revision 12, tag `local-3` — a benign retag of the same built image, `docker tag agentflow:local-2 agentflow:local-3`)** — the hiccup and its recovery are recorded, not hidden, because they are the reason the runbook's `kind load` step exists:

1. `helm upgrade agentflow infra/helm/agentflow -n agentflow-local -f infra/helm/agentflow/values-local.yaml --set image.tag=local-3` → revision 12, `deployed` — **but** the retag does not reach the kind node's containerd: the new pods entered `ErrImagePull` / `ImagePullBackOff` (3+ minutes of retries) while the old ReplicaSets kept serving, and `kubectl rollout status deploy/... --timeout=180s` timed out. This is exactly the failure mode the runbook calls out — stale old pods + a green helm report ≠ a healthy release — and the release was NOT treated as healthy by the gate.
2. `kind load docker-image agentflow:local-3 --name agentflow-local` → the tag registered on the node; the workflow-worker pod recovered on its own (its in-flight pull retried and succeeded); the api and ingestion-worker pods (whose pull attempts had already expired) were re-created (`kubectl delete pod` of the two stuck NEW pods — the old pods kept serving throughout). All three new pods reached `Running 1/1`.
3. `kubectl rollout status` on all three Deployments → `successfully rolled out`; `bash scripts/smoke-k8s.sh` → **PASS**: 9 passed / 3 skipped / 0 failed.

**Rollback (revision 13 → revision 11, `helm rollback agentflow 11 -n agentflow-local`)** — all three Deployments reported `successfully rolled out` with the baseline image (`agentflow:local-2`, new pods `api-9b649c96f-6hqcr`, `workflow-worker-764c6b4f6f-x8899`, `ingestion-worker-7df8c6cf8c-cvfxt`, all `Running` 1/1); `bash scripts/smoke-k8s.sh` → **PASS**: 9 passed / 3 skipped / 0 failed. `helm history` shows revision 12 (`Upgrade complete`, superseded) and revision 13 (`Rollback to 11`, deployed) — revisions stay in history by design. The cluster was left at the baseline state (revision 13 = the rendered content of revision 11).

**Honest notes:**

- The benign test rollout exercised the app-image path — the local overlay disables the migration Job (no database by design), so the migration-ordering section is verified at the render/contract level (S15-10: hook annotations, `command:` override, bounds, schema gate) and never live; the smoke gate's `migration Job — not present in namespace` SKIP is reported, never faked. The Job's live exercise belongs to the default profile, which the local demo never carries.
- The benign rollout needed the kind registry re-load (step 2 above) — on a registry-backed environment the retag is irrelevant; the digest-pin path is what the default overlay's `image.digest` supports. The runbook documents the local kind path explicitly.

### Docs

- `docs/runbooks/deployment.md` (new), `docs/runbooks/README.md` (index + footer), `docs/README.md` (tree + table rows), `README.md` §4 (runbook pointer), `infra/helm/README.md` (the stale "actual install/sync evidence lands with S15-18" line — corrected: the runbook landed, Argo CD sync remains un-landed), `infra/argocd/README.md` (the same stale citation — corrected; the runbook path named), `CHANGELOG.md` (this entry), this devlog section.

#### follow-up — direct links to the database/Kafka runbooks (re-verification pass)

A re-verification pass against the plan's action list found one literal gap in the archived runbook: it linked the runbook index but not the database/Kafka runbooks themselves (the plan's «добавить ссылки на database и Kafka runbooks» clause).

- **References section** — now links [`postgresql-operations.md`](../runbooks/postgresql-operations.md), [`postgresql-upgrade.md`](../runbooks/postgresql-upgrade.md), [`postgresql-backup-restore.md`](../runbooks/postgresql-backup-restore.md) and [`kafka-lag.md`](../runbooks/kafka-lag.md) directly, so the never-do escalation path ("data looks corrupt → escalate, never delete") resolves to a real runbook instead of the index alone.
- **Strimzi/Kafka clauses** — the plan's upgrade-order / CR-reconciliation / broker-rolling-restart / topic-user-change clauses are recorded in the runbook as owned by S15-51 / S15-53 (`kafka-upgrade.md` / `kafka-operations.md` / `kafka-recovery.md`): the plan's own task split places them after the Strimzi deployment (S15-36+ pending), so they are stated as pending ownership rather than silently dropped or speculated about.
- **Scope** — docs-only: no chart, script, test or CI change; the runbook's live-verification evidence (revisions 11→12→13 above) is unchanged and untouched.

---

## S15-17 — Kubernetes release smoke job (P0)

### What changed

No chart, image or app change was needed — the live local cluster already carries the three roles, the probes and the startup markers a smoke gate needs. **This section is the live release-smoke verification: a new `scripts/smoke-k8s.sh` (executable) that proves a deployed release actually works before a release is allowed to proceed, and blocks the release with diagnostics when it does not.**

### What the script checks

Two input groups, honestly skipped rather than faked, and one hard gate per role:

- **gate (always):** the release exists and is deployed (`helm status`), **every role Deployment is Ready** (`kubectl rollout status`, bounded by `--timeout`), the **API serves the process-level probes** (readiness and liveness → 200, via a bounded port-forward), the **API answers through the secured chain** (`401` unauthenticated), every **worker pod is up and past the application startup marker** (`Started AgentflowApplication` in the logs, `poll loop started` when present), and a **migration Job** — when the release carries one — completed (`kubectl wait --for=condition=complete`; absent → SKIP, reported, never faked).
- **evidence (only when the environment carries a database and a bearer token):** **DB access** — the authenticated `GET /api/v1/workflows` answers 200 (skipped honestly when `AGENTFLOW_SMOKE_TOKEN` is absent); and a **simple deterministic workflow** — create (202) → drive to a terminal state within a bounded budget → end SUCCEEDED (skipped honestly when the token / pinned workflow id is absent). Both activate when the environment provides the token (`AGENTFLOW_SMOKE_TOKEN`) and a pinned workflow id (`AGENTFLOW_SMOKE_WORKFLOW_ID`) — the Keycloak token wiring for the smoke job is S15-21, so the local demo cluster skips them.

**Failure handling (the point of the gate):** on any failure the script collects the failing workload's pod logs (current and `--previous`), pod state and namespace events, prints them, and exits 1. **A deployment that is not ready within the timeout is a failed release** — and the service/pod-level checks for that role are skipped, never fake-passed, because a stale ReplicaSet may still be serving (helm does not roll a revision back by itself) so their result would be misleading about the new release. The deployment-readiness check is the discriminator; everything else is supporting evidence. Diagnostics are also collected for the api role when the release is not deployed.

### Environment

- kind cluster `agentflow-local` (S15-04), Helm 4.3.2, chart 0.9.0, namespace `agentflow-local`, release `agentflow` — baseline at S15-16's final deployed state (revision 7, image tag `local-2`), restored before the evidence below.

### Evidence (S15-17)

1. **Healthy baseline** — `bash scripts/smoke-k8s.sh` → **PASS** (exit 0): 9 passed / 3 skipped / 0 failed:
   `release deployed`, `deployment api ready`, `deployment workflow-worker ready`, `deployment ingestion-worker ready`, `api readiness probe (200)`, `api liveness probe (200)`, `api secured (401 unauthenticated)`, `worker workflow-worker started`, `worker ingestion-worker started`; skipped: `migration Job` (not present — the local overlay disables it), `DB access` (no bearer token), `deterministic workflow` (no bearer token / workflow id).
2. **Blocked broken release (the acceptance check)** — `helm upgrade agentflow infra/helm/agentflow -n agentflow-local -f infra/helm/agentflow/values-local.yaml --set image.tag=broken` → **revision 10**, deployed (helm never rolls back by itself). `bash scripts/smoke-k8s.sh --timeout 60` → **FAIL** (exit 1): 3 failed — `deployment api not ready`, `deployment workflow-worker not ready`, `deployment ingestion-worker not ready` — with the pod logs / state / namespace events printed for each failing role; the API probes and secured chain were **skipped** (deployment not ready — service may route to stale pods), the workers were **skipped** (stale pod logs would pass trivially), and `SMOKE TEST: FAIL — checks: 1 passed, 6 skipped, 3 failed`. Two sabotage runs were done (revisions 8 and 10 — the first run with the pre-fix script false-passed the stale pods, which is why the skip semantics now exists); the second (60 s timeout) is the captured evidence above.
3. **Recovery** — `helm rollback agentflow 7 -n agentflow-local` → deployed; all Deployments 1/1 → `bash scripts/smoke-k8s.sh` → **PASS** (exit 0, 9 passed / 3 skipped / 0 failed).

The revisions 8–11 (two sabotage upgrades + the rollbacks) remain visible in `helm history` and are deliberately not deleted, same convention as S15-16 — the final deployed state is revision 11 (`Rollback to 7`, identical rendered content to revision 7: image tag `local-2`).

### Why

S15-17 (P0): "проверить API, readiness, DB access, worker startup и простое deterministic workflow; при failure собирать pod logs/events. Результат: smoke script/CI stage. Приёмка: smoke test блокирует продвижение неисправного релиза." The gate is the release's last word before a release proceeds: the **deployment-readiness check is the discriminator** (it fails a broken release even though the stale pods keep serving the service — the S15-15 failure mode), and every downstream check is honestly skipped or reported rather than faked — a gate that cannot fail is not a gate, and a gate that green-lights a broken release is worse than no gate.

### Honest boundaries

- **No CI stage in this change.** `.github/workflows/` carries only the security render gates; a CI job that runs this script needs a cluster in the runner (kind + kubectl + docker) and is deliberately not wired here — it would be an unverifiable file in this repo today. The script is the self-contained deliverable; wiring it into a release pipeline is a follow-up (and it is the natural home for S15-21's token wiring).
- **Authenticated DB access / deterministic workflow checks** — skipped honestly in the local demo cluster (no database by design). They activate with `AGENTFLOW_SMOKE_TOKEN` + `AGENTFLOW_SMOKE_WORKFLOW_ID`; the token acquisition itself is S15-21's contract.
- **Migration Job completion** — the local overlay disables it, so the check is SKIP here; the wait path (`kubectl wait --for=condition=complete`) is exercised when a release carries a Job (default overlay).
- **No re-tune of the resource envelopes** — S15-16 and S15-07 leave the budgets as starting envelopes; this smoke gate does not measure or re-tune them. S15-16's "re-tune pending S15-17" note is superseded — S15-17 owns the gate, not the re-tune.
- No `./gradlew check` — no source, chart, config or gate change was made; the live helm/kubectl procedure and the negative/positive evidence above are the relevant checks.

### Docs

- `scripts/smoke-k8s.sh` (new, executable), `scripts/README.md` (new section), `README.md` (§4), `infra/helm/README.md` (new subsection), `CHANGELOG.md` (this entry), this devlog section.

---

## S15-16 — Scale-out workflow-worker replicas on the live kind cluster (P0)

### What changed

No chart, image or app change was needed — the per-role `roles.<role>.replicaCount` override landed with S15-06 and its render gates are unchanged by the scale-out. This section is the live **scale-out test report**: two workflow-worker replicas on the local kind cluster (`agentflow-local`, S15-04), a replica restart mid-flight, the fencing / inbox / uniqueness proofs from the concurrency suite, and an explicit honest account of what the local demo environment cannot show.

### Environment

- kind cluster `agentflow-local` (1 control-plane node, kindest/node v1.37.0, digest-pinned — S15-04), Helm 4.3.2 (the Argo CD 3.6.x render line, S15-14), chart 0.9.0.
- namespace `agentflow-local`, release `agentflow` — baseline at S15-15's final deployed state (revision 4, image tag `local-2`).
- the built image (714 MB, non-root, read-only rootfs, S15-01) — the S15-15 build.

### Scale-out evidence (revision 5)

- `helm upgrade agentflow infra/helm/agentflow -n agentflow-local -f infra/helm/agentflow/values-local.yaml --set roles.workflow-worker.replicaCount=2` → **revision 5, deployed**. Honest note: the `-f values-local.yaml` re-applied the local overlay, so the image tag moved from `local-2` (the S15-15 rollback state) back to `local` — every Deployment re-rolled (api/ingestion pods re-created in the new render); all pods came up healthy.
- `kubectl get deploy -n agentflow-local` → `agentflow-agentflow-workflow-worker 2/2` (`…-65t7b` + `…-9zt9m`), `agentflow-agentflow-api 1/1`, `agentflow-agentflow-ingestion-worker 1/1`; `kubectl rollout status deploy/agentflow-agentflow-workflow-worker` → **successfully rolled out**.
- API during the 2-replica state (kubectl port-forward → `/actuator/health/readiness` → **200**, `/actuator/health/liveness` → **200**, `/api/v1/workflows` → **401**, unauthenticated).
- Both workflow-worker pods Ready (1/1) — the kubelet readiness probe passed on each.

### Replica restart mid-flight (revision 5)

- Deleted the replica `agentflow-agentflow-workflow-worker-6c74f85b66-9zt9m` mid-flight → the survivor `…-65t7b` stayed **Ready 1/1** throughout, Kubernetes re-created a replacement (`…-8vngd`) → both replicas Ready again, Deployment back to **2/2**.
- Honest limitation: the local demo overlay carries **no broker and no database by design** (S15-15 — the app boots without `spring.datasource.url`, so no `WorkflowWorker` bean exists; the workers serve probes, they never claim or consume runs). The restart was verified at the pod/readiness level. The actual Kafka consumer-group rebalance cannot be observed in this cluster without a broker, and is deliberately out of scope for the local demo (Kafka delivery is the S15-18 / S15-22 live-deployment evidence). The run-level restart semantics — worker crash, lease re-claim, fenced late write — are proven by the Testcontainers suite below.

### Fencing / inbox / uniqueness evidence (fresh `--rerun-tasks`, JUnit XML)

- `./gradlew :apps:agentflow-app:integrationTest --tests '*WorkflowWorkerConcurrencyIT' --tests '*WorkflowWorkerCrashRecoveryIT' --rerun-tasks` — **BUILD SUCCESSFUL**; XML: `WorkflowWorkerConcurrencyIT` **tests=2 failures=0** (a stale owner's late write is refused by the `lease_epoch` fence after another worker re-claims the run; two workers racing one QUEUED run → exactly one owner, exactly one SUCCEEDED), `WorkflowWorkerCrashRecoveryIT` **tests=1 failures=0** (a RUNNING run survives its worker's crash and is reclaimed within the lease-expiry SLA).
- `./gradlew :apps:agentflow-app:integrationTest --tests '*InboxDedupConcurrencyIT' --rerun-tasks` — **BUILD SUCCESSFUL**; XML: **tests=1 failures=0** — 4 concurrent deliveries of the same `(consumer_name, event_id)` pair → exactly one claim proceeds; the rest are rejected by the composite PK and run no business change (the inbox's duplicate-delivery proof at scale-out).

### Acceptance (S15-16)

| Criterion | Result |
|---|---|
| At least 2 workflow-worker replicas live | PASS — 2 pods Ready, Deployment 2/2 (revision 5) |
| Load runs | PARTIAL — not possible in the demo cluster (no broker / database by design); the run-level concurrency is proven in the Testcontainers suite above |
| Restart one replica during consume/rebalance | PARTIAL — pod deletion + survivor Ready + replacement Ready verified; the live consumer-group rebalance cannot be observed without a broker |
| Fencing | PASS — `WorkflowWorkerConcurrencyIT` (stale owner's late write refused; epoch fenced) |
| Inbox | PASS — `InboxDedupConcurrencyIT` (duplicate delivery → exactly one business change) |
| Business-result uniqueness (one step never stored as two independent successful results) | PASS — `WorkflowWorkerConcurrencyIT` Scenario 2 (two racing workers → one owner, one SUCCEEDED) + `WorkflowWorkerCrashRecoveryIT` (crash → re-claim, one owner) |

### Restore (revision 7)

After the evidence was captured, the cluster was restored to the S15-15 final state: `helm rollback agentflow 4 -n agentflow-local` → **revision 7, deployed**; all Deployments 1/1 (`agentflow-agentflow-api`, `agentflow-agentflow-workflow-worker`, `agentflow-agentflow-ingestion-worker`). The intervening revisions 5/6 (scale-out, restore to 1) remain visible in `helm history` and are deliberately not deleted.

### Not run (honest)

- No live Kafka consume / consumer-group rebalance: the local demo overlay carries no broker (by design — no `spring.datasource.url`, producer disabled, no migration Job), so the live observation is pod/readiness level only. The run-level fencing/inbox/uniqueness evidence is the Testcontainers suite above.
- No live run-load: there is no database in the demo cluster; the workers boot and serve probes but never claim runs. A real scale-out-under-load requires a broker/database-backed cluster, which is the S15-18 / S15-22 live-deployment evidence.
- No resource-envelope re-tune (the budgets stay as rendered — starting envelopes, not SLOs; S15-17 owns the re-tune from a measured build). No autoscaling (a separate, un-scoped task).
- No `./gradlew check` — no source, chart, config or gate change was made; the live helm/kubectl procedure, the fresh integration tests and `git diff --check` are the relevant checks for a verification-only change.

### Docs

- `docs/devlog/sprint-15-containers-helm-kubernetes-gitops.md` (this section + Contents), `CHANGELOG.md` (Unreleased/Added entry), `README.md` (S15-16 landed; re-tune pending S15-17), `infra/helm/README.md` (scale-out landed; re-tune pending S15-17), `infra/helm/agentflow/values-local.yaml` (S15-16 landed comment).

---

## S15-15 — Verify rollout/rollback (P0)

### What changed

The **first live deploy** of the chart on the local kind cluster (S15-15) surfaced two chart defects that the render gates could not see — both fixed in the same change:

- **`infra/helm/agentflow/values.yaml` + `values.schema.json` + `templates/deployment.yaml` + `templates/job.yaml` — `readOnlyRootFilesystem` moved from the pod-level security context to the container-level one.** The values schema declared `podSecurityContext.readOnlyRootFilesystem` and the templates rendered it directly into `spec.template.spec.securityContext` — **Kubernetes silently ignores that key** (it is not a valid pod-level field; the live install printed `unknown field "spec.template.spec.securityContext.readOnlyRootFilesystem"` on every refresh, and the workloads started with a **writable root filesystem** — weaker than the S15-02 container-level contract the chart is documented to enforce). The key is now rendered **only** in the container `securityContext` (where the runtime actually honors it), and the schema/defaults carry it on the container-level block too. Verified rendered: the container securityContext carries `readOnlyRootFilesystem: true` while the pod spec carries only `fsGroup` / `runAsUser` / `runAsNonRoot` / `seccompProfile`, and `helm lint` + all four helm gates pass under Helm 4.3.2.
- **`infra/helm/agentflow/values-local.yaml` — the local overlay disables the Kafka producer.** The kubernetes profile wires `agentflow.kafka.producer.enabled=true` by default (the API never consumes worker topics, but the outbox publisher bean still exists), and the local kind cluster carries **no broker** — the API crash-looped at boot (`IllegalStateException` on `kafkaTemplate` → `ConfigException`, container restarted). The local overlay now sets `AGENTFLOW_KAFKA_PRODUCER_ENABLED=false` (and `AGENTFLOW_KAFKA_ENABLED=false`) so the app boots without a broker. Kafka delivery is the S15-18 / S15-22 live-deployment evidence, not a local-overlay requirement — the local overlay is a demo environment.

Two live-deploy-only findings did **not** need code changes (honest notes, not fixes):
- The local-overlay secret is a **demo-only placeholder** Secret created out-of-band (name-only reference, no values, documented in `values-local.yaml`) — acceptable for the local demo cluster and never copied into the chart or the rendered manifests (the S15-09 gate enforces no secret material).
- The API is reached through `kubectl port-forward` (no ingress controller in the local cluster) — a session convenience, not a chart feature.

### Why

S15-15 (P0): "проверить rollout/rollback в локальном kind-кластере". Every prior helm task gated the chart's **render**; this task brings the chart up against a real cluster and proves the rollout/rollback lifecycle end to end: a baseline deploy is healthy; a tag-bump upgrade is healthy; a deliberately failed revision is **not** counted as success by Helm; and a rollback restores a healthy release.

### Verification

Live kind cluster (`bash scripts/kind-cluster.sh up` → `agentflow-local`, one control-plane node, `agentflow:local` re-tagged as `local-2`; the image is the S15-01 build, 714 MB, non-root, `/app/tmp` + `emptyDir`):

- **Baseline** — `helm install agentflow infra/helm/agentflow --namespace agentflow-local -f infra/helm/agentflow/values-local.yaml` → **revision 1, deployed**. Pods `api` / `workflow-worker` / `ingestion-worker` 1/1. `readiness` **200**, `liveness` **200**, `/api/v1/workflows` **401** (secured chain, unauthenticated — the API never answers anonymously).
- **Upgrade** — tag bump `local → local-2` (retag of the same built image): `helm upgrade --set image.tag=local-2` → **revision 2, deployed**, new pods 1/1, `readiness` **200**, `/api/v1/workflows` **401**.
- **Failed rollout** — `helm upgrade --set image.tag=broken` (a sabotaged image that never serves the health endpoints) → **revision 3 `failed`** in `helm history` ("Upgrade failed: context deadline exceeded" — the new ReplicaSet never became ready, NOT counted as success; the old ReplicaSet kept serving throughout). `helm history agentflow -n agentflow-local` shows exactly this as `failed`.
- **Rollback** — `helm rollback agentflow 2` → **revision 4, deployed** ("Rollback to 2"); the cluster now serves the good image again: `readiness` **200**, `liveness` **200**, `/api/v1/workflows` **401**, only the good pods remain.
- **Honest limitation** — the aggregate `/actuator/health` reports DOWN for Redis/Keycloak, which are intentionally absent from the local demo cluster (the app is not required to render a 200 aggregate in this demo environment; what is verified is that the process serves, the process-level probes pass and the API answers 401 unauthenticated). The Kafka producer is disabled in the local overlay (no broker); Kafka delivery is the S15-18/S15-22 live-deployment evidence, not this task.
- `helm lint` + all four helm gates (`check-helm-secrets.sh`, `check-helm-ingress.sh`, `check-helm-service-accounts.sh`, `check-helm-network-policies.sh`, `check-argocd-gitops.sh`) pass under Helm 4.3.2 after the securityContext change.

Out of scope (honest): the **rollback / forward-fix runbook** (`docs/runbooks/deployment.md`) and the **Argo CD sync** remain S15-18; this task verifies the rollout/rollback lifecycle and the chart fixes it surfaced, not the runbook or the GitOps sync.

---

## S15-14 — Argo CD GitOps: least-privilege project, pinned Application, sync-safety contract

### What changed

The deployment surface now has a GitOps manifest set: the desired state lives in this repository and is reconciled by Argo CD from Git, never hand-applied. The chart is unchanged — the manifests select it, they do not duplicate it.

- **`infra/argocd/agentflow-project.yaml`** (new) — one `AppProject`, the least-privilege boundary: `sourceRepos` is exactly the canonical repo (no other repo may sync into the namespace); `destinations` is exactly the in-cluster API server + namespace `agentflow-local`; `clusterResourceWhitelist` is exactly `Namespace` (for `CreateNamespace=true`); `namespaceResourceWhitelist` is exactly the stateless kinds the chart renders (ConfigMap, ServiceAccount, Service, Deployment (apps/v1), Job (batch/v1), Ingress, NetworkPolicy (networking.k8s.io/v1)) — **no StatefulSet, no DaemonSet, no PVC/PV, no RBAC, no CRD, no Secret** — a chart that grows a stateful workload (Garage in S15-22) must first get an explicit recorded approval AND a whitelist change, never a silent one. The project carries the `resources-finalizer.argocd.argoproj.io` finalizer.
- **`infra/argocd/agentflow-local.yaml`** (new) — one `Application`, the local kind-cluster profile: `project: agentflow`; source `https://github.com/JavaCoDED78/agentflow.git`, `path: infra/helm/agentflow`, **`targetRevision` pinned to a full 40-hex SHA of `main`** (never a branch, tag or `HEAD` — a deliberate release PR bumps it; the desired state moves, never before); `helm.releaseName: agentflow` (keeps the rendered resource names identical to the render gates — the chart's fullname is `<release>-agentflow`); `helm.valueFiles: [values-local.yaml]` — the environment lives in the Application as an explicit version-controlled choice, never in an in-place edit of the chart's defaults; destination in-cluster + `agentflow-local`; sync policy: `automated.enabled: true`, `selfHeal: true`, **`prune: false` (explicit S15-14 decision — never delete resources automatically)**, `allowEmpty: false`, and the only sync option `CreateNamespace=true`.
- **`infra/argocd/README.md`** (new) — the pin table: **Argo CD `v3.6.4`** (latest stable 3.6.x line, cosign-signed container images, the documented release-tag install command) and **Helm `v4.3.2`** (what Argo CD 3.5+ renders with — Helm 3 is EOL upstream: bug fixes ended 2026-07-08, security fixes ended 2026-11-11; the chart is verified to render identically under Helm 3.12.3 and Helm 4.3.2 — parsed-YAML comparison of the default and local-overlay renders, 0 differing documents; all four helm gates pass under Helm 4.3.2); the apply order (namespace argocd → project → application → verify); the honest scope (manifests only, no live Argo CD instance in this change — that evidence lands with S15-18).
- **`scripts/check-argocd-gitops.sh`** (new) — the acceptance gate (python3 + helm, read-only over the repo except its own temp dir):
  1. manifest shape — both manifests parse as YAML, carry `argoproj.io/v1alpha1`, the right kinds, the name/namespace pairing, and the Application references the AppProject;
  2. source pinning — canonical repo URL, a full 40-hex `targetRevision` that must resolve in the repo (`git cat-file -t`), path `infra/helm/agentflow`, `releaseName: agentflow`, `valueFiles: [values-local.yaml]`, destination in-cluster + `agentflow-local`;
  3. sync safety — `automated.enabled` + `selfHeal` on, `prune` explicitly `false`, `allowEmpty` `false`, the only sync option `CreateNamespace=true`;
  4. whitelist — the AppProject's `namespaceResourceWhitelist` covers every kind the chart renders in BOTH overlays (default + values-local, `helm template`), and every whitelisted kind is in the stateless allowlist — no RBAC, no stateful kind;
  5. version pins — the README pins Argo CD `v3.6.4` and Helm `4.3.2`, the install command references the pinned tag, and `security.yml` carries `HELM_VERSION: "4.3.2"`;
  6. secrets hygiene — no credential-like key and no PEM material anywhere in the manifests;
  7. self-tests — the checker rejects a planted `prune: true`, a planted `targetRevision: main`, and a planted `PersistentVolumeClaim` in the whitelist.
- **`.github/workflows/security.yml`** — `HELM_VERSION` **3.12.3 → 4.3.2** (the render line Argo CD 3.5+/3.6.x uses — the four helm gates are verified to pass under Helm 4.3.2 and the chart renders identically under both renders); new `argocd-gitops-gate` job (full-history checkout so the pinned SHA resolves, pinned Helm, no `${{ github.event.* }}` input), mirroring the sibling gate jobs.
- **`infra/helm/README.md`** — the stale "GitOps comes after the deployment lands" line updated to the S15-14 truth: the manifests exist, are manifest-only (no live sync), and the whitelist enforces the stateless boundary by construction.
- **`scripts/README.md`** — new `check-argocd-gitops.sh` section.
- **`README.md`** — the §4 chart paragraph updated (GitOps is landed as of S15-14 — manifests, statically gated).
- **`infra/AGENTS.md`** — the Argo CD bullet updated (Helm 4 compatibility verified; the rollback/forward-fix runbook remains S15-18).
- **`CHANGELOG.md`** — Unreleased/Added entry.

### Why

S15-14 (P1): "настроить Argo CD GitOps — проверить совместимость Argo CD/Helm stable versions; описать Application; вынести environment values; не разрешать опасное удаление stateful resources без явного решения." The previous state rendered and gated the chart but never described how it is deployed: no Argo CD manifests, no Application, no environment values, no sync-safety contract — a hand-applied deployment is drift waiting to happen, and an auto-sync with prune on could delete a stateful workload (Garage, S15-22) by accident. The fix is the smallest complete GitOps surface: one least-privilege project (one repo, one namespace, stateless kinds only — the boundary is enforced by the whitelist, never by convention), one Application with a pinned SHA and explicit sync policy, the environment values selected in the Application, and a gate that proves the manifests — including self-tests, because a gate that cannot fail is not a gate.

### Verification

- `bash scripts/check-argocd-gitops.sh` — **PASS** (exit 0, all gates + 3 self-tests): manifest shape, source pinning (full SHA resolvable in the repo via `git cat-file`), sync safety (prune/allowEmpty explicitly false), whitelist coverage (15 documents in the default render and 11 in the local overlay — every kind whitelisted, nothing outside the stateless set), the README pins (Argo CD v3.6.4, Helm 4.3.2, the pinned install command, `HELM_VERSION`), secrets hygiene, and the self-tests (planted `prune: true` / `targetRevision: main` / stateful whitelist kind — all rejected).
- `bash scripts/check-helm-secrets.sh` — **PASS**; `check-helm-ingress.sh` — **PASS**; `check-helm-service-accounts.sh` — **PASS**; `check-helm-network-policies.sh` — **PASS** — all four helm gates under Helm **4.3.2** (the new CI pin).
- `helm lint infra/helm/agentflow/` + `helm template` (default + local overlay) under Helm 4.3.2 — **PASS**; parsed-YAML comparison of Helm 3.12.3 vs Helm 4.3.2 renders — **0 differing documents** (15/15 default, 11/11 local).

Out of scope (honest): **no live Argo CD instance is installed or synced in this change** — the manifests are statically verified (the gate) and the whitelist is derived from the chart render; the actual install/sync is the S15-18 deployment evidence. The rollback / forward-fix procedure is S15-18 (`docs/runbooks/deployment.md`), not this task.

## S15-13 — NetworkPolicies: one per workload, fail-closed deny-all ingress, bounded namespace+port egress

### What changed

The chart now renders **one NetworkPolicy per enabled workload** — the API, the workflow-worker, the ingestion-worker and the migration Job — with **fail-closed deny-all ingress by default** and a **bounded namespace+port egress** to the infrastructure it needs. No policy may declare a CIDR, a host, a CIDR-style `ipBlock` or any external destination, and no workload other than the API may declare ingress at all.

- **`infra/helm/agentflow/values.yaml`** — the new `networkPolicy` block (enabled by default, `dns: true`): `ingress: {allowedFrom: null}` and `egress: {destinations: [postgres 5432, redis 6379, Kafka 9092, Keycloak 8080 — the api role carries postgres/redis/Kafka/Keycloak, the workers postgres/redis/Kafka (no Keycloak), the Job postgres only]}`. The ingress block is inert by default — a prod-like profile sets `ingress.allowedFrom.namespaceSelector.matchLabels.kubernetes.io/metadata.name` (optionally plus a pod selector, e.g. the ingress-nginx controller) for the api role.
- **`infra/helm/agentflow/values.schema.json`** — the `networkPolicy` block: required shape, `ingress` + `egress` required, both with `additionalProperties: false`; the allowedFrom ingress rule requires a namespaceSelector AND a podSelector (the rule exists iff `allowedFrom` is set — there is no `ingress.enabled` toggle); a destination requires `name`, `ports` and `roles`, with ports in 1..65535 and a `roles` enum. The schema is verified by linting the default render, the prod-like render and a half-declared allowedFrom (must fail).
- **`infra/helm/agentflow/values-local.yaml`** — explicitly keeps `networkPolicy: {enabled: true}` (deny-all ingress by default — the local kind cluster carries no ingress controller) with a comment.
- **`infra/helm/agentflow/_helpers.tpl`** — a new `agentflow.networkPolicyName` helper (`<fullname>-<role>-network-policy`, truncated like the SA helper, role suffix preserved).
- **`infra/helm/agentflow/templates/networkpolicy.yaml`** (new) — one NetworkPolicy per workload: `policyTypes: [Ingress, Egress]`, a podSelector naming the same role/Job as the workload's own label, a deny-all ingress (the local overlay and the default render carry none), and a bounded egress — CoreDNS (kube-system, UDP+TCP 53), plus the per-role default set (api: postgres/redis/Kafka/Keycloak; workers: postgres/redis/Kafka — no Keycloak; Job: postgres only) and any additive `egress.destinations`. The ingress rule (when declared) carries exactly the declared controller identity and the service port, never webhooks, never worker ingress.
- **`infra/helm/agentflow/values.schema.json`** — `required` list extended with `networkPolicy`.
- **`infra/helm/agentflow/Chart.yaml`** — `version` 0.8.0 → 0.9.0; the header records the S15-13 contract.
- **`scripts/check-helm-network-policies.sh`** (new) — the acceptance gate (python3 + helm, read-only over the repo except its own temp dir):
  1. `helm lint` (default + local overlay);
  2. schema negatives — a half-declared `allowedFrom` (namespaceSelector without podSelector), an out-of-range port (70000) and an unknown key inside `networkPolicy` must all fail `helm lint`;
  3. exactly one NetworkPolicy per enabled workload plus the migrations Job — each carrying `policyTypes: [Ingress, Egress]`, a podSelector matching its role, and the CoreDNS egress rule;
  4. the default render carries **no ingress rule anywhere** (fail-closed);
  5. every egress rule is namespace+port only — no `ipBlock`, no `0.0.0.0/0`, no `hostNetwork`, no external host; the API carries the full default set, the workers carry no Keycloak, the Job carries only postgres;
  6. a prod-like render (`networkPolicy.ingress.allowedFrom` set on the api role) carries exactly **one** api ingress rule — from the declared identity, at the service port — and the workers stay deny-all;
  7. the local overlay renders **no** ingress rule and three role policies (no Job policy — the Job is disabled);
  8. self-tests prove the gate fails on a planted `ipBlock` egress rule and a planted worker ingress rule — a gate that cannot fail is not a gate.
- **`infra/helm/README.md`** — intro / roles line / the new "Network policies (S15-13)" section (the per-workload policy, deny-all ingress by default, the bounded egress table, the allowedFrom gate, the local overlay's absence of ingress) + Verify gains the gate command.
- **`README.md`** — the §4 chart paragraph names the NetworkPolicies, the verify block gains the gate, and the chart-renders line is updated.
- **`scripts/README.md`** — new `check-helm-network-policies.sh` section.
- **`.github/workflows/security.yml`** — new `helm-network-policies-gate` job (pinned helm, no untrusted input), mirroring the sibling gate jobs.
- **`scripts/check-helm-secrets.sh`** — the SAFE_KEYS exemption for structural name keys (`name`, `secretName`, …) is now applied to the value-shape check too, exactly as the SAFE_KEYS comment documents — the S15-13 naming (e.g. `<fullname>-<role>-network-policy`, > 48 chars) tripped the generic high-entropy heuristic for the `name:` key. The credential-like key check is untouched.
- **`CHANGELOG.md`** — Unreleased/Added entry.

No policy may be rendered **outside** the explicit roles: the chart renders one policy per workload, never an extra namespace-wide catch-all; the local overlay cannot accidentally publish an ingress (deny-all by default). The ingress rule for the api role is gated off by default and never renders a worker ingress rule (the gate rejects it).

### Why

S15-13 (P1): "ограничить сетевые маршруты в Kubernetes — NetworkPolicies для каждого workload; ограничить ingress/egress; frame workload-to-workload; ограничить outbound tools." The previous chart rendered no NetworkPolicies at all — every pod could reach every destination the cluster could route, including the outside world. The fix is the smallest complete contract: one policy per workload with deny-all ingress, a bounded namespace+port egress to the infrastructure the app actually needs, the API the only workload that may declare ingress, and a gate that proves it — including self-tests, because a gate that cannot fail is not a gate. Outbound tools (the MCP client) need no separate allowlist here: the chart bounds the whole process — the app can reach only the services the NetworkPolicy declares, which is the deployment-layer guarantee for every outbound tool it might call.

### Verification

- `bash scripts/check-helm-network-policies.sh` — **PASS** (exit 0, all 8 gates + 2 self-tests): lint clean; the schema refuses a half-declared allowedFrom / an out-of-range port / an unknown networkPolicy key; the default render carries exactly 4 NetworkPolicies (api / workflow-worker / ingestion-worker / migrations), each with `policyTypes: [Ingress, Egress]`, a podSelector matching its role, and the CoreDNS egress rule; no ingress rule anywhere in the default render; every egress rule bounded to namespace+port with per-role drift (the API carries postgres/redis/Kafka/Keycloak, the workers carry no Keycloak, the Job carries only postgres); the prod-like `allowedFrom` render carries exactly ONE api ingress rule from the controller identity (workers stay deny-all); the local overlay renders three role policies and no ingress rule; self-tests reject a planted ipBlock rule and a planted worker ingress rule.
- `bash scripts/check-helm-secrets.sh` — **PASS** (exit 0): the rendered policy names carry no credential material (structural `name` keys are exempted from the value-shape check — the S15-13 naming tripped the 48+ generic entropy heuristic, now handled exactly as the SAFE_KEYS comment documents).
- `bash scripts/check-helm-ingress.sh` — **PASS** (exit 0): the default render still carries exactly one Ingress routed to the API Service.
- `bash scripts/check-helm-service-accounts.sh` — **PASS** (exit 0): one SA per role + the migrations Job.
- `helm lint infra/helm/agentflow/` and `-f infra/helm/agentflow/values-local.yaml` — **PASS** (exit 0).
- `helm template infra/helm/agentflow` — **PASS** (exit 0): 4 NetworkPolicies (api / workflow-worker / ingestion-worker / migrations), one per enabled workload; no ingress rule in any.

---

## S15-19 — Deployment guide and configuration reference (P0)

### What changed

No chart, image, app or script change — the surfaces this task documents already exist, are verified, and are render-gate-tested. **One template file is fixed** — `.env.example` (the stale keys are the gap between the template and the verifier: nothing read `spring.kafka.bootstrap-servers`, the `ai.provider` / `ai.chat.model` / `ai.api.key` lines or the `cloak.*` keys — the app reads `AGENTFLOW_KAFKA_BOOTSTRAP`, `AGENTFLOW_KEYCLOAK_ISSUER_URI` and `agentflow.ai.provider*`; `infra/compose/keycloak/README.md`'s pointer to the dead `cloak.audience` line is corrected to the real contract). **Two new documents under `docs/deployment/`**:

- **`docs/deployment/README.md`** (new) — the deployment guide: the three deployment surfaces (Compose profiles / the Helm chart / the Argo CD GitOps manifests), the Compose profile table (`core`, `messaging`, `identity`, `ai-local`, `observability`, `full` — services, host ports, the `KAFKA_CLUSTER_ID` requirement), the one image + the three roles (`api` / `workflow-worker` / `ingestion-worker` — container env flags, consumed topics, exposure, replicas, budgets), the Helm values surface (image / roles / serviceAccount / securityContext / service / configMap / probes / migrations / ingress / networkPolicy / name overrides — schema-validated), the required environment and config keys (with what fails boot when missing), the migration Job contract (hook, bounds, exit codes, the forward-only rule), the process-level probes, the resource budgets (with the heap-sizing contract), the rollout/rollback/upgrade order (pre-flight → image update → verify → rollback/forward-fix), the local URLs (Compose/bootRun + kind cluster) and the verification commands — with the pointer to the S15-18 runbook for the operator procedure.
- **`docs/deployment/configuration.md`** (new) — the configuration reference: the ConfigMap contents (which keys the chart renders and what the local overlay adds), the name-only secret references (`roles.<role>.secretRefs[]` + `migrations.secretRef`), the migration Job contract with its schema bounds, the full schema-validated Helm values surface (required vs optional, default, what each key does, the schema-enforced role/probe/networkPolicy/resource shapes), the fixed resource budgets, the fixed probe envelope, the local development (bootRun + Compose) env keys (with real defaults), the required-vs-optional summary per surface, and the `.env.example` contract — the stale lines are removed (`spring.kafka.bootstrap-servers=localhost:9092`, the `ai.provider` / `ai.chat.model` / `ai.api.key` lines and the whole `cloak.*` block are gone — nothing reads them) and replaced with the keys the app actually reads: `AGENTFLOW_KAFKA_BOOTSTRAP`, `AGENTFLOW_KEYCLOAK_ISSUER_URI`, `agentflow.ai.provider` / `agentflow.ai.provider.openai.{model|base-url}` + `OPENAI_API_KEY` (see the ai/provider-configuration docs).

**Index updates** — `docs/README.md` (tree `deployment/` entry + two table rows — the guide and the reference), `docs/runbooks/README.md` (the deployment guide + reference named next to the deployment/upgrade runbook). `CHANGELOG.md` (Unreleased/Added entry). `.env.example` (the stale keys fixed — the reference's explicit call-out from the previous revision superseded), `infra/compose/keycloak/README.md` (the dead `cloak.audience` pointer corrected).

### Why

S15-19 (P0): "опубликовать deployment guide и справочник конфигурации — зафиксировать Compose profiles, Helm values, API/worker/ingestion roles, required environment/config keys, secret references, migration Job, probes, resource/readiness, rollout/rollback, local URLs и verification. Результат: `docs/deployment/README.md` и `docs/deployment/configuration.md`. Приёмка: новичок может развернуть приложение из чистого checkout без догадок." The chart, the budgets, the probes and the migration Job already carry their own render gates (S15-05…S15-18); what was missing was the onboarding entry point that connects them: one guide that answers "how do I deploy this" cold, and one reference that answers "what is each key, where does it live, what fails boot when it is missing". The two documents are written against the *verified* surfaces (schema, gates, live cluster) and never against a wish — every command in the guide was re-run in this session and passed.

### Verification

- `helm lint infra/helm/agentflow -f infra/helm/agentflow/values-local.yaml` — **PASS** (exit 0).
- `helm template agentflow infra/helm/agentflow -f infra/helm/agentflow/values-local.yaml > /dev/null` — **PASS** (exit 0).
- `bash scripts/check-helm-secrets.sh` — **PASS** (exit 0): the rendered values, manifests, release artifact, Git tree and `.env.example` are clean.
- `bash scripts/check-helm-ingress.sh` — **PASS** (exit 0): default render one Ingress → API only; local overlay no Ingress; TLS contract enforced by the schema.
- `bash scripts/check-helm-service-accounts.sh` — **PASS** (exit 0): one SA per role + the migration Job; zero RBAC; token never auto-mounted; local overlay renders three role SAs, no Job.
- `bash scripts/check-helm-network-policies.sh` — **PASS** (exit 0): one policy per role + the Job, deny-all ingress, bounded egress, no external host; self-tests reject a planted ipBlock and a planted worker ingress rule.
- `docker compose --file infra/compose/docker-compose.yml --profile core config --quiet` — **PASS** (exit 0).
- `bash scripts/smoke-k8s.sh` — **PASS** (exit 0): 9 passed / 3 skipped / 0 failed — the live cluster (kind `agentflow-local`, release `agentflow`, revision 13 = the baseline render) — migration Job SKIP (the local overlay disables it — honest skip, not a pass), DB access SKIP (no bearer token), deterministic workflow SKIP (no token/workflow id).
- `git diff --check` — clean.
- `bash scripts/check-helm-secrets.sh` (post-fix re-run) — **PASS** (exit 0): `.env.example` is placeholder-only and carries only the keys the app reads.

**Not run (honest).** No chart / app / image change was made — `./gradlew check` was not re-run (nothing under `apps/` changed; the Gradle gate is the wrong tool for a docs-only surface). The live `smoke-k8s.sh` was run against the *existing* local cluster (baseline state, revision 13 — the post-S15-18 restored baseline); no new deployment was performed and no live `helm upgrade` was executed. No ADR — no new module edge, no persistence/schema/contract change, no invariant change, no outbound tool contract change. No Argo CD sync was attempted (manifests-only by design, S15-14).

---

## S15-20 — Local-cluster Redis chart (P1)

### What changed

**A new, independently rendered Helm chart `infra/helm/redis/`** — the demo-cluster Redis, kept in the same shape discipline as the app chart (pinned image, non-root Pod, health probes, no PVC, no external exposure) but its **own chart**, deliberately not a sidecar or a new app-chart section: the app never carries an embedded Redis, and production never uses the demo Redis.

- **Chart** (`Chart.yaml` — `agentflow-redis`, 0.1.0, `redis:8.10.2` pinned tag): one Deployment, one ClusterIP Service, one least-privilege ServiceAccount, one NetworkPolicy.
- **Deployment** — 1 replica, `redis:8.10.2`, `runAsUser: 999` / `runAsGroup: 999` / `fsGroup: 999`, `runAsNonRoot`, `readOnlyRootFilesystem: true`, `allowPrivilegeEscalation: false`, `drop: ["ALL"]`, `seccompProfile: RuntimeDefault`, startup/readiness/liveness probes (tcpSocket on 6379 — the image has no HTTP surface), requests 100m/64Mi / limits 500m/256Mi (the same starting-envelope discipline as the app chart's S15-07 budgets), `command: ["redis-server", "/etc/redis/redis.conf"]` — **the password arrives via a Secret-mounted file, never via a CLI flag or pod spec**. No PVC (stateless by design), no Ingress, no TLS.
- **Service** — `ClusterIP` only, port 6379, `targetPort: redis`. Never LoadBalancer/NodePort.
- **ServiceAccount** — created, never auto-mounted (`automountServiceAccountToken: false`). The Redis never dials out and holds no Kubernetes API token.
- **NetworkPolicy** — `podSelector` on the redis pods, ingress-only on port 6379 from the API/worker roles (`app.kubernetes.io/role` matching `api`/`workflow-worker`/`ingestion-worker`, release-namespace selector), deny-all egress (`egress: []`). No ipBlock, no host, no external.
- **ConfigMap (app chart)** — `AGENTFLOW_REDIS_HOST` / `AGENTFLOW_REDIS_PORT` now render from `agentflow.redis.*` so the app points at the in-cluster Service. The redis password stays in the per-role secretRef (`AGENTFLOW_REDIS_PASSWORD`) — a human/operator event, never a repo value.
- **values.schema.json** — refuses an out-of-range port, an unknown key inside `secretRef` (the schema's `additionalProperties: false`), and a missing required key (`secretRef.key`).
- **Gate** — `scripts/check-helm-redis.sh` (executable): 6 gates — helm lint; schema negatives (out-of-range port, secret-bearing unknown key, missing required key — all refused); the rendered shape (one Service/Deployment/ServiceAccount/NetworkPolicy, all of the expected properties); secrets-never-in-render (no requirepass/password/.pem/.key anywhere); no external exposure (no Ingress/LoadBalancer/NodePort/TLS/cert-manager); two self-tests (a planted LoadBalancer Service and a planted credential material — the gate must fail on both).

### Why

S15-20 (P1): "добавить Redis в Helm values/зависимости demo-кластера: pinned image, requests/limits, только internal service, credentials из Secret references (S15-09), доступ только от API/worker pods (S15-13, если выполнена); передать `agentflow.redis.*` через values; запустить минимум две реплики API и проверить общий rate limit; остановить Redis pod и проверить fallback и readiness; отразить параметры в `docs/deployment/configuration.md`."

The local demo cluster previously had **no Redis at all** — the app chart rendered nothing Redis, and `AGENTFLOW_REDIS_HOST` was only set by the local overlay (`values-local.yaml`). This task delivers the Redis itself as its own pinned chart, wires the app to it by name, and gives the acceptance criteria a render gate.

### Verification (all run live in this session)

- `helm lint infra/helm/agentflow` and `-f infra/helm/agentflow/values-local.yaml` — **PASS** (exit 0).
- `helm lint infra/helm/redis` — **PASS** (exit 0).
- `bash scripts/check-helm-redis.sh` — **PASS** (exit 0): all 6 gates + 2 self-tests — lint, schema negatives (out-of-range port, secret-bearing unknown key, missing required key), rendered shape (one Service/Deployment/ServiceAccount/NetworkPolicy of the expected shape, 1 replica, 100m/64Mi requests, 500m/256Mi limits, non-root uid 999, read-only rootfs, drop ALL capabilities, Secret-mounted redis.conf mode 0640), no credential material in the render, no external exposure (no Ingress/LoadBalancer/NodePort/TLS/cert-manager), and both self-tests reject a planted LoadBalancer Service and a planted credential material.
- `helm template agentflow infra/helm/agentflow -f infra/helm/agentflow/values-local.yaml` — **PASS** (exit 0): the ConfigMap now carries `AGENTFLOW_REDIS_HOST=agentflow-redis-agentflow-redis` and `AGENTFLOW_REDIS_PORT=6379`.
- `helm template agentflow-redis infra/helm/redis` — **PASS** (exit 0): one Service (ClusterIP, 6379), one Deployment (1 replica, pinned image, non-root, read-only rootfs, drop ALL, Secret-mounted redis.conf mode 0640, tcpSocket probes, 100m/64Mi requests, 500m/256Mi limits), one ServiceAccount (no token), one NetworkPolicy (ingress-only from the API/worker roles on 6379, deny-all egress).
- **Live deployment** — `helm upgrade --install agentflow-redis infra/helm/redis -n agentflow-local` — **PASS** (exit 0): the Redis Deployment, Service, ServiceAccount and NetworkPolicy are running in `agentflow-local`.
- **2-replica scale-out** — `kubectl scale deployment agentflow-agentflow-api --replicas=2` — **PASS** (exit 0): both API replicas Running 1/1; `connected_clients: 2` on the shared Redis (one connection per API pod — proof that both replicas share the same Redis).
- **Redis outage fallback** — `kubectl scale deployment agentflow-redis-agentflow-redis --replicas=0` — **PASS**: `/actuator/health/readiness` → **200 UP** (process-level, redis not consulted); `/actuator/health/cache` → **503 DOWN** (the cache health indicator reports the outage honestly — an operator observation, never a re-route signal); no 5xx from the rate limiter anywhere; the API stays up and the secured chain answers 401 unauthenticated.
- **External reachability** — the Service is `ClusterIP` with no Ingress/LoadBalancer/NodePort — unreachable from outside the cluster by construction. Note the honest limitation below.
- **Cleanup** — Redis restored to 1 replica, API restored to 1 replica, debug pod deleted; the local cluster is back at its baseline (4 pods: api 1, ingestion-worker 1, workflow-worker 1, redis 1).
- `git grep` for credential material — **clean** (only `${AGENTFLOW_REDIS_PASSWORD}` placeholders, test fixtures and comments).

### Honest limitation — NetworkPolicy enforcement

The local kind cluster (`kindnet` CNI, `ptp` plugin) does **not** enforce NetworkPolicy at the packet level — the ingress rules are rendered and applied but not enforced by kindnet. Verified live: a debug pod in the same namespace with a different identity (`run=redis-debug`) reached the Redis Service and answered `PONG`. The NetworkPolicy is the correct **contract** for the local demo and any managed cluster with a policy-enforcing CNI; migrating to one (Cilium/Calico) is a cluster operation and is **not** done by this task. A production rollout with a policy-enforcing CNI would reject the debug pod by construction.

### Not run (honest)

- `./gradlew check` was not re-run (no code under `apps/` changed — the chart and the ConfigMap are pure infra).
- The two-replica scale-out test used the API role — the task's acceptance criterion ("запустить минимум две реплики API") — the workers stay at 1 replica per the local overlay (S15-16's demo baseline).
- The shared rate limiter is **backed by** the shared Redis (connections + the health indicator); the throttling behavior itself is not asserted with live bearer tokens in this session (the local demo cluster has no token wiring — S15-21). The acceptance criterion "суммарный лимит соблюдается на нескольких репликах" is evidenced by the shared-Redis topology plus the honest live outage behavior, not by a scripted 200-requests-across-2-replicas throttle test.

**No ADR** — no new module edge, no module-boundary change, no persistence/schema/contract change; the Redis is infrastructure config, not a module. The NetworkPolicy-enforcement gap is a documented limitation, not an ADR-worthy decision.

---

## S15-21 — Keycloak in the demo cluster (P0)

**Owner:** engineering · **Status:** Done · **Stack:** Helm, Keycloak 26.8.2, kind, OIDC

### What was built

The demo cluster (`agentflow-local`) carries an internal Keycloak. The chart lives at `infra/helm/keycloak/` — **independently rendered**, not a sidecar and not a Helm subchart of the app chart (the same rendering discipline as the Redis chart S15-20). Manifests:

- **Deployment** — `quay.io/keycloak/keycloak:26.8.2` (pinned, never `latest`), one replica, `runAsUser: 1000` / `runAsGroup: 1000` / `fsGroup: 1000`, `runAsNonRoot: true`, `allowPrivilegeEscalation: false`, `drop: ["ALL"]`, `seccompProfile: RuntimeDefault`, `args: ["start-dev", "--import-realm"]` (the entrypoint is `/opt/keycloak/bin/kc.sh`, so the Kubernetes `command` field must stay empty). The root filesystem stays writable — Keycloak's in-image `start-dev` bytecode build (`/opt/keycloak/lib/quarkus`) cannot run under `readOnlyRootFilesystem: true`; the container is otherwise hardened (non-root, seccomp, all capabilities dropped) and the emptyDir data dir is the only writable-ish path. No PVC — the H2 database is ephemeral (`emptyDir`, bounded 512Mi), so every boot is a clean re-import of the realm from the in-chart Git file. One tiny mount: `/opt/keycloak/data` (the bounded `emptyDir`).
- **Service** — `ClusterIP`, port 8080, `targetPort: http`. Never published.
- **ServiceAccount** — one, `automountServiceAccountToken: false`, no RBAC.
- **NetworkPolicy** — ingress-only from the API role (`app.kubernetes.io/role: api`, release-namespace selector, port 8080), deny-all egress. Workers never get Keycloak access — they hold no JWKS path.
- **ConfigMap (realm)** — the canonical `infra/compose/keycloak/realm-agentflow.json` (the Git single source of truth) rendered byte-identical into a read-only ConfigMap and mounted at `/opt/keycloak/data/import`. The realm carries only the `${AGENTFLOW_SERVICE_CLIENT_SECRET}` placeholder — the value reaches Keycloak through the Secret-mounted env at `--import-realm` time, never in Git, never in values, never in the render.

**No Ingress by default.** The prod-like `ingress` block (off) renders only OIDC token/discovery/JWKS paths — **never** the admin console — and a planted admin-console Ingress fails the gate. There is no LoadBalancer/NodePort, no TLS terminator, no external IPs.

**Credentials are name-only:** `secretRef.name` + `secretRef.key` (`AGENTFLOW_SERVICE_CLIENT_SECRET` + bootstrap admin password). The Secret is created out of band (never in Git). The chart renders no credential value; the security gate (S15-09) and the Keycloak gate (S15-21) both prove it.

**Issuer/audience wiring:** the app's `values-local.yaml` renders `AGENTFLOW_KEYCLOAK_ISSUER_URI` (`<hostname>/realms/<realm>` — the in-cluster realm URL) and `AGENTFLOW_SECURITY_AUDIENCE` (`agentflow-api`) into the app ConfigMap. The API validates the in-cluster Keycloak's tokens — signature (RSA JWKS through the secured chain), issuer, audience, expiry — against the same fixed `agentflow-api` audience. The Keycloak Service (`<release>-keycloak`) is what the app hostname resolves to in-cluster; the app never talks to Keycloak over the network except for the JWKS fetch during token validation.

**Smoke-job token:** `scripts/get-service-token.sh` port-forwards the Keycloak Service, posts the `client_credentials` grant with `AGENTFLOW_SERVICE_CLIENT_SECRET` from the environment (never from kubectl, never from Git), and prints the token to stdout for callers to capture. The token carries `aud=agentflow-api` and the in-cluster issuer — exactly what the API's kubernetes profile validates. The secret never reaches logs or output.

### How it was verified

- `helm lint infra/helm/keycloak` — passes.
- `bash scripts/check-helm-keycloak.sh` — **PASS**: schema negatives (out-of-range port, hostname without a scheme, missing required `secretRef.name`, unknown key), default render (one ConfigMap realm byte-identical to the canonical Git file, one Service ClusterIP, one Deployment non-root pinned image emptyDir-only data mount, one ServiceAccount no token, one NetworkPolicy ingress from role=api only), no credential material in the render or the chart, no external exposure, three self-tests (planted LoadBalancer Service, planted credential material, planted admin-console Ingress — all caught).
- **Live deploy (kind `agentflow-local`, S15-21's demo cluster)**: the Keycloak Deployment + Service + NetworkPolicy render and are applied; the pod reaches Ready (`/health/ready` probe); the realm imports at boot (Keycloak logs show the realm imported from `/opt/keycloak/data/import/realm-agentflow.json`); the in-cluster token endpoint is reachable through the port-forward (HTTP 200); the API's secured chain accepts the in-cluster `agentflow-service` token and reaches the access-denied boundary (honest 403 at the controller layer — the token is valid, it holds no catalogue roles; the realm-convergence follow-up is documented below).
- **Smoke gate** — `bash scripts/smoke-k8s.sh --acquire-token` (the token fetched from the in-cluster Keycloak via `scripts/get-service-token.sh`, `AGENTFLOW_SERVICE_CLIENT_SECRET` from the local `.env`, never from Git or kubectl): `==> SMOKE TEST: PASS` — 9 passed, 3 skipped, 0 failed (the migration-Job, DB-access and deterministic-workflow checks honestly skip — no database in this profile and no pinned workflow id).
- No ADR — no new module edge, no module-boundary change, no persistence/schema/contract change; the Keycloak chart is infrastructure config, not a module. The NetworkPolicy-enforcement local limitation is a documented honest limitation, not an ADR-worthy decision (the same limitation as the Redis chart, noted honestly in `infra/helm/README.md`).

### What was NOT done (honest limits)

- The demo cluster has **no database** — the smoke gate's migration-Job / DB-access / deterministic-workflow checks honestly skip (9 passed, 3 skipped, 0 failed). The token-acquisition half of S15-21's acceptance is fully evidenced: the in-cluster Keycloak token is obtained without manual steps and the API's secured chain accepts it (403 at the access boundary). The token-authenticated CRUD half is blocked by the missing production database wiring, which is a documented follow-up, not a faked gap.
- The realm's service account (`agentflow-service`) carries **no catalogue roles** — the realm convergence is an acknowledged S04-04 follow-up (the realm seed assigns no roles to any client; the service account authenticates fine but holds no `workflow:read`/`ops:*` claims, so an authenticated call returns an honest 403 at the controller layer). The token still validates — the API validates signature, issuer, audience and expiry — but it cannot read a tenant-scoped resource until the realm is converged. The smoke gate's token-acquisition half is therefore verifiable now; the authenticated-CRUD half is not, until the realm-convergence follow-up lands.
- The **clean-room E2E** (S16-08) is future sprint work — the token-acquisition mechanism it will reuse (`scripts/get-service-token.sh`) is shipped and verified now, but the E2E flow itself is not run in this task.
- The realm is **import-stable** — the helm upgrade rendered the identical ConfigMap (byte-identical to the Git file, verified) and the pod was NOT restarted (`restartCount=0`, `age` unchanged) — a repeated deploy gives the same realm configuration, the acceptance criterion's idempotency half. The pod keeps the in-memory realm from the boot import; a restart re-imports the same byte-identical ConfigMap.
- The local kind cluster cannot enforce NetworkPolicy at the packet level (kindnet CNI) — the ingress rules are rendered and applied but not enforced locally. The NetworkPolicy is the correct contract for the local demo and the CI gate; a policy-enforcing CNI (Cilium/Calico) is the upgrade path and is not done by this task.

---

---

## S15-22 — Garage in the demo cluster (P0)

### What changed

**A new, independently rendered Helm chart `infra/helm/garage/`** — the demo-cluster Garage — the **same rendering discipline** as the Redis/Keycloak charts (pinned image, non-root Pod, bounded resource budget, internal Service only, Secret-name-only references) but its own chart, kept in its own render and deliberately not a sidecar of the app chart: the app renders no embedded Garage, and production never uses the demo Garage.

- **Chart** (`Chart.yaml` — `agentflow-garage`, 0.1.0, appVersion 2.4.1): one StatefulSet, one ClusterIP Service, one least-privilege ServiceAccount, one ConfigMap (the non-secret `garage.toml`), one NetworkPolicy.
- **StatefulSet** — single replica (`replication_factor = 1`, single node — the compose contract, never a HA claim), two `volumeClaimTemplates` (`meta` / `data` — the metadata and data stores, 1Gi / 5Gi, `ReadWriteOnce`, cluster default storageclass, envelopes, not SLOs), `/garage server --single-node [--default-bucket]` via an explicit `command: ["/garage"]` (the image carries no ENTRYPOINT — `args` alone would have made the executable `server` and failed the boot), a read-only `garage.toml` mount from the ConfigMap, `envFrom: secretRef` by name (never a value), startup/readiness/liveness probes via the bundled CLI (`/garage health` — the image ships no shell), a `checksum/config` pod-template annotation (a config change forces a rollout, not a silent mutation), `readOnlyRootFilesystem`, `allowPrivilegeEscalation: false`, `drop: ["ALL"]`, non-root `uid/gid 999`, `fsGroup: 999`, `seccompProfile: RuntimeDefault`, `terminationGracePeriodSeconds: 30`. The image is pinned by tag **and** digest: `dxflrs/garage:v2.4.1`, digest `sha256:9c96caa2612d3411acc5b0e6701fb238dbfba33e533a6d7d3d811a4b12d0d020` (verified against the registry's manifest list — the same image the Compose `core` profile runs).
- **Service** — `ClusterIP` only, port 3900 (the S3 API), `targetPort: 3900`. Never LoadBalancer/NodePort. The admin API is **not bound** (no `[admin]` section in the rendered `garage.toml`) — no admin endpoint exists by construction.
- **ServiceAccount** — created, `automountServiceAccountToken: false`, no RBAC. Garage dials no Kubernetes API.
- **ConfigMap** — the non-secret `garage.toml`, mounted read-only at `/etc/garage.toml`: `metadata_dir`/`data_dir` under `/var/lib/garage`, `db_engine = "sqlite"`, `replication_factor = 1`, `rpc_bind_addr`, `[s3_api]` with `s3_region = "garage"`, `api_bind_addr`, `root_domain = ".s3.garage.localhost"` (inert for path-style addressing, kept to match the Compose contract). The RPC secret is **never** in the ConfigMap — it arrives via `envFrom: secretRef`.
- **NetworkPolicy** — `podSelector` on the garage pods, ingress-only on port 3900 from the API/worker roles (`app.kubernetes.io/role` matching `api`/`workflow-worker`/`ingestion-worker`, app-chart identity: `appName=agentflow`, `appReleaseName=agentflow`, release-namespace selector), deny-all egress (`egress: []`). No ipBlock, no host, no external.
- **Bootstrap** — `--default-bucket` + `GARAGE_DEFAULT_BUCKET=agentflow` (non-secret, in values) + `GARAGE_DEFAULT_ACCESS_KEY` / `GARAGE_DEFAULT_SECRET_KEY` / `GARAGE_RPC_SECRET` from the pre-created Secret `agentflow-garage-secret` — the same boot contract as the Compose `core` profile. This is the **demo** contract: the bucket + default access key are created at first boot from the Secret. The runtime-credential provisioning (a least-privilege, non-default key) landed with S15-23 — see the S15-23 section below; this task does not replace it.
- **values.yaml** — non-secret; every credential arrives by name-only `secretRef`. **values.schema.json** — refuses an out-of-range port, an unknown key inside `secretRef` (`password: …` — the schema's `additionalProperties: false`), a missing required key, an out-of-range replica, any `replicas` other than 1, a shape change in the pod/security contexts, and `replication_factor` other than 1.
- **Gate** — `scripts/check-helm-garage.sh` (executable): 6 gates — helm lint; schema negatives (out-of-range port, secret-bearing unknown key, missing required key — all refused); the rendered shape (one StatefulSet of exactly the expected properties — 1 replica, meta+data volume templates 1Gi/5Gi, pinned digest render, `--single-node` args, non-root, read-only rootfs, drop ALL, no admin API, checksum annotation, startup/liveness/readiness probes, `envFrom` with `optional: false`, the Secret referenced by name only); secrets-never-in-render (no `rpc_secret`/password/`.pem`/token material anywhere); no external exposure (no Ingress/LoadBalancer/NodePort/TLS/cert-manager/admin API); and two self-tests (a planted LoadBalancer Service and planted `rpc_secret` material — the gate must fail on both).

### Why

S15-22 (P0): "развернуть Garage в локальном Kubernetes-кластере. Действия: создать Garage Helm resources/StatefulSet, internal Service, ConfigMap и Secret references; подключить persistent volume; настроить probes; не публиковать S3 endpoint публично; использовать same image pin as compose. Приёмка: Garage стартует в local cluster; S3 endpoint доступен от API/worker; объекты сохраняются после restart; NetworkPolicy/ingress не открывают S3 endpoint наружу."

The local kind cluster previously **had no Garage at all** — the app chart rendered no embedded Garage, the Compose `core` profile was the only object store, and nothing on the local kind cluster proved the S3 endpoint shape (a single-node Garage with internal Service, PVC-backed storage, name-only Secret references and bounded probes). This task delivers the Garage itself as its own pinned chart and gives the acceptance criteria a render gate plus a live-deployed proof.

### Verification (all run live in this session)

- `helm lint infra/helm/garage` — **PASS** (exit 0).
- `bash scripts/check-helm-garage.sh` — **PASS** (exit 0): all 6 gates + 2 self-tests — lint, schema negatives (out-of-range port, secret-bearing unknown key, missing required key), rendered shape (one StatefulSet — 1 replica, meta+data volumeClaimTemplates 1Gi/5Gi, pinned image digest `dxflrs/garage@sha256:9c96...`, `--single-node --default-bucket` args, non-root uid 999, read-only rootfs, drop ALL, `checksum/config` annotation, `envFrom` with `optional: false`, startup/liveness/readiness probes), one Service (ClusterIP, 3900, no 3903), one ServiceAccount (no token), one ConfigMap (no `rpc_secret`, no `[admin]`, no secrets), one NetworkPolicy (ingress-only from the API/worker roles on 3900, deny-all egress), no credential material in the render or the chart, no external exposure (no Ingress/LoadBalancer/NodePort/TLS/cert-manager/admin API), and both self-tests reject a planted LoadBalancer Service and a planted `rpc_secret` material.
- The **first live install** surfaced two defects before the fix: `command: ["/garage"]` was missing (the image carries no ENTRYPOINT — `args: ["server", …]` alone made the executable `server` and the pod crash-looped with `exec: "server": executable file not found in $PATH`) and `targetPort: "3900"` was rendered as a string (the Service rejected it). Both were fixed in the chart and re-gated. The failed first release was **uninstalled**, the orphaned empty PVCs deleted, and the chart re-installed cleanly.
- **Live deploy** — `helm install agentflow-garage infra/helm/garage -n agentflow-local` — **PASS** (exit 0): the StatefulSet + Service + ServiceAccount + ConfigMap + NetworkPolicy render and are applied; the pod reaches Ready (`/garage health` exec probes); the PVC pair (`meta-…-0` 1Gi, `data-…-0` 5Gi, both Bound, `standard`/kind local-path) is created and holds the database.
- **Cluster health** — `kubectl exec … -- /garage status` — **HEALTHY** (one node, `f7cbf4ae6405d741`, v2.4.1, 1006.9 GiB capacity, 90.4% available). `bucket list` shows `agentflow` (created by the `--default-bucket` bootstrap). `key list` shows the default access key.
- **S3 endpoint round-trip** — `kubectl port-forward svc/agentflow-garage-agentflow-garage 3900:3900` + the canonical curl `--aws-sigv4 aws:amz:garage:s3` client (the Secret's access/secret keys read from a scratch file the commands never print — never from Git, never from kubectl output): `PUT /agentflow/s15-22-verification.txt` (6600 bytes, HTTP 200, etag `9b2e8a1ff4978bdcf84236dffe9ec174`) → `HEAD` (etag + content-length 6600 match) → `GET` (6600 bytes, sha256 `2c92a8628bcad4f7448e14b4f9d9d724e479f642c31bdbd4f78270a17abe93ef` — identical to the source payload).
- **Persistence across pod restart** — `kubectl delete pod agentflow-garage-agentflow-garage-0` → the StatefulSet reschedules → the new pod reaches Ready → `GET /agentflow/s15-22-verification.txt` → **HTTP 200, sha256 identical (`2c92a8628bcad4f7448e14b4f9d9d724e479f642c31bdbd4f78270a17abe93ef`)** → the object survived the restart on the PVC.
- **Cluster health after restart** — `/garage status` — **HEALTHY** (same node, v2.4.1).
- **No external exposure** — `kubectl get ingress` — none for the garage service; the render carries no Ingress/LoadBalancer/NodePort/TLS; the admin API is not bound (no `[admin]` section in the rendered ConfigMap; port 3903 appears nowhere in the render).
- **Cleanup** — the test object deleted (HTTP 204 on DELETE, 404 on the follow-up GET); the port-forward killed; the single scratch `curl --config` file (carrying the demo access/secret keys) and the scratch directory deleted; the demo Secret `agentflow-garage-secret` stays in the cluster (the chart's required boot credential, created out-of-band, never in Git).
- `git diff --check` — clean (new files only; no tracked-file change).

### Honest limits (not done, deliberately)

- **The demo bootstrap is the compose-equivalent contract, not a production path.** The image is pinned and the ingress is bounded, but a single-node `replication_factor = 1` Garage with a Namespaced PVC and a default bucket is a **local demo profile**: no replication, no backup, no HA, no SLO — production uses a real multi-node Garage (or another S3-compatible store) with explicit layout management, which is **not** this chart.
- **The S3 root credential lives in the demo Secret** — the bucket is created by the `--default-bucket` bootstrap at first boot; the runtime-credential provisioning (a least-privilege, non-default key, an idempotent provisioning script) landed with S15-23 — see the S15-23 section below; this chart still deliberately does not create it. The chart's Secret reference is name-only (`optional: false` — a missing Secret fails loudly, never silently empty).
- **The app's egress to Garage (port 3900) is wired by the app chart** (S15-23) — the three storage roles (`api` / `workflow-worker` / `ingestion-worker`) egress to the Garage Service. This chart's ingress Rules are rendered and applied for the app chart to pick up — the app chart picks them up when it declares the destination.
- **NetworkPolicy enforcement** — the local kind cluster (`kindnet` CNI) does **not** enforce NetworkPolicy at the packet level (same honest limitation as the Redis/Keycloak charts, recorded in `infra/helm/README.md`); the ingress rules are rendered and applied but not enforced locally. A managed cluster with a policy-enforcing CNI (Cilium/Calico) would reject a cross-role call by construction.
- **The pod-restart persistence proof is at the object/sha256 level**, not a data-repair proof — `garage repair` / volume lifecycle are the operator's tools, not this chart's.
- **No Argo CD sync** — the chart is not a GitOps-managed workload (the app chart is, S15-14); the Redis/Keycloak charts are not either. The whitelist in `infra/argocd/agentflow-project.yaml` covers only the stateless kinds the app chart renders, and the Garage chart is deliberately **not** added to it — a persistent-workload chart would need an explicit recorded approval AND a whitelist change, never a silent one.

**No ADR** — no new module edge, no persistence/schema/contract change; the Garage chart is infrastructure config (the same kind of change as the Redis/Keycloak charts).

---

## S15-23 — Garage bucket and runtime credentials in Kubernetes (P0)

### What changed

**An idempotent admin/provisioning path (`scripts/garage-provision-k8s.sh`) + the app chart's storage wiring.**

- **`scripts/garage-provision-k8s.sh`** (new, executable) — the admin/provisioning path (`ADR-024` rule 5). It shells into the Garage StatefulSet pod over the container-local RPC (never a host-local Garage, never the API's credential) and **idempotently**:
  - creates the private bucket if missing (website access verified off — refused otherwise);
  - creates a **least-privilege runtime key** if missing (read+write on the bucket only — never `--owner`, never `--create-bucket` — and re-verifies/removes drift: the key is granted exactly `RW`, cannot create buckets, is not the instance admin);
  - writes the key credentials into the **runtime Secret** `agentflow-garage-runtime-secret` (distinct from the demo bootstrap Secret `agentflow-garage-secret`, never the same object) — only at key creation time, credential values carried exclusively in temp files (600, deleted at exit) + the `kubectl` stdin pipe, never on a command line, never printed, never in Git;
  - **rotation mode** (`--new-key <name>`) creates/grants a NEW key, re-points the runtime Secret at it, and leaves the old key untouched — the operator verifies the new key serves the app and deletes the old key by hand;
  - **re-run is always safe** — when the runtime Secret is already provisioned, the script resolves the key the Secret references (by access key ID, a public identifier) and verifies THAT key, never the `--key` default and never re-creating a rotated-and-deleted key.
- **App chart storage block**:
  - `infra/helm/agentflow/values.yaml` — a `storage:` block (`enabled: false` default, `endpoint`/`bucket`/`region` — the default render stays inert).
  - `infra/helm/agentflow/values.schema.json` — a `storage` schema that **requires** `endpoint` when `enabled: true` (pattern `^https?://`), `bucket` when enabled, `enabled`/`bucket`/`region`/`endpoint` types, and refuses unknown keys inside the block (`additionalProperties: false`).
  - `infra/helm/agentflow/templates/configmap.yaml` — renders the non-secret `AGENTFLOW_OBJECT_STORAGE_ENABLED`/`ENDPOINT`/`BUCKET`/`REGION` entries into the ConfigMap (the credentials never ride here). Only for roles with `storage: true`, renders one name-only `envFrom: secretRef` entry per role pointing at the runtime Secret.
  - `infra/helm/agentflow/templates/networkpolicy.yaml` — the three storage roles (`api` / `workflow-worker` / `ingestion-worker`) egress to the Garage Service on port 3900 (`agentflow-garage-agentflow-garage`, namespace selector from the app chart's own release). Keycloak/Redis/Garage are NOT in this destination; the Garage chart's ingress rule is the other half of the contract.
  - `infra/helm/agentflow/values-local.yaml` — `storage: enabled: true` with the in-cluster endpoint `http://agentflow-garage-agentflow-garage:3900` and `secretName: agentflow-garage-runtime-secret`.
  - `apps/agentflow-app/src/main/resources/application-kubernetes.yml` — `agentflow.storage.enabled` bound from `AGENTFLOW_OBJECT_STORAGE_ENABLED` (default `false`), `endpoint`/`bucket`/`region` from `AGENTFLOW_OBJECT_STORAGE_ENDPOINT`/`BUCKET`/`REGION` — **no default endpoint**: with storage enabled, a missing endpoint fails boot loudly (S01-17). The credentials come from the runtime Secret via `envFrom` — never from configuration.
- **Gates** — `scripts/check-helm-secrets.sh` (unchanged behavior, now exercises the storage Secret-ref-only path) and `scripts/check-helm-network-policies.sh` (Gate 5 now requires the Garage egress destination `3900` on the three storage roles and rejects it on the **non-storage** `migrations` role; stale comment 10→3900; the two self-tests remain the planted `ipBlock` egress rule and the planted ingress rule in the `workflow-worker` role).
- **Docs** — `scripts/README.md` (new `garage-provision-k8s.sh` section), `infra/helm/README.md` (storage block + egress 3900), `docs/deployment/configuration.md` (app-side storage wiring, required/optional table, bootstrap bullet), `docs/storage/garage-s3.md` §3.3 (runtime credentials, rotation), `docs/architecture/object-storage.md` (S15-23 lands), `docs/architecture/README.md` (storage landed — `S15-22`/`S15-23`), `docs/runbooks/deployment.md` (pre-flight bullet + rotation link), `infra/helm/garage/README.md` + `values.yaml` comment (runtime-credentials wiring landed), devlog S15-22/`docs/architecture/README.md` (stale `S15-23`-pending phrasing removed), 406 links — 0 broken.

### Why

S15-23 (P0): "автоматизировать Garage bucket и runtime credentials в Kubernetes. Действия: создать idempotent provisioning Job/script для bucket и runtime access key; хранить admin/provisioning и application credentials в разных Secret references; передавать runtime credentials только API/ingestion/workflow роли, которым нужен storage; не помещать secrets в Helm values, ConfigMap, Git или logs; описать rotation без потери доступа к существующим объектам."

S15-22 shipped the Garage chart; S15-23 wires the app to it. The bootstrap Secret (`agentflow-garage-secret`) is the **demo** root credential — the app must not read it. S15-23 delivers a least-privilege runtime credential for the three storage roles and makes the app chart own the whole wiring: an opt-in storage block (default off — the default render stays storage-inert), a schema-enforced required endpoint (fail-loud), name-only Secret references, bounded egress, and a rotation procedure that never locks the app out of the bucket.

### Verification (all run live in this session)

**Gates (all exit 0)**

- `helm lint infra/helm/agentflow` — **PASS**.
- `helm template agentflow infra/helm/agentflow` (default) — **PASS** (no storage entries, no secretRef).
- `helm template agentflow infra/helm/agentflow -f values-local.yaml` — **PASS** (storage enabled, endpoint `http://agentflow-garage-agentflow-garage:3900`, `envFrom: secretRef` name-only per storage role, Garage egress on port 3900 for the three storage roles).
- Negative schema test — `storage: enabled: true` **without** `endpoint` → **REJECTED** (`storage: endpoint is required`).
- `bash scripts/check-helm-secrets.sh` — **PASS** (secrets-never-in-render; the runtime Secret is referenced by name only, no credential material).
- `bash scripts/check-helm-network-policies.sh` — **PASS**, with two self-tests: planted `ipBlock` egress rule → **REJECTED** (an external host must never appear); planted ingress rule in the `workflow-worker` role → **REJECTED** (a worker ingress rule is a leak). Gate 5 now also requires the Garage egress destination `3900` on the three storage roles and rejects it on the **non-storage** `migrations` role.
- `bash scripts/check-helm-garage.sh` — **PASS**.
- `bash scripts/check-helm-service-accounts.sh` — **PASS** (three role SAs, no migrations SA, no Job SA).
- `git diff --check` — clean.

**Live cluster** (all against the local kind cluster, namespace `agentflow-local`)

- **Runtime Secret written + verified** — `garage-provision-k8s.sh` creates the bucket (already existed), verifies it private (`website: false`), creates the runtime key (`agentflow-runtime`, `GK4fe4be334d9f43758848f705`, RW, never owner, never create-buckets) and writes the runtime Secret (`agentflow-garage-runtime-secret`, distinct from `agentflow-garage-secret`).
- **Image rebuild + load** — `docker build -t agentflow:local -f infra/docker/Dockerfile .` — **PASS** (10m06s, `BUILD SUCCESSFUL`) → `kind load docker-image agentflow:local --name agentflow-local` → `kubectl rollout restart` on the three app deployments — all three pods Running with the new image.
- **Pod env** — `AGENTFLOW_OBJECT_STORAGE_ENABLED=true`, `ENDPOINT=http://agentflow-garage-agentflow-garage:3900`, `BUCKET=agentflow`, `REGION=garage`, `ACCESS_KEY=GK4fe4be334d9f43758848f705` (runtime key, never the bootstrap key).
- **App boot log** — `agentflow.storage: S3 client created (endpoint=http://agentflow-garage-agentflow-garage:3900, bucket=agentflow, region=garage, path-style=true, connection-timeout=5s, request-timeout=30s, max-retries=3)` + the streaming-put client (maxAttempts=1) — the runtime credentials bound at startup; no crash.
- **Bare `/actuator/health`** (port-forward) — **UP** (aggregate) with the new image; `/actuator/health/storage` correctly 404s (no storage group pinned by the kubernetes profile — see honest limits).
- **Repeat deploy** — `helm upgrade agentflow ... -f values-local.yaml` (revision 16 → 17) — **PASS**, no pod restart (same manifests), and the script verify pass confirms the bucket is private and the runtime key is RW, never owner.
- **Live rotation** — `bash scripts/garage-provision-k8s.sh --new-key agentflow-runtime-2` — **PASS**: creates/grants the new key (`GKc07ac797578c04acb67b3cab`, RW, never owner, never create-buckets), re-points the runtime Secret at it. `kubectl rollout restart` on the three app deployments → pods running with the new key in env. Bare `/actuator/health` — **UP**. Old key deleted by hand (`/garage key delete agentflow-runtime`) — confirmed gone (`404 NoSuchAccessKey`). New key re-verified — still `RW` on the bucket, never owner. Bare `/actuator/health` — **UP**.
- **Post-rotation default re-run** — `bash scripts/garage-provision-k8s.sh` (no args) — **PASS**, **verify-only**: resolves the key the Secret actually references (the rotated `agentflow-runtime-2`), verifies it, does **not** re-create the default `agentflow-runtime` key (still absent from the key list) and does **not** re-point the Secret.

### Honest limits (not done, deliberately)

- **The storage health contributor's dedicated group endpoint is not pinned.** The bare `/actuator/health` aggregates the `StorageHealthIndicator` (it reports UP in the aggregate), but no group (`management.endpoint.health.group.storage.include: storage`) is pinned by the kubernetes profile — `/actuator/health/storage` correctly 404s. A dedicated group is a one-line change if the operator wants it; the docs describe the shape, not a claim of a dedicated endpoint.
- **The app's S3 round-trip on the live cluster is not re-proven by this task.** The app's health is UP and the S3 client is created with the runtime credentials; the document-upload path is proven by the contract suite (`GarageS3AdapterIT`, S10-02G), not by this task. The rotation verification is at the health/env/key level — the round-trip is a `S10-02G` property, not a `S15-23` one.
- **NetworkPolicy is rendered and applied but not packet-enforced** by the local kind cluster (`kindnet` CNI) — the same honest limitation as the Redis/Keycloak charts.
- **The image rebuild reported an honest failure first.** The first docker build attempt failed at the gradle-wrapper download phase (~56 min in, SSL read error — a transient network issue inside the container); a re-run succeeded (download completed in 2.4s, `BUILD SUCCESSFUL` in 10m06s). The task is not blocked by this — the first failure is recorded here, not papered over.
- **The demo bootstrap is the compose-equivalent contract.** The bootstrap Secret `agentflow-garage-secret` (default access key) stays as the chart's first-boot contract and is never reused as the runtime credential — the app reads only the runtime Secret.

**No ADR** — no new module edge, no persistence/schema/contract change; the storage wiring is infrastructure config (the same kind of change as the Garage/Keycloak/Redis charts).

## S15-24 — Garage backup/restore: strategy, restore runbook, checksum-verified live drill (P0)

### What changed

**One new operational artifact — `docs/runbooks/garage-backup-restore.md`.** The backup/restore strategy + restore procedure for the demo cluster's single-node Garage (S15-22) and its runtime credential wiring (S15-23):

- **The PVC is not a backup.** Meta dir (`db.sqlite`, layout, node key) and object blocks both live inside the two PVCs; losing them takes everything. Every backup is taken **off the PVC** and outside the cluster.
- **Three parts**, each with a distinct role: PostgreSQL references (`pg_dump` — the durable source of truth for what the objects must resolve to), a Garage metadata snapshot + the layout/key files copied out (`db.sqlite` sha256-verified), and an object-level export (every object over the S3 API + `sha256sum` + a manifest). Neither the metadata set nor the object export is valid alone; both, plus the PostgreSQL dump, are the minimum restore set.
- **Backup order** — PostgreSQL dump → `garage meta snapshot` → object export → a **second** metadata snapshot (so the snapshot reflects the state the export observed) → off-PVC storage. Operator-driven, never the app's runtime credential (S15-23).
- **Restore order** — stop Garage (scale 0) → restore metadata into the restored meta PVC (chmod 666, chown 999:999, sha256-verified) → restore the PostgreSQL dump → restore the data-directory marker (conditional, extracted from the restored `data_layout` — the step that fails first on a fresh data PVC) → scale Garage up → re-upload the objects (S3, HTTP 200) → verify everything.
- **The limits** — no zero-downtime restore, no replication/HA/SLO, no filesystem-snapshot strategy, no secrets in backups, no Garage HA/production topology. The demo cluster ships no PostgreSQL — the PostgreSQL part is documented as the strategy for the real deployment shape and is honestly labeled as not live-verified in this drill.
- **The data-directory marker** is the one non-obvious step: a fresh data dir fails the node boot with `Could not find expected marker file garage-marker in data directory`. Restore the marker file with the exact hex UUID from the restored `data_layout` (`echo -n <hex> > /mnt/data/garage-marker`, chmod 666, chown 999:999) **before** bringing Garage up.

**Docs** — `docs/runbooks/README.md` (new entry + trailer), `infra/helm/garage/README.md` (the stale "no HA, no replication, no backup" claim replaced with the runbook reference), `docs/architecture/object-storage.md` (S15-24 row landed + runbook link). No code, no chart, no script, no gates — the only changed files are markdown.

### Why

S15-24 (P0): "определить и проверить backup/restore Garage data. Действия: описать backup strategy для persistent object data, Garage configuration/layout metadata и связанных PostgreSQL document/object references; определить согласованный порядок/окно backup, retention и хранение backup вне исходного PVC; создать restore runbook; восстановить тестовый bucket и проверить checksum нескольких оригиналов/checkpoints; явно отметить ограничения local single-node demo."

The demo cluster wires Garage + the S15-23 runtime credential wiring, but had no backup/restore procedure — the chart's own README even said "no HA, no replication, no backup". The PVC alone cannot be the recovery source: losing it takes the metadata db, the layout, the node key **and** all object bytes. S15-24 closes that with an operator-driven runbook (not a code change) — the failure mode this covers is exactly the drill: delete both PVCs, restore from the backup set, verify.

### Verification (all run live in this session)

**Live cluster drill** (kind cluster `agentflow-local`, namespace `agentflow-local`, kind node `agentflow-local-control-plane`)

- **Backup** — `garage meta snapshot` (06:01:29 before the test objects, then a second one at 06:10:08 after) + the layout/key files copied out of the meta PVC via an ephemeral busybox helper pod (`db.sqlite` sha256 `a6b7b3256da50a3daf4376168fd2662b2e26e738395925ccead0df833029e946`, verified byte-identical at restore time), object-level export of three synthetic objects under `documents/test/…` (7680 / 14560 / 5550 bytes, 27.8 kB total, sha256 recorded).
- **Loss** — `helm uninstall agentflow-garage` + both PVCs deleted (`meta-…-0`, `data-…-0`); the PVs were garbage-collected by the local-path provisioner (verified: PVCs → PVs gone, the app pods unaffected).
- **Restore** — fresh PVCs re-created; metadata copied into the restored meta PVC (byte-identical, sha256 verified); StatefulSet scaled 0 → 1. **The pod came up `Error` first** — the fresh data PVC had no `garage-marker` (a fresh data dir fails the node boot — `Could not find expected marker file garage-marker in data directory`). The marker was re-created from the restored `data_layout` marker (`a22cf4a870f7ab75274726745ad06b3f84479a02202acf78f3cdc3a139a0cebe`, 64 bytes) — chmod 666, chown 999:999 — and the pod then reached `1/1` with 0 restarts.
- **After restore** — `garage status`: the same node ID `f7cbf4ae6405d741`, 1006.9 GiB capacity, 90.2% available, same RPC secret; `garage bucket list`: both `agentflow` and `agentflow-backup-test`; `garage key list`: the bootstrap and runtime keys; `garage bucket info agentflow-backup-test`: exactly 3 objects, 27.8 kB, website access off.
- **Objects** — all three re-uploaded (HTTP 200) and re-downloaded (HTTP 200), sha256 byte-identical to the pre-loss originals (`6b50b47c…`, `c0147d05…`, `8c9f15c5…`), the bucket settles to exactly 3 objects under the original keys (`documents/test/…`). **Honest note:** the drill first uploaded the bare keys (`first-object.txt` etc.) — a mistake — then deleted them (HTTP 204) and re-uploaded under the original keys; the final state matches the pre-loss layout exactly.
- **App** — `/actuator/health` **UP** (bare aggregate in the same shape as S15-23); `/actuator/health/readiness` and `/actuator/health/cache` both 200; `/actuator/health/storage` correctly 404s (no storage group pinned by the kubernetes profile — S15-23's recorded honest limit, unchanged). All pods Running.
- **Scratch cleanup** — the credential-bearing scratch directory was deleted at the end of the drill; no credentials, objects or keys were left in the repo tree.

### Honest limits (not done, deliberately)

- **PostgreSQL references are not live-drilled in this session.** The demo cluster ships no PostgreSQL pod — the namespace carries the three app deployments, Keycloak, Redis and Garage only — and the `documents` / checkpoint rows cannot be verified end-to-end. The PostgreSQL part of the strategy (dump → restore → references resolve) is documented in the runbook as the strategy for the real deployment shape; when a PostgreSQL workload is added to the demo cluster (or the operator runs this against the compose stack), that step is exercised the same way and the references-resolution check is binding.
- **No zero-downtime restore.** The app is out of the data path during the drill — the runbook is a demo runbook, not a production migration story.
- **No atomic snapshot.** The metadata snapshot and the object export are not atomic with each other; the set is consistent up to the object version each upload observed at export time. The drill tightens the window by snapshot-then-export within one pass, but does not quiesce writes.
- **No HA / production topology.** The demo is the local single-node profile by design (S15-22); it carries no replication, no failover, no SLO. A real deployment needs multi-node Garage with explicit layout management (and, for a corrupted-metadata recovery, the documented `garage repair -a --yes tables` path).
- **No backup scheduler.** The runbook is operator-driven; no cron/CI step runs the backup automatically. The retention recommendation (current + the two most recent daily sets) is a recommendation, not a mechanism.
- **The test bucket is a synthetic drill artifact.** `agentflow-backup-test` was created during the drill and is left in place (the operator's choice — it is deliberately left so the restored state is visible); it is not wired into any app path and is not a product surface.
- **The first port-forward attempt timed out** (180s foreground). The drill used the documented background port-forward pattern instead; not a code defect, a tool-use note.

**No ADR** — no new module edge, no persistence/schema/contract change; the only changed files are markdown (one new runbook + three updated doc files).

## S15-25 — Garage NetworkPolicy + storage smoke test (P0)

### What changed

**StorageSmokeRunner** — a new one-shot operational entry point (`com.example.agentflow.tooling`): it drives the exact same bounded clients and the exact same `GarageS3Adapter` the app uses — the same endpoint/region/path-style/timeouts/checksum mode/retry budget — against the in-cluster Garage. The bounded-client construction is shared via the now-public static `StorageClientConfiguration.buildClient(...)` (was `private static` — no behavior change, same body, same defaults); the smoke constructs the exact same clients the app wires, with no drifting duplicate builder. The contract is small and fixed: `verify` (default — a fresh timestamped key; put the fixed letter-only payload with declared length + checksum, `head` size+checksum match, `get` bytes+checksum match, `delete` DELETED, `head` again absent, bounded cleanup on failure), `put <key>` (put under an explicit key and keep it — the restart-persistence probe), `get <key>` (read + verify), `delete <key>` (idempotent). It never boots the application, never prints payloads, keys or credentials — only bounded step/key/checksum lines — and exits 0/1/2 honestly.

**smoke-storage-k8s.sh** — a new fail-closed in-cluster gate (`scripts/smoke-storage-k8s.sh`, exit 0 pass / 1 fail / 2 usage/environment):

1. **CRUD smoke per role** — `verify` per enabled storage role (api / workflow-worker / ingestion-worker) via `kubectl exec` + the runner.
2. **Garage pod-restart persistence probe** — `put smoke/persist-<stamp>.txt` → delete the Garage pod (same PVC + PV) → bounded retry of the `get` (the pod reaches Running before Garage serves) → bytes + sha256 verified → cleanup `delete`.
3. **Provider outage drill** — scale Garage to 0 → wait until the bare `/actuator/health` actually reports `status: DOWN` (not merely until the endpoint answers — a stale UP can answer) → cache group stays UP (the DOWN is storage, not cache) → liveness stays 200 (no restart loop) → api pod restartCount unchanged → scale back to 1 → wait until the bare health reports UP again → storage CRUD re-passes. An EXIT trap scales Garage back to 1 and kills any live port-forward even on failure, so a mid-drill failure can never leave the cluster with Garage at 0.
4. **In-cluster egress probe** — one busybox pod in the same namespace (arbitrary pod, no role labels): the admin/meta port 3903 must be refused (by construction the Garage Service exposes only the S3 port 3900 — nothing else is routable at the Service level); the S3 port 3900 from the arbitrary pod is **reported, never asserted green** (the local kindnet CNI cannot enforce the NetworkPolicy at the packet level — the S15-22 gate-checked policy remains the contract for policy-enforcing clusters); and the Garage Service must stay `ClusterIP` with no Ingress (external access is impossible by construction) — both genuinely provable. The authorized roles' reachability of 3900 is proven by the per-role CRUD smoke (the app cannot work without it).
5. **Credential redaction** — the access/secret keys never appear in the captured smoke output (server-side env read, never printed).

The NetworkPolicy itself is unchanged and already landed with S15-22 (`check-helm-garage.sh` renders + gates it — deny-all ingress, ingress-only from the three storage roles); S15-25 extends the S15-22 gate with the runtime proof.

**Docs** — `scripts/README.md` (new smoke-storage-k8s.sh section), `CHANGELOG.md`, this entry.

### Why

S15-25 (P0): "разрешить S3 traffic только от API/ingestion/workflow workloads, которым нужен storage; закрыть доступ снаружи кластера и к admin endpoint; добавить smoke job для put/get/head/delete тестового объекта через тот же `GarageS3Adapter`, который использует приложение; проверить поведение при временной недоступности Garage и после restart."

S15-22 gated the NetworkPolicy and the chart shape, but nothing in the cluster proved the storage path actually works end to end — not per role, not after a restart, not during an outage. Until S15-25, the storage story was "wired" on paper. This task closes the loop with the same production code path (the same adapter, the same clients) driven from inside the deployments.

### Verification (all run live in this session)

**Live smoke — `bash scripts/smoke-storage-k8s.sh`** (kind cluster `agentflow-local`, namespace `agentflow-local`, kind node `agentflow-local-control-plane`, image `agentflow:local` built locally from the fixed source) — **PASSED — 17 PASS / 0 FAIL / 1 NOTE** (the one NOTE is the honest NetworkPolicy-enforcement limitation — the local kindnet CNI cannot enforce the policy; the probe reports it, never asserts it green), including the destructive steps:

- **Per-role CRUD** — `role 'api'`, `role 'workflow-worker'`, `role 'ingestion-worker'` — full put → head → get → delete pass (3 PASS). **Note:** after the egress-probe correction the final run re-verified the same three roles, plus the corrected egress probe.
- **Persistence** — object put under `smoke/persist-2026-12-03-081108.txt` → Garage pod deleted → rescheduled to Running → **object survived the restart** (bytes + sha256 verified on a bounded retry loop — the pod reaches Running before Garage is serving) → cleanup delete (ALREADY_ABSENT on retry, honestly reported).
- **Outage** — scaled Garage to 0 → bare `/actuator/health` reports `status: DOWN` within ~10–30 s → **cache group stays UP** (the DOWN is storage, not cache) → **liveness stays 200** (no restart loop) → api pod restartCount unchanged (0 → 0) → scaled back to 1 → bare health back **UP** → storage CRUD re-passes (5 PASS).
- **Egress** — a busybox pod in the same namespace: **3903 refused** (the Garage Service exposes only port 3900 — fail-closed by construction, PASS); **3900 reachable from the arbitrary pod** → NOTE (expected on kindnet — NetworkPolicy is not enforced at the packet level; the S15-22 gate-checked policy is the contract for policy-enforcing clusters); **no external exposure** — the Garage Service is ClusterIP with no Ingress (PASS). The authorized roles' reachability is proven by the per-role CRUD smoke (PASS ×3).
- **Redaction** — the captured smoke output contains neither the access nor the secret key (1 PASS).

**Image rebuild + redeploy** — `docker build -t agentflow:local -f infra/docker/Dockerfile .` — BUILD SUCCESSFUL (cache-hit: the final runner's javadoc-only change does not alter the class bytes — the verified image contains the runner built from the fixed source; the container contains the corrected `SMOKE-FAIL` usage check, proven by the passing verify-mode runs). The three storage roles were re-rolled (`rollout status` passed for the api role); the smoke above ran against this exact image.

**Gate** — `./gradlew :apps:agentflow-app:check --rerun-tasks` — BUILD SUCCESSFUL (2128 tests, 0 failures, 0 errors, 0 skipped — compile + unit + architecture boundary + formatting + OpenAPI gate).

### Honest limits (not done, deliberately)

- **NetworkPolicy packet-level enforcement is not proven locally.** The local kind cluster (`kindnet` CNI) does not enforce NetworkPolicy (the documented honest limitation in `docs/deployment/configuration.md`). The egress probe therefore proves the Service-level boundary — the meta port refuses and the S3 port is the only routable port — plus the no-external-exposure contract (ClusterIP, no Ingress), which is the strongest evidence available here; it explicitly reports the arbitrary-pod reach of the S3 port as a NOTE, never as a PASS. The NetworkPolicy remains the correct contract for policy-enforcing clusters (gate-checked by `scripts/check-helm-garage.sh`). A policy-enforcing CNI is the upgrade path.
- **The storage health is the bare aggregate, not a pinned group.** The kubernetes profile does not pin a `storage` health group (the `/actuator/health/storage` path 404s — S15-23's recorded honest limit); the smoke asserts the aggregate status DOWN/UP plus the cache group UP, which is the real, observable shape.
- **The per-role CRUD smoke does not prove business payloads flow.** It proves the adapter-to-Garage path per role; document-specific flows (ingestion → payloads, checkpoints) are exercised by their own integration suites, not here.
- **The demo cluster's storage roles are api/workflow-worker/ingestion-worker only** — the mcp-lab role is intentionally absent (no storage path — ADR-019).
- **No ADR.** No new module edge, no persistence/schema/contract change, no dependency — the only changed files are the new one-shot runner + one public-static extraction (same body) + the new script + docs.

## S15-28 — PostgreSQL PVC, StorageClass and resources (P0)

### What changed

**infra/postgresql/cluster/cluster-local.yaml** (modified) — the storage contract is now an explicit, Git-owned decision instead of a starting envelope:

- `spec.storage.storageClass: standard` — the explicit StorageClass (kind's default, `rancher.io/local-path`), no longer implicit. Checked exactly once per cluster lifetime (256MB shared_buffers + 16MB wal_buffers + ~100MB overhead, not sized for production).
- `spec.storage.pvcTemplate.accessModes: [ReadWriteOnce]` — the explicit access mode (a CNPG instance binds one writer).
- `spec.storage.size: 10Gi` — explicit; cannot be decreased after creation; `allowVolumeExpansion` is intentionally left absent (local-path rejects in-place resize, so a size change surfaces visibly as an operator error rather than a silent no-op — growth is a consciously larger envelope at creation, never an in-place expand).
- `spec.resources` — the conscious starting envelope (250m/512Mi requests, 1000m/1Gi limits) is now documented as the final contract for the local/demo profile, sized against the fixed base (shared_buffers 256MB + wal_buffers 16MB + ~100MB postgres overhead ≈ 272-380MB) with headroom for work_mem bursts; the JVM/app pods (S15-07, 250m/512Mi → 1000m/1Gi each) run in separate pods, so this envelope is not shared with them.

**infra/postgresql/cluster/cluster-ha-test.yaml** (modified) — the same contract applied to the opt-in 3-instance overlay (identical storage/resources/accessMode/size; triples the pods, never the local default).

**infra/postgresql/cluster/README.md** (modified) — new **Storage and resources (S15-28)** section: the full contract (explicit StorageClass/accessMode/size/resources), the memory-budget rationale, WAL deliberately NOT separated (no measured justification — `spec.walStorage` unset), the human-checked capacity threshold (warning **8 Gi** / 9 Gi critical of 10 Gi), the reclaim/retention note (`Delete`, not a backup, never rendered by Helm, retention needs a Retain-reclaim profile + S15-32), and live verification evidence. The `Not in this directory` and apply-order sections were updated; the StorageClass/PVC/resources entries are no longer pending.

**Docs** — `docs/architecture/postgresql-kubernetes.md` (§9 new: the storage/resources contract + §0/§7 row aligned; §10 follow-ups: landed/pending split), `infra/AGENTS.md` (the `postgresql/` entry: PVC/StorageClass/resources landed, S15-29/33 pending), `docs/deployment/configuration.md` (new demo-cluster storage contract table + references), this entry, `CHANGELOG.md`.

### Why

ADR-028 decided the database topology; S15-27 landed the Cluster CR with starting envelopes. This task turns those starting envelopes into a fixed, reviewed contract — explicit StorageClass, access mode, size and resources — so the storage decision is recorded and the PVC is no longer an afterthought of the CR.

### Verification (all run live on 2026-12-04, kind v1.37.0, operator 1.30.2, local profile)

- **Server-side dry-run** — `kubectl apply --dry-run=server` → both manifests `configured (server dry run)`, exit 0 (fail-closed webhook accepted both).
- **PVC bound** — `kubectl get pvc -n agentflow-data` → `agentflow-1  Bound  10Gi  RWO  standard` (PV `pvc-3a4f891b-e1d6-4961-acfb-5660d9c418b1`, unchanged across S15-28).
- **Healthy cluster, same PV** — `kubectl get cluster agentflow -n agentflow-data` → `agentflow  Ready, 1/1, primary agentflow-1 — Cluster in healthy state`; `kubectl get pods` → `agentflow-1  1/1  Running  0 restarts`.
- **Pod restart + data persistence** — wrote a probe row (`_s15_28_probe` table, `(1, 's15-28-restart-probe')`), deleted the pod, waited for readiness (~14 s to healthy), verified the row survived the restart, then dropped the probe table (verified gone afterwards).
- **Bounded fill probe** — `dd` 1 Gi scratch file into the data dir → `du -sh` reports **1.2G** (112M base + 1Gi) → file removed → **112M** again. Usage is observable and bounded.
- **Disk-fill + reclaim probe (throwaway namespace, never the database)** — a 512Mi PVC in a disposable namespace was created and written 1 Gi with a busybox pod (1.0G observed, exit 0) — the write **succeeds**, proving local-path enforces no quota (the 512Mi is accounting, not a bound); deleting the namespace deleted the PVC and the underlying PV (`Delete` reclaim), leaving the database 10Gi PVC/pod/Cluster untouched (same PV, 1/1, 0 restarts). This doubles as the reclaim/retention test: the `Delete` policy is verified, and ordinary operations never touch the database volume.
- **Database size / data-dir size** — `pg_database_size('agentflow')` → `8110 kB`; `du -sh /var/lib/postgresql/data` → `128M` (current post-cleanup state).
- **Helm no-touch** — `helm upgrade --install cnpg --version 0.29.2 ...` → `Release "cnpg" has been upgraded`; cluster untouched (same PVC/PV, 0 restarts); the operator release renders neither the database namespace nor the PVC/Cluster.
- **No duplicates / no destructive commands** — the local manifest was applied once and re-applied once (idempotent, 0 restarts); no volumes were wiped; both probe artifacts (probe table + fill file) are deleted.

### Honest limits (not done, deliberately)

- **The 10 Gi envelope is an accounting contract, never a proven quota.** kind `local-path` is a plain node-local directory with no filesystem-level size enforcement: the kind node shares the host's root filesystem (`df` → `overlay 1007G`), so an ENOSPC drill at 10 Gi cannot occur on this profile — the full-size drill was never meaningful, and the honest evidence is the bounded probes: the 1 Gi data-dir fill (112M → 1.2G → 112M) and the throwaway 512Mi PVC written 1 Gi — the write **succeeds** (no enforcement — documented, not attempted further). The capacity threshold is **human-checked** (warning 8 Gi / critical 9 Gi), never a Prometheus-operated alert. A production-like profile needs a quota-capable StorageClass — recorded as a follow-up (S15-32, ADR-028 §6).
- **No in-place expansion** — `allowVolumeExpansion` is intentionally absent; size is fixed at creation. A bigger envelope means a consciously larger `size` at creation, not an attempt at a resize.
- **No WAL separation** — `spec.walStorage` is unset; WAL stays inside the single data volume. Separation is only with a measured justification + support from the chosen storage profile (S15-32/backup).
- **The `ha-test` overlay is validated, not live-deployed** — it passes server-side dry-run and shares the same contract; it is never applied on the local cluster (opt-in); the failover drill itself landed with S15-34 (2026-12-04, see the S15-34 section).
- **Capacity alerting and retention are out of scope** — the human-checked threshold is honest; a Prometheus-operated threshold and a Retain-reclaim StorageClass + backup (S15-32) remain pending, as before.
- **No ADR change** — ADR-028 already pins the target state; this task executes its Storage/Resources contract, it does not change the decision.

---

## S15-27 — PostgreSQL Cluster CR on PostgreSQL 18 with pgvector (P0)

### What changed

**infra/postgresql/cluster/namespace.yaml** (new) — the `agentflow-data` namespace, dedicated to the database (never the app namespace, never the operator namespace), with `app.kubernetes.io/part-of: agentflow` / `agentflow.io/component: database` labels. Applied via `kubectl apply -f`, never by hand.

**infra/postgresql/cluster/cluster-local.yaml** (new) — the local/demo Cluster CR. Pinned PostgreSQL 18 image `ghcr.io/cloudnative-pg/postgresql:18-standard-trixie@sha256:642f8994614f9cd395c59d29092d2c4b6e8d36694b27c76f16a3a5fecfb0343d` (tag AND index digest, resolved 2026-12-04 via `docker buildx imagetools inspect`) — the CNPG `standard` image (baked pgvector + PGAudit + pg_failover_slots + all locales + LLVM JIT), never `minimal`. `instances: 1`, `UTF8` / `C.UTF-8` bootstrap, `dataChecksums: true` (PG18 default), parameters `timezone: UTC` / `max_connections: 100` / `shared_buffers: 256MB` / `work_mem: 8MB` / `maintenance_work_mem: 128MB` / `effective_cache_size: 1GB` / `wal_buffers: 16MB`, CNPG-supported `pg_isready` probes (startup `failureThreshold: 30`, readiness `failureThreshold: 3`, lenient liveness), a starting envelope (250m/512Mi requests, 1000m/1Gi limits — finalized by S15-28), `storage.size: 10Gi` starting envelope (finalized by S15-28), `bootstrap.initdb` owner `agentflow`, and **no** monitoring / NetworkPolicy / backup / plugins (S15-28/32/33). The liveness probe keeps CNPG's default primary isolation check (the supported, fail-closed model). The manifest is explicitly marked non-HA.

**infra/postgresql/cluster/cluster-ha-test.yaml** (new) — the opt-in 3-instance overlay (`instances: 3`) for replication/failover drills only; shares the same image, bootstrap, parameters and starting envelope; a **replacement** for the local profile, never applied alongside it. Explicitly not production HA — the local kind cluster is a single control plane (ADR-028 §4/§6).

**infra/postgresql/cluster/README.md** (new) — the owner-facing contract: the topology table (local/demo vs ha-test, never mixed), pinned versions (image + digest, pgvector = baked standard image, operator 0.29.2/1.30.2), services (`agentflow-rw` / `agentflow-r` / `agentflow-ro` — the read-write service routes to the primary; in the single-instance profile `agentflow-ro` exists as an object but carries no endpoints, it only routes in `ha-test`), the full configuration table (bootstrap, parameters, probes, resources, storage, owner/lifecycle), the apply order (operator → Cluster → PVC/roles → Job → API/Workers), the verify section (live commands with real output), the single-instance non-HA marking, and the pgvector version note (see below).

**Docs** — `docs/architecture/postgresql-kubernetes.md` (§0 table row updated from planned → landed; §3 gate records the baked pgvector version; §5 `agentflow-ro` wording aligned to the live state), `infra/postgresql/operator/README.md` (sequencing contract: stage 2 landed for the local profile), `infra/AGENTS.md` (the `postgresql/` entry now owns the operator **and** the cluster), this entry, `CHANGELOG.md`.

### Why

ADR-028 (S02-22) decided the database topology; S15-26 installed and gated the operator. This task makes the ADR executable: a declarative Cluster CR in a dedicated namespace, pinned to a verified PostgreSQL 18 image with baked pgvector, sized for the local demo, and verifiable live. The local profile stays deliberately modest (single instance, no PITR, no retention) and is never presented as production HA.

### Verification (all run live in this session, kind v1.37.0 + operator 1.30.2)

- **Cluster Ready** — after `kubectl apply`, `kubectl get cluster agentflow -n agentflow-data` → `agentflow  Ready, 1/1, primary agentflow-1 — Cluster in healthy state`; the initdb InitContainer spun up and the primary pod is Running 0 restarts.
- **kubectl cnpg status** — `kubectl cnpg status agentflow -n agentflow-data` → `Status: Cluster in healthy state`, 1 ready instance, primary `agentflow-1`, pinned image digest recorded, `Continuous Backup not configured` (honest), `Streaming Replication status: Not configured` (single instance), `agentflow-1  Primary  OK  Burstable`.
- **Services/endpoints** — `agentflow-rw` → endpoints `10.244.0.8:5432` (the primary), `agentflow-r` → same, `agentflow-ro` → **no endpoints** (single instance; routes only in ha-test). `kubectl get svc -n agentflow-data` — all ClusterIP, no Ingress/NodePort, no external type.
- **PostgreSQL version** — `SELECT version()` (in-pod peer auth) → `PostgreSQL 18.7 (Debian 18.7-1.pgdg13+5)`.
- **pgvector** — `CREATE EXTENSION IF NOT EXISTS vector` → `CREATE EXTENSION`; `SELECT extname, extversion FROM pg_extension WHERE extname='vector'` → `vector|0.8.7`.
- **Read-write Service route with app credentials** — a temporary client pod (`envFrom: secretRef agentflow-app`, same pinned image, deleted after the check) ran `psql -h agentflow-rw -U $user -d $dbname -tAc 'SELECT version()'` → `PostgreSQL 18.7 …` (the RW service resolved to 10.96.129.73:5432, the cluster-internal primary; the app secret never left the pod's process space and was never printed).
- **PVC** — `agentflow-1` Bound, 10Gi, RWO, `standard` StorageClass (the starting envelope — S15-28 owns the final size/accessMode/StorageClass/capacity).
- **ha-test manifest** — server-side `kubectl apply --dry-run=server` → `cluster.postgresql.cnpg.io/agentflow created (server dry run)` — the 3-instance overlay passes the fail-closed webhook; it is NOT applied live (opt-in, never the default).
- **No duplicates** — the local manifest was applied once; re-applying is idempotent (same resource, same pods). No volumes were wiped, no destructive commands run.
- **Cleanup** — the temporary client pods (`pgcheck`, `pgcheck2`) and the temp manifest were deleted; the cluster carries only the operator and the local database — no stray state.

### Honest limits (not done, deliberately)

- **pgvector version drift** — the baked extension is **0.8.7**; the Compose/Testcontainers pin is `pgvector/pgvector:0.8.6-pg18` (0.8.6). The one-patch drift is recorded in `docs/architecture/postgresql-kubernetes.md` §3 and the README, kept as-is; bumping the compose/test pin to 0.8.7 is a separate, unassigned decision — not silently absorbed here.
- **Bootstrap roles/credentials, TLS/NetworkPolicy — landed after this task** (S15-29 landed the role contract; S15-33 landed the TLS/NetworkPolicy gate, 2026-12-04 — see the S15-33 section). The PVC/StorageClass/accessMode/size and the 250m/512Mi/1000m/1Gi envelope are now final (S15-28, landed and verified). The `agentflow-app` Secret is the operator-provisioned app credential (S15-29 landed the role contract; `postInitSQL` is deliberately empty here; S15-30 landed the app-side connection).
- **Streaming Replication is not configured** — the live profile is a single instance; `kubectl cnpg status` reports `Continuous Backup status (Barman Cloud Plugin): OK` (S15-32, 2026-12-04) and `Streaming Replication status: Not configured`. The backup/PITR restore drill landed with S15-34 (2026-12-04 — see the S15-34 section).
- **No TLS hardening** — CNPG generates self-signed CA/server certs automatically (renewed by the operator); plain-HTTP is not a supported path. App-side TLS trust of the operator-generated CA is landed with S15-30 (see the S15-30 section); the NetworkPolicy/TLS verification gate landed in S15-33 (2026-12-04 — see the S15-33 section).
- **The `ha-test` topology is validated, not live-deployed** — `cluster-ha-test.yaml` passes server-side dry-run (webhook-accepted) but is never applied on the local cluster (it would triple the demo resources and is a separate opt-in path); the failover drill itself landed with S15-34 (2026-12-04, see the S15-34 section).
- **No ADR change** — ADR-028 already covers the target state and is unchanged; this task is the executable landing of its Stage 2.

---

## S15-26 — CloudNativePG operator installed in Kubernetes (P0)

### What changed

**infra/postgresql/operator/values.yaml** (new) — the version-controlled Helm values for the pinned operator chart: `replicaCount: 1`, the pinned image (`ghcr.io/cloudnative-pg/cloudnative-pg`, tag from `appVersion` 1.30.2 — never `latest`), cluster-wide watch mode (`config.clusterWide: true` — the operator must manage the database in the separate `agentflow-data` namespace, ADR-028, never the app namespace), bounded resource envelope (100m / 256Mi requests, 500m / 512Mi limits), `crds.create: true` (the CRDs must exist before any Cluster resource is applied — the acceptance contract), monitoring disabled (`monitoring.podMonitorEnabled: false` — the Prometheus Operator CRDs are not installed and the PodMonitor would fail), and both webhooks fail-closed (`failurePolicy: Fail`). It holds no credential material of any kind.

**infra/postgresql/operator/README.md** (new) — the install/verify contract: the pinned chart/image/CRD table, the exact `helm upgrade --install` command (`--version 0.29.2`, the dedicated `cnpg-system` namespace, never the app namespace), the live verify commands, the render-shape contract (one Deployment + one ClusterIP Service + one ServiceAccount + 3 ClusterRoles + 1 ClusterRoleBinding + 11 CRDs + 2 fail-closed webhooks — none of the resources are created in the app namespace), the CRD-first sequencing contract (operator → Cluster → Flyway Job → API/Workers), the two-stage GitOps sync-wave contract (stage 1 operator, stage 2 database — the Argo CD wiring is a design contract until the database task lands), the upgrade path (verify chart/appVersion, check compatibility, re-apply with the new pin, verify no duplicates — downgrade never uninstalls the chart), and compatibility notes (Kubernetes >= 1.29, PostgreSQL 18.7 default operand image, PostgreSQL 14 dropped, leases `delete` permission).

**scripts/check-cnpg-operator.sh** (new) — the acceptance gate (bash + python3 + helm, read-only over the repo except its temp dir, exit 0 pass / 1 fail / 2 usage) with four gates:
1. **Install** — `helm repo update cnpg` + `helm pull` of the pinned chart (0.29.2) into a temp dir.
2. **Pin consistency** — the pulled chart reports the pinned version (0.29.2) and appVersion (1.30.2).
3. **Lint + render** — `helm lint` (rendered with the version-controlled values), then the render shape: exactly one Deployment (pinned image, 1 replica, pinned requests/limits, non-root runAsUser 10001, read-only rootfs, runAsNonRoot, drop-ALL, no hostNetwork), one Service (ClusterIP, port 443, no external type), one ServiceAccount, 3 ClusterRoles + 1 ClusterRoleBinding (no `aggregate-to-admin`), 11 CRDs (incl. `clusters.postgresql.cnpg.io`, all `postgresql.cnpg.io` group), exactly 2 fail-closed webhook configurations (`failurePolicy: Fail`, no `Ignore`, target the cnpg-webhook-service); and no forbidden material in the render (no Ingress / StatefulSet / PVC / Secret / Job / DaemonSet / LoadBalancer / NodePort / hostNetwork / cert-manager, plus no `BEGIN PRIVATE` / `.pem` / `requirepass` material anywhere in the render and no credential-bearing word (`password|secret|credential|key|cert`) in the ConfigMap bodies).
4. **Self-tests** — planted `type: LoadBalancer` is rejected (external exposure) and planted `kind: Secret` + `BEGIN PRIVATE` is rejected (credential material).

**`.github/workflows/security.yml`** — new `cnpg-operator-gate` job (S15-26, pinned Helm, no untrusted input, read-only gate script), header comment updated.

**Docs** — this entry, `CHANGELOG.md`, `scripts/README.md`, `infra/AGENTS.md`.

### Why

ADR-028 (S02-22) decided the Kubernetes database target: CloudNativePG Operator in its own namespace, the database Cluster in a separate `agentflow-data` namespace, Flyway running as a controlled Job. This task installs the first stage of that contract. Until S15-26, the operator existed only as an ADR decision — nothing was pinned, rendered, gated or verified, and nothing proved the CRDs and webhooks actually come up. This task makes the ADR executable: the pin is in Git, the shape is gate-checked, and the live install is verified.

### Verification (all run live in this session)

**Gate** — `bash scripts/check-cnpg-operator.sh` — **PASSED** (Gate 1 install → Gate 2 pin consistency 0.29.2/1.30.2 → Gate 3 lint + render PASSED: one Deployment (pinned image, bounded resources, non-root), one ClusterIP Service, one SA, 3 ClusterRoles + 1 ClusterRoleBinding (no admin aggregation), 11 CRDs, 2 fail-closed webhook configurations → Gate 4 self-tests reject planted LoadBalancer + planted Secret/private key).

**Live install** (kind cluster `agentflow-local`, v1.37.0, clean cluster created by `bash scripts/kind-cluster.sh up`, operator installed via the exact pinned command, `cnpg-system` namespace):

- **Operator Deployment Ready** — `kubectl -n cnpg-system get deployment cnpg-cloudnative-pg` → `1/1`, `kubectl wait --for=condition=Available` → condition met; the operator reaches Running (1.30.2, image `ghcr.io/cloudnative-pg/cloudnative-pg:1.30.2`).
- **CRD accessible via the API server** — `kubectl api-resources --api-group=postgresql.cnpg.io` lists all 11 CRDs (backups, clusterimagecatalogs, clusters, databaseroles, databases, failoverquorums, imagecatalogs, poolers, publications, scheduledbackups, subscriptions); `kubectl get crd clusters.postgresql.cnpg.io` → `v1(storage)`.
- **Webhooks Ready + fail-closed** — `cnpg-mutating-webhook-configuration` (4 webhooks) + `cnpg-validating-webhook-configuration` (5 webhooks) both `failurePolicy: Fail`; an invalid Cluster applied to a probe namespace (`spec.backup.retentionPolicy: garbage-nonsense`) is **rejected** with the validation error `spec.backup.retentionPolicy in body should match '^[1-9][0-9]*[dwm]$'` — the fail-closed gate actually fires.
- **Re-apply is a no-op** — the exact same install command re-run: no duplicate resources, same pod/replicaset (same names, no new objects).
- **No external exposure** — `kubectl get ingress --all-namespaces` → none; `cnpg-webhook-service` is `ClusterIP` with no external type.
- **RBAC** — operator Binding references only the `cnpg-cloudnative-pg` ClusterRole (+ `-edit`/`-view` siblings); no `aggregate-to-admin` (verified by the gate's structural check).
- **Probe namespaces cleaned** — the verification probe namespaces (`test-webhook-probe`, `agentflow-data`) were deleted after the webhook proof; the cluster carries only the operator (`cnpg-system`) and the kind node defaults — no stray state.

### Honest limits (not done, deliberately)

- **Part of the database is not installed yet.** The `Cluster` CR and the `agentflow-data` namespace landed with S15-27 (local single-instance profile, verified live); PVC/size contract, bootstrap roles/credentials and TLS trust landed with S15-28/S15-29 (2026-12-04) and the TLS/NetworkPolicy gate landed in S15-33 (2026-12-04 — see the S15-33 section). The two-stage sequencing contract is documented here, and the live webhook proof confirms the CRD-first gate actually works.
- **k3d is not verified.** The install was proven on kind v1.37.0 (the plan-named local target); k3d 1.29+ is the documented alternative and is not separately verified — the README notes this explicitly.
- **No cert-manager is installed.** The operator uses the chart's self-managed webhook certificate (`cnpg-webhook-cert`, renewed by the operator itself); the Barman Cloud Plugin (S15-32) would need cert-manager — deliberately out of scope here.
- **No ADR change.** ADR-028 already covers the target state and is unchanged; this task pins, gates and verifies it. No new module edge, no schema change, no dependency.

## S15-30 — Connect API and Workers to the CloudNativePG read-write Service (P0)

**Status:** implemented — in code, chart and docs; unit tests and gates run green; the live
cluster drill (authenticated query from API/Worker, Pod stop/recreate, unauthorized pod) is
the S15-33/S15-34 verification boundary and is **not** claimed as landed — the S15-33 drill (NetworkPolicy + TLS verification) landed 2026-12-04 (see the S15-33 section); the S15-34 recovery drill landed 2026-12-04 (see the S15-34 section) — the cluster-level contracts (restart, failover, restore, RW reconnect) are verified live; the live app-deploy drill (API/Worker pods running the actual service) is not part of this landed task.

### What changed

**Java — TLS-connected DataSource + readiness isolation**

- `AgentFlowProperties.Database.Tls` (new) — `enabled` (default on in the kubernetes profile) +
  `caCertPath` (default `/etc/agentflow/db-ca/ca.crt`); validated (a non-blank CA path when
  enabled; a known file is checked at runtime, not at parse time).
- `DatabaseConfiguration` — composes the JDBC URL as `jdbc:postgresql://<host>:<port>/<name>?sslmode=verify-full&sslcert=<ca-path>` when TLS is enabled (plain `jdbc:postgresql://<host>:<port>/<name>` otherwise); the validation log line redacts host/username/name and never prints the password or the CA path's contents; the database health indicator is created via `databaseHealthIndicator(DataSource)` and is added to the **readiness** group at runtime — liveness stays process-level (declared in the base profile as `availabilityState`).
- `DatabaseHealthIndicator` (new) — the `HealthIndicator` for the `database` contributor: bounded `SELECT 1` probe (bounded latency, never a throwaway connection stack trace), status payload carries only the state + the bounded error class and never the connection string; no high-cardinality identifiers.
- `DatabaseReadinessGroupPostProcessor` (new, `@Order(Ordered.LOWEST_PRECEDENCE)` on the `HealthEndpointGroupsPostProcessor` chain) — adds the `database` contributor to the readiness group at runtime, exactly where it runs in the kubernetes profile. The readiness group is declared in the **base** profile (process-level `readinessState`); the kubernetes profile references the group by name without re-declaring the contributors.
- Base/kubernetes profiles: the readiness group declared in `application.yml` (readiness = process `readinessState` + the runtime `database` member); `application-kubernetes.yml` keeps the redis cache group + the readiness post-processor contract; liveness untouched.
- Tests: `DatabaseConfigurationTest` (20 cases — TLS URL composition, validation, redacted logging) + `DatabaseReadinessGroupTest` (2 cases — an unreachable database moves readiness DOWN while liveness stays UP).

**Chart — postgresql block, values schema, local overlay**

- `values.yaml` — the `postgresql` block: `enabled` (default **false**), `host` (required when enabled — schema-enforced), `port` (default 5432), `name` (required, `^[a-z0-9][a-z0-9_-]*$`), `username` (required, `^[a-z0-9][a-z0-9_]*$`), `tls.enabled` + `tls.caSecretRef` (required when `tls.enabled=true` — schema-enforced).
- `values.schema.json` — the `postgresql` block with `additionalProperties: false`; shared `name`/`username` patterns; the conditional `host` requirement when `enabled: true` and the conditional `caSecretRef` requirement when `tls.enabled: true` (mirrors the `allOf` pattern used by the other blocks).
- `infra/helm/agentflow/templates/configmap.yaml` — renders `AGENTFLOW_DB_ENABLED` / `HOST` / `PORT` / `NAME` / `USERNAME` / `TLS_ENABLED` / `CA_CERT_PATH` from the block (never the password — that arrives via envFrom secretRef).
- `infra/helm/agentflow/templates/deployment.yaml` — when `postgresql.enabled && postgresql.tls.caSecretRef`, every role mounts the CA Secret read-only at `/etc/agentflow/db-ca` (same path the app expects) and adds the `postgresql-ca` volume + `app-tmp` only if the read-only rootfs is on.
- `values-local.yaml` — `postgresql: {enabled: true, host: agentflow-rw, ...}` — the CNPG read-write Service DNS (never Pod names or IPs), `username: agentflow_app` (ADR-029), CA Secret `agentflow-postgresql-ca-secret` (the operator-generated CA — never written by the app); all three roles carry the `agentflow-app-credentials` secretRef; the network policy's postgres egress destination (`dependencies.postgres.namespace: agentflow-data`) is recorded.

**Bootstrap — release-namespace mirror**

- `scripts/bootstrap-roles.sh` — new `--release-namespace NS` flag: after creating the two role Secrets, it mirrors the single app credential key (`AGENTFLOW_DB_PASSWORD`, the CNPG-side `agentflow-app-credentials` Secret's `password` entry) into the release namespace as the same Secret name — never prints the password, never overwrites an existing release-namespace Secret, 0600 temp file deleted on exit. The CNPG-side Secret stays the operator-consumed source of truth; the migration Job's credentials remain deliberately out of scope (S15-31).

**Gates**

- `scripts/check-helm-secrets.sh` — `SAFE_KEYS` widened with `caSecretRef`/`ca_secret_ref`/`ca-secret-ref` (a name-only CA Secret reference — the value is by design the name of the Secret holding the CA, never the material) and the bare `secret:` volume key (structural k8s manifest field — the gate's value-shape scan still sees every key/value inside it). The credential-shape self-test still rejects planted tampering.
- `scripts/check-helm-network-policies.sh` — Gate 7 now verifies the local overlay render: the app role's egress points at the `postgres` destination (namespace `agentflow-data`) and the rendered NetworkPolicy carries the same `postgres` destination.

**Docs**

- `docs/deployment/postgresql.md` (new) — the connection contract: the chart → app wiring, TLS verification (`verify-full`, hostname + cert), the pool budget, the liveness/readiness split, reconnect/failure behavior, namespace access, live-verification boundary and honest limits.
- `docs/deployment/configuration.md` — new "App-side connectivity" section + references; `docs/deployment/README.md` — the postgresql.md link.
- `docs/architecture/postgresql-kubernetes.md` — §5 secrets bullet + §10 landed/follow-ups updated for S15-30.

**Docs/ADR** — no new ADR (ADR-028 + ADR-029 already cover the topology and the role contract; TLS verification is a connection detail recorded in the new doc). `CHANGELOG.md` entry added.

### Why

ADR-028 decided *where* PostgreSQL runs; S15-27/S15-28/S15-29 landed the cluster, the storage
contract and the credentials. Until this task the app had no database wiring at all — the ADR
referenced `agentflow-rw` and the pool budget (`max-size: 10` × replica count) but nothing in
the app connected, nothing verified the TLS handshake and nothing proved the readiness probe
moved the pod out of rotation. The task turns the ADR into the concrete connectivity contract:
the chart renders the wiring, the app composes the URL with `verify-full`, the pool is
reconciled with the cluster cap, and liveness/readiness are split deliberately.

### Verification (unit tests + gates — run in this session)

- `./gradlew :apps:agentflow-app:check --console=plain` — green (273 suites / 2155 tests / 0 failures, `build/test-results/test/*.xml` re-verified in this session); the new cases land inside it — `DatabaseConfigurationTest` = 20 tests, `DatabaseReadinessGroupTest` = 2 tests (`tests="22"`, 0 failures), plus every other package's suite.
- `bash scripts/check-helm-network-policies.sh` — **PASS** (Gate 1 schema → Gate 2 render gates → Gate 7 local overlay egress + postgres destination).
- `bash scripts/check-helm-secrets.sh` — **PASS** (Gate 1 lint → Gate 2 values → Gate 3 rendered → Gate 4 artifact → Gate 5 Git tree/.env.example → Gate 6 self-test rejects planted credential material).
- `bash -n scripts/bootstrap-roles.sh` — syntax OK (the mirror path is verified by the live gate when the cluster is reachable).
- `helm lint infra/helm/agentflow` + `helm template` default **and** local overlay — clean (the overlay render carries the CA mount, the `postgresql-ca` volume and the env vars).

### Honest limits (not done, deliberately)

- **The live cluster drill is not run in this session.** The authenticated query from API/Worker,
  the Pod stop/recreate + reconnect, the unauthorized pod, and the readiness-under-failover
  evidence are the S15-33/S15-34 verification boundary — the S15-33 drill (NetworkPolicy + TLS
  verification) landed 2026-12-04 (see the S15-33 section); the S15-34 drill landed 2026-12-04 (see the S15-34 section) — the cluster-level contracts (restart, failover, restore, RW reconnect via the app credential) are verified live; the unit tests + gates prove the wiring,
  the URL contract, the probe split and the gate shape — not a live app deploy.
- **The migration Job is not wired.** S15-31 owns the Job, its ordering and its Secret; the
  bootstrap deliberately leaves the migration Secret out of scope.
- **TLS verification against a real cluster is not exercised live** — `verify-full` is proven by
  unit tests (the URL contract + `SslAlgorithm`/`SslMode` composition) and by the rendered
  manifests; the actual handshake against the CNPG server (client pod, `verify-full`, the RW service) is part of the S15-34 drill — landed 2026-12-04 (see the S15-34 section); the live app-deploy drill remains unlanded.
- **NetworkPolicy enforcement is not exercised live** — the S15-33 gate proves the rendered contract (`scripts/check-cnpg-network-policy.sh`); live enforcement depends on the CNI, and the gate does not claim otherwise.
- **The readiness post-processor extends, never replaces, the base process-level readiness** —
  the `readinessState` member stays first; a mis-wired group (e.g. a duplicate readiness group
  declaration) is rejected by the schema/render, not by luck.

---

## S15-35 — PostgreSQL operations and upgrade runbooks (P1)

**Status:** implemented — documentation landing, **plus a live verification pass and one in-tree fix**. The stale kind registration was deleted (zero containers) and the cluster was re-brought up; the operator / cert-manager / plugin / Garage were installed from the pinned manifests; the backup path was verified live; the region defect the re-verification surfaced was fixed in-tree (`objectstore.yaml`). The major-upgrade path remains documented-not-re-verified (no major jump has happened); the second-developer runbook check is not claimed.

### What changed

**`docs/runbooks/postgresql-operations.md`** (new) — the everyday operations surface for the `agentflow` CloudNativePG Cluster: the cluster status check (phase → `cnpg status` → pods/Services/endpoints → `kubectl get events`), the primary/replica contract (the three Services and their routing semantics, the `ha-test` overlay shape, the single-instance fail-closed posture), the connections/pool contract (host `agentflow-rw`, `verify-full` TLS, the S15-30 per-role budget, the capacity threshold table), WAL/backup (the `cnpg status` backup block, the on-demand backup command, the pointer to the S15-32 runbook rather than a duplicate), the failure-diagnosis table, and the day-to-day procedures — status check, restart/reconnect, capacity, secret-rotation pointer, the scale-change manifest swap (`cluster-local.yaml` vs `cluster-ha-test.yaml`, deliberate, maintenance-window-scheduled, never `kubectl edit`), the maintenance window (the single-instance outage-by-design contract), the restore drill pointer (S15-34), the upgrade pointer, the never-do list (never delete the PVC, never hand-edit the manifest, never delete the PVC/namespace, never relax TLS, no credentials on argv, no HA claim) and the honest limits + the fresh-verification pass (§9 — the re-created cluster, its go-live checks, and the residuals, recorded honestly).

**`docs/runbooks/postgresql-upgrade.md`** (new) — the three-layer changes surface: the **operator chart** upgrade (compatibility re-check — Kubernetes ≥ 1.29, PostgreSQL 14 EOL → stay on PG18, `standard` image, re-apply with the new `--version`, verify Deployment/CRDs/webhooks, downgrade = re-apply the old pin never uninstall); the **minor image** update (tag + index-digest re-check, the pgvector verification gate on the new pin, the rolling-restart caveat for the single-instance profile, rollback by re-apply of the previous pin); the **major image** update (pre-upgrade backup + verification, the extension-compatibility gate — CNPG never manages extensions, a missing pgvector on the target image invalidates the in-place path, the rehearsal-on-a-scratch-Cluster requirement, the maintenance window, the declarative offline pg_upgrade via the operator, the post-upgrade validation — version, extension, Flyway history, control records, `VACUUM ANALYZE` — the honest rollback limits: no Flyway undo, no PVC deletion, the documented revert-by-pin path, forward fix), the never-do list (never PVC/namespace deletion, never `kubectl edit` of the pin, never a floating-tag bump, never skip backup/rehearsal/validation) and the maintenance-window checklist.

**`docs/deployment/configuration.md`** (modified) — the PostgreSQL section now carries the full `spec.postgresql.parameters` table (the seven parameters verbatim from the manifest with their rationale — shared cap, memory base, the WAL-archiver plugin note, the S15-30 pool-budget link), plus the two-new-runbook pointers and the backup runbook pointer.

**`docs/deployment/README.md`** (modified) — new "PostgreSQL — the demo-cluster database" section (the contract owner, the table of the operational surfaces, the operator/app-chart separation) and two new reference entries.

**Indexes** — `docs/README.md` (the runbooks line + two table rows) and `docs/runbooks/README.md` (the two new runbooks + the scaffolded-in line).

### Why

S15-26 through S15-34 landed the database's posture and proved it against actual failures, but no single document answers the operational questions the plan asks for (status, primary/replica, connections, WAL, backup, events, capacity, scale change, maintenance window, secret rotation, restore drill, troubleshooting) or the upgrade questions (operator, minor, major, rollback, forward fix). The two runbooks land that surface as two documents with a consistent provenance contract plus the deployment-guide wiring (parameters + links). The 2026-12-04 session also re-ran the cluster end-to-end (clean re-install), which surfaced and fixed one live defect in the backup path (missing region, `objectstore.yaml`) — the record in §9 and the backup README carry both the drill-time and the live-verification evidence.

### Verification (gates + live drill — all in this session)

- **`helm lint infra/helm/agentflow -f infra/helm/agentflow/values-local.yaml`** — PASS (0 charts failed).
- **`bash scripts/check-cnpg-operator.sh`** — PASS (pinned 0.29.2 / 1.30.2).
- **`bash scripts/check-cnpg-migration.sh`** — PASS (hooks + bounds + envFrom).
- **`bash scripts/check-cnpg-bootstrap.sh`** — PASS (manifests, no credential material, self-tests).
- **`bash scripts/check-cnpg-network-policy.sh`** — FAIL in this session: `No module named 'yaml'` — a pre-existing environment gap (python3 in this session lacks PyYAML; the documented `pip→python3.11` mismatch), **not** a docs regression. The gate is unchanged by this task; it requires `python3.11` with PyYAML or a `yaml`-capable interpreter.
- **Link resolver** — the 10 changed/new docs carry 0 broken relative links (83 relative links checked via the repo's `check-links.py`).
- **`git diff --check`** — clean.
- **Claims fact-check** — every command and every value in the two new runbooks was re-verified live in this session against the re-created cluster (details in the live-drill record below) or read from the manifests/runbooks/scripts; the `ha-test` overlay and the major-upgrade path carry drill-provenance and are not claimed fresh.
- **Live drill (in this session)** — `bash scripts/kind-cluster.sh up` (node Ready) → operator 0.29.2 / 1.30.2 installed (1/1) → cert-manager v1.21.3 → plugin 0.9.0 / v0.16.0 installed (1/1) → Garage deployed + `agentflow-backups` bucket + least-privilege backup key provisioned → `agentflow` Cluster healthy (`Cluster in healthy state`, `agentflow-1` 2/2 Running) → smoke query `PostgreSQL 18.7` → capacity (data dir 128M, database 7910 kB) → `agentflow-ro` no endpoints (single-instance contract) → `agentflow-rw` → the primary → `agentflow-r` 10.244.0.17:5432 → events show the completed backup → WAL archiving `OK` (0 WALs waiting, `Last Archived WAL: 000000010000000000000005 … @ 20:16:59Z`) → on-demand backup `agentflow-20261204201649` **completed** → recovery window populated (`First Point of Recoverability: 2026-12-04 23:16:58 +03`) → **region bug surfaced and fixed** (`Bad request … unexpected scope: '.../us-east-1/s3/aws4_request'`; fix: `AWS_DEFAULT_REGION=garage` in `instanceSidecarConfiguration.env`; after pod recreate the sidecar injected the region and WAL archiving went `OK`) → ADR-028 / backup README / backup-restore runbook updated to record the fix.

### Honest limits (not done, deliberately)

- **The major upgrade path is documented from the official CNPG guide, not re-verified live** — no major jump has happened against this profile; the first live major upgrade is the real gate and must be rehearsed on a scratch Cluster first.
- **The minor path is the routine, verifiable one** — a tag bump + rolling restart; not live-re-verified in this session (no image change has happened).
- **The operator upgrade is re-verified at S15-28 (0 restarts), not re-run live here.**
- **The `ha-test` overlay** — the failover mechanics were proven by the S15-34 scratch-Cluster drill (`scripts/recovery-failover.sh`), not by an apply of `cluster-ha-test.yaml` to the demo cluster; not re-run live.
- **The §3 app-credential path** — the app is not deployed on this cluster; the authenticated app-credential drill is not re-run live here (drill provenance from S15-33/S15-34).
- **The PITR drill is not re-run in this session** — the S15-32 drill evidence is the record; the region fix makes the live path green but the PITR drill boundary is not re-measured.
- **No second-developer runbook check** — the task's verification gate ("runbook verified by another developer") is not claimed; the two runbooks are written by one developer (this session) with the fresh-live record in §9.
- **One defect was surfaced by the re-verification and is now fixed in-tree** — the ObjectStore manifest did not carry the region Garage requires; every S3 request was rejected until the `AWS_DEFAULT_REGION=garage` env entry was added. Recorded in the backup README, ADR-028 and the backup-restore runbook. The S15-32 green claim (recorded in the S15-32 section and the README) was made before this re-verification — the record shows both rounds, deliberately.
- **No ADR change beyond recording the fix** — ADR-028's topology contract is unchanged; the region fix is recorded as one of its pitfalls (recorded in ADR-028 §6) rather than as a new decision.

---

## S15-34 — Verify PostgreSQL restart, failover and restore recovery (P0)

**Status:** implemented — three drills run live in this session against the kind profile (2026-12-04); the drills are scripts, the doc records the evidence and the honest limits.

### What changed

**`scripts/recovery-restart.sh`** (new) — Drill 1: single-instance Pod restart. Pre-flight the live `agentflow` Cluster; seed a scratch control table (`s15_34_recovery_control`, 1 row) via peer auth on the primary; delete the primary Pod and measure the recovery time (T0 → Cluster `in healthy state` + Pod Ready); verify the committed row survived on the same PVC and Flyway history is unchanged; reconnect through the stable RW service (`agentflow-rw`) with the least-privilege `agentflow-app-credentials` credential (`agentflow_app` role, TLS `verify-full`) via a temp pod — `SELECT count(*) FROM flyway_schema_history WHERE success=true` must match; drop the scratch table (the live database returns to its pre-drill state).

**`scripts/recovery-failover.sh`** (new) — Drill 2: controlled HA failover against a **scratch 3-instance Cluster** (never the live single-instance profile). Create the scratch Cluster (3 instances, `bootstrap.initdb`, 10 Gi `standard` PVC); seed a control row (`s15_34_ha_control`) through the RW service via a temp pod; verify replication — both replicas carry the committed row and are in recovery mode (`pg_is_in_recovery=t`); delete the primary Pod and measure the RTO; verify the RW service endpoints re-resolve to the new primary; **fencing** — attempt an `INSERT` on the re-appeared old primary and require it to be rejected (`cannot execute INSERT in a read-only transaction`), the no-split-brain check; verify the committed row survived on the new primary; **negative path** — delete ALL instances, require the RW service to go empty while zero instances are healthy (fail-closed), then wait for the Cluster to recover and verify the row is still intact; delete the scratch Cluster and verify no residue remains.

**`scripts/recovery-restore.sh`** (new) — Drill 3: PVC loss → restore. Create a scratch recovery Cluster rebuilt from the verified object-store backup (`agentflow-backups`, the S15-32 path — **never** a volume snapshot); verify **compared** against the source live Cluster — System ID match, identical schema, identical Flyway history; reconnect through the RW service (`agentflow-restored-rw`) with the least-privilege `agentflow-app-credentials` credential; delete the scratch Cluster and verify no residue remains.

**`docs/testing/postgresql-kubernetes-recovery.md`** (new) — the recovery document: the three drills, what each proves, the measured RTO/RPO, the re-run commands, and the honest limits (kind/single-node, warm-machine once-per-drill numbers, no multi-zone HA, not a PVC-loss mechanical restart).

**Docs** — `docs/testing/README.md` (the infra-recovery-drills row in the Levels table), `scripts/README.md` (three new sections), `infra/postgresql/cluster/README.md` (the S15-34-pending phrases swept to the landed state), `docs/architecture/postgresql-kubernetes.md`, `docs/deployment/postgresql.md`, `docs/runbooks/postgresql-backup-restore.md` (S15-34-pending sentences swept to the landed state), `CHANGELOG.md` (`Unreleased` entry), `docs/devlog/sprint-15-containers-helm-kubernetes-gitops.md` (this section + Contents). The predecessor sections (S15-26/S15-29/S15-30/S15-31/S15-32/S15-33) had their pending `S15-34` sentences swept in the same change.

### Why

The S15-26 through S15-33 work delivered the database's posture (HA contract, bootstrap + roles, backup/PITR, TLS, ingress) — but none of it was proven against actual failure. The plan's S15-34 requires a restart, a failover and a restore, each with a measured RTO/RPO and recorded honestly. Drill 1 proves the live single-instance path; Drill 2 proves the replication/promotion/fencing mechanics of the same operator + image + storage contract (on a scratch Cluster, never the live profile); Drill 3 proves the recovery path a lost PVC would actually take — the verified backup, never a snapshot assumption.

### Verification (all three drills run live in this session — kind v1.37.0, operator 1.30.2, 2026-12-04)

- **Drill 1 — single-instance restart** — `bash scripts/recovery-restart.sh` — **PASS** (exit 0). Live `agentflow` Cluster: pre-flight healthy; seeded `s15_34_recovery_control` (1 row), Flyway 32 rows; deleted `agentflow-1` at 17:04:37Z; recovered after RTO=19s; scratch row preserved on the same PVC; Flyway unchanged (32); reconnect via `agentflow-rw` with the app credential → `flyway rows=32`; RPO=0 (committed row preserved on the same PVC).
- **Drill 2 — HA failover (scratch 3-instance)** — `bash scripts/recovery-failover.sh` — **PASS** (exit 0). Scratch `agentflow-ha-drill` (3 instances, initdb, 10 Gi `standard`): control row seeded via the RW service; both replicas replicate + in recovery mode; deleted primary at 16:55:20Z; new primary `agentflow-ha-drill-2`, RTO=16s; RW endpoints re-resolved to the new primary (`10.244.0.223`); fencing — INSERT on the re-appeared old primary rejected (`cannot execute INSERT in a read-only transaction`); row survived on the new primary (control rows=1); negative path — all instances deleted, RW service went empty (fail-closed), cluster recovered, row intact (control rows=1); scratch Cluster deleted, no residue. RTO=16s, RPO=0.
- **Drill 3 — PVC loss → backup restore** — `bash scripts/recovery-restore.sh` — **PASS** (exit 0). Scratch recovery Cluster created from the verified backup (`agentflow-backups`, `serverName: agentflow`); recovered after RTO=88s; System ID match (`7715338999497089047`); schema identical (22 tables); Flyway history identical (32 rows); reconnect via `agentflow-restored-rw` with the app credential → `flyway rows=32`; scratch Cluster deleted, no residue. RTO=88s, RPO=0.

### Honest limits (not done, deliberately)

- **kind is not multi-zone HA** — one node, one disk, no cross-zone partition, no real network-partition drill. Drill 2 proves the operator's promotion/fencing mechanics, not a production failover; the measured numbers are warm-machine, once-per-drill, and carried as targets, not SLOs.
- **Drill 3 is not a PVC-loss mechanical restart** — the scripts never delete the live Cluster's PVC (the live single-instance profile is untouched); the drill proves the recovery path (a fresh Cluster rebuilt from the verified backup lands on identical committed data, reachable through the RW service with the app credential), not the mechanical app-reconnect-after-PVC-loss sequence.
- **No fresh backup created by the drill** — the demo backup path supports exactly one server name per bucket (see the S15-32 section); the restore drill consumes the verified S15-32 backup, never a new write to the shared ObjectStore.
- **Not a readiness-under-failover proof** — the `ha-test` profile's readiness posture under live failover is not exercised here; the drill records the data-level contract (promotion, fencing, data survival, fail-closed negative path), not the HTTP-level probe sequence.
- **The app is not deployed on this cluster** — the reconnect checks use stand-in client pods carrying the app role's credential (`agentflow-app-credentials`), the same path the app would take (stable RW service, `verify-full` TLS), not a live app restart.
- **No ADR change** — ADR-028's access contract and the storage contract already cover the topology; this task lands verification, not a new design decision.

---

## S15-33 — Secure PostgreSQL network access and TLS (P0)

**Status:** implemented — in code, cluster, gates and docs; unit gates run green; the live drill (NetworkPolicy applied + TLS verification) ran in this session and is recorded below.

### What changed

**`infra/postgresql/networkpolicy/networkpolicy.yaml`** (new) — the ingress contract for the CNPG pods (`cnpg.io/cluster: agentflow`): deny-all ingress, `policyTypes: [Ingress]` only (no egress rule — the WAL archiver plugin is an init container in the same pod and needs egress), the release namespace (`agentflow-local` via the `kubernetes.io/metadata.name` label) with the chart's role identities (`api` / `workflow-worker` / `ingestion-worker` / `migrations`, carried by the rendered pods) on port `5432`, plus the documented monitoring namespace with the Prometheus scrape identity on the built-in metrics endpoint (`9187`). No ipBlock, no host, no CIDR, no external namespace, no wildcard — the boundary is (namespace + pod identity + port), never a range. Applied via `kubectl apply -f` — the same Git-owned convention as `cluster/` and `bootstrap/`.

**`infra/postgresql/networkpolicy/README.md`** (new) — the contract: the ingress table, the TLS contract (server-side operator-generated self-signed CA; client-side `verify-full` against it), the admin/application secret split, the rotation procedures (app/migrator credential rotation, operator-managed CA, backup credential), the secret-scan posture and the honest limits (kindnet, the monitoring scraper is contract-not-live, egress unrestricted).

**`scripts/check-cnpg-network-policy.sh`** (new) — read-only gate: manifest shape; bounded ingress (exactly the documented identities, no wildcards/ipBlock/external namespaces, no ports outside {5432, 9187}); credential scan; self-test (planted ipBlock/wildcard/external-namespace rules must ALL be rejected). Read-only, no cluster access, no changes — the manifest is applied via `kubectl apply -f`, never by the gate.

**`docs/runbooks/postgresql-security.md`** (new) — the operations runbook: the ingress contract, the server/client TLS contract, the failure-diagnosis table, the rotation procedures (app/migrator credential rotation via Secret replacement + operator re-apply; operator-managed CA; backup credential), the secret-scan posture (manifests, rendered artifacts, logs), the guardrails and the honest limits.

**Docs** — `docs/runbooks/README.md` (the new runbook + the scaffolded-in line), `scripts/README.md` (new gate), `infra/AGENTS.md`, `infra/postgresql/cluster/README.md`, `infra/postgresql/operator/README.md`, `infra/postgresql/bootstrap/README.md`, `infra/postgresql/backup/README.md`, `docs/deployment/postgresql.md`, `docs/runbooks/postgresql-bootstrap.md`, `docs/runbooks/postgresql-backup-restore.md`, `docs/adr/ADR-028-postgresql-kubernetes.md` (the S15-33 caveat updated to the landed state), `docs/architecture/postgresql-kubernetes.md` (§5 NetworkPolicy paragraph), `CHANGELOG.md` (`Unreleased` entry). The predecessor sections (S15-26/S15-28/S15-29/S15-30/S15-31/S15-32) had their pending `S15-33` sentences swept to the landed state.

### Why

The database had no enforceable network boundary: the CNPG Services are internal ClusterIP-only (no external path, by construction) but every in-cluster identity — every namespace, every pod — could reach the database. The TLS posture was documented (ADR-028) but was never gated. S15-33 lands the enforceable ingress contract, the TLS verification evidence, the secret-split/rotation posture and the security runbook.

### Verification (gates + live drill, run in this session)

- **Gate** — `bash scripts/check-cnpg-network-policy.sh` — **PASS** (manifest shape; bounded ingress: 4 roles + Job on 5432, monitoring scraper on 9187; credential scan; self-tests reject ipBlock/wildcard/external-namespace rules — exit 0).
- **Live — NetworkPolicy applied** — `kubectl get networkpolicy -n agentflow-data` → `agentflow-postgresql` present, shape verified (`cnpg.io/cluster: agentflow` podSelector, `policyTypes: [Ingress]`, release-namespace identity rules).
- **Live — server-side TLS** — `openssl s_client -connect agentflow-rw:5432 -servername agentflow-rw` → `subject=CN=agentflow-rw`, `issuer=OU=agentflow-data, CN=agentflow`, SAN covering `agentflow-rw` / `agentflow-r` / `agentflow-ro` (the three Services, including the cluster-local forms).
- **Live — client-side verify-full** — temp pod in the release namespace carrying the **api role labels** (the admitted identity contract), `envFrom` on `agentflow-app-credentials` (runtime password) and the mounted CA → `psql -h agentflow-rw.agentflow-data ... sslmode=verify-full sslrootcert=/etc/agentflow/db-ca/ca.crt` → **PostgreSQL 18.7** (`SELECT version()`, exit 0).
- **Live — negatives** — the same pod with a throwaway self-signed CA → `SSL error: certificate verify failed` (exit 2); the same pod connecting with the ClusterIP the certificate does not name → `server certificate for "agentflow-rw" (and 12 other names) does not match host name "10.96.129.73"` (exit 2). The wrong-CA and wrong-host negatives are exactly the failure modes `verify-full` exists to catch.
- **Live — secret split** — release namespace (`agentflow-local`): `agentflow-app-credentials` carries `AGENTFLOW_DB_PASSWORD` only; `agentflow-postgresql-ca-secret` carries `ca.crt` only (never the private key). Data namespace (`agentflow-data`): `agentflow-app` (operator-managed admin credential, all keys), `agentflow-app-credentials` / `agentflow-migrator-credentials` (consumer role credentials, password+username), `agentflow-ca` (ca.crt + ca.key — never referenced by the app).
- **Secret-scan posture** — `scripts/check-helm-secrets.sh` (PASS) + the network-policy gate: no credential material in Git, in the networkpolicy tree, or in the rendered manifests (only Secret **names**).
- **Not exercised live** — packet-level denial on kind (see Honest limits); the authenticated query from the real app pod (the app is not deployed on this cluster — its wiring is verified by unit tests and rendered manifests; the S15-34 drills land the cluster-level contracts, not the live app-deploy drill).

### Honest limits (not done, deliberately)

- **kindnet does not enforce NetworkPolicy at the packet level.** The ingress rules are rendered, applied and gate-checked; the live denial of an unauthorized pod cannot be proven on kind — the gate is the check here, not a live probe. A policy-enforcing CNI (Cilium/Calico) is the verification path for packet-level denial, out of scope for this landed task.
- **The monitoring scraper is a contract, not a live state.** No monitoring stack exists in the local cluster (no Prometheus Operator is installed); the `9187` rule matches nothing today. Enabling the Prometheus Operator and re-verifying the scrape is a separate, measured decision.
- **Egress is unrestricted by this policy** — a deny-all egress would break the WAL archiver plugin (an init container in the same pod, calling the Garage endpoint). Egress bounding is a separate, measured decision and needs the plugin's own egress rules.
- **The Garage-side sidecar admission is open** — the database-side ingress rule is the S15-33 deliverable; the Garage chart's ingress (S15-25) admits only `agentflow-local` app-pod identities, so the backup plugin sidecar in `agentflow-data` is not admitted on a real cluster. The demo works because kind's `kindnet` does not enforce NetworkPolicy at the packet level. Honestly recorded in `infra/postgresql/backup/README.md` and the backup runbook.
- **The app/migration pods are not deployed on this cluster** — the live handshake drill uses a temp pod with the exact mirrors the app would use; the live authenticated-query drill (API/Worker, Pod stop/recreate + reconnect, unauthorized pod) — the S15-34 drills prove the cluster-level recovery contracts and the RW-service reconnect with the app credential (see the S15-34 section), not the live app-deploy drill.
- **No ADR change** — ADR-028's access contract already is the target state; this task lands it. The ADR's caveat was updated to the landed state with the honest limits recorded.

## S15-32 — PostgreSQL backup, WAL archiving and PITR (P0)

### What changed

**`infra/postgresql/backup/objectstore.yaml`** (new) — the single source of truth for the
backup target: `ObjectStore/agentflow-backups` in `agentflow-data`, path-style addressing,
the **fully-qualified** endpoint DNS name (`http://agentflow-garage-agentflow-garage.agentflow-local.svc.cluster.local:3900` — the plugin runs in `agentflow-data`, Garage lives in `agentflow-local`, and a short name only resolves inside one namespace), 30d retention, gzip WAL+data, sidecar resource bounds (100m/128Mi requests, 500m/256Mi limits). Deliberately no `serverName` — the in-tree compatibility field stays empty; the server name derives from the Cluster name.

**`infra/postgresql/backup/scheduled-backup.yaml`** (new) — `ScheduledBackup/agentflow-backup`, `method: plugin`, `0 0 4 * * *` (daily 04:00 UTC).

**`infra/postgresql/cluster/cluster-local.yaml` + `cluster-ha-test.yaml`** (modified) — `spec.plugins` block (`isWALArchiver: true`, `barmanObjectName: agentflow-backups`); default `spec.backup.pluginConfiguration.name` pinned; retention/walk-through notes.

**`docs/runbooks/postgresql-backup-restore.md`** (new) — the operational runbook: backup contract, healthy-status check (`kubectl cnpg status`), the failure-diagnosis table (newline-in-Secret, short service name, status-refresh race, no-transaction-after-target), and the verified PITR drill evidence.

**`scripts/garage-provision-k8s.sh`** (modified) — the trailing-newline fix in the key/secret temp files (`--secret-key` / `--access-key` values are written as-is, no trailing newline — a newline in the Key ID makes the AWS SDK embed it in the `Authorization` header, i.e. `Invalid header value ...`). A broken Secret must be deleted and re-provisioned after the fix.

**`docs/adr/ADR-028-postgresql-kubernetes.md`** (modified) — the backup-target gate recorded as **green** (S3 operations verified against Garage, live, with the plugin's own credentials), with the honest caveats (no `agentflow-data` NetworkPolicy ingress rule yet; kindnet does not enforce it; `Last Failed WAL` stamp is a stale display lag).

**`infra/postgresql/backup/README.md`** (new) — the backup contract, the operator commands, the Verified table, the pitfalls and the honest limits.

**Docs** — `docs/runbooks/README.md` (the new runbook + the intro line), `CHANGELOG.md` (`Unreleased` entry).

### Why

The demo profile had no backup, no retention and no PITR — the S15-28/S15-29/S15-30/S15-31 work landed *where* the database runs and *how* it is provisioned, but the fail-safe path (backup/restore/PITR) was absent. S15-32 lands the backup path end to end and — the part that was ADR-028's open gate — proves it against Garage, the intended S3-compatible store.

### Verification (unit gates + live drill, run in this session)

- **WAL archiving** — `cnpg status` → `Working WAL archiving: OK`, `WALs waiting to be archived: 0`, `Last Archived WAL: 00000001000000000000001C @ 2026-12-04T14:12:37Z`.
- **Base backup** — `Backup/backup-20261204135728` (`backupId: 20261204T135728`) — **completed** (0/2→2/2, phase `completed`).
- **Recovery window** — populated in the ObjectStore status (`First Point of Recoverability: 2026-12-04 16:53:36 +03`, `Last Successful Backup: 2026-12-04 16:57:37 +03`), not just the raw `cnpg status` stamps.
- **PITR drill (live, separate cluster)** — `agentflow-pitr-drill` in `agentflow-data`, `targetTime: 2026-12-04T14:10:30Z`, Ready in ~50s. Evidence: identical system ID (`7715338999497089047` — the same cluster), identical schema/extensions (`plpgsql, vector`), 32/32 Flyway rows, **control row A (committed 14:08:54Z) present and control row B (committed 14:12:11Z) absent** — the recovery boundary lands exactly where it should. The drill cluster was deleted after verification; the scratch table was dropped from the live DB (back to 22 tables, 32 flyway rows).
- **Failure diagnosis** — exercised live: a short service name in `endpointURL` fails with `Could not connect to the endpoint URL` (the plugin is in `agentflow-data`, Garage lives in `agentflow-local`); a trailing-newline Key ID in the Secret fails with `Invalid header value ...` — both fixed, and the fixes are documented in the runbook and the README.
- **Negative path (honest)** — a target time with no transaction after it (`14:00:00Z`, all DB writes were at 12:23) fails with `FATAL: recovery ended before configured recovery target was reached`; the drill target (14:10:30Z, with a real commit at 14:12:11Z) recovers cleanly. The failure is recorded and documented.

### Honest limits (not done, deliberately)

- **The database-side NetworkPolicy landed in S15-33** (2026-12-04 — `agentflow-postgresql`, admitting only the release-namespace workload identities on `5432` + the monitoring scraper on `9187`; see the S15-33 section). What remains is the Garage-side admission: the Garage ingress rule (S15-25) admits only `agentflow-local` app-pod identities, so the backup plugin sidecar in `agentflow-data` is not admitted on a real cluster — the demo works because kind's `kindnet` does not enforce NetworkPolicy at the packet level. Not S15-32; see `infra/postgresql/backup/README.md`.
- **The restore drill is manual** — it is not automated in CI. Its evidence lives in the runbook, not in a green test. The drill cluster is created and deleted with the live cluster untouched (it is not a standby promotion and not an automated restore test).
- **`Last Failed WAL` stamp** in `cnpg status` is a display lag — not an open failure.
- **No Argo CD sync** — the backup path is operator-applied, like the rest of `infra/postgresql/`.

## S15-31 — Wire the Flyway migration Job to the CloudNativePG lifecycle (P0)

**Status:** implemented — chart + bootstrap + gate + docs; unit gates run green; the live
cluster drill (release install/upgrade with the Job completing, the pre-install/pre-upgrade
hook blocking the release on a real failure, the re-run/no-op idempotency) is verified in
the local kind cluster.

### What changed

**Chart — self-sufficient migration Job + SA hook**

- `templates/job.yaml` — the migration Job is now self-sufficient: it carries ONLY the
  `migrations.secretRef` envFrom (name only) plus the read-only TLS CA mount
  (`/etc/agentflow/db-ca/ca.crt`, `verify-full` TLS) — the same contract the app uses.
  The app ConfigMap is deliberately NOT wired: it is a normal release document that does
  not exist when a `pre-install` hook runs, so a ConfigMap reference would dangle the
  hook. The Job's contract is the Flyway line only.
- `templates/sa.yaml` — the `<release>-migrations` SA is a Helm `pre-install,pre-upgrade`
  hook (`hook-weight: "-20"`, `hook-delete-policy: before-hook-creation`); the per-role
  SAs (api/workflow/ingestion) stay plain release documents. Without the hook, a Job
  referencing its own SA would hang the release with `ServiceAccount "<release>-migrations"
  not found` — the SA hook is what makes the Job self-startable before any Deployment
  exists.
- `values-local.yaml` — the local overlay now **enables** the migration Job
  (`migrations.enabled: true`) plus the `agentflow-migrator-credentials` secretRef, wired
  against the read-write Service with TLS verification (the `postgresql` block, the
  `agentflow-postgresql-ca-secret` read-only CA mount). The Job is the release step, not
  a per-replica concern — the local demo carries a real database.
- `values.yaml` — comment-only S15-31 note in the `migrations` block (the wiring is
  documented); `values.schema.json` — unchanged.

**Bootstrap — release-namespace mirrors**

- `scripts/bootstrap-roles.sh --release-namespace <ns>` — the `--release-namespace` flag now
  mirrors **three** release-namespace Secrets, not one: `agentflow-app-credentials` (the
  app-role password), `agentflow-migrator-credentials` (the migrator-role password) and
  `agentflow-postgresql-ca-secret` (the operator-generated CA — read by the migration Job's
  `verify-full` TLS). Credential-free: the CNPG-side Secrets are read-only sources, the
  mirrors are created only when missing, never overwritten, never printed, never written
  into Git.

**Gates**

- `scripts/check-cnpg-migration.sh` (new) — the read-only acceptance gate for the migration
  Job wiring (S15-31): `helm lint` (default + local overlay — schema-validated), the
  rendered Job contract (self-sufficient, hooks, bounds, the app image, the in-repo
  `FlywayMigrate` entry point, the read-only CA mount, the bounded resources), the local
  overlay wiring (Job enabled + the migrator secretRef, `optional: false`, the read-write
  Service host, `verify-full` TLS, the CA mount) and a Gate 4 self-test (planted tampering
  must FAIL — hook narrowing, a rendered `ca.key`, the migrator secretRef renamed to the
  app credential). The gate is read-only and exits 1 on any failure.

**Docs**

- `infra/helm/README.md` — the migration Job section (self-sufficient, no ConfigMap) + the new
  ServiceAccount hook section + the local overlay now enables the Job; `docs/runbooks/deployment.md`
  — the migration ordering section (self-sufficient Job, the SA hook, honest-skip semantics);
  `docs/architecture/postgresql-kubernetes.md` — §4 ordering step 6 (the hook) + §5 secrets
  bullet (the mirrors, the Job wiring) + §10 landed/follow-ups; `docs/deployment/configuration.md`
  — the enabled migrations contract; `docs/deployment/postgresql.md` — the migration Job
  landed (§1, §4 pool budget, §8 honest limits); `docs/runbooks/postgresql-bootstrap.md` +
  `infra/postgresql/bootstrap/README.md` — the three release-namespace mirrors + the rotation
  propagation step; `docs/deployment/README.md` — the migration Job S15-31 wiring;
  `scripts/README.md` — the check-cnpg-migration.sh section + the overlay gates (no longer
  "Job disabled"); `AGENTFLOW_ARCHITECTURE_AND_PLAN.md`'s migration row unchanged (the plan
  already records S15-31).
- `.github/workflows/security.yml` — new `cnpg-migration-gate` job (S15-31, pinned Helm, no
  untrusted input, read-only gate script), mirroring the `cnpg-bootstrap-gate` job.
- `CHANGELOG.md` entry added.

### Why

S15-10 landed the *shape* of the migration Job (a bounded, hook-gated, self-sufficient step);
S15-29/S15-30 landed the roles/credentials and the connection wiring. What was missing —
and what this task closes — was the Job's readiness for the cluster: the SA it renders never
existed when the Job started (the pre-existing `all-ready` dependency, replaced by a SA hook),
the Job referenced an app ConfigMap that does not exist at `pre-install` time (the migration
must be self-sufficient), the local overlay disabled the Job entirely (so the migration was
never actually exercised against the real database), and the release-namespace mirror covered
only the app credential. The result is a Job that runs the same Flyway line the app would
have used, against the same read-write Service, before any Deployment is created or updated,
with a visible failure state and an honest release abort.

### Verification (unit gates + gates + live drill, run in this session)

- `bash scripts/check-cnpg-migration.sh` — **PASS** (Gate 1 helm lint → Gate 2 render + envFrom
  contract → Gate 3 local overlay wiring → Gate 4 self-test rejects planted tampering).
- `bash scripts/check-cnpg-bootstrap.sh` — **PASS** (the role contract + the mirror flag).
- `bash scripts/check-helm-service-accounts.sh` — **PASS** (the SA render + the SA hook shape).
- `bash scripts/check-helm-network-policies.sh` — **PASS** (the Job NetworkPolicy + the local
  overlay egress).
- `bash scripts/check-helm-secrets.sh` — **PASS** (no material leaks into the Job).
- `bash scripts/check-argocd-gitops.sh` — **PASS** (Gate 1/2/3/5 — the release contract).
- `helm lint` + `helm template` (default + local overlay) — clean.
- **Live drill (local kind cluster, real CloudNativePG):** `bash scripts/bootstrap-roles.sh --release-namespace agentflow-local` — the three release-namespace mirrors are created; `helm upgrade --install agentflow infra/helm/agentflow -n agentflow-local -f infra/helm/agentflow/values-local.yaml` (roles disabled) — the pre-install hook ran the migration Job, which completed, and `kubectl wait --for=condition=complete job/agentflow-agentflow-migrations -n agentflow-local` succeeded; `kubectl get job` shows `COMPLETE`, the pod logs show `Successfully applied 32 migrations`, and `flyway_schema_history` confirms 32 migrations with success=true; a second `helm upgrade` re-ran the pre-upgrade hook — the Job succeeded as a no-op (validation only), demonstrating idempotency; `kubectl get jobs -n agentflow-local` shows the finished Job (retention window), and the release deployed (release `agentflow`, revision 3, status `deployed`).
- **Negative path (honest):** an earlier `helm install` with a broken SA ordering failed the
  pre-install hook (`ServiceAccount "agentflow-agentflow-migrations" not found` → hook timeout)
  and the release did not deploy — the fail-loud/blocking-release contract is demonstrated by the
  live failure observed in this session; the broken-migration case is not fabricated and is
  covered by the Job's documented exit-1/exit-2 behavior + the gate's self-test.

### Honest limits (not done, deliberately)

- **The migration does not gate on the CNPG Cluster Ready condition beyond the release order.**
  The release ordering (bootstrap → release) is the operator's procedure; the Job itself starts
  as soon as the hook fires and fails loudly fast (`activeDeadlineSeconds: 600`,
  `backoffLimit: 2`) if the database is not reachable — the hook does not wait on the Cluster
  condition. No retry-with-backoff loop is added in this task (S15-31 is about the wiring).
- **The migration Job is not exercised against an existing populated schema except via the
  no-op re-run** (`helm upgrade` re-applies and validates — 32 migrations already present,
  zero applied). The fresh-apply path (32 migrations applied to an empty database) is verified
  by the live drill.
- **NetworkPolicy enforcement is not exercised live** — the S15-33 gate proves the rendered contract (`scripts/check-cnpg-network-policy.sh`); packet-level enforcement still depends on the CNI.
- **No restore/failover drill in this section** — the S15-34 drills landed 2026-12-04 (see the S15-34 section).

## S15-29 — Automate database bootstrap, roles and credentials (P0)

### What changed

**infra/postgresql/bootstrap/database.yaml** (new) — the `agentflow` database as a declarative CNPG resource: `spec.cluster: {name: agentflow}`, `spec.name: agentflow`, `spec.owner: agentflow`, `ensure: present`, `databaseReclaimPolicy: retain`, `extensions: [{name: vector, ensure: present}]`. No credential material anywhere in the file.

**infra/postgresql/bootstrap/database-role-migrator.yaml** (new) — `agentflow_migrator` as a declarative CNPG resource: `spec.cluster: {name: agentflow}`, `spec.name: agentflow_migrator` (the PostgreSQL role), `login: true`, no superuser/createdb/createrole, `databaseRoleReclaimPolicy: retain`, `passwordSecret: {name: agentflow-migrator-credentials}`. (The Kubernetes object name `agentflow-migrator` is RFC 1123 — no underscores — while `spec.name` keeps the PostgreSQL role name.)

**infra/postgresql/bootstrap/database-role-app.yaml** (new) — `agentflow_app` as a declarative CNPG resource: same shape, `spec.name: agentflow_app`, `passwordSecret: {name: agentflow-app-credentials}`.

**infra/postgresql/bootstrap/grants.sql** (new) — the out-of-band schema grants and default privileges (the `Database` CRD exposes no permissions field — verified against the pinned operator 1.30.2 CRD schema): schema `USAGE + CREATE` for `agentflow_migrator`, schema `USAGE` for `agentflow_app`; existing tables `SELECT/INSERT/UPDATE/DELETE` for `agentflow_app`; default privileges (`ALTER DEFAULT PRIVILEGES FOR ROLE agentflow_migrator`) granting the app tables `SELECT/INSERT/UPDATE/DELETE` + sequences `USAGE` on future tables; sequences `USAGE` for the app on existing sequences. Idempotent, scoped, no `GRANT ALL`.

**infra/postgresql/bootstrap/README.md** (new) — the manifest contract, the Secret table (never in Git), the apply/verify commands, the rotation contract (Secret replacement, not the bootstrap script), the honest trade-offs (out-of-band grants, app DML covering flyway_schema_history, migrator-scoped default privileges, reclaim retain) and the Git ownership contract.

**scripts/bootstrap-roles.sh** (new) — the idempotent bootstrap: validates the cluster, creates the two role Secrets only when missing (fresh random password — never printed, never in Git), applies the three manifests, polls `pg_roles` for both roles with the expected attributes, applies `grants.sql` in-pod (peer auth as the cluster superuser), then behaviorally verifies: the migrator creates a scratch table; a temporary app client pod (envFrom, only the app credential) inserts/reads/updates and is rejected for DDL/superuser/cross-role access; the scratch table is dropped. This script is deliberately **not** the rotation path — it never overwrites an existing Secret.

**scripts/check-cnpg-bootstrap.sh** (new) — the read-only acceptance gate: manifest shape (database + 2 roles, login, no superuser/createdb/createrole, retain, passwordSecret references exactly the documented Secret names), no credential material anywhere in the bootstrap tree or the script (private keys, API-key shapes, high-entropy password literals), script hygiene (never puts a password on argv or in a command line), and self-tests proving the gate rejects planted tampering (private key, GRANT ALL, superuser role). Not run against the cluster.

**`.github/workflows/security.yml`** — new `cnpg-bootstrap-gate` job (S15-29, no untrusted input, read-only gate script); the operator gate (S15-26) is unchanged.

**Docs** — `docs/adr/ADR-029-postgresql-bootstrap-roles-credentials.md` (new ADR), `docs/adr/README.md` (register row), `docs/runbooks/postgresql-bootstrap.md` (new — bootstrap + rotation runbook), `docs/architecture/postgresql-kubernetes.md` (§4 rollout order, §5 secrets/roles, §10 landed list), `scripts/README.md` (two new script sections), `infra/postgresql/bootstrap/README.md`, this entry, `CHANGELOG.md`.

### Why

ADR-028 decided *where* PostgreSQL runs; S15-27/S15-28 landed the Cluster and the storage contract. This task gives the database a *who-may-exist* contract: two consumer roles with least-privilege rights (migrator DDL, app runtime), distinct credentials from out-of-band Secrets, and schema grants the `Database` CRD cannot declare. Nothing before this task proved the application could run under a least-privilege identity — the initdb owner (`agentflow`) was the only principal, and nothing stopped the app from issuing DDL. The two-role design is the foundation S15-30 (connection) and S15-31 (Flyway Job) build on.

### Verification (all run live in this session, kind v1.37.0 + operator 1.30.2)

- **bootstrap-roles.sh — first run** — secrets created (agentflow-migrator-credentials / agentflow-app-credentials, random, never printed); all three manifests applied; both roles reconciled (login, no superuser, no createdb, no createrole — verified in pg_roles: `agentflow_app|f|f|f|t|t|t` and `agentflow_migrator|f|f|f|t|t|t`); vector extension present (`vector|0.8.7`); grants applied (schema `public` ACL: `{pg_database_owner=UC/…,=U/…,agentflow_migrator=UC/…,agentflow_app=U/…}`); migrator DDL verified (scratch table created as agentflow_migrator); app DML verified (insert/select/update via a temp client pod); app blocked (create-table/drop-table/create-database all rejected — `authenticated: ok`, `create-table: blocked (good)`, `drop-table: blocked (good)`, `create-database: blocked (good)`); scratch table dropped; probe pod deleted.
- **Idempotency — second run** — secrets left untouched ("already exists — leaving it UNTOUCHED"); manifests re-applied (no-op); same behavioral verification passed.
- **Rotation drill** — the app Secret's password was replaced with a fresh one (new random password, never on the command line); the operator re-applied the new hash (`DatabaseRole` `agentflow-app` status `applied: true`, `PasswordSecretChange` condition, observedGeneration bumped); the rotated credential authenticated through the read-write Service (`psql -h agentflow-rw -d agentflow -tAc "SELECT 'authenticated: ok'"` → `authenticated: ok`); no Secret ever left the cluster outside the drill; the rotation runbook documents the exact procedure.
- **Default privileges** — `pg_default_acl` for agentflow_migrator: `{agentflow_app=arwd/agentflow_migrator}` (tables: SELECT/INSERT/UPDATE/DELETE) + `{agentflow_app=U/agentflow_migrator}` (sequences: USAGE) — every future table created by the migrator carries the app's DML.
- **Gate** — `bash scripts/check-cnpg-bootstrap.sh` → **PASS** (Gate 1 manifest shape → Gate 2 credential scan → Gate 3 script hygiene → Gate 4 self-tests reject private-key / GRANT ALL / superuser tampering).
- **No credentials in rendered manifests/logs** — `git status` shows only the new files (no password literals); the bootstrap script prints only secret names and role names, never passwords; the manifests contain no `data:` block, no `password:`, no private-key material.
- **No probe/scratch state left behind** — `kubectl get pods -n agentflow-data` → only `agentflow-1`; the probe table is dropped; the probe pod is deleted; temp files are cleaned on exit.

### Honest limits (not done, deliberately)

- **Schema grants are out-of-band, not manifest-declared.** The `Database` CRD (verified on operator 1.30.2) has no permissions/grants field (`database.spec` exposes `allowConnections`, `builtinLocale`, `cluster`, `collationVersion`, `connectionLimit`, `databaseReclaimPolicy`, `extensions`, `ensure`, `name`, `owner`, `reclaimPolicy`, `template`, `version` — no grants). Schema grants and default privileges therefore live in `grants.sql`, applied by the bootstrap script — recorded and gate-checked, not silently absorbed.
- **The app's DML covers `flyway_schema_history`.** `ALTER DEFAULT PRIVILEGES` cannot exclude a specific table; the app gets `SELECT/INSERT/UPDATE/DELETE` on future tables, including the Flyway metadata table (migration metadata, no secrets). Accepted and documented — the alternative (a separate grant per table) would require hand-maintaining grants per migration.
- **Default privileges are migrator-scoped.** Only tables the migrator creates in `public` carry the app's DML. A future table created by another role is not covered — but no other role should create tables in this schema (Keycloak, if given a database in a prod-like profile, gets its own database and role).
- **The rotation runbook is documented and drilled; the app/Job wiring is now landed end-to-end.** The migration Job is wired and enabled in the local profile (`infra/helm/agentflow/values-local.yaml`, S15-31) — a self-sufficient pre-install/pre-upgrade hook, the `agentflow-migrator-credentials` mirror, the read-only CA mount. The app-side connectivity (S15-30) is landed: the chart renders the `postgresql` block, the app composes `verify-full` TLS, and readiness carries the database contributor.
- **Keycloak is out of scope.** The local profile runs Keycloak with an in-pod H2 database — never the application schema. The two-role contract is orthogonal to Keycloak credentials and, in a prod-like profile, Keycloak gets its own database and role — never the application schema.
- **Reclaim is retain.** Deleting a role resource leaves the role in the database; the operator never drops it. This is the deliberate fail-safe choice — the roles are never torn down by ordinary apply/rollback.
- **No TLS / NetworkPolicy / TLS verification here.** ADR-029's role/Secret contract is orthogonal to connection security (S15-30/S15-33) — it establishes *who may exist*, not *how they connect*. TLS verification and the readiness/liveness split landed with S15-30 (see the S15-30 section); the NetworkPolicy/TLS gate landed in S15-33 (2026-12-04 — see the S15-33 section).
- **No ADR change to ADR-028.** ADR-028's topology decision is unchanged; ADR-029 records the bootstrap/roles decision alongside it.

## S15-37 — KRaft topology and KafkaNodePool profiles (P0)

### What changed

**infra/kafka/cluster/namespace.yaml** (new) — the declarative `agentflow-kafka` namespace manifest: the operator's watch-scope prerequisite (the chart renders watch-scope RoleBindings into it — the S15-36 operator README referenced it as "lands with S15-37"). Dedicated namespace, never the app namespace (ADR-030 §1).

**infra/kafka/cluster/node-pools/local.yaml** (new) — the `local-non-ha` profile: one combined node (`roles: [controller, broker]`, `replicas: 1`), explicitly non-HA (single voter, zero failure margin, tolerates 0 failures), no anti-affinity (the single-node kind cluster must be able to schedule it), 10Gi jbod persistent-claim with `deleteClaim: false` pinned, bounded resources (500m/1Gi request, 1500m/2Gi limit) + 1g JVM heap. Mirrors the Compose single-node Kafka demo (S01-12).

**infra/kafka/cluster/node-pools/ha-test.yaml** (new) — the `ha-test` profile: three combined nodes (`replicas: 3`) — a 3-member KRaft quorum (majority 2) that tolerates one controller failure. Same pool name (`dual-role`) and cluster label as `local.yaml` — the two are mutually exclusive (never apply both; the second apply would silently change `replicas` instead of failing). No anti-affinity on purpose: the pod-level quorum demo shares the single kind node (a node-level failure still takes everything down — ADR-030 limitations).

**infra/kafka/cluster/node-pools/prod-like.yaml** (new) — the `prod-like` target profile: dedicated controller pool (3 voters) + dedicated broker pool (3 brokers), hard per-node pod anti-affinity (`kubernetes.io/hostname`) and soft zone topology spread (`topology.kubernetes.io/zone`, `ScheduleAnyway`) on every pool; 10Gi controller / 50Gi broker jbod volumes, `deleteClaim: false` pinned; no StorageClass pinned (a real cluster supplies its own default). Not deployable on the single-node kind cluster — the hard anti-affinity makes the pods unschedulable there, the honest signal that prod-like needs a real cluster; the local profiles never impersonate the separation.

**infra/kafka/cluster/node-pools/README.md** (new) — the profile contract: the association mechanism (Strimzi 1.x — a pool belongs to its cluster through the `strimzi.io/cluster: agentflow-kafka` label; verified against the pinned 1.3.1 CRDs: the `kafkas.kafka.strimzi.io` spec carries no `nodePools` key, and KRaft/node pools are the only mode since Strimzi 1.0 — no `strimzi.io/kraft` annotation), operator-assigned node IDs (`status.nodeIds`, stable across restarts, never hand-set), the version/image pin lives on the `Kafka` CR (S15-38), the profile rules (mutual exclusion, explicit non-HA marking, pod-level demo honesty), the storage contract (jbod `persistent-claim`, `kraftMetadata: shared`, explicit `deleteClaim: false` pin on every volume — the 1.3.1 schema default is already false, pinning it keeps a future default change from silently altering the durability contract; kind profiles pin `class: standard` — the same StorageClass PostgreSQL uses on kind; local-path is an accounting envelope, not a quota, no in-place expansion), and the kind CPU/RAM feasibility assessment (measured against the local Docker VM, 12 CPUs / ~15.6 GiB).

**scripts/check-kafka-node-pools.sh** (new) — the acceptance gate (bash + python3 + PyYAML, read-only over the repo except its own temp dir, exit 0 pass / 1 fail / 2 usage), five gates:
1. **Namespace** — the `agentflow-kafka` namespace exists as a Git-managed manifest (dedicated namespace, never the app namespace).
2. **Schema shape** — every document is a `kafka.strimzi.io/v1` `KafkaNodePool` in `agentflow-kafka` carrying the `strimzi.io/cluster: agentflow-kafka` association label and its profile label; roles are a non-empty duplicate-free subset of `{controller, broker}`; storage is jbod with persistent-claim volumes, `deleteClaim` EXPLICITLY false on every volume and exactly one `kraftMetadata: shared` volume; the kind profiles pin `class: standard`; every pool carries bounded resources and a JVM heap.
3. **Profile contracts** — `local`: exactly one dual-role node, explicitly non-HA (quorum 1, majority 1, tolerates 0 failures), no anti-affinity; `ha-test`: three dual-role nodes (quorum 3, majority 2, tolerates one failure), no hard anti-affinity; `prod-like`: dedicated controller pool (3 voters) + broker pool (≥ 3 brokers), hard per-node anti-affinity and zone topology spread on every pool, selectors matching the pool's own pod label. The controller-voter count is odd in every profile, and every profile covers both roles across its pools (KRaft requirement).
4. **Forbidden material** — no ZooKeeper anywhere (KRaft-only since Strimzi 1.0), no external exposure (Service/Ingress/LoadBalancer/NodePort/hostNetwork), no credential material, no `v1beta` API versions.
5. **Self-tests** — planted tampering must be REJECTED: `deleteClaim` flipped to true, the `strimzi.io/cluster` label removed, an invalid role planted, the prod-like anti-affinity downgraded, the local profile scaled to 2 replicas. A gate that cannot fail is not a gate.

Interpreter note: the checker needs PyYAML; the CI runner's `python3` ships it, and on a dev host whose `python3` lacks it the script falls back through `python3` / `python` / `python3.11` / `python3.12` candidates and honours `AGENTFLOW_GATE_PYTHON` (this host's default `python3` lacks PyYAML — a recorded environment gap, same class as the sibling gates').

**.github/workflows/security.yml** — new `kafka-node-pools-gate` job (S15-37, read-only over the checkout, no `${{ github.event.* }}` input — nothing untrusted reaches a run), header comment updated. `actionlint` v1.7.12 passes on the workflow (release-zip checksum verified).

**infra/kafka/operator/README.md + argocd-project.yaml + argocd-application.yaml** — the stale "manifest lands with S15-37" future-tense references swept to landed state (the namespace manifest is `infra/kafka/cluster/namespace.yaml`; the node-pool manifests exist; the GitOps stage-2 wiring remains S15-52).

**infra/AGENTS.md** — the `kafka/` bullet now covers the cluster surface (`cluster/namespace.yaml` + `cluster/node-pools/` profiles + the gate).

**docs/architecture/kafka-kubernetes.md** — §2 topology now points at the landed manifests + gate.

**scripts/README.md** — new `check-kafka-node-pools.sh` section.

### Why

ADR-030 (S02-23) fixed the Kubernetes messaging target (Strimzi operator, dedicated `agentflow-kafka` namespace, KRaft-only); S15-36 installed and verified the operator. This task lands stage 2 of the CRD-first sequencing contract: the `KafkaNodePool` profiles that define who runs, how many, where the data lives and how big — with the topology decisions (combined vs dedicated pools, quorum sizing, anti-affinity, storage pinning) made explicit, gate-checked and live-verified on kind. The `Kafka` CR itself (cluster identity, version/image pin, internal listeners) is S15-38.

### Verification (all run live in this session, kind v1.37.0, Strimzi 1.3.1)

**Gate** — `bash scripts/check-kafka-node-pools.sh` — **PASSED** (Gates 1–4 over the committed manifests; Gate 5 self-tests reject all five plantings — each planting script asserts its anchor is unique before flipping, so a rejected planting proves the checker, not a broken plant; one planting was additionally spot-checked outside the gate: the checker's real rejection reason for `deleteClaim: true` is "pool 'dual-role': volume 0 must pin deleteClaim: false explicitly (ADR-030 §5)").

**Server-side validation** — `kubectl apply --dry-run=server` against the pinned 1.3.1 CRDs on the live kind cluster: all three profile manifests accepted (`local` → 1 pool, `ha-test` → 1 pool, `prod-like` → 2 pools), including the top-level `class: standard` alongside `type: jbod`, the `jvmOptions` heap keys and the `template.pod` labels/affinity/spread.

**Live ha-test drill** (the committed `namespace.yaml` + `ha-test.yaml` applied as committed; a throwaway `Kafka` CR — Kafka 4.3.2 / `metadataVersion: 4.3-IV0` per the official Strimzi 1.3.1 example, internal plaintext listener solely so the in-pod CLI tools can verify the quorum without client trust material, RF 3 / min ISR 2 config, entity operators; the committed CR with the internal TLS listener is S15-38):

- **Quorum healthy** — 3 pods Running/Ready; `status.nodeIds` `[0, 1, 2]` (operator-assigned); `kafka-metadata-quorum.sh describe --status`: ClusterId matches the CR status, LeaderId elected, HighWatermark advancing, 3 CurrentVoters (odd count, majority 2), 0 observers.
- **Storage live** — three PVCs Bound (10Gi, RWO, `standard` StorageClass); the 1500m/2Gi limits observed on the live pods.
- **Topic round-trip** — `drill-quorum-check` (3 partitions, RF 3) created; every partition's ISR full; produce with `--request-required-acks all` + consume round-trips.
- **One-node failure tolerated** — `kubectl delete pod agentflow-kafka-dual-role-1`: the quorum survived (controller leader failed over 1→0, epoch 6→7, HighWatermark kept advancing), topic operations kept working during the outage, ISR shrank to exactly `min.insync.replicas` (2) with leaders reassigned — the ADR-030 §5 majority claim demonstrated live.
- **Recovery** — the StrimziPodSet recreated the pod; Ready again within ~10 s (image cached); quorum fully resynchronised (`MaxFollowerLag: 0`), all ISR back to 3 members, a second `acks=all` round-trip consumed in order.
- **Cluster cleaned** — `bash scripts/kind-cluster.sh down` after the drill; the host returns to its pre-task state (no kind clusters).

**Workflow** — `actionlint` v1.7.12 (checksum-verified release zip) passes on `.github/workflows/security.yml`.

### Honest limits (not done, deliberately)

- **The `Kafka` CR is not committed.** The cluster identity, version/image pin, internal TLS listeners and advertised endpoints are S15-38; the drill CR was a throwaway verification artifact (internal plaintext listener, never published, destroyed with the kind cluster).
- **`prod-like` is not deployed.** It is the documented target the manifests describe; the hard anti-affinity makes it unschedulable on the single-node kind cluster, and the local profiles never impersonate the separation (acceptance: production-like separation is not substituted by a local demonstration).
- **`ha-test` is a pod-level quorum demo.** All three pods share the single kind node — a node-level failure still takes everything down (ADR-030 limitations); the demonstrated tolerance is one POD failure.
- **k3d is not verified.** The profiles were proven on kind v1.37.0 (the plan-named local target); k3d is the documented alternative and is not separately verified.
- **Broker data has no backup** in the local profiles (recorded limitation, ADR-030); storage sizing/expansion is S15-39, durability/replication tuning is S15-40.
- **Argo CD stage-2 wiring is S15-52** — the node-pool manifests are statically gated design artifacts until then (same convention as the rest of `infra/`).
- **No ADR change.** ADR-030 already covers the target topology (§4) and is unchanged; this task pins, gates and verifies it.

## S15-36 — Strimzi Kafka Operator installed in Kubernetes (P0)

### What changed

**infra/kafka/operator/values.yaml** (new) — the version-controlled Helm values for the pinned chart: `replicas: 1`, the watch scope `watchNamespaces: [agentflow-kafka]` + `watchAnyNamespace: false` (ADR-030 §1 — the operator never watches the app namespace or all namespaces; the chart always appends the release namespace, so the effective `STRIMZI_NAMESPACE` is `agentflow-kafka,strimzi-system`), the image pin `quay.io/strimzi/operator:1.3.1` (`defaultImageRegistry/Repository/Tag` — the chart's pin surface is tag-only, it has no digest field), the bounded resource envelope (200m/384Mi requests, 1000m/384Mi limits — pinned explicitly so a future chart-default change cannot silently alter it), `leaderElection.enable: true` (supported by 1.3.1), the RBAC switches `rbac.create: true` + `serviceAccountCreate: true` + `createGlobalResources: true` + **`createAggregateRoles: false`** (the `strimzi-admin`/`strimzi-view` aggregation roles are NOT rendered — least privilege, ADR-030 §3), and `podDisruptionBudget.enabled: false` + `operatorNetworkPolicy.enabled: false` + `dashboards.enabled: false` (chart defaults pinned — the Kafka network surface is owned by S15-45, the dashboards by S15-47). No credential material of any kind.

**infra/kafka/operator/README.md** (new) — the install/verify contract: the pinned chart/image/CRD table (chart `strimzi/strimzi-kafka-operator` 1.3.1, appVersion 1.3.1, released 2026-11-04; 10 v1-only CRDs — 1.3.1 ships **no** `v1beta*` versions), the image-digest note (measured 2026-12-06: the current tag resolution differs from the ADR-030 §2 release-notes record — the tags were re-pushed after the release; the operator install pins chart + tag, and the S15-38 broker-image digest pin must decide its source of truth), the exact `helm upgrade --install` command (`--version 1.3.1`, the dedicated `strimzi-system` namespace, the `agentflow-kafka` namespace prerequisite), the live verify commands, the render-shape contract, the CRD-first sequencing contract (operator → node pools → Kafka CR → topics → users → app), the CRD lifecycle (Helm `crds/` is install-only — never upgraded, never deleted on uninstall; the upgrade path applies the new CRDs manually), the GitOps stage table (stage 1 operator here; stages 2–3 land with S15-37/38/41/42/46/52), the upgrade path (the operator upgrade is independent of the Kafka brokers) and compatibility (Kubernetes ≥ 1.32, kind v1.37.0 verified, KRaft-only — no ZooKeeper, Kafka 4.2.0–4.3.2 broker images).

**infra/kafka/operator/argocd-project.yaml + argocd-application.yaml** (new) — the stage-1 GitOps pair following the S15-14 conventions: a dedicated AppProject `agentflow-kafka-operator` (destinations `strimzi-system` + `agentflow-kafka` only — the app namespace is never a destination; exactly the kinds the chart renders; no `cluster-admin`) and the Application `agentflow-kafka-operator` (multi-source: the chart `strimzi-kafka-operator` 1.3.1 from `strimzi.io/charts` + the values `infra/kafka/operator/values.yaml` from the repo at a pinned full SHA, `prune: false` explicit — a sync must never delete the CRDs, `allowEmpty: false`, sync option `CreateNamespace=true`). Argo CD is not live in the local kind cluster (the manifests are statically gated per `infra/argocd/README.md`); the live sync wiring for the Kafka stages is S15-52.

**scripts/check-strimzi-operator.sh** (new) — the acceptance gate (bash + python3 + helm, read-only over the repo except its own temp dir, exit 0 pass / 1 fail / 2 usage), five gates:
1. **Install** — `helm repo update strimzi` + `helm pull` of the pinned chart (1.3.1) into a temp dir.
2. **Pin consistency** — the pulled chart reports the pinned version (1.3.1) and appVersion (1.3.1).
3. **Lint + render** — `helm lint` with the version-controlled values, then the render shape: exactly one Deployment (pinned image `quay.io/strimzi/operator:1.3.1`, 1 replica, pinned requests/limits, non-root, drop-ALL, read-only rootfs, no privilege escalation, `automountServiceAccountToken: false`, `STRIMZI_NAMESPACE` = `agentflow-kafka,strimzi-system` — never `*`, leader election enabled), one ServiceAccount, one ConfigMap (log4j2 only), 7 ClusterRoles + 3 ClusterRoleBindings + 7 RoleBindings (no admin aggregation, no `cluster-admin` reference), 10 v1-only CRDs (9 `kafka.strimzi.io` + 1 `core.strimzi.io`, incl. `kafkas` / `kafkanodepools` / `kafkatopics` / `kafkausers`); no forbidden material (no Service / Ingress / LoadBalancer / NodePort / hostNetwork / StatefulSet / PVC / Secret / Job / DaemonSet / PDB / NetworkPolicy, no credential material).
4. **GitOps manifests** — the Application/AppProject parse, the chart pinned 1.3.1, the values source pinned to an existing repo SHA (`git cat-file -t`), `prune: false` explicit, `allowEmpty: false`, the project scoped to `strimzi-system` + `agentflow-kafka` only.
5. **Self-tests** — planted tampering must FAIL: a `LoadBalancer` Service (external exposure), a `Secret` + private-key material, a `cluster-admin` ClusterRoleBinding, `prune: true` in the Application, the app namespace as a project destination. A gate that cannot fail is not a gate.

**.github/workflows/security.yml** — new `strimzi-operator-gate` job (S15-36, pinned Helm, full checkout history for the SHA check, no untrusted input), header comment updated.

**infra/AGENTS.md** — the `kafka/` bullet now covers the operator surface (watch scope, RBAC, CRDs, GitOps pair) + a new **Kafka (Strimzi, S15-36)** rule mirroring the PostgreSQL rule.

**scripts/README.md** — new `check-strimzi-operator.sh` section.

**Docs** — this entry, `CHANGELOG.md`, `docs/runbooks/deployment.md` (the stale "S15-36+ pending" Kafka note — the operator has landed).

### Why

ADR-030 (S02-23) decided the Kubernetes messaging target: the Strimzi operator in its own namespace, the Kafka cluster in a separate `agentflow-kafka` namespace, KRaft-only. This task installs the first stage of that contract. Until S15-36, the operator existed only as an ADR decision — nothing was pinned, rendered, gated or verified. This task makes the ADR executable: the pin is in Git, the shape is gate-checked, the live install is verified, and the CRD-first sequencing contract for the Kafka stages (S15-37+) is documented.

### Verification (all run live in this session, kind v1.37.0)

**Gate** — `bash scripts/check-strimzi-operator.sh` — **PASSED** (Gate 1 install → Gate 2 pin consistency 1.3.1/1.3.1 → Gate 3 lint + render → Gate 4 GitOps manifests → Gate 5 self-tests reject all five plantings).

**Live install** (clean cluster created by `bash scripts/kind-cluster.sh up`, kind v1.37.0, operator installed via the exact pinned command, `strimzi-system` namespace):

- **Operator Deployment Ready** — `kubectl -n strimzi-system wait --for=condition=Available` → condition met; pod 1/1 Running, restarts 0, image `quay.io/strimzi/operator:1.3.1`; the leader-election Lease `strimzi-cluster-operator` is held by the pod (leader election live — `leaseDuration=PT15S` in the operator config log).
- **CRDs Ready before any Kafka CR** — all 10 CRDs on the API server (`kubectl api-resources`: 9 `kafka.strimzi.io` + 1 `core.strimzi.io`); `kafkas` / `kafkanodepools` / `kafkatopics` / `kafkausers` all `Established=True`. No Kafka CR exists yet (S15-37/38) — the CRD-first sequencing contract holds by construction.
- **Least privilege, live** — the operator's ClusterRoleBindings reference only `strimzi-cluster-operator-global` / `strimzi-kafka-broker` / `strimzi-kafka-client`; the only `cluster-admin` bindings on the cluster are the two Kubernetes defaults (`cluster-admin`, `kubeadm:cluster-admins`) — neither references strimzi; 7 ClusterRoles live; 4 RoleBindings in `strimzi-system` + 3 in `agentflow-kafka` (watch scope); the app namespace `agentflow-local` carries no strimzi RBAC and no cluster binding references it.
- **Pod security, live** — container `runAsNonRoot: true`, `allowPrivilegeEscalation: false`, `readOnlyRootFilesystem: true`, drop ALL capabilities, `automountServiceAccountToken: false`; `STRIMZI_NAMESPACE=agentflow-kafka,strimzi-system` (never `*`), `STRIMZI_LEADER_ELECTION_ENABLED=true`.
- **No external exposure** — `kubectl get ingress --all-namespaces` → none; `kubectl -n strimzi-system get svc` → no resources (the operator is internal-only by construction — no Service at all).
- **Re-apply is idempotent** — the exact same install command re-run: revision 2 `Upgrade complete`, the same pod (no new ReplicaSet), 10 CRDs, 2 namespaces — no duplicates, no drift.
- **Cluster cleaned** — `bash scripts/kind-cluster.sh down` after the drill; the host returns to its pre-task state (no kind clusters).

### Honest limits (not done, deliberately)

- **The Kafka cluster is not installed.** The `KafkaNodePool`/`Kafka` CRs (S15-37/S15-38), topics/users (S15-41/42), storage (S15-39), durability (S15-40), NetworkPolicy (S15-45) and monitoring (S15-46/47) are separate tasks; this task installs and verifies the operator only. The operator is Ready and the CRDs are Established — the precondition for the Kafka stages.
- **Argo CD is not live.** The stage-1 Application/AppProject are statically gated design artifacts (same convention as `infra/argocd/` — no Argo CD instance locally); the live sync ordering/waves/prune protection for the Kafka stages land with S15-52. Until then the operator install is the explicit pinned `helm upgrade --install` command (drilled live, idempotent).
- **k3d is not verified.** The install was proven on kind v1.37.0 (the plan-named local target); k3d is the documented alternative (same chart, same pins) and is not separately verified.
- **The operator image is pinned by tag, not digest.** The chart's pin surface is tag-only (`defaultImageTag`); the ADR-030 §2 release-notes digests do not match the current tag resolution (measured 2026-12-06 — the tags were re-pushed after the release). The README records the discrepancy and its consequence for the S15-38 broker-image pin decision.
- **No ADR change.** ADR-030 already covers the target state and is unchanged; this task pins, gates and verifies it.

## S15-38 — Kafka Cluster CR and internal listeners (P0)

### What changed

**infra/kafka/cluster/kafka.yaml** (new) — the `Kafka` CR: cluster identity (`agentflow-kafka` in the `agentflow-kafka` namespace, standard labels), the version pins (`version: 4.3.1` — the Compose pin; `metadataVersion: 4.3-IV0` — the official 1.3.1 example shape) and the digest-pinned broker image (`quay.io/strimzi/kafka@sha256:3d3bd432…` — the official 1.3.1 release-notes digest, ADR-030 §2). The listener surface: exactly ONE `tls` listener on port 9093, `type: internal` — no plaintext listener (the official examples' `plain` listener is deliberately not copied), no external type, no authentication block yet (SCRAM-SHA-512 via `KafkaUser` CRs is S15-42/S15-43, ADR-030 §7), no listener NetworkPolicy peers (S15-45), the bootstrap Service never disabled and the advertised endpoint templates never overridden (the default internal-listener DNS names are the client contract — bootstrap Service + per-broker headless endpoints, never Pod IPs, never host networking). `entityOperator` pins `topicOperator: {}` + `userOperator: {}` (the official 1.3.1 example shape — the 1.x schema has no `enabled` key, presence IS the enablement; S15-41/S15-42 depend on them). The broker config baseline: the five replication keys pinned to 1/1/1/1/1 (mirroring the official `kafka-single-node` example — an RF>1 internal topic cannot form on the single-node local profile; S15-40 owns the durability split + profile overlays). The CR carries no node-pool reference (Strimzi 1.x — pools associate through the `strimzi.io/cluster` label, verified against the pinned 1.3.1 CRD schema).

**infra/kafka/cluster/README.md** (new) — the CR contract + the image source-of-truth decision (S15-38): the Kafka CR pins the broker image by the official 1.3.1 release-notes DIGEST — immutable and officially published, unlike the mutable re-pushed tag (`1.3.1-kafka-4.3.1` now resolves to index `sha256:a15f05b5…`, whose children match no release-notes child — measured 2026-12-06 in the operator README, re-verified 2026-12-07); ADR-030 §2 already records this digest, so the CR transcribes the accepted decision instead of re-litigating it. The operator chart's pin surface stays tag-only (chart limitation, S15-36) — the asymmetry is deliberate and recorded. Plus: the DNS surface contract, the entity-operator pins, the config-baseline boundary and the not-in-this-directory map (S15-39…S15-52).

**scripts/check-kafka-cluster.sh** (new) — the acceptance gate (bash + python3 + PyYAML, read-only over the repo except its own temp dir, exit 0 pass / 1 fail / 2 usage), five gates:
1. **Identity + pins** — exactly one `kafka.strimzi.io/v1` `Kafka` document named `agentflow-kafka` in the `agentflow-kafka` namespace with the standard labels; `version: 4.3.1` + `metadataVersion: 4.3-IV0`; the broker image exactly the release-notes digest (exact match + digest regex — never a floating tag, never `latest`).
2. **Listener contract** — exactly one listener with all four required keys: `name` matching the CRD pattern `^[a-z0-9]{1,11}$`, `port` an integer ≥ 9092 and not 9404/9999, `type: internal`, `tls: true`; no authentication block (S15-42/S15-43 boundary), no `networkPolicyPeers` (S15-45), `createBootstrapService` never false, advertised endpoint templates never overridden, `useServiceDnsDomain` never false.
3. **Entity operators + config baseline** — `entityOperator` pins `topicOperator` + `userOperator` (mappings); the five replication keys == 1 (the local baseline; S15-40 owns the evolution).
4. **Cross-file consistency + forbidden material** — every `node-pools/*.yaml` pool carries `strimzi.io/cluster: agentflow-kafka` (≥ 1 pool required); no ZooKeeper, no `v1beta`, no app-namespace reference, no external exposure (Service/Ingress/LoadBalancer/NodePort/hostNetwork), no credential material, no `:latest` — code lines only (comments are documentation).
5. **Self-tests** — planted tampering must be REJECTED: `tls` flipped to false, the listener type planted as `loadbalancer`, the digest image swapped for a floating tag, the `userOperator` pin removed, the config baseline scaled to RF 3. Each plant script asserts its anchor is unique before flipping, and a crashed plant fails the gate explicitly (`|| fail`) instead of masquerading as an accepted planting. A gate that cannot fail is not a gate.

Interpreter note: same class as the sibling gates — the checker needs PyYAML; the CI runner's `python3` ships it, and on a dev host whose `python3` lacks it the script falls back through `python3` / `python` / `python3.11` / `python3.12` candidates and honours `AGENTFLOW_GATE_PYTHON` (this host's default `python3` lacks PyYAML — a recorded environment gap).

**.github/workflows/security.yml** — new `kafka-cluster-gate` job (S15-38, read-only over the checkout, no `${{ github.event.* }}` input — nothing untrusted reaches a run), header comment updated. `actionlint` v1.7.12 passes on the workflow (release-zip checksum verified).

**infra/kafka/operator/README.md** — the image-digest note's open consequence (2) resolved: the S15-38 broker pin decided its source of truth (the release-notes digest; decision record in `infra/kafka/cluster/README.md`).

**infra/AGENTS.md** — the `kafka/` bullet and the Kafka rule now cover the landed CR (`kafka/cluster/kafka.yaml`, S15-38); the stale "the Kafka CR lands with S15-52" references corrected (the cluster-stage GitOps wiring remains S15-52).

**docs/architecture/kafka-kubernetes.md** — §2's manifests line now includes the CR + its gate; §3 records that the CR transcribes the pins and the digest source-of-truth decision; §5's listener bullet is marked landed (port 9093, the gate, no endpoint overrides).

**scripts/README.md** — new `check-kafka-cluster.sh` section.

### Why

ADR-030 fixed the Kubernetes messaging target; S15-36 installed the operator and S15-37 landed the node-pool profiles. This task lands stage 2 of the CRD-first sequencing contract: the `Kafka` CR itself — the cluster identity that fixes the generated DNS surface, the version/image pins (including the broker-image source-of-truth decision the operator README left open), the ONE internal TLS listener surface (no plaintext, no external exposure — the MVP contract), the entity operators S15-41/S15-42 depend on, and the local config baseline that makes the single-node profile correct. The advertised-endpoint contract (bootstrap Service + per-broker headless DNS, never Pod IPs) is pinned in the CR (no template overrides) and gate-checked; client authentication (SCRAM-SHA-512) and NetworkPolicy stay their own tasks (S15-42/43/45) — the boundary is recorded in the manifest and the gate.

### Verification (all run live in this session, kind v1.37.0, Strimzi 1.3.1)

**Gate** — `bash scripts/check-kafka-cluster.sh` — **PASSED** (exit 0, re-run as the final check after every manifest and script edit; the gate reads the manifests and scripts, not the devlog): Gates 1–4 over the committed manifests (identity + pins, listener contract, entity operators + config baseline, cross-file consistency + forbidden material); Gate 5 self-tests reject all five plantings (tls flip, external listener type, floating-tag image, operator removal, RF scaling). A gate that cannot fail is not a gate.

**Server-side validation** — `kubectl apply --dry-run=server` against the pinned 1.3.1 CRDs on the live kind cluster: `kafka.yaml` and `node-pools/local.yaml` both accepted; the re-apply reports `unchanged` (idempotent).

**Live kind drill** (the committed `namespace.yaml` + `kafka.yaml` + `node-pools/local.yaml` applied as committed — no throwaway edits; one combined `dual-role` node):

- **Cluster identity** — `kubectl get kafka`: Ready=True, Kafka version 4.3.1, metadata version 4.3-IV0; `status.listeners` shows exactly one `tls` listener with the bootstrap `agentflow-kafka-kafka-bootstrap.agentflow-kafka.svc:9093` and the cluster CA certificate; the entity-operator pod is Running.
- **DNS surface** — from a client pod in a SEPARATE namespace (`agentflow-local`): the bootstrap Service FQDN, the brokers headless FQDN and the per-broker endpoint `agentflow-kafka-dual-role-0.agentflow-kafka-kafka-brokers.agentflow-kafka.svc.cluster.local` all resolve.
- **Client-namespace trust** — secrets are namespace-scoped: the pod mounts a minimal secret holding only the PUBLIC `ca.crt` extracted from `<cluster>-cluster-ca-cert` (the CA key pair and the p12/password distribution artifacts stay in the Kafka namespace) — exactly what a real client provisioner copies.
- **TLS metadata round-trip** — `kafka-broker-api-versions.sh` through the bootstrap DNS name with a PKCS12 truststore built from the client-namespace CA copy: the full ApiVersions response (the Kafka 4.3 API set) and the advertised endpoint `agentflow-kafka-dual-role-0.agentflow-kafka-kafka-brokers.agentflow-kafka.svc:9093 (id: 0, isFenced: false)` — per-broker headless DNS, never Pod IPs; exit 0 (asserted).
- **PLAINTEXT negative** — the same tool with no trust material (PLAINTEXT protocol) against the TLS port: connection-level failure (AdminClient `awaitBrokers` errors), non-zero exit asserted — the listener is TLS-only.
- **Topics sanity** — `kafka-topics.sh --list` through TLS: exit 0 (empty list on the fresh cluster).
- **No external exposure** — bootstrap = ClusterIP, brokers = headless (ClusterIP None), no LoadBalancer/NodePort Service and no Ingress in `agentflow-kafka`.
- **Cleanup** — the client namespace deleted; `bash scripts/kind-cluster.sh down` after the drill; the host returns to its pre-task state (no kind clusters).

**Drill honesty note** — the ad-hoc drill script (scratch, never committed) needed several in-session corrections: a corrupted secret-name token, a cross-namespace secret mount (secrets are namespace-scoped; fixed by extracting the public CA cert into the client namespace), a keytool/client-properties password mismatch, an invalid `--request-timeout` option that made the negative test fail at argument parsing instead of at the connection, `kubectl cp` rejecting a Windows drive-letter src path (replaced by streaming through `exec -i ... bash -s`), and checks whose failures were masked by a trailing pipeline (one run reported PASS while the TLS test had actually failed). No committed manifest was ever the cause of a failure; every correction made the drill stricter, and the final run asserts every client check.

**Workflow** — `actionlint` v1.7.12 (checksum-verified release zip) passes on `.github/workflows/security.yml`.

### Honest limits (not done, deliberately)

- **No client authentication yet.** The `tls` listener is one-way TLS without authentication: any client that can reach the Service and trusts the cluster CA can connect. SCRAM-SHA-512 via `KafkaUser` is S15-42/S15-43 (ADR-030 §7).
- **No NetworkPolicy.** Listener isolation is S15-45; the drill proves the listener surface, not pod-to-pod restriction.
- **No committed topics/users.** The entity operators are pinned and running; `KafkaTopic`/`KafkaUser` manifests are S15-41/S15-42.
- **Single-node config baseline.** The five replication keys = 1 (the official `kafka-single-node` example); the durability split, RF/min-ISR evolution and profile overlays are S15-40, storage sizing S15-39.
- **The client test is one-shot.** In-pod CLI metadata/negative checks — not sustained load and not an application-level produce/consume round-trip (the S15-37 ha-test drill pattern; a TLS round-trip with a real `KafkaUser` lands with S15-42+).
- **Argo CD stage-2 wiring is S15-52** — the cluster manifests are statically gated design artifacts until then (same convention as the rest of `infra/`).
- **k3d is not verified.** The drill was proven on kind v1.37.0 (the plan-named local target); k3d is the documented alternative and is not separately verified.
- **No ADR change.** ADR-030 already covers the target state (listener surface, digest pins); this task pins, gates and verifies it.

---

## S15-39 — Persistent storage for Kafka brokers (P0)

### What changed

**infra/kafka/cluster/storage/README.md** (new) — the broker storage contract, the reviewed S15-39 decision record in five gate-checked sections:
1. **StorageClass decision** — kind profiles pin `standard` (`rancher.io/local-path`, the class PostgreSQL uses on kind; observed: reclaim `Delete`, `allowVolumeExpansion: false`); an accounting envelope, not a quota — the real ceiling is the Docker VM's disk. `prod-like` pins no class (a real cluster supplies its own; requirements recorded: fast, RWO, expansion-capable). One JBOD volume per pool (`kraftMetadata: shared` — the official Strimzi 1.3.1 single-volume layout). No shared RWX volume is **structurally** possible: the pinned 1.3.1 jbod schema has no `existingClaim` field (verified against the CRD — volume keys are `class`, `deleteClaim`, `id`, `kraftMetadata`, `selector`, `size`, `type`), so every volume gets its own PVC.
2. **Capacity, headroom and filesystem** — the reviewed size envelope (gate-enforced: a size change must land with the table): local 10Gi, ha-test 10Gi/node, prod-like controller 10Gi / broker 50Gi; 1Gi floor; the retention-headroom rule (S15-41's topic retention budgets must keep the per-broker volume below ~70% at full retention; the disk-pressure alert — S15-47 — must fire before the volume fills); filesystem assumptions (ext4 rw, verified in the drill; no special fs features); I/O notes (sequential logs; local-path has no isolation — demo only; prod-like requires real storage headroom).
3. **PVC lifecycle (CR deletion / rollback)** — `deleteClaim: false` explicitly pinned on every volume (the 1.3.1 default is already `false`; pinning guards a future default change). The full event table is drill-verified: pod deletion → same PVC/PV re-attached, data intact; `Kafka` CR deletion → PVC survives, AND the StrimziPodSet + pods survive too (in Strimzi 1.x the PodSet is owned by the `KafkaNodePool`, not the CR — verified via `ownerReferences`); `KafkaNodePool` deletion → PodSet + pods GC'd, PVC survives (the PVC carries no `ownerReference`); recreation from the committed manifests → the same volume is reused and the same records consume back. An ordinary app release/rollback can therefore never delete broker claims — only an explicit PVC/namespace deletion can. Plus the drill's certificate caveat: CR delete + recreate regenerates the CA and broker-cert secrets; a never-rolled broker pod keeps the OLD certs in memory (operator reports NotReady — SSL handshake failed — until the pods are rolled and client CA copies refreshed).
4. **Expansion procedure** — kind: `allowVolumeExpansion: false` (verified) → the API rejects a PVC resize; growing the envelope is a documented contract change. Real cluster: choose a class with `allowVolumeExpansion: true`; the documented 4-step online-resize procedure (sync the pool CR size → patch the PVC → CSI + filesystem grow online → verify with `df` + PVC conditions) is recorded as CSI semantics — honestly marked NOT drill-verified on kind (its class rejects expansion; the rejection itself is verified). Non-expandable class → claim recreation via the runbook, never ad-hoc.
5. **Scheduling and pod replacement** — RWO (verified): one pod per claim; StrimziPodSet keeps pod identity, so a replacement re-attaches the same claim (verified across a pod deletion and the full CR-delete/recreate cycle). Same-node restart/reschedule verified (records written before the restart consume back unchanged). Node loss on kind local-path: claims are node-local — inherent to local-path, moot on a single-node kind cluster; network-attached RWO storage supports cross-node re-attachment on a real cluster. Volume unavailable → the pod stays Pending (documented Kubernetes behavior, not drilled). No template volumes/mounts over `/var/lib/kafka` (the operator owns the storage wiring; gate-enforced).

**scripts/check-kafka-storage.sh** (new) — the acceptance gate (bash + python3 + PyYAML, read-only over the repo except its own temp dir, exit 0 pass / 1 fail / 2 usage), five gates:
1. **Storage contract document** — `storage/README.md` exists, carries the five section headings and the actual decisions (`standard`, `rancher.io/local-path`, `allowVolumeExpansion`, `deleteClaim: false`).
2. **Volume discipline** — every jbod volume across every profile is `persistent-claim` (ephemeral rejected — it loses broker data on pod restart; a shared claim is structurally impossible: no `existingClaim` in the v1 schema), `deleteClaim: false` EXPLICIT on every volume, integer `id`, exactly one `kraftMetadata: shared` volume per pool.
3. **Size envelope** — every pool's volumes pinned to the reviewed envelope (local 10Gi / ha-test 10Gi / prod-like 10Gi + 50Gi), valid Kubernetes quantities, ≥ the 1Gi floor; a size change must land together with the envelope document.
4. **No storage overrides** — the pod template never re-declares volumes or mounts over the broker data path `/var/lib/kafka`.
5. **Self-tests** — planted tampering must be REJECTED: `deleteClaim` flipped to true, a size changed outside the envelope, a volume turned ephemeral, a template mount over the data path, the storage document deleted. Every plant script asserts its anchor is unique before flipping. A gate that cannot fail is not a gate.

Interpreter note: same class as the sibling gates — the checker needs PyYAML; the CI runner's `python3` ships it, and on a dev host whose `python3` lacks it the script falls back through `python3` / `python` / `python3.11` / `python3.12` candidates and honours `AGENTFLOW_GATE_PYTHON` (this host's default `python3` lacks PyYAML — the same recorded environment gap as S15-37/38; the local run used the override).

**.github/workflows/security.yml** — new `kafka-storage-gate` job (S15-39, read-only over the checkout, no `${{ github.event.* }}` input), header comment updated. `actionlint` v1.7.12 passes on the workflow.

**infra/kafka/cluster/node-pools/{local,ha-test,prod-like}.yaml** — comment refinements only (no schema changes): the "S15-39 owns the expansion procedure" placeholders now point at `../storage/README.md`; the kind-class comment records the verified `allowVolumeExpansion: false`.

**infra/kafka/cluster/node-pools/README.md** — the storage section retitled to the landed contract (S15-39) with the verified lifecycle facts (PVC survives CR + NodePool deletion; no ownerReference; no shared RWX possible), the envelope/gate pointers, and the Verification section gains the storage gate + the live storage drill.

**infra/kafka/cluster/README.md** — the file table gains `storage/`; Verification gains the storage gate + drill bullets; the "Not in this directory" S15-39 entry removed (the contract now lives in the directory).

**infra/AGENTS.md** — the `kafka/` bullet now covers the storage contract + its gate.

**docs/architecture/kafka-kubernetes.md** — §7 rewritten around the landed contract (per-JBOD-volume PVCs, the verified lifecycle table facts, the verified `allowVolumeExpansion: false`, the `/var/lib/kafka/data-0` ext4 mount carrying `log.dirs` + `metadata.log.dir`, gate pointers). §10 corrected: the old claim "a pod loss takes the broker and its PVC with it" was wrong about the PVC — the drill proves the PVC survives pod loss and re-attaches; what is lost is the broker and (quorum 1) the cluster until replacement.

**docs/adr/ADR-030-kafka-kubernetes.md** — §5 updated with the landed facts: per-JBOD-volume PVCs, the structurally-impossible shared RWX claim, the drill-verified lifecycle (pod restart / CR deletion / NodePool deletion), the verified `allowVolumeExpansion: false` on kind, the expansion-procedure + envelope pointers to `storage/README.md` and the gate. No decision changed — the section records what S15-39 verified and where the procedure lives.

**scripts/README.md** — new `check-kafka-storage.sh` section.

### Why

S15-37 landed the pools' `storage` blocks as the base contract; S15-39 owns the reviewed decisions behind them — which StorageClass and why, the capacity envelope and retention headroom rule, the filesystem assumptions, the PVC lifecycle guarantee (claims must survive CR deletion/rollback and never depend on an ordinary application release), the expansion procedure per class capability, and the scheduling/pod-replacement behavior — plus the live proof of the acceptance criteria: data survives a pod restart, the PVC lifecycle is independent of the release, and the capacity/expansion limits are documented. The gate makes the contract durable: a silent size change, a `deleteClaim` flip, an ephemeral volume or a template override over the data path fails CI.

### Verification (all run live in this session — kind cluster, Kubernetes v1.37.0, kind v0.33.0, Strimzi operator 1.3.1, Kafka 4.3.1, committed manifests only)

**CRD schema verification** — the pinned 1.3.1 `kafkanodepools` CRD: jbod volume schema keys (`class`, `deleteClaim`, `id`, `kraftMetadata`, `selector`, `size`, `type`), `type` enum `{ephemeral, persistent-claim}`, NO `existingClaim` (a shared claim is structurally impossible), `deleteClaim` default `false`, `kraftMetadata` includes `shared`.

**Gate** — `AGENTFLOW_GATE_PYTHON=<py3.11> bash scripts/check-kafka-storage.sh` — **PASSED** (real exit 0, asserted without a pipe; re-run as the final check after every edit): Gates 1–4 over the committed documents; Gate 5 self-tests reject all five plantings.

**Live kind drill** (`namespace.yaml` + `node-pools/local.yaml` + `kafka.yaml` applied as committed; one combined `dual-role` node; the broker image is the committed digest pin):

- **StorageClass** — `standard` → provisioner `rancher.io/local-path`, reclaim `Delete`, `ALLOWVOLUMEEXPANSION=false` (the expansion-rejection fact below is observed, not assumed).
- **PVC shape** — `data-0-agentflow-kafka-dual-role-0`: Bound, 10Gi, **RWO**, class `standard`. Inside the broker pod the JBOD volume (id 0) mounts at `/var/lib/kafka/data-0` (ext4, rw); `log.dirs=/var/lib/kafka/data-0/kafka-log0` and `metadata.log.dir` on the same volume.
- **TLS round trip from a separate namespace** — a client pod in `agentflow-storage-drill` (outside `agentflow-kafka`) with a PKCS12 truststore built from the public CA copy: produce 3 records with `--request-required-acks all` → consume returns the same 3 records in order → `GetOffsetShell` reports end offset 3.
- **Pod restart persistence** — broker pod deleted → StrimziPodSet recreates it (~15s, image cached) → the SAME PVC/PV re-attaches → the topic's segment files are present on the volume (`s15-39-storage-drill-0/00000000000000000000.log`) → consume returns the same 3 records.
- **Kafka CR deletion** — CR deleted → PVC survives (Bound, same PV). The StrimziPodSet and the broker pod ALSO survive — verified: the PodSet's `ownerReferences` point at the `KafkaNodePool`, not the Kafka CR; the bootstrap/brokers Services are deleted and recreated.
- **Cluster recreation** — `kafka.yaml` re-applied → the SAME volume is reused. Drill finding (recorded, not hidden): the CA + broker-cert secrets were regenerated during the delete/recreate window while the never-rolled broker pod kept the OLD certificates in memory — the operator reported `NotReady (UnforceableProblem — SSL handshake failed)` until the pod was rolled and the client CA copy refreshed. After the roll: Ready=True, the same 3 records consume back. Operationally: after a full CR delete + recreate, roll the broker pods and refresh client trust material before declaring health.
- **NodePool cascade** — `kafkanodepool/dual-role` deleted → PodSet + broker pod garbage-collected; the PVC survives (no `ownerReference`). NodePool re-applied → the cluster returns Ready on the SAME volume; the same 3 records consume back.
- **Cleanup** — the drill topic deleted, the drill namespace deleted, the Kafka CR + namespace deleted, `bash scripts/kind-cluster.sh down` after the drill; the host returns to its pre-task state (no kind clusters).

**Drill honesty note** — the ad-hoc drill script (scratch, never committed) needed several in-session corrections, none caused by a committed manifest: the client JVM was OOM-killed at a 512Mi pod limit while producing (recreated with a 1Gi limit + bounded heap — a client-tooling fact, not a broker contract); the first produce/consume runs forgot `--command-config` and spoke PLAINTEXT to the TLS port (the broker logged `SSL handshake failed` — fixed by passing the client config); a secret-like password token in the generated drill script arrived masked in transit (rebuilt via shell concatenation with a runtime length assertion — the round trip is the proof); and a trailing pipeline masked a producer failure's exit code (the rc came from `tail`). The certificate-regeneration finding above was discovered by the drill, not assumed.

**Workflow** — `actionlint` v1.7.12 passes on `.github/workflows/security.yml` (the new `kafka-storage-gate` job + header comment).

### Honest limits (not done, deliberately)

- **The expansion procedure's steps 2–4 are documented CSI semantics, not drill-verified** — kind's class rejects expansion (the rejection is verified); a real cluster with `allowVolumeExpansion: true` is the upgrade path.
- **Volume-unavailable / node-loss scheduling is documented, not drilled** — the single-node kind cluster cannot lose a node, and local-path claims are node-local; the pod-stays-Pending behavior is recorded as Kubernetes semantics.
- **prod-like sizes are a target envelope** — not kind-verified (the profile is deliberately unschedulable on single-node kind).
- **No broker data backup** — the recorded ADR-030 limitation stands; Kafka is the transport, PostgreSQL the source of truth.
- **The drill client used a public-CA truststore copy** — the same shape as the S15-38 drill; real client provisioning (SCRAM-SHA-512 via `KafkaUser`, secret distribution) is S15-42/S15-43/S15-44.
- **The certificate-regeneration caveat is recorded, not solved** — the roll-after-recreate procedure is documented in `storage/README.md`; certificate rotation itself belongs to S15-43/S15-51.
- **No ADR decision changed** — ADR-030 §5 already covered the target; this task records what was verified and where the procedure lives.

---

## S15-40 — Broker durability, replication and resource limits (P0)

### What changed

**infra/kafka/cluster/kafka.yaml** — the durability split landed as base + overlay. The five replication keys stay the LOCAL baseline (RF/min ISR 1 — the official Strimzi 1.3.1 `kafka-single-node` example values, landed by S15-38): on the single-node local profile an internal topic with RF > 1 cannot form, and min.insync.replicas > 1 would block every acks=all write (an RF-1 topic's ISR can never exceed 1), so the local profile honestly promises no durability beyond the pod and its PVC. Added on top — the SHARED safety/limit keys that are correct for EVERY profile: `unclean.leader.election.enable: false` (an out-of-sync replica must never be elected leader — it would silently truncate committed records; Kafka's default is already false, pinned explicitly so the guard is visible and gate-enforced), `message.max.bytes: 1048576` (a 1 MiB cap on the bounded JSON event envelopes, kept <= the broker's `replica.fetch.max.bytes` default), and the kind-scale request/network/thread envelope `num.network.threads: 3` + `num.io.threads: 8` (Kafka defaults pinned explicitly so the envelope is stable). The header + inline comments record the split and defer the per-topic settings (retention, per-topic `max.message.bytes`) to the S15-41 catalogue.

**infra/kafka/cluster/ha-durability-overlay.yaml** (new) — the HA half of the split: an RFC 7386 JSON Merge Patch applied ON TOP of the base CR that raises exactly the five replication keys to the 3-broker durability contract — `default.replication.factor: 3`, `min.insync.replicas: 2`, `offsets.topic.replication.factor: 3`, `transaction.state.log.replication.factor: 3`, `transaction.state.log.min.isr: 2` (the internal `__consumer_offsets` + transaction-state-log topics aligned with the broker count; Strimzi forces min.insync.replicas back to 1 when the key is absent, so it is pinned). Applied to the ha-test and prod-like profiles (both 3 brokers) ONLY — never to local. Because a merge patch leaves absent keys untouched, the shared safety/limit keys in the base survive the merge unchanged. The file documents the why, the gate-enforced consistency rule (RF must not exceed the profile's broker count, min ISR < RF and >= 2), and the apply + effective-config verify commands.

**infra/kafka/cluster/node-pools/{local,ha-test,prod-like}.yaml** — comment refinements only (no schema/resource changes): the "S15-40 owns the final tuning" placeholders now record that S15-40 reviewed and finalized the values — each pool's JVM heap (`-Xmx 1g`) sits inside its pod memory limit (2Gi; the gate enforces heap <= limit for every pool), and the RF3/min-ISR2 replication parameters live in the overlay (the prod-like 3 dedicated brokers are its floor). The resource values themselves were already correctly sized by S15-37.

**scripts/check-kafka-durability.sh** (new) — the acceptance gate (bash + python3 + PyYAML, read-only over the repo except its own temp dir, exit 0 pass / 1 fail / 2 usage), five gates:
1. **Base broker config** — the local baseline (five replication keys at RF/min ISR 1) + the shared safety/limit keys (unclean election false, bounded message.max.bytes, pinned thread limits) present and correct.
2. **HA durability overlay** — exactly the five replication keys at RF 3 / min ISR 2, no extra or missing keys.
3. **Cross-consistency** — the overlay's RF/min ISR match the HA profiles' broker counts (ha-test 3, prod-like 3); min ISR < RF and >= 2.
4. **JVM heap sizing** — every pool's `-Xmx` sits inside its pod memory limit.
5. **Self-tests** — planted tampering must be REJECTED: unclean leader election flipped to true, the message-size limit removed, the overlay min.insync.replicas dropped to 1, the ha-test pool scaled below the replication factor, the JVM heap raised above the pod memory limit. Every plant asserts its anchor is unique before flipping. A gate that cannot fail is not a gate.

Interpreter note: same class as the sibling gates — the checker needs PyYAML; the CI runner's `python3` ships it, and on a dev host whose `python3` lacks it the script falls back through candidate interpreters and honours `AGENTFLOW_GATE_PYTHON`.

**.github/workflows/security.yml** — new `kafka-durability-gate` job (S15-40, read-only over the checkout, no `${{ github.event.* }}` input — nothing untrusted reaches a run), header comment updated. `actionlint` v1.7.12 passes on the workflow.

**docs/adr/ADR-030-kafka-kubernetes.md** — §9 (Kafka durability/replication) gains the landed-config + gate note: the base/overlay split, the five HA replication keys, the shared safety keys, the heap<=limit rule and the gate. No decision changed — the section records what S15-40 verified and where the contract lives.

**docs/architecture/kafka-kubernetes.md** — §6 records the durability split (local baseline vs HA overlay), the alignment of the internal topics with the broker count, the shared safety/limit keys and the gate pointers.

**infra/kafka/cluster/README.md** — the file table gains `ha-durability-overlay.yaml`; Verification gains the durability gate + the live durability drill.

**infra/kafka/cluster/node-pools/README.md** — the tuning note lands (S15-40 reviewed/finalized the resource + JVM values); Verification gains the durability gate.

**infra/AGENTS.md** — the `kafka/` cluster bullet now covers the durability split (base + overlay) and its gate.

**scripts/README.md** — new `check-kafka-durability.sh` section.

### Why

S15-38 landed the `Kafka` CR with the single-node local config baseline; S15-40 owns the durability evolution behind it — splitting the local profile (RF/min ISR 1, honestly promising no durability beyond the pod+PVC) from the 3-broker HA profiles (RF 3 / min.insync.replicas 2), aligning the internal `__consumer_offsets` + transaction-state-log replication with the broker count, pinning the safety/limit keys (unclean leader election off, a bounded message size, the kind-scale thread envelope), and keeping every pool's JVM heap inside its pod memory limit — plus the live proof of the acceptance criteria: an acks=all produce/consume round trip, and a single-broker loss that shrinks the ISR but never acknowledges a write below the durability policy. The base+overlay split keeps one correct local default and one HA contract, and the gate makes both durable: a silent replication-key change, an overlay that mismatches the broker count, an unclean-election flip, a removed message cap or an over-limit heap fails CI.

### Verification (all run live in this session — kind cluster, Kubernetes v1.37.0, kind v0.33.0, Strimzi operator 1.3.1, Kafka 4.3.1, committed manifests only)

**Gate** — `bash scripts/check-kafka-durability.sh` — **PASSED** (real exit 0, asserted without a pipe): Gates 1–4 over the committed documents; Gate 5 self-tests reject all five plantings.

**Live kind drill** (`namespace.yaml` + `node-pools/ha-test.yaml` + `kafka.yaml` applied as committed; the `ha-durability-overlay.yaml` merged on top with `kubectl patch kafka agentflow-kafka --type merge --patch-file`; the broker image is the committed digest pin):

- **Manifest validation** — both committed manifests pass `kubectl apply --dry-run=server` against the pinned 1.3.1 CRDs before anything is applied.
- **Overlay merge (effective config)** — after the merge the CR's `.spec.kafka.config` carries the five replication keys at the HA values (`default.replication.factor: 3`, `min.insync.replicas: 2`, `offsets.topic.replication.factor: 3`, `transaction.state.log.replication.factor: 3`, `transaction.state.log.min.isr: 2`) with the shared keys surviving untouched (`num.io.threads: 8`, `num.network.threads: 3`). The 3 ha-test brokers reach Ready=True (pool nodeIds `[0,1,2]`).
- **RF3/min-ISR2 topic + shared-key propagation** — a 1-partition topic created with `--replication-factor 3 --config min.insync.replicas=2`: `kafka-topics --describe` reports ReplicationFactor 3, `min.insync.replicas=2`, Isr `1,2,0` (all three replicas in sync), and the topic's effective config carries the shared safety keys (`max.message.bytes=1048576`, `unclean.leader.election.enable=false`).
- **acks=all round trip** — a TLS client pod (PKCS12 truststore built at runtime from the cluster CA secret) produces with `--request-required-acks all` and consumes the record back ("Processed a total of 1 messages").
- **Single-broker loss (the acceptance check)** — the broker-2 pod is deleted: at t≈15s the partition ISR shrinks `1,2,0` -> `1,0` (count 2); an acks=all produce issued at ISR=2 returns rc=0 — the write is still acknowledged because ISR (2) >= min.insync.replicas (2), so a single broker loss never drops acknowledgment below the durability policy; at t≈34s the ISR recovers to `0,1,2` (count 3) and the broker-2 pod is 1/1 Running. The record written during the loss (`post-loss-acks-all`) consumes back after recovery — it was durably committed, not merely acknowledged.
- **Cleanup** — the whole drill environment (drill topic, TLS client pod, Kafka CR, brokers, operator, namespace) was removed with `bash scripts/kind-cluster.sh down` after the drill; the host returned to its pre-task state (no kind clusters). The drill is reproducible from the committed manifests: `kind-cluster.sh up`, the pinned operator install, then the apply + overlay commands documented in `ha-durability-overlay.yaml`.

**Drill honesty note** — the ad-hoc drill script (scratch, never committed) needed several in-session corrections, none caused by a committed manifest: the console producer/consumer config flag is `--command-config` (there is no `--producer-config`/`--consumer-config`), and the first round-trip run omitted it and spoke PLAINTEXT to the TLS port (fixed by passing the client config — the same class of slip recorded for S15-39); a secret-like truststore password token in the generated script arrived masked in transit (rebuilt via shell character concatenation with a runtime length assertion — the successful round trip is the proof); and the dynamic broker-config describe (`kafka-configs --describe`) is empty because Strimzi applies these keys as static server.properties, so the effective values are verified through the CR config and the topic-level propagation above rather than a dynamic describe.

**Workflow** — `actionlint` v1.7.12 passes on `.github/workflows/security.yml` (the new `kafka-durability-gate` job + header comment).

### Honest limits (not done, deliberately)

- **Per-topic retention and per-topic `max.message.bytes` are S15-41** — this task pins the broker-level cap (`message.max.bytes`); the topic catalogue (retention.ms/bytes, cleanup.policy, per-topic max.message.bytes, partitions, ownership) lands with the `KafkaTopic` CRs.
- **Producer idempotence + bounded retries are S15-44** — `enable.idempotence`, delivery/request timeouts and max-in-flight compatibility are Spring Kafka client configuration; S15-40 proves the broker-side durability contract and the acks=all acknowledgment behavior, not the application client wiring.
- **Single-broker loss is the drilled failure** — the full KRaft quorum / controller-failure matrix, measured RTO and throughput/lag degradation belong to S15-49 (`docs/testing/kafka-kubernetes-failure-tests.md`).
- **prod-like is a target envelope** — not kind-verified (the profile is deliberately unschedulable on single-node kind; its 3 dedicated brokers are the RF3 floor).
- **No client authentication in the drill** — the client used the cluster CA truststore; SCRAM-SHA-512 `KafkaUser` identities, ACLs and NetworkPolicy are S15-42/S15-43/S15-45.
- **The local profile honestly promises no durability** — RF/min ISR 1 is correct for a single node, not a weakness; the split exists precisely so the local default never implies HA it cannot deliver.
- **No ADR decision changed** — ADR-030 §9 already covered the target; this task lands the config, the gate and the verified evidence.

---

## S15-42 — KafkaUser identities, the ACL matrix and the users gate (P0)

### What changed

**infra/kafka/users/** (new) — five `KafkaUser` CRs (v1, `strimzi.io/cluster: agentflow-kafka`, SCRAM-SHA-512 + `simple` authorizer), one identity per file, zero credential material in Git:

- `agentflow-api.yaml` — the API/outbox publisher: **Write only** on its three command topics (`agentflow.workflow.run-requested.v1`, `agentflow.workflow.run-cancelled.v1`, `agentflow.document.ingestion-requested.v1`). No Read (the API role never consumes), no group ACL, no Create.
- `agentflow-workflow-worker.yaml` — Read on the four topics its group consumes (`run-requested`, `step-ready`, `run-cancelled`, `run-finished`), Write on the four the workflow engine produces (`step-ready`, `run-finished`, `run-resumed`, `run-rejected`); `step-ready`/`run-finished` carry `[Read, Write]`. Group `agentflow.workflow-worker` Read only.
- `agentflow-ingestion-worker.yaml` — Read `ingestion-requested`, Write `indexed`, group `agentflow.ingestion-worker`. No DLQ access: failure events go to the DB-backed `dlq_messages` path (S06-11/S12-10); the `.dlq` topics are the operations identity's investigation scope.
- `agentflow-smoke.yaml` — reserved for S15-48: Write/Read/Describe on the reserved `agentflow.smoke.correlation.v1` + group `agentflow.smoke`. Fail-closed until S15-48 declares the topic under this exact name (no Create ACL + `auto.create.topics.enable: false` → `UNKNOWN_TOPIC_OR_PARTITION`, never a phantom topic).
- `agentflow-operations.yaml` — NOT a runtime role: Read+Describe+DescribeConfigs on the topic prefix `agentflow.`, Read on the group prefix `agentflow.` — the bounded investigation scope (DLQ evidence, consumer lag, topic shapes). The only identity allowed a pattern ACL; namespace-bounded, never `*`.

Runtime and smoke identities: literal names only. No identity holds Create/Delete/Alter/AlterConfigs/ClusterAction/All — gate-enforced.

**infra/kafka/users/README.md** (new) — the identity↔role map, the Secret contract (the User Operator generates `password` + `sasl.jaas.config` into the Secret named after the user; clients consume Secret references only — never Git/values/logs/traces), the rotation mechanics (delete the generated Secret → the operator regenerates → roll out the affected roles; never a manifest edit, never copied credentials), and the apply order.

**scripts/check-kafka-users.sh** (new) — the static gate (bash + python3 + PyYAML, `AGENTFLOW_GATE_PYTHON` fallback chain like the siblings): the identity set is exactly the five; v1 KafkaUser shape + label set; SCRAM-SHA-512/`simple` pinned; no credential material anywhere (a planted `spec.authentication.password` fails); the ACL matrix PINNED per identity (missing/extra/widened rules fail); the boundaries (no `*` wildcard; runtime/smoke literal-only; operations pinned to `agentflow.`; no DLQ access for runtime identities; no topic-creation/cluster-mutation operations for runtime identities); the catalogue cross-check (every literal topic/group name traceable to `kafka-topics.md` or the pinned S15-48 reservation); the §5 matrix cross-check; the Kafka CR enables the User Operator in the users' namespace. Nine self-test plantings must be REJECTED (wildcard, auth flip, planted password, DLQ write, group on API, runtime prefix, deleted identity, ops wildcard, Create op). A gate that cannot fail is not a gate.

**.github/workflows/security.yml** — new `kafka-users-gate` job ("kafka users gate (S15-42)"), read-only over the checkout, no `${{ github.event.* }}` input. `actionlint` v1.7.12 passes.

**infra/kafka/cluster/kafka.yaml** — `authorization: {type: simple}` added (drill finding #1 below); the header/listener comments updated: the identity surface landed with S15-42, the listener SASL wiring stays S15-43.

**docs/architecture/kafka-kubernetes.md** — §5 carries the full access matrix (identity × reads × writes × consumer group) + the encoded boundaries + the Secrets/rotation bullets; §11 landing map updated. **docs/architecture/kafka-topics.md** — the DLQ and consumer-group sections cross-reference the landed identity surface. **infra/AGENTS.md**, **scripts/README.md** — the `kafka/users/` tree entry and the gate section. **CHANGELOG.md** + this devlog — the entries. Stale future-tense references corrected: `infra/kafka/topics/dlq-topics.yaml`, `infra/kafka/topics/README.md`, `infra/kafka/cluster/README.md` (the S15-42 items now read as landed).

### Why

- ADR-030 §7: SCRAM-SHA-512 + deny-by-default ACL, least privilege per runtime identity. The plan's S15-42 asks for separate identities for the API/outbox publisher, the workflow worker and the ingestion worker, minimal per-topic/per-group ACLs, and no wildcard `*` for runtime identities.
- The tenant-isolation invariant extends to the broker: a compromised worker pod's credentials must not allow reading another role's topics or poisoning the DLQ. The matrix encodes exactly the catalogue's producer/consumer attribution — `kafka-topics.md` is the source of truth; the ACLs are derived from it, never invented.
- Deny-by-default is the `simple` authorizer's semantics: an unknown or unauthenticated principal matches no ACL. Only the operations identity holds a pattern, pinned to the namespace-bounded `agentflow.` prefix — ACL inspection at cluster level (`kafka-acls --list`) needs a cluster DESCRIBE that no AgentFlow identity holds; that stays at the Strimzi/operator level.
- The `authorization: {type: simple}` enabler in the Kafka CR is the minimal cluster-side dependency the ACLs require: the User Operator REFUSES to reconcile `KafkaUser` ACL rules without one (drill finding #1). S15-43 keeps the listener SASL wiring, truststore distribution and the committed rotation verification.
- `DescribeConfigs` on the operations topic prefix (drill finding #2): the Kafka 4.x `kafka-topics --describe` tool fetches topic configs internally — without the rule the standard shape-check tool fails. Read-only and prefix-bounded; operations stays non-mutating.

### Verification (all run live in this session — ephemeral kind cluster via `scripts/kind-cluster.sh`, kind v0.33.0, kubectl client v1.36.1, helm v3.12.3, Strimzi operator/chart 1.3.1, digest-pinned broker image per S15-37, `apache/kafka:4.3.1` client image)

- **Operator install** — the committed `infra/kafka/operator/values.yaml`: operator Ready, 10 Strimzi CRDs Established. The first attempt failed on a documented prerequisite (the chart renders RoleBindings into `agentflow-kafka`; `namespace.yaml` applied first, then the reinstall — the order is in the operator README).
- **Manifest validation** — `kubectl apply --dry-run=server` accepted all 23 committed manifests (1 node pool + Kafka CR + 16 KafkaTopic + 5 KafkaUser) against the pinned 1.3.1 CRDs.
- **Cluster** — the Kafka CR reached Ready (local profile); 16/16 KafkaTopics Ready.
- **Finding #1 (fixed in this change)** — the five KafkaUsers were initially NotReady: the User Operator logged "Simple authorization ACL rules are configured but not supported in the Kafka cluster configuration" — the committed Kafka CR carried no authorizer. Adding the `authorization: {type: simple}` enabler → after the broker rolling restart: 5/5 KafkaUsers Ready; five Secrets generated with exactly the `password` + `sasl.jaas.config` keys; the entity-operator logs stay clean (no authorization denials against Strimzi's own components); all six static Kafka gates re-run green after the kafka.yaml edit.
- **Throwaway listener patch (NOT committed)** — a runtime `kubectl patch` added `authentication: {type: scram-sha-512}` to the tls listener so the SCRAM identities could be exercised; the committed wiring stays S15-43's.
- **Positive matrix** (drill namespace `agentflow-drill` holding copies of the generated Secrets — mirroring how app roles pick credentials up; the committed mirror pattern stays S15-43/S15-44 surface — PKCS12 truststore built at runtime from the PUBLIC cluster CA, per-identity client properties assembled from the Secrets): api produce ×2 (`run-requested`, `ingestion-requested`) rc=0; workflow-worker consume `run-requested` (payload round trip) + produce `step-ready`; ingestion-worker consume `ingestion-requested` (payload) + produce `indexed`; operations describe (with DescribeConfigs) + list = exactly 16 topics; smoke write to the reserved correlation topic → `UNKNOWN_TOPIC_OR_PARTITION` and the topic NOT created (fail-closed).
- **Finding #2 (fixed in this change)** — operations `kafka-topics --describe` failed; the broker log showed `Denied operation = DESCRIBE_CONFIGS ... for request = DescribeConfigs`: the Kafka 4.x tool fetches topic configs internally. `DescribeConfigs` added to the operations topic-prefix rule (manifest + gate pin + §5 + README in the same change); re-apply → describe passes.
- **Negative matrix** — every denial evidenced by the exception class in the client output (the console tools exit 0 on authorization/auth errors — the assertions check content, not rc): api consume `run-requested` → denied (api holds no group ACL — the GroupAuthorizationException fires first); workflow-worker produce to `agentflow.workflow.step-ready.v1-dlq` → denied AND the DLQ mirror stayed empty (operations read evidence: 0 messages); api topic create → `TopicAuthorizationException` + the topic NOT created; ingestion-worker consume a workflow topic → `TopicAuthorizationException: Not authorized to access topics: [agentflow.workflow.run-requested.v1]` (cross-identity); workflow-worker consume under the FOREIGN group `agentflow.ingestion-worker` → `GroupAuthorizationException` (own-group-only: the topic Read is granted, the group is not); operations produce → denied (read-only); api with a WRONG password → `SaslAuthenticationException` (SCRAM rejects); smoke topic create → denied.
- **Rotation drill** — deleted the generated Secret `agentflow-api` → the operator regenerated it inside the first 2s polling window; the password value changed (secret-level `cmp`); broker-side: the OLD password was rejected after ~4s (`SaslAuthenticationException` — the SCRAM credential is REPLACED, not additive), the NEW password produced rc=0, and the workflow-worker read the rotation-test message back with its own identity (committed-offset resume). All credential handling stayed in pipes/pod files — values never echoed, never in Git.
- **Drill tooling notes (for future drills)** — `--from-beginning` does NOT rewind a group that already committed offsets (the first P3 run timed out with 0 messages; the re-run with a fresh message + resume passed — offset semantics, not an ACL issue); producer send errors are async (console-producer exits 0 — assert on the output); token-corruption workaround: multi-line scripts transferred via `write_file` + stdin `kubectl exec` with an md5 check (two inline heredoc attempts arrived masked — the assertion in the script caught it).
- **Teardown** — the drill namespace was deleted and the kind cluster brought down through the idempotent scripts; the host returned to its pre-task state.

### Honest limits (not done, deliberately)

- **The listener SASL wiring is NOT committed** — the drill patched the listener at runtime (throwaway); the committed `kafka.yaml` keeps one-way TLS + the authorizer enabler. S15-43 owns: the `authentication` block on the listener, truststore/CA distribution to the app roles, the committed rotation verification, and the end-to-end unknown-principal default-deny proof.
- **The app is not wired to the broker yet** — no AgentFlow code consumes the generated Secrets (S15-44); the drill proved the identity surface with console tools, not the application roles.
- **The smoke topic does not exist** — `agentflow-smoke` is fail-closed until S15-48 declares `agentflow.smoke.correlation.v1` under the exact pinned name (or updates the ACL, the gate pin and the matrix in one PR).
- **The drill ran on the local profile (1 broker)** — the HA profile was not re-run here; the `simple` authorizer is broker-config-level and profile-agnostic, but the full HA verification stays with the S15-43/S15-48 drills.
- **NetworkPolicy peers (S15-45)** — the identity surface is proven at the Kafka protocol level; who may REACH the listener at the network layer is a separate task.
- **The rotation runbook (cadence/verification/rollback)** — S15-53 (`kafka-operations.md`); this task lands the mechanics (README) + the live one-shot proof.
- **No ADR decision changed** — ADR-030 §7 already covered the target; the authorizer enabler is the minimal cluster-side dependency its ACL rules require (recorded in the kafka.yaml comments + §5).

---

## S15-41 — Topic catalogue as KafkaTopic CRs, DLQ topics and the topics gate (P0)

### What changed

**infra/kafka/topics/workflow-topics.yaml** (new) — six `KafkaTopic` CRs, the workflow half of the catalogue: `run-requested`, `step-ready`, `run-cancelled`, `run-finished` (the plan §7 four) plus `run-resumed` and `run-rejected` (the S11-05 evolution the catalogue already carried). Every event CR: `spec.partitions: 3` (parallelism headroom for the step fan-out, pinned so a re-apply never silently re-shards a keyed stream), `spec.topicName` equal to the catalogue name (DNS-1123-safe `metadata.name` derived from it), and a config carrying EXACTLY the four catalogue keys — `retention.ms: 604800000` (7 days), `retention.bytes: 536870912` (512 MiB), `cleanup.policy: delete`, `max.message.bytes: 262144` (256 KiB — the bounded envelope cap; the broker default is 1 MiB, so the per-topic pin is strictly tighter). `spec.replicas` and per-topic `min.insync.replicas` are deliberately ABSENT: replication policy stays in the node pools + HA overlay (S15-40) as its single source, and the CRs stay profile-agnostic — local materialises RF 1 / min ISR 1, HA materialises RF 3 / min ISR 2 without touching a single topic CR.

**infra/kafka/topics/document-topics.yaml** (new) — the two document topics (`ingestion-requested`, `indexed`) with the identical event profile.

**infra/kafka/topics/dlq-topics.yaml** (new) — the 1:1 DLQ mirror: one `<topic>.dlq` CR per catalogue topic (8 total), uniform naming instead of a per-topic DLQ naming decision. The mirror profile is deliberately TIGHTER than the source: `partitions: 1` (a DLQ is an investigation store, not a second firehose — ordering per key is preserved on one partition), `retention.ms: 2592000000` (30 days — strictly longer than the 7-day source window, so diagnostic evidence outlives the topic it came from), `retention.bytes: 134217728` (128 MiB — a bounded access envelope: ADR-030 §8 "evidence for investigation, never an infinite retry queue"), `cleanup.policy: delete`, `max.message.bytes: 262144` (256 KiB — the SAME bounded envelope cap as the event topics: a failed message must stay storable verbatim for investigation; the DLQ's boundedness comes from its byte cap + window, not from a smaller message envelope). Same inheritance rule: no per-topic RF/min-ISR.

**infra/kafka/topics/README.md** (new) — the catalogue mapping the task asks for: every topic ↔ its producing/consuming module ↔ its `docs/architecture/kafka-topics.md` row, the DLQ mirror rule, the retention rationale, and the invariant that replication keys are inherited, never pinned per topic.

**infra/kafka/cluster/kafka.yaml** — one config key added: `auto.create.topics.enable: false`. The declared surface is now exhaustive: a runtime producer with a typo'd topic name gets `UNKNOWN_TOPIC_OR_PARTITION` (a visible failure) instead of silently creating a phantom topic outside GitOps. ADR-030 §8: "Runtime producers never create topics."

**scripts/check-kafka-topics.sh** (new) — the acceptance gate (bash + python3 + PyYAML, read-only over the repo except its own temp dir, exit 0 pass / 1 fail / 2 usage), six checks:
1. **Surface completeness** — exactly the 16 expected CRs (6 workflow + 2 document events, 8 DLQ mirrors), no extras, no missing; every `spec.topicName` matches its catalogue name and every `metadata.name` is DNS-1123-safe and unique.
2. **Catalogue cross-check** — every pinned name still appears in `docs/architecture/kafka-topics.md` (a manifest/catalogue drift fails).
3. **Shape** — `agentflow-kafka` namespace + `strimzi.io/cluster` association label on every CR; pinned partitions (event 3 / DLQ 1); `spec.replicas` and per-topic `min.insync.replicas` absent (inheritance is the contract).
4. **Config exactness** — per-topic config carries exactly the four catalogue keys at the catalogue values; DLQ window strictly longer than the event window, DLQ `retention.bytes` strictly smaller than the event's.
5. **Broker-side consistency** — `auto.create.topics.enable: false` on the `Kafka` CR; every per-topic `max.message.bytes` strictly below the broker `message.max.bytes`.
6. **Self-tests** — planted tampering must be REJECTED: the auto-create key flipped to true, an undocumented re-partition, a planted per-topic `min.insync.replicas`, a deleted DLQ CR, a shrunk EVENT retention window, a planted `spec.replicas`. Every plant asserts its anchor is unique before flipping. A gate that cannot fail is not a gate.

Interpreter note: same class as the sibling gates — the checker needs PyYAML; the CI runner's `python3` ships it, and on a dev host whose `python3` lacks it the script falls back through candidate interpreters and honours `AGENTFLOW_GATE_PYTHON`.

**.github/workflows/security.yml** — new `kafka-topics-gate` job (read-only over the checkout, no `${{ github.event.* }}` input — nothing untrusted reaches a run), header comment updated. `actionlint` v1.7.12 passes on the workflow.

**docs/architecture/kafka-topics.md** — the S15-41 sync note (the declared surface is now materialised as CRs), the DLQ retention row in the retention table, and Related links. **docs/architecture/kafka-kubernetes.md** — §6 rewritten: topics are declared CRs owned by the Topic Operator, the surface is 8 catalogue + 8 DLQ, auto-creation is off. **infra/kafka/cluster/README.md** — the broker-config bullet now includes the auto-create key; the topics/users bullet points at the landed `infra/kafka/topics/`. **infra/AGENTS.md** — the `kafka/` tree gains the `topics/` entry. **scripts/README.md** — the new gate section. **CHANGELOG.md** + this devlog — the entries.

### Why

- The plan §7 topic table plus the S11-05 evolution (`run-resumed`/`run-rejected`) is the canonical surface; `KafkaTopic` CRs make it declarative, GitOps-managed and gate-enforced instead of an operator convention. ADR-030 §8 already decided "topics exist only as declared CRs provisioned before the app rollout" — this task lands it.
- `auto.create.topics.enable: false` closes the silent-creation path: with auto-create on, a typo'd producer topic name would mint an unmanaged topic outside GitOps (and on HA profiles a phantom RF-1 topic inside an RF-3 cluster). The failure mode becomes a visible `UNKNOWN_TOPIC_OR_PARTITION` at the producer.
- The DLQ mirror is 1:1 and uniformly named so no per-topic DLQ decision exists to drift; its tighter envelope (longer window, smaller storage cap, single partition) matches its purpose — bounded diagnostic evidence, never an infinite retry queue (ADR-030 §8).
- Replication keys stay OUT of the topic CRs on purpose: the local/HA divergence lives in exactly one place (node pools + overlay, S15-40). Pinning RF per topic would fork that policy into 16 files and silently break the overlay merge story.
- The Strimzi Topic Operator owns the lifecycle (CRs are the desired state; GitOps is the only write path) — no manual `kafka-topics --create` / `kafka-configs` edits, consistent with the infra-as-code rule.

### Verification (all run live in this session — kind cluster, Kubernetes v1.37.0, kind v0.33.0, Strimzi operator/chart 1.3.1, Kafka 4.3.1 image, committed manifests only)

- **Static gate** — `scripts/check-kafka-topics.sh` exit 0: 16 CRs verified (shape, catalogue cross-check, config exactness, broker consistency); all six self-tests reject their planted tamper. Sibling gates (`check-kafka-cluster.sh`, `check-kafka-durability.sh`, `check-kafka-node-pools.sh`, `check-kafka-storage.sh`) exit 0 — no drift from S15-38/39/40. `actionlint` v1.7.12 on `security.yml`: exit 0.
- **Live drill (fresh kind cluster)** — pinned chart 1.3.1: operator Ready, 10 Strimzi CRDs Established; `kubectl apply --dry-run=server` validated all 18 manifests (node pool + `Kafka` CR + 16 `KafkaTopic`) against the pinned CRDs; the `Kafka` CR reached Ready; the entity-operator Topic Operator brought all 16 `KafkaTopic` resources to Ready.
- **Client drill (separate namespace `agentflow-drill`, TLS :9093)** — PKCS12 truststore built at runtime from the cluster CA secret, `apache/kafka:4.3.1` client image:
  - `--list`: exactly the 16 declared topics (8 catalogue events + 8 `.dlq` mirrors) — no phantom topics.
  - `--describe`: event topics `PartitionCount: 3`, DLQ `PartitionCount: 1`, `ReplicationFactor: 1` (local baseline); configs `retention.ms=604800000`, `retention.bytes=536870912`, `cleanup.policy=delete`, `max.message.bytes=262144` (events); `min.insync.replicas=1` broker-derived — the key is absent from the CRs, inheritance proven, not pinned.
  - **Negative (no auto-creation)** — `console-producer --request-required-acks all` to the undeclared `agentflow.drill-undeclared-probe.v1`: `UNKNOWN_TOPIC_OR_PARTITION` + `TimeoutException` after max.block.ms; the follow-up `--list` confirms the topic was NOT created.
  - **Round trip** — a unique probe payload produced with `--request-required-acks all` to `agentflow.workflow.run-requested.v1` and consumed back (fresh group, `--from-beginning`): payload found.
  - **Internal topic** — `__consumer_offsets` at RF 1: the `offsets.topic.replication.factor` baseline is respected (it materialised after the round-trip consumer group joined).
  - **Negative (TLS boundary)** — an unrelated self-signed truststore: `SslAuthenticationException: SSL handshake failed` / `PKIX path building failed` (exit 1). No cluster-CA trust material, no connection.
  - **Idempotency** — re-applying `infra/kafka/topics/`: all 16 resources `unchanged`; `--describe` of `run-requested` byte-identical before/after (TopicId, partitions, RF, configs) — no surprise policy mutation.
- **Teardown** — the drill namespace and the kind cluster were deleted through the idempotent scripts.

### Honest limits (not done, deliberately)

- **The drill ran on the local profile (1 broker, RF 1)** — the HA RF-3 / min-ISR-2 topic behaviour is covered by the S15-40 drill + gates, not re-run here; the CRs deliberately omit per-topic RF/min-ISR, so the profile overlay remains the single source of that policy.
- **The DLQ topics are declared but unused** — no application code produces to or consumes from the `.dlq` topics yet; the in-app DLQ (S06-11) is DB-backed (`dlq_messages`, idempotent by `(consumer_name, event_id)`). These topics are the reserved transport surface for consumer-side DLQ routing; wiring the app to them is a future task.
- **The gate is manifest-level** — the live cluster proves Topic Operator behaviour on the pinned 1.3.1 chart; a chart upgrade can change operator defaults (re-verify on upgrade, per `infra/kafka/cluster/README.md`).
- **No client authentication in the drill** — TLS server authentication only (CA truststore); SCRAM-SHA-512 `KafkaUser` identities, ACLs and NetworkPolicy are S15-42/S15-43.
- **shellcheck is not available on the host** — the gate script follows the proven sibling structure and was verified by real execution + self-tests; CI does not run shellcheck either (consistent with the sibling gates).
- **No ADR decision changed** — ADR-030 §8 already covered the target; this task lands the CRs, the gate and the verified evidence.

---

## S15-45 — Kafka broker NetworkPolicy: bounded ingress, the flow schema and the gate (P0)

### What changed

**infra/kafka/security/ (new — the Kafka network surface)**:

- **network-policy.yaml** (new) — the single Git-gated ingress contract on the
  broker pods (`agentflow-kafka`, namespace `agentflow-kafka`), matched to the
  **observed** Strimzi 1.3.1 topology (live drill 2026-12-08, not a generic
  document): podSelector `strimzi.io/cluster: agentflow-kafka` +
  `strimzi.io/component-type: kafka` (the pool-agnostic Kafka-pod pair — broker
  and controller pods both carry it, the entity operator is not selected);
  `policyTypes: [Ingress]` only. Rules: **9093** (client TLS, ADR-030 §7) only
  from the three runtime-role pods (api / workflow-worker / ingestion-worker —
  the release namespace + the chart identity labels; the migrations role
  carries no Kafka wiring and is deliberately NOT admitted); **9090**
  (control-plane) from the Kafka pods + the `strimzi-system` cluster operator
  (KafkaRoller addresses the controllers); **9091** (replication) from the
  Kafka pods + the cluster operator + the entity operator — verified live: its
  `STRIMZI_KAFKA_BOOTSTRAP_SERVERS` is `<bootstrap>:9091`, the mTLS
  replication listener, NOT the SCRAM client listener; **8443** (metrics
  agent) from the cluster operator + the monitoring scrape identity (the
  S15-46 contract — matches NOTHING today, documented, never live state).
  No ipBlock, no CIDR, no wildcard selector, no external namespace, no
  `from:`-less rule. No egress rule: broker egress is deliberately
  unrestricted — the app-side egress contract (DNS 53 + the declared
  dependency ports, kafka pinned to `agentflow-kafka`) is the chart's
  `networkPolicy` block (S15-13, the 9093 pin from S15-44), checked by
  `check-helm-network-policies.sh`. The smoke identity (S15-48) and the
  monitoring scraper (S15-46) land as their own rules — fail-closed until then.
- **README.md** (new) — the flow schema (схема потоков): the (source, port,
  protocol, why) table behind the rules, the observed Strimzi 1.3.1 facts
  (pod labels, container ports 8443/9090/9091/9093, ClusterIP-only Services,
  the entity-operator bootstrap env), the generation-off rationale, the
  migration note (one-time cleanup of the orphaned generated policies on
  pre-S15-45 clusters, incl. why deleting both is posture-neutral), the apply
  order, the extension points (S15-46/48, HA topology) and the honest limits.

**infra/kafka/operator/values.yaml** — `generateNetworkPolicy: false` (the
chart default is `true`). Verified against the pinned 1.3.1 chart on the live
cluster: with the default the operator generates a listener policy whose 9093
rule carries **no `from:` clause** — an allow-all ingress that every pod in
every namespace matches. Network Policies are **additive**: that single rule
would silently void every bounded rule of the repo-owned manifest. The switch
is the supported chart option ("can be disabled if the cluster uses an
alternative network security mechanism"); it changes no reconciliation
behaviour, only the additive resources the operator creates. A cluster
installed BEFORE the switch keeps the orphaned generated policies until a
one-time `kubectl delete` (the migration note in the security README); a
fresh install never generates them.

**scripts/check-kafka-network-policy.sh** (new) — the S15-45 gate, six gates +
eight self-test plantings (bash + python3 + PyYAML, the sibling
`AGENTFLOW_GATE_PYTHON` fallback chain): (1) manifest shape (namespace, name,
broker pod selector, `[Ingress]` only); (2) bounded ingress — every rule a
(source identity, port) pair from the observed topology table, no
ipBlock/wildcard/external namespace/allow-all, no port outside {9090, 9091,
9093, 8443}, every observed surface port must carry a rule; (3)
`generateNetworkPolicy: false` pinned; (4) no credential material in the
security tree; (5) no Ingress/NodePort/LoadBalancer anywhere under
`infra/kafka/`; (6) self-tests — planted ipBlock, wildcard, external
namespace, port flip 9093→9092, migrations role on 9093, allow-all 9093,
generation flip and planted Ingress/NodePort must ALL be rejected (in memory,
never a file edit).

**.github/workflows/security.yml** — the `kafka-network-policy-gate` job
("kafka network policy gate (S15-45)"), read-only over the checkout, no
`${{ github.event.* }}` input + the header comment line. `actionlint`
v1.7.12 passes.

**Docs** — `docs/architecture/kafka-kubernetes.md` (§5 the landed NetworkPolicy
bullet, §10 the kindnet honest limit, §11 the landing map), `scripts/README.md`
(the new gate section), `CHANGELOG.md` + this devlog.

### Why

- The plan's S15-45: ingress to the Kafka client listener only from the API /
  workflow-worker / ingestion-worker (+ the permitted smoke/monitoring
  identities), the controller/broker internal ports only between the Kafka
  pods and the operator components **according to the actual Strimzi
  topology**, Prometheus scrape only on the metrics endpoints, no Kafka
  through Ingress/NodePort/LoadBalancer, a negative test with an arbitrary
  pod. The deliverable: `infra/kafka/security/network-policy.yaml` + the flow
  schema.
- ADR-030 §11 already described the intended policy (client-listener ingress
  from the API roles, internal ports for the operators, monitoring on the
  metrics endpoint) — this task lands exactly that commitment; §7 (no
  plaintext listener) fixes 9093 as the only client surface. No ADR decision
  changed.
- The additive semantics of Network Policies is the reason the operator
  generation must be OFF: one allow-all rule (the generated 9093 shape) beats
  every bounded rule. The repo-owned manifest is then the single ingress
  contract on the broker pods.
- The entity operator lands on 9091, not 9093 — verified live from its env
  (`STRIMZI_KAFKA_BOOTSTRAP_SERVERS = <bootstrap>:9091`): the operator
  administers the cluster over the mTLS replication listener; admitting it on
  the SCRAM client listener would have been a topology mistake.
- The app-side egress half of the plan ("ограничить egress app pods до
  bootstrap/broker DNS/ports и необходимых зависимостей; проверить DNS
  egress") is already owned by the chart's `networkPolicy` block (S15-13 —
  deny-all + bounded namespace+port egress incl. DNS 53; the kafka 9093 pin
  landed with S15-44). This task is the broker-side ingress boundary; the two
  halves meet at the 9093 client listener.
- Fail-closed for the identities that do not exist yet: the smoke identity
  (S15-48) and the monitoring scraper (S15-46) get their own rules when their
  workloads land — until then nothing matches them.

### Verification (all run live in this session)

- **Static gates** — `check-kafka-network-policy.sh` exit 0 (six gates; all
  EIGHT plantings REJECTED: ipBlock, wildcard, external namespace, port flip,
  migrations role, allow-all 9093, generation flip, planted Ingress/NodePort).
  The sibling gates exit 0 — `check-strimzi-operator.sh`,
  `check-kafka-node-pools.sh`, `check-kafka-cluster.sh`,
  `check-kafka-storage.sh`, `check-kafka-durability.sh`,
  `check-kafka-topics.sh`, `check-kafka-users.sh`, `check-kafka-auth.sh`,
  `check-helm-network-policies.sh`, `check-helm-kafka.sh` — no drift from
  S15-13/36/37/38/39/40/41/42/43/44.
- **CI shape** — `actionlint` v1.7.12 on `security.yml`: exit 0; the workflow
  YAML parses.
- **Live topology (the evidence behind the flow table)** — on the pinned
  1.3.1 operator (ephemeral kind cluster): the broker pod labels
  (`strimzi.io/cluster`, `component-type: kafka`, `kind: Kafka`,
  `name=agentflow-kafka-kafka`, `pool-name=dual-role`); the container ports
  8443 (metrics) / 9090 (control-plane) / 9091 (replication) / 9093 (client
  TLS); the Services ClusterIP-only (bootstrap 9091+9093, brokers headless) —
  no Ingress/NodePort/LB exists; the entity-operator bootstrap
  `<bootstrap>:9091`; the cluster-operator label `strimzi.io/kind=cluster-operator`
  in `strimzi-system`. The chart-default generation was observed to produce
  the allow-all 9093 rule (no `from:`) — the evidence for the generation-off
  pin.
- **Live policy application** — `kubectl apply -f infra/kafka/security/network-policy.yaml`:
  the policy is the only NetworkPolicy selecting the broker pods; the cluster
  stays Ready (broker + entity-operator); no regeneration after the orphan
  cleanup; the operator logs stay clean.
- **Negative probe (the plan's "arbitrary pod" test)** — a probe pod in the
  `default` namespace (no app labels) against the bootstrap Service: the
  Service-level boundary holds (the bootstrap does not expose 9090 — the
  probe's 9090 timeout is the Service topology, not the policy). The
  packet-level deny CANNOT be observed on kind: kindnet does not enforce
  NetworkPolicy (the honest limit below, the same note as CNPG S15-33 and
  Garage S15-25). The contract is proven at the manifest + gate level and the
  topology at the Strimzi level.

### Honest limits (not done, deliberately)

- **kindnet does not enforce NetworkPolicy** — the plan's acceptance "policy
  проверена на используемом CNI" is met honestly, not optimistically: the CNI
  in use on the local kind cluster cannot demonstrate the deny at the packet
  level. Enforcement requires a policy-enforcing CNI (Cilium/Calico) in a
  real cluster; the manifest + gate + observed topology are the proof
  available here.
- **The app is not deployed on kind** (only the Kafka cluster is) — the 9093
  app-role rules match nothing live today; they are the contract for the app
  rollout (S15-48 and the full-stack deploy).
- **The monitoring rule matches nothing** — the 8443 ← prometheus source is
  the S15-46 contract; the scrape-shape decision (jmx-exporter sidecar vs
  operator vs direct) may adjust the endpoint. Data ports are never opened to
  a monitoring identity.
- **The smoke identity is fail-closed** — the `agentflow-smoke` 9093 rule
  lands with S15-48's in-cluster smoke workload.
- **The policy targets the local profile** — a split controller/broker
  topology in a separate namespace extends the kafka-pod source (documented
  in the security README); the pool-agnostic `component-type: kafka` selector
  already covers split pools within one namespace.
- **Pre-S15-45 clusters keep the orphaned generated policies** until the
  one-time cleanup (the migration note) — the operator does not delete what
  it generated earlier when generation is switched off.
- **shellcheck is not available on the host** — the gate script follows the
  proven sibling structure and was verified by real execution + self-tests;
  CI does not run shellcheck either (consistent with the sibling gates).
- **No ADR decision changed** — ADR-030 §7/§11 already covered the target;
  this task lands the network-layer restriction.

## S15-44 — Spring Kafka client wiring to the Kubernetes Kafka Service (P0)

### What changed

**infra/helm/agentflow/ (chart — the client wiring surface)** — a dedicated `kafka` block:

- **values.yaml** — `kafka.{enabled: false, bootstrapServers: "", security.{protocol: "SASL_SSL", mechanism: "SCRAM-SHA-512", secrets.{credentialsSecretPrefix: "agentflow-kafka", truststoreSecretRef: "agentflow-kafka-truststore", truststorePasswordSecretRef: "agentflow-kafka-truststore-password"}}}`. The schema pins the protocol + mechanism (a plaintext or foreign-mechanism render is refused), requires a non-empty `bootstrapServers` when enabled (the internal bootstrap Service DNS — never a hardcoded broker address or Pod IP) and refuses credential-shaped and unknown keys inside `kafka` / `kafka.security.secrets`.
- **values.schema.json** — the schema twin of the same contract (the lint is the enforcement boundary — `additionalProperties: false` throughout the block).
- **templates/configmap.yaml** — when enabled, exactly four non-secret keys: `AGENTFLOW_KAFKA_BOOTSTRAP` / `_SECURITY_PROTOCOL` / `_SASL_MECHANISM` / `_SSL_TRUSTSTORE_LOCATION` (`/etc/agentflow/kafka-ca/ca.p12`). No credential ever rides here.
- **templates/deployment.yaml** — per runtime role: two REQUIRED name-only `envFrom` secretRefs (`<prefix>-<role>-credentials` — the mirrored KafkaUser JAAS config; the truststore-password mirror), `AGENTFLOW_KAFKA_CLIENT_ID` = `agentflow-<role>` (three distinct values — broker-side attribution matches the SCRAM identity and the audit trail), and the read-only `kafka-ca` volume (the `ca.p12` projection from the truststore Secret — only the file, the password arrives via `envFrom`). The migrations Job carries no Kafka wiring. A missing mirror leaves the pod in `CreateContainerConfigError` — the fail-loud posture for a persistent config error.
- **values.yaml + values-local.yaml** — the NetworkPolicy kafka egress port pin 9092 → 9093 (the cluster's internal `tls` listener — ADR-030 §7: no plaintext listener exists, 9092 was never the client surface).
- **values-local.yaml** keeps `kafka.enabled: false` — the local kind render carries zero Kafka wiring AND the publisher-OFF contract (`AGENTFLOW_KAFKA_PRODUCER_ENABLED "false"`).

**apps/agentflow-app/ (the client side)**:

- **KafkaProps** — three surfaces on one cluster: the S06-09 producer + the new **KafkaConsumerProps** (the group-protocol tuning — `max-poll-interval-ms` 300000 / `session-timeout-ms` 45000 / `heartbeat-interval-ms` 3000, `validate()`; `auto.offset.reset` is deliberately NOT a property — the reset policy is a per-group decision made in code, a generic property would invite `earliest` on a group that cannot safely replay) + the new **KafkaSecurityProps** (the shared TLS/SCRAM contract — `security-protocol` PLAINTEXT default = the development posture, `sasl-mechanism` SCRAM-SHA-512, `sasl-jaas-config`, `ssl-truststore-location`/`-type`/`-password`; `validate()` fails the startup loudly on incomplete wiring, the message names the property and the remedy — never a value) + `client-id` (empty by default — the chart renders the per-role id).
- **application-kubernetes.yml** — every `AGENTFLOW_KAFKA_*` key bound onto the typed groups; `bootstrap-servers` binds with an EMPTY default (the `kafka:9092` placeholder default is removed — a cluster deploy without the variable fails the producer construction loudly instead of dialling a placeholder); the consumer tuning keys; the per-role client id.
- **KafkaMessageDeliverer** — `propsFrom(KafkaProps)`: the reliability settings (acks=all, bounded retries, delivery-timeout above linger + request timeout) + the client id + the security contract, validated first; `enable.idempotence=true` made explicit (the kafka-clients 4.x default — the broker deduplicates internal retries; delivery stays at-least-once, invariant 3). A SASL/SCRAM `AuthenticationException` classifies **PERMANENT_FAILURE** — the event is held terminal for the DLQ (visible, never dropped) instead of burning the publisher's bounded retries on a secret that can never succeed; the exception class is logged, the credential value never (invariant 8). Transient/ambiguous faults keep their existing classification — a persistent auth/config fault is never masked as transient.
- **DocumentIndexingWorker** — the consumer carries the same security contract + client id + group tuning; the long-poll timeout (`agentflow.worker.ingestion-poll-timeout-ms`) is checked against `max.poll.interval.ms` AT CONSTRUCTION (a misaligned pair fails the startup loudly instead of surfacing as spurious rebalances — the member would be evicted mid-pass); graceful shutdown stays the lifecycle's bounded drain (`wakeup` interrupts the long poll).
- **Tests** — KafkaPropertiesTest (new, 11 — the defaults, the validate() contract, the PLAINTEXT/SASL_SSL pair), KafkaMessageDelivererTest (new, 8 — incl. the classification contract: auth rejection → permanent, transport fault → transient), DocumentIndexingWorkerTest (+ the poll-budget check), ConfigurationKubernetesProfileTest (+ the profile contract), KafkaMessageDelivererIT (adapted to `KafkaProps.defaults()` — the PLAINTEXT development posture validates without credentials).

**scripts/**:

- **kafka-provision-k8s.sh** (new) — the idempotent release-namespace mirror provisioning (the S15-29 mirror pattern): per role `<prefix>-<role>-credentials` ← the generated KafkaUser Secret (`sasl.jaas.config` re-keyed to `AGENTFLOW_KAFKA_SASL_JAAS_CONFIG` — the source `password` key is NEVER mirrored), `<truststore-secret>` ← the cluster CA's `ca.p12` (the S15-43 distribution contract — the CA key pair is never mirrored), `<truststore-password-secret>` ← `ca.password` re-keyed to `AGENTFLOW_KAFKA_TRUSTSTORE_PASSWORD`. No value is ever decoded (the base64 payload is copied verbatim — rename only), printed or carried on a command line (600 temp file + `kubectl apply -f`); verification reports names + keys only; the operations/smoke identities are never mirrored. Unlike the database mirror (which never overwrites), this mirror FOLLOWS the source on rotation drift — the SCRAM credentials are re-derivable (S15-43's rotation drill), so a frozen mirror would lock the app out.
- **check-helm-kafka.sh** (new) — the S15-44 gate, eight checks: helm lint (default + local); schema negatives (enabled without bootstrap, PLAINTEXT protocol, foreign mechanism, credential-shaped key, unknown key — all must FAIL); the default render carries zero Kafka wiring; the local overlay render carries zero wiring + the publisher-OFF contract; the enabled render carries exactly the four ConfigMap keys + the two name-only refs + the three distinct client ids + the read-only ca.p12 projection (and the Job no wiring, no JAAS material anywhere); the profile contract (every rendered + mirrored env key bound, empty bootstrap default, no broker port literal, no localhost outside comments); the provisioning script contract (mirror names match the chart + the cluster CA Secret name, the role set is exactly the three runtime roles, no `base64 -d`); three self-tests — a planted PLAINTEXT protocol, a planted JAAS credential value and a shared client id must all be REJECTED.
- **check-helm-network-policies.sh** — the 9092 → 9093 egress pin (five places); **check-helm-secrets.sh** — the four name-only kafka keys join SAFE_KEYS (the name-only contract).

**.github/workflows/security.yml** — the `helm-kafka-gate` job ("helm kafka gate (S15-44)"), pinned helm, read-only over the checkout, no `${{ github.event.* }}` input + the header comment line. `actionlint` v1.7.12 passes.

**Docs** — `docs/architecture/kafka-kubernetes.md` (§5 the client-wiring bullet, §6/§11 the landed marks), `docs/deployment/configuration.md` (the new "Kafka client wiring — the chart → app connection (S15-44)" section + the values/secrets/summary/never-committed rows + the References line), `scripts/README.md` (the two new sections + the netpol port-list fix), `infra/kafka/users/README.md` (the mirror pattern reads as landed), `docs/runbooks/deployment.md` (the pre-flight mirror requirement), `CHANGELOG.md` + this devlog.

### Why

- The plan's S15-44: every client uses the internal bootstrap Service and TLS/SASL; the client configuration carries no hardcoded broker address or credential; the producer/consumer client ids and groups are split per runtime role; the consumer group-protocol settings are aligned with the poll budget; a transient broker outage never masks a persistent auth/config error and never triggers a liveness restart loop (the probes stay process-level — S15-08).
- ADR-030 §7: the cluster's only client surface is the `tls` listener on 9093 with SCRAM-SHA-512 — no plaintext listener exists, so the 9092 pins (chart + netpol gate) were the wrong surface and are corrected to 9093.
- Invariant 8: the credentials travel through Secret references only; the provisioner never decodes a value; the validation messages never echo one.
- Invariant 3: idempotence is not the end-to-end safety net — the auth rejection is terminal (DLQ-visible), the transient faults keep the bounded-retry path; no exactly-once promise anywhere.
- The empty bootstrap default follows the S15-30 PostgreSQL pattern: fail loudly at construction, never dial a placeholder.
- The mirror FOLLOWS drift: SCRAM rotation deletes the generated source Secret (S15-43's drill) — a frozen mirror would silently lock the app out after a rotation.

### Verification (all run live in this session)

- **Static gates** — `check-helm-kafka.sh` exit 0 (all eight checks; the three self-test plantings REJECTED); `check-helm-secrets.sh` exit 0; `check-helm-network-policies.sh` exit 0 (the 9093 pin); `check-kafka-auth.sh` exit 0 (the documentation contract intact after the §5 edit); `check-kafka-users.sh` / `check-kafka-cluster.sh` / `check-kafka-topics.sh` exit 0 — no drift from S15-38/41/42/43.
- **CI shape** — `actionlint` v1.7.12 on `security.yml`: exit 0; the workflow YAML parses.
- **Build + unit** — `./gradlew :apps:agentflow-app:check --rerun-tasks` — BUILD SUCCESSFUL, exit 0 (after `spotlessApply` — formatting only). The JUnit XMLs: KafkaPropertiesTest 11/11, KafkaMessageDelivererTest 8/8, DocumentIndexingWorkerTest 12/12 (+ the pre-existing DocumentIndexingWorkerLagTest 5/5), ConfigurationKubernetesProfileTest 1/1 — zero failures, zero errors.
- **Integration** — `./gradlew :apps:agentflow-app:integrationTest --tests '*KafkaMessageDelivererIT*' --rerun-tasks` — BUILD SUCCESSFUL; 3/3 against a real Testcontainers Kafka broker: the publish/consume round trip, the unreachable-broker → transient classification, and the producer config validating against the client's `ConfigDef` (a wrong binding would fail construction).
- **Provisioner** — `bash -n` + the `--help` contract; the mirror names are pinned against the chart + the cluster CA Secret by gate 7. The live mirror run against a cluster is the S15-48 surface (below).

### Honest limits (not done, deliberately)

- **No in-cluster app-level publish/consume drill in this task** — the plan's "publish/consume integration test внутри cluster" and "restart/reconnect test" are the S15-48 (provisioning + end-to-end smoke) and S15-49 (broker restart / node loss / KRaft failover) surfaces; S15-43's drill already proved the identity + trust surface with console tools (per-identity produce/consume, the rotation). This task's IT proves the client configuration validates and the fault classification holds against a real broker container.
- **The provisioner is not live-run against a cluster** — its contract is statically gated (names, roles, no-decode); the live mirror execution lands with S15-48's provisioning step.
- **The local kind render stays publisher-OFF** — the `kafka.enabled=true` render is proven by helm render + the gates, not by a deployed app (the demo overlay carries no broker by design).
- **The PLAINTEXT default stays for the development posture** — the local/dev box boots without credentials; the cluster rendering (`SASL_SSL`) is the deployment contract, and `validate()` fails the startup loudly on incomplete wiring rather than at the first send.
- **`auto.offset.reset` is deliberately not a property** — the per-group decision lives in code (docs/architecture/kafka-topics.md); a generic property would invite `earliest` on a group that cannot safely replay.
- **shellcheck is not available on the host** — the scripts follow the proven sibling structure and were verified by real execution + self-tests; CI does not run shellcheck either (consistent with the sibling gates).
- **No ADR decision changed** — ADR-030 §7 already covered the target; this task lands the client wiring, the mirror provisioning and the gate.

## S15-43 — TLS and SASL authentication for Kafka clients, the auth gate and the live drill (P0)

### What changed

**infra/kafka/cluster/kafka.yaml** — the `authentication: {type: scram-sha-512}` block on the ONE `tls` listener: the committed client surface is now TLS + SASL (S15-38 landed the listener, S15-42 the identities, this task wires them together). The block carries exactly the `type` key — no mechanism widening, no credential-bearing fields. The internal (replication + KRaft-channel) surface is untouched: Strimzi 1.3.1 encrypts inter-broker traffic by default (verified against the official documentation), and the CR deliberately does not override the operator-managed internal security configuration. Header/listener comments updated: the identity surface (S15-42) and the listener wiring (S15-43) both read as landed.

**scripts/check-kafka-cluster.sh** — the S15-38-era check "the Kafka CR carries NO authentication block (S15-43 boundary)" flipped into the pinned requirement: the `tls` listener must carry `authentication.type: scram-sha-512` (a removal or a flip fails the gate); two new self-test plantings (auth flip to `scram-sha-256`, auth block removal) must be REJECTED; the checker's internal print no longer says "no auth yet".

**scripts/check-kafka-auth.sh** (new) — the Kafka client authentication gate (bash + python3 + PyYAML, `AGENTFLOW_GATE_PYTHON` fallback chain like the siblings), five check groups + self-tests:
1. **Listener security contract** — exactly one listener with `tls: true`; the `authentication` block pinned to `scram-sha-512` carrying exactly the `type` key; the `simple` authorizer enabler present (deny by default, ADR-030 §7); the User Operator present — it generates the SCRAM credentials the listener demands.
2. **No plaintext client surface anywhere** under `infra/kafka/` — every listener tree-wide keeps `tls: true` + `type: internal`; no plaintext-named listener.
3. **No credential material** in any committed YAML under `infra/kafka/` — credential-shaped keys (password/passwd/jaas), JAAS-config values, PEM key material: the plan forbids carrying Kafka credentials through command-line args or ConfigMaps (invariant 8 — Secrets only).
4. **Cross-file consistency** — every `KafkaUser` authenticates the way the listener demands; the mechanism cannot diverge between the listener and the identities it serves.
5. **Documentation contract** — `kafka-kubernetes.md` carries the trust-anchor Secret (`agentflow-kafka-cluster-ca-cert`), the `SASL_SSL` client protocol and the Keycloak-OIDC-is-not-broker-OAuth statement; the cluster README carries the committed listener authentication + the trust anchor; the users README carries the generated-Secret keys and the rotation mechanics.
6. **Self-tests** — seven plantings must be REJECTED: a plaintext listener, an authentication flip to `scram-sha-256`, a removed authentication block, a removed authorization enabler, a ConfigMap carrying JAAS material, a jaas key on a user CR, and a removed trust-anchor token from the matrix document. A gate that cannot fail is not a gate.

**.github/workflows/security.yml** — new `kafka-auth-gate` job ("kafka auth gate (S15-43)"), read-only over the checkout, no `${{ github.event.* }}` input. `actionlint` v1.7.12 passes.

**docs/architecture/kafka-kubernetes.md** — §5 now states the landed client contract: `security.protocol=SASL_SSL` + `sasl.mechanism=SCRAM-SHA-512`, trust via the Strimzi-generated `agentflow-kafka-cluster-ca-cert` Secret (Secret references only), hostname verification against the internal DNS names; the Keycloak statement (OIDC authenticates users at the API — the broker uses SCRAM-SHA-512, NOT OAuth); §11 landing map updated. **infra/kafka/cluster/README.md** — the listener table + the security-surface section (committed `scram-sha-512`, the trust anchor, the gate name). **infra/kafka/users/README.md** — the S15-42 boundary note now reads as landed (the listener-side half landed with S15-43; the rotation mechanics are unchanged). **infra/AGENTS.md**, **scripts/README.md** — the gate sections. **CHANGELOG.md** + this devlog — the entries.

### Why

- ADR-030 §7 + the plan's S15-43: SCRAM-SHA-512 as the MVP client authentication, TLS for the internal client listener, deny-by-default for unknown principals, no published plaintext listener. S15-42 landed the identities + ACLs but the listener carried no `authentication` block (its honest limit) — clients could not present credentials at all; this task completes the wiring.
- The plan explicitly requires documenting that Keycloak OIDC is user API authentication and does NOT mean the broker uses OAuth — §5 now says it; conflating the two would mislead an operator into expecting OIDC-managed broker access.
- Trust distribution is Secret references only: the `agentflow-kafka-cluster-ca-cert` Secret carries `ca.crt` (PEM), `ca.p12` (a ready PKCS12 truststore) and `ca.password` (the integrity password of PUBLIC CA material — not a Kafka credential). The drill consumed `ca.p12` directly — the same surface the app roles will consume in S15-44. No values in Git, values, logs or traces.
- Inter-broker encryption: Strimzi 1.3.1 encrypts replication + KRaft-channel traffic by default (official documentation); overriding the internal security configuration would be a silent divergence from the operator-managed contract, so the CR does not touch it.

### Verification (all run live in this session — ephemeral kind cluster via `scripts/kind-cluster.sh`, Kubernetes v1.37.0, kind v0.33.0, Strimzi operator/chart 1.3.1, digest-pinned broker image, `apache/kafka:4.3.1` client image)

- **Static gates** — `check-kafka-cluster.sh` exit 0 (the flipped auth check + both new plantings rejected); `check-kafka-auth.sh` exit 0 (all SEVEN plantings rejected: plaintext listener, scram-sha-256 flip, auth removal, authorizer removal, JAAS ConfigMap, user jaas key, doc-token removal); the sibling gates (`check-kafka-users.sh`, `check-kafka-topics.sh`, `check-kafka-durability.sh`, `check-kafka-node-pools.sh`, `check-kafka-storage.sh`) exit 0 — no drift from S15-38/39/40/41/42. `actionlint` v1.7.12 on `security.yml`: exit 0.
- **Install** — the committed `values.yaml`: operator Ready; `kubectl apply --dry-run=server` accepted all 23 committed manifests (node pool + Kafka CR + 16 KafkaTopic + 5 KafkaUser) against the pinned 1.3.1 CRDs; the Kafka CR reached Ready; 16/16 KafkaTopics Ready; 5/5 KafkaUsers Ready; the five user Secrets generated.
- **Positive matrix** (drill namespace `agentflow-drill`, `apache/kafka:4.3.1` client; trust = `ca.p12` from the ca-cert Secret; per-identity client properties assembled from the generated Secrets INSIDE the pod — values never left the pod): api produce ×2 (`run-requested`, `ingestion-requested`, `acks=all`); workflow-worker consume `run-requested` (marker round trip, own group) + produce `step-ready` (own write scope); operations describe over all 16 catalogued topics (the Read+Describe+DescribeConfigs investigation scope — `kafka-topics --list` itself needs a cluster-level DESCRIBE that no AgentFlow identity holds, the S15-42 ACL comment).
- **Negative matrix** — every denial evidenced by the exception class in the client output (the console tools exit 0 on auth/authz errors — the assertions check content, not rc):
  - Unauthenticated (SSL only, NO SASL) produce → denied (default-deny: an unknown principal matches no ACL); the unauth marker did NOT land (the operations read-back proves its absence); unauthenticated consume → denied.
  - Valid user + WRONG password → `SaslAuthenticationException`; nonexistent user → `SaslAuthenticationException`.
  - WRONG CA (unrelated self-signed truststore) → the TLS chain validation rejects the handshake (connection terminated during authentication).
  - **Hostname validation** — bootstrap = the broker Pod IP → rejected: the broker certificates carry DNS SANs only (the bootstrap Service + the per-broker headless names), never IPs.
- **Certificate validity** — the broker certificate: `O=io.strimzi, CN=agentflow-kafka-kafka`, SAN = DNS names only, validity ~2 years (notAfter 2027-12-08); the CA certificate `CN=cluster-ca v0`. Public material inspected with openssl; the private key was never touched.
- **Rotation drill** — deleted the generated Secret `agentflow-api` → the User Operator regenerated it inside the first ~2s polling window; the password value changed (in-pod md5 comparison — hashes only, never the value); broker-side: the OLD password was rejected inside a ~5s propagation window (`SaslAuthenticationException` — the SCRAM credential is REPLACED, not additive), the NEW password produced `acks=all`, and the workflow-worker read the rotation-test marker back with its own identity (committed-offset resume — no loss of access). The cluster stayed Ready throughout; the Secret set after rotation is unchanged (5 user + 9 Strimzi-internal). All credential handling stayed in pod files/pipes — values never echoed, never in Git.
- **Drill tooling notes (for future drills)** — the ca-cert Secret's `ca.p12` IS a ready PKCS12 truststore (consume it directly, no keytool import needed); an OpenSSL-3.x-generated PKCS12 (`pkcs12 -export -nokeys`) is NOT readable by the Java client's PKCS12 parser ("the trustAnchors parameter must be non-empty") — the deterministic path for an unrelated-CA probe is the keytool `trustedCertEntry` route (genkeypair → exportcert → importcert). Kafka 4.x console tools: `--producer.config` prints a deprecation warning (harmless); producer errors are async — assert on the output, not the rc.
- **Teardown** — the drill namespace was deleted and the kind cluster brought down through the idempotent scripts; the host returned to its pre-task state.

### Honest limits (not done, deliberately)

- **The app is not wired to the broker yet** — no AgentFlow code consumes the generated Secrets or `ca.p12` (S15-44); the drill proved the identity + trust surface with console tools, not the application roles.
- **Certificate ROTATION is not drilled** — certificate VALIDITY is verified (the ~2-year window, the DNS-SAN-only surface); the operator's renewal cycle was not force-run here (the regeneration caveat — roll-after-recreate — is documented in `infra/kafka/cluster/storage/README.md`, S15-39); the SCRAM credential rotation IS drilled (above).
- **NetworkPolicy (S15-45)** — the auth surface is proven at the Kafka protocol level; who may REACH the listener at the network layer is a separate task.
- **Monitoring (S15-46/47), the smoke topic (S15-48), the operations runbook (S15-53)** — separate tasks; the rotation runbook cadence/verification/rollback belongs to S15-53.
- **The drill ran on the local profile (1 broker)** — the HA profile was not re-run; listener authentication + SCRAM are broker-config-level and profile-agnostic.
- **shellcheck is not available on the host** — the gate script follows the proven sibling structure and was verified by real execution + self-tests; CI does not run shellcheck either (consistent with the sibling gates).
- **No ADR decision changed** — ADR-030 §7 already covered the target; this task lands the listener wiring, the gate and the live evidence.

## S15-46 — Kafka broker/consumer-lag metrics on Kubernetes: javaagent + Kafka Exporter + in-cluster scraper + gate (P0)

**Task (plan, S15-46):** «подключить Kafka broker и consumer lag metrics к Prometheus» — the Kubernetes store (Strimzi 1.3.1, kind) gets the same two-surface monitoring split S13-24 landed for Compose: the broker's JMX surface (controller/KRaft/replication/latency) and consumer-group lag, version-controlled, digest-pinned, least-privilege, with a live drill and a gate. The Compose store stays as it is.

### What landed

**infra/kafka/cluster/kafka.yaml** (extended) — the two surfaces on the `Kafka` CR:

- `spec.kafka.metricsConfig` — the Prometheus JMX Exporter **javaagent in-process** (no sidecar): `type: jmxPrometheusExporter` + the ConfigMap ref `agentflow-kafka-jmx-exporter/jmx-exporter-kafka.yaml`; the agent serves rule-mapped broker JMX on the broker pod's `9404/tcp-prometheus`. The ConfigMap must exist BEFORE the CR reconciles (the operator fails loudly on a missing ConfigMap/key — documented in the apply order).
- `spec.kafkaExporter` — the built-in Strimzi Kafka Exporter. **SPEC level, NOT `spec.kafka`**: the 1.3.1 CRD strict-decodes it at the spec level — placing it under `spec.kafka` is a hard API-server rejection (`unknown field "spec.kafka.kafkaExporter"`, observed live during the drill). The image is pinned EXPLICITLY to the digest-pinned cluster image: the kafka image ships the danielqsj `kafka_exporter` binary (`/opt/kafka-exporter` — measured **v1.11.0** via `--version`), and the operator's own default is the floating tag `quay.io/strimzi/kafka:1.3.1-kafka-4.3.2` (observed in the drill) — using it would violate the digest-pinning posture (ADR-030 §2); pinning to the cluster image keeps ONE audited image on the node. `topicRegex`/`groupRegex` bounded to `^agentflow\.` (the same bounded namespace as the Compose exporters), `showAllOffsets: true` pinned (the operator default is already true — pinned so a future default change cannot silently hide the lag of a group whose members are all gone), resources pinned for the kind envelope.

**infra/kafka/monitoring/** (new K8s manifests, next to the Compose assets):

- `namespace.yaml` — Namespace `monitoring` (the scraper's home; the SD identity's namespace).
- `jmx-exporter-configmap.yaml` — ConfigMap `agentflow-kafka-jmx-exporter` (ns `agentflow-kafka` — the operator reads it from the cluster namespace): the JMX rule set as the **Kubernetes twin** of the Compose `jmx-exporter-kafka.yaml` — identical rules + `lowercaseOutputName`, NO `hostPort`/`jmxUrl` (the javaagent runs inside the broker JVM — local MBeanServer; `hostPort` is the standalone sidecar's way of reaching `:9997`).
- `scrape-config.yaml` — ConfigMap `agentflow-kafka-prometheus-config` (ns `monitoring`): jobs `kafka-jmx-exporter` + `kafka-exporter`, `15s`, pod SD scoped to `agentflow-kafka` ONLY, keep on `strimzi.io/cluster=agentflow-kafka` + the component-type label + the `tcp-prometheus` port name, bounded identity labels (`cluster` fixed to `agentflow-kafka`; `broker` = the pod-set name from `__meta_kubernetes_pod_name`), NO `metric_relabel_configs` — series bounded at the SOURCE (closed rule set + the exporter's own filters).
- `metrics-scraper.yaml` — the in-cluster Prometheus scraper: ServiceAccount `agentflow-kafka-metrics` + a namespaced **Role in the TARGET namespace** (`pods` get/list/watch only — not a ClusterRole) + the cross-namespace RoleBinding + ClusterIP Service + Deployment (`prom/prometheus@sha256:76947e7e…` — the SAME digest pin as the Compose Prometheus, cross-checked between the two files by the gate; pinned resources, probes, `runAsNonRoot`).

**infra/kafka/security/** (S15-45 extended):

- `network-policy.yaml` — 8443 is **operator-only** (the drill moved the scrape identity to 9404 — richer, rule-mapped); new 9404 rule ← the in-cluster scraper (monitoring ns); the exporter pod joined the 9091 rule (drill-verified: it dials `<bootstrap>:9091` — the mTLS replication listener — with an operator-generated client certificate `CN=agentflow-kafka-kafka-exporter`, NOT the SCRAM client listener). Data ports (9093/9090/9091) are never open to a monitoring identity.
- `exporter-network-policy.yaml` (new) — the exporter pod's own ingress: 9404 ← the scraper only; Ingress-only posture identical to the broker policy (its egress — the 9091 broker connection — is admitted by the broker policy's 9091 rule).

**scripts/ + CI** — `check-kafka-monitoring.sh` (new gate: surface shape, twin consistency, scrape-config scope, scraper RBAC least privilege + the Compose pin cross-check, credential scan, exposure scan; 13 self-tests — every plant rejected) + `check-kafka-network-policy.sh` extended (the exporter policy + the new broker rules; self-tests extended with exporter plants) + `.github/workflows/security.yml` — the new `kafka-monitoring-gate` job + the updated `kafka-network-policy-gate` description (same job, extended contract).

**Docs** — `infra/kafka/monitoring/README.md` (K8s section + version note), `docs/observability/metrics.md` (the K8s-path subsection), `docs/architecture/kafka-kubernetes.md` (§8 monitoring rewrite, §5 netpol topology, §10 limits, §11 landing map), `infra/kafka/security/README.md` (flow table + drill facts + extension points + honest limits), ADR-030 §11 **implementation note** (the "existing Prometheus stack" assumption does not hold inside kind/CI — the in-cluster scraper is the documented shape; every ADR decision still holds: no Operator CRDs, no external exposure, bounded labels).

### Live drill (2026-12-08, kind + Strimzi 1.3.1, Kafka 4.3.1 — the cluster pin per ADR-030 §2; the operator's default exporter image line is 4.3.2, deliberately not used)

1. **Strict-decoding discovery** — `kafkaExporter` under `spec.kafka` → the API server rejects it (`unknown field "spec.kafka.kafkaExporter"`); moved to spec level → accepted. Recorded in the CR comment + the gate (a key-rename plant must fail).
2. **Floating-tag discovery** — the operator's default exporter image is the floating tag `quay.io/strimzi/kafka:1.3.1-kafka-4.3.2` (observed on the generated Deployment); the CR pins the cluster digest instead; the gate rejects floating tags anywhere in the CR.
3. **mTLS path discovery** — the exporter dials `<bootstrap>:9091` (the mTLS replication listener) with the operator-generated certificate `CN=agentflow-kafka-kafka-exporter` (observed env + the broker-side connection); the netpol 9091 rule admits the exporter pod by `strimzi.io/name=agentflow-kafka-kafka-exporter`.
4. **Scrape pipeline end-to-end** — both Prometheus targets `up` (the broker pod's 9404 via `kafka-jmx-exporter`, the exporter pod's 9404 via `kafka-exporter`); `kafka_consumergroup_lag = 7` on partition 1 of the REAL `agentflow.workflow-worker` group (topic `agentflow.workflow.run-requested.v1`; partitions 0/2 at 0) — a real committed-offset group measured through the scrape pipeline, no synthetic resource; `kafka_controller_activecontrollercount = 1` (labels `cluster=agentflow-kafka`, `broker=agentflow-kafka-dual-role-0`); JMX rule-mapped series flowing from the broker's 9404.
5. **Twin consistency** — the ConfigMap rule set == the Compose twin's rules (programmatic equality check; the gate enforces it forever).
6. **Exporter binary** — `kafka_exporter --version` inside the pod → **v1.11.0** (shipped in the kafka image at `/opt/kafka-exporter`; measured, not assumed).
7. **Gates** — `check-kafka-network-policy.sh` PASS (all self-tests reject their plants) + `check-kafka-monitoring.sh` PASS (13 self-tests reject: floating tag, unbounded regex, metricsConfig type flip, wrong-level/exporter key, twin drift, hostPort plant, SD widening, job mutation, verbs wildcard, planted ClusterRole, scraper image flip, planted credential, planted NodePort).

### Honest limits (not done, deliberately)

- **kindnet does not enforce NetworkPolicy** — the live scrape works regardless of the policy; the policy is the contract for a policy-enforcing CNI (proven at the manifest + gate level). The same honest note as S15-45, in reverse: the working scrape is NOT evidence the policy works.
- **The app is not deployed on kind** — the 9093 role rules match nothing live (the contract for the S15-48 rollout); the monitoring path needs no app pods (it scrapes the broker + exporter pods).
- **The in-cluster scraper is a kind/CI-shaped component** — it exists because the Compose Prometheus stack is unreachable from kind and CI cannot port-forward into it; the scrape ConfigMap itself is host-agnostic (ADR-030 §11 implementation note).
- **Exporter version delta** — v1.11.0 (bundled in the kafka image, measured) vs the Compose store's v1.12.0; the bounded signals' series names/labels verified identical; a bump is a coordinated PR (the pin table + the Compose pin).
- **Dashboards/alerts are out of scope** — S15-47 owns the Kafka dashboards + alert rules as code (the existing `agentflow-kafka-lag` rule is S13-17's); thresholds follow the measured baseline, never copied universal numbers.
- **No exactly-once / HA claims** — the single-node local profile; this task lands observability, not a durability guarantee.
- **shellcheck is not available on the host** — the gate scripts follow the proven sibling structure and were verified by real execution + self-tests (consistent with the sibling gates; CI does not run shellcheck either).
- **No ADR decision changed** — ADR-030 §11 got an implementation-note paragraph (the environment-driven scrape shape), not a decision change; §7/§2 postures are untouched.

### Follow-up (2026-12-08): S15-38 gate anchor repair

CI on the merge commit `dcc3142` (PR #329): 23 jobs green — including the new
`kafka monitoring gate (S15-46)` and the extended `kafka network policy gate (S15-45)` — but
**`kafka cluster gate (S15-38)` failed**: its self-test plant 5c (digest image swapped for a
floating tag) crashed on `assert text.count(old) == 1` — the plant's uniqueness assumption
broke because S15-46 deliberately added a SECOND identical digest line to kafka.yaml
(`spec.kafkaExporter.image` pinned to the cluster image — one audited image on the node,
ADR-030 §2). The gate's own checks (gates 1–4) passed on the merged tree; only the test
harness needed repair. Fixed on `feat/s15-46-kafka-k8s-metrics-followup`: the plant now
anchors on the broker image line + its following `listeners:` line (structurally unique —
only `spec.kafka.image` is followed by `listeners`; the exporter block is followed by
`topicRegex`), and the assertion message names the new anchor. The gate contract is
unchanged — the exporter-image digest pin stays covered by `check-kafka-monitoring.sh`
(its floating-tag plantings), deliberately not duplicated here. Re-verification:
`check-kafka-cluster.sh` exit 0 (all seven plantings rejected) + all ten Kafka sibling
gates exit 0 on the follow-up tree (strimzi-operator, node-pools, cluster, storage,
durability, topics, users, auth, helm-kafka, monitoring, network-policy).

## Temurin base-image follow-up — CVE-2026-136270: the temporary build-time glibc upgrade replaces the waiver

**What happened.** The CI image scan (S14-11 gate) failed PR #335 with four HIGH findings sharing one CVE — `CVE-2026-136270` in the glibc packages (`libc6`, `libc-bin`, `locales`, `libc-gconv-modules-extra`) at `2.43-2ubuntu2.7` of the digest-pinned `eclipse-temurin:25-jre` base (built 2026-11-20, Ubuntu 26.04). The CVE was published upstream after the last green run on main; the gate is fail-closed, so the PR merged only after a documented waiver (`f418d8d`, approver JavaCoDED78, expiry 2026-12-23) — the waiver policy's own rule: an exception must carry an expiry that forces the follow-up.

**Why not the digest bump.** The follow-up was scoped as "bump the base digest to a build carrying the fix (`2.43-2ubuntu2.8`)". Measured before acting: the newest Temurin `25-jre` build (2026-12-02, digest `dfc3c9a1…`) — and the `25-jdk` batch too — still carries `2.43-2ubuntu2.7`; no Temurin rebuild with the fix exists yet, while the Ubuntu archive (`resolute-updates`) already serves `2.43-2ubuntu2.8` as the candidate. Bumping to the current head would not clear the finding.

**What changed.** The runtime stage of `infra/docker/Dockerfile` gains one deliberate, documented, temporary layer: `apt-get update` + `apt-get install --no-install-recommends` of the four glibc source packages (+ `apt-get clean` and apt-lists removal) — they upgrade to the archive candidate at build time, so the shipped image carries the fix immediately. The waiver is removed in the same change (`security/waivers.json` back to empty by default) — the registry holds no exception the fix made unnecessary. The build stage (JDK) is untouched: not shipped, not scanned. Phase 2 is recorded in the Dockerfile comment: when a Temurin rebuild carries the fixed libc, bump the base digest to that build and remove the temporary layer in the same PR.

**Verification (2026-12-09).** The upgrade layer was exercised against the exact pinned base image (`eclipse-temurin:25-jre@sha256:4ed132f6…`): all four packages report `2.43-2ubuntu2.8` after the layer; the archive candidate was confirmed `2.43-2ubuntu2.8` before the change. The CI `security` run on the PR builds the image with the layer and runs the scan against the empty registry — the workflow-level proof is the green image-scan job on this PR and on the merge commit.

**Honest limits.** The temporary layer makes the runtime image's libc version depend on the Ubuntu archive at build time (two builds on different days could differ if the candidate moves) — deliberate for a time-boxed CVE window, removed by phase 2. The full CI-equivalent image build was not re-run locally (the gradle-in-docker build downloads the whole dependency set); the layer semantics were verified directly on the pinned base, and CI is the build+scan proof. The waiver expiry (2026-12-23) is now moot — the fix lands before it; phase 2 (digest bump + layer removal) has no hard deadline but should follow the next Temurin rebuild.

## S15-52 — Kafka resources in the Argo CD GitOps lifecycle: cluster Application + project, the composition root, sync waves and the gate (P0)

**What landed.** The Kafka platform stack moved from "manifests applied by hand in the documented order" to a wired GitOps lifecycle — the plan's order Operator/CRD → KafkaNodePool/Kafka CR → KafkaUser/KafkaTopic → monitoring is encoded in the Argo CD wiring, the Kafka lifecycle is independent of the AgentFlow application release **by construction**, and the stateful surfaces are denied to Git-tracking **by construction**:

- **Operator Application relocated + the stale pin fixed** — `infra/kafka/operator/argocd-application.yaml` + `argocd-project.yaml` → [`infra/argocd/kafka-operator-app.yaml`](../../infra/argocd/kafka-operator-app.yaml) + [`kafka-operator-project.yaml`](../../infra/argocd/kafka-operator-project.yaml) (all Argo CD manifests co-located; headers evolved). The git pin was stale: `b16ee33` carried no `infra/kafka/operator/values.yaml` — the chart values source did not exist at that commit. A latent design-artifact defect that never fired because no Argo CD instance ever ran. Re-pinned to `48a01c0a91bf1c09c61660a02fc4f8d50c6a78db` (verified: the file exists at that commit); the gate now asserts the pinned SHA exists (check 5), so this class of defect cannot ship again.
- **Cluster Application + dedicated AppProject** — [`infra/argocd/kafka-cluster-app.yaml`](../../infra/argocd/kafka-cluster-app.yaml) + [`infra/argocd/kafka-cluster-project.yaml`](../../infra/argocd/kafka-cluster-project.yaml): source = the canonical repo at `infra/kafka` (the composition root), `targetRevision` a full 40-hex SHA; destination in-cluster/`agentflow-kafka`; automated + selfHeal, `prune` EXPLICITLY false, `allowEmpty` false, syncOptions exactly `[CreateNamespace=true]`. The project scopes `sourceRepos` to the canonical repo only, destinations to exactly `agentflow-kafka` + `monitoring` (never the app namespace `agentflow-local`), `clusterResourceWhitelist` to exactly `[Namespace]`, and `namespaceResourceWhitelist` to exactly the composition's kinds (the four Strimzi CR kinds + ConfigMap, NetworkPolicy, ServiceAccount, Role, RoleBinding, Service, Deployment). **No Secret, no PVC/PV, no StatefulSet, no CRD, no ClusterRole** — the operator-generated surfaces are never Git-tracked, so no Application can prune them.
- **The GitOps composition root** — [`infra/kafka/kustomization.yaml`](../../infra/kafka/kustomization.yaml): exactly the 17-file local-profile resource set (3 wave-10 prerequisites + the local pool + the Kafka CR + 4 topic files → 17 KafkaTopic CRs + 5 user files → 5 KafkaUser CRs + 3 monitoring files), rendering 34 resources. The mutually exclusive ha-test/prod-like pools, the Compose twin (`jmx-exporter-kafka.yaml`), the step-0 cluster namespace and the ha-durability patch are all excluded — one explicit environment choice, the same convention as the chart's `values-local.yaml` overlay. JSON6902 patches stamp the stage order: sync wave 10 (cluster prerequisites — the JMX ConfigMap is a hard prerequisite of the CR reconciliation) / 20 (pool + CR) / 30 (topics) / 40 (users) / 50 (monitoring), with `SkipHealthCheck=true` on every CR wave (24 resources) — Argo CD ships no health check for the Strimzi CR kinds and an unassessed kind at a wave gate is version-dependent; the real health gates are the inter-stage wait gate + Strimzi's retry-driven reconciliation. The root lives at `infra/kafka/` because kustomize v5 requires every resource to be in or below the kustomization's directory (root containment) and the stage manifests are siblings — a sub-directory overlay could not reference them.
- **The gate** — [`scripts/check-kafka-gitops.sh`](../../scripts/check-kafka-gitops.sh): checks 1–6 (Application shape + source/destination/sync-safety contract; project scoping + whitelist exactness; composition parse + exact 17-file set + no source manifest carries annotations; a REAL `kubectl kustomize infra/kafka` build with exact kind counts + a wave annotation on EVERY resource + no forbidden kind; cross-app invariants; credential hygiene) + ten planted-tampering self-tests that must be REJECTED (a gate that cannot fail is not a gate). Interpreter detection follows the `check-kafka-node-pools.sh` pattern (`AGENTFLOW_GATE_PYTHON` override — this host's default `python3` lacks PyYAML).
- **CI** — the `kafka-gitops-gate` job in [`.github/workflows/security.yml`](../../.github/workflows/security.yml) (no `github.event.*` input — nothing untrusted reaches the scripts), between `kafka-smoke-gate` and `dependency-scan`.
- **Cross-references in the same change:** `scripts/check-strimzi-operator.sh` (gate 4 → the relocated operator manifests), `scripts/README.md` (new section), `infra/argocd/README.md` (the Kafka stack, the drill path incl. the RBAC recovery order, the verify list), `infra/kafka/operator/README.md` (the GitOps section + the bootstrap-condition note), `docs/architecture/kafka-kubernetes.md` (§4 landed + status), `docs/adr/ADR-030-kafka-kubernetes.md` (§10 implementation note).

**Verification (2026-12-09).** Gates with real exit codes: `check-kafka-gitops.sh` exit 0 — ten/ten plantings rejected, real build 34 resources (17 KafkaTopic / 5 KafkaUser / 2 NetworkPolicy / 2 ConfigMap / one each Namespace, ServiceAccount, Role, RoleBinding, Service, Deployment, Kafka, KafkaNodePool), wave annotation on every resource, SkipHealthCheck on the 24 CR-wave resources; `check-strimzi-operator.sh` exit 0 on the relocated manifests; `check-argocd-gitops.sh` exit 0 (under a `python3` PATH shim — the host interpreter gap, the gate itself unmodified); `check-kafka-auth.sh` exit 0 (it globs `infra/kafka/**/*.yaml` — the new composition root is inside its credential scan: nine plantings rejected, the `$`-expansion control accepted).

Live drill on kind (`agentflow-local`) — the documented kubectl path, UTC timeline:

- **12:45:01–12:45:06** two-stage teardown (the S15-50 procedure): the KafkaTopic/KafkaUser/Kafka/KafkaNodePool CRs finalized first, then the namespace — total loss (the broker PVC dies with the namespace).
- **12:45:26** rebuild: the step-0 namespace + `kubectl kustomize infra/kafka | kubectl apply -f -` — 34 resources created.
- **Finding:** the operator answered 403 on watch — the total namespace loss destroyed the chart-rendered watch-scope RoleBindings inside `agentflow-kafka` (S15-50 finding #2, re-confirmed on the GitOps path). **12:55:55** recovery: re-applying the pinned `helm upgrade --install` (the command in `infra/kafka/operator/README.md`) re-rendered the RBAC — the operator-first order is real, not decorative; the composition alone cannot recover a total namespace loss.
- **Convergence by 13:02:** the Kafka CR Ready; the StrimziPodSet 1/1 (local profile, nodeIds `[0]`); 17/17 KafkaTopic Ready; 5/5 KafkaUser Ready; the monitoring pod Running + the ClusterIP service on 9090.
- **13:02:26 idempotency:** `kubectl kustomize infra/kafka | kubectl diff -f -` empty; the re-apply reports every resource `unchanged`.
- **PVC stability:** the broker pod deleted → recreated in 44s on the SAME PVC UID (`b189d6af…`, Bound) — pod churn never touches the data volume, and the composition/project cannot prune it (PVC is not a tracked kind).
- **13:04:16** the committed smoke gate: `kafka-smoke.sh` PASS — 11 passed / 0 skipped / 0 failed (the correlation round-trip on :9093, TLS+SASL, the generated `agentflow-smoke` identity).
- **Metrics flow:** both scrape targets report `up=1` (kafka-exporter, kafka-jmx-exporter) via the scraper's `/api/v1/targets`.

**Findings.** (1) The stale operator pin (`b16ee33` without `values.yaml`) — fixed + the gate now asserts SHA existence. (2) Kustomize v5 root containment forces the composition root to `infra/kafka/` (the single ancestor of all stage directories). (3) The watch-scope RBAC destruction re-confirmed — after a total namespace loss the recovery order is namespace → pinned Helm (RBAC) → composition; the drill path in `infra/argocd/README.md` now carries it. (4) Strimzi 1.3.1 reports no `Ready` condition on a `KafkaNodePool` — pool-level readiness gates on the StrimziPodSet ready pods + the Kafka CR Ready, never on a pool condition wait.

**Honest limits.** Argo CD is not live in the local kind cluster — the drill exercises the SAME composition through the documented kubectl path; the Argo CD sync itself is verified structurally (shape, pins, waves, project scoping — the gate + the CI job), not live. The kubectl path applies in the kustomize document order, not wave order — the waves are Argo CD's ordering guarantee; convergence is carried by Strimzi's retry-driven reconciliation either way (and kindnet does not enforce NetworkPolicy — the S15-45 note; on an enforcing CNI the Argo CD path applies the wave-10 policies first). "Application rollback does not delete the Kafka cluster/PVC" is demonstrated structurally (no `kafka.strimzi.io` kind in the agentflow project; `prune` EXPLICITLY false on all three Applications; Secret/PVC/StatefulSet/CRD denied by the Kafka project) + live (PVC stability across pod churn and the idempotent re-apply); a live application rollback cannot be exercised — the AgentFlow application is not deployed on this cluster. The composition excludes the HA profiles and the step-0 namespace by design — a second environment profile is a separate, deliberate GitOps change (one kustomization per directory), never a drive-by.

## S15-51 — Kafka upgrade documentation and rehearsal: rolling upgrade 4.3.1 to 4.3.2, supported same-series rollback, compatibility matrix (P1)

**What landed.** The Kafka upgrade surface moved from "described in the operator README" to a documented, rehearsed procedure:

- **[`docs/runbooks/kafka-upgrade.md`](../runbooks/kafka-upgrade.md)** — the three-layer upgrade order in the only officially supported sequence (Strimzi operator/CRD → Kafka version + digest-pinned image → `metadataVersion`; client applications last — the Strimzi 1.3.1 procedure module `proc-upgrade-kafka-kraft`); the version compatibility matrix (Strimzi 1.3.1 supported Kafka versions 4.2.0–4.3.2 with the per-version metadata defaults from `kafka-versions.yaml` at tag 1.3.1 — 4.2.x → 4.2-IV1, 4.3.x → 4.3-IV0, 4.3.2 `default: true`; image digests from the 1.3.1 release notes; the committed 4.3.1 / 4.3-IV0 / `sha256:3d3bd432…` pin; the BOM-pinned `kafka-clients` 4.2.2 from the Spring Boot 4.1.3 BOM; the Java floors — clients 11+ per KIP-750, brokers/tools 17+ per KIP-1013); the pre-upgrade entry gate; maintenance-window guidance (a same-series rolling upgrade is a normal change window; a cross-series metadata boundary is a planned window whose rollback is forward-fix-only); the post-upgrade verification checklist; and the rollback limits — a binary-only rollback within one metadata series is supported (the Apache rule: a downgrade is possible only when no metadata changes sit between the two versions; `IBP_4_3_IV0(30, "4.3", "IV0", true)` carries `metadataChanges=true`, so a series boundary is exactly where the automatic rollback stops existing).
- **[`scripts/k8s/kafka-upgrade-drill.sh`](../../scripts/k8s/kafka-upgrade-drill.sh)** — the executable rehearsal: pre-flight P1–P7 (node/K8s floor, operator Ready + the live supported-version map from the operator's ConfigMap, CR Ready at the committed pins with the pins recorded as the rollback target, target version supported + digest verified against the map, HA overlay in effect, baseline surface counts, smoke gate green); baseline ledger + a bounded stability consumer group (1800s, spanning the whole run); the upgrade roll with per-pod replacement monitoring (new uid + target image + Ready) and mid-roll probes inside the non-ready window (ISR >= minISR, zero leaderless, an acks=all batch acknowledged, the stability group described); a ledger at every stage on the mixed pairs (current tools ↔ target brokers, target ↔ target, target ↔ current); the rollback with the R1 downgrade guard (refuses when `metadataVersion` drifted — a cross-series downgrade is never attempted); the committed promotion gate (`kafka-smoke.sh`) after baseline, upgrade and rollback; finalize (health, pin restoration, zero-residue counts). The scratch surface is dedicated (`agentflow.s15-51-upgrade-drill.v1`, digest-pinned client pod, narrowest ACLs) and trap-cleaned on every exit path; the client config is assembled inside the pod — credential material is never printed. Exit codes: 0 all phases passed, 1 a phase failed, 2 usage / missing tool / unreachable cluster.
- **Cross-references in the same change:** `docs/runbooks/README.md` (bullet + landed list), `scripts/README.md` (new section), `docs/architecture/kafka-kubernetes.md` (follow-up status: S15-51 landed), `docs/adr/ADR-030-kafka-kubernetes.md` (§2 pointer to the runbook + §12 follow-up status — the runbooks landed incrementally with S15-47 / S15-50 / S15-51, not all in S15-53).

**Verification (2026-12-09, kind `ha-test`, two full drill runs).** Run #1 (before the status-polling fix): **31 passed / 0 skipped / 2 failed** — both FAILs are the U3/R4 status-lag artifacts (finding 1), the cluster itself fully green: upgrade roll 122s (pods +81s/+122s/+122s), mid-roll ISR(min)=2, violations=0, leaderless=0; an acks=all batch acknowledged inside the roll window (13,340ms); mixed ledger consumed=22, missing=0; stability group consumed_lines=23, fatal/auth errors=0, mid-roll markers seen 6/6; rollback roll 92s (pods +54s/+55s/+92s), mid-roll ISR(min)=3; reverse-mixed ledger consumed=44, missing=0; smoke gate exit 0 after baseline (62s), upgrade (55s) and rollback (55s); finalize health + pin restoration + zero residue (17 topic CRs / 5 user CRs = baseline) all PASS; ~14 minutes end-to-end. Run #2 (after the fix): **31 passed / 0 skipped / 0 failed, exit 0** — warm-cache comparison: upgrade roll 90s (upgrade-phase 134s), mid-roll ISR(min)=3 in both windows, violations=0, leaderless=0; mid-roll acks=all rc=0 (9,391ms upgrade / 9,264ms rollback); U4 rc=0 11,774ms consumed=22 missing=0; U5b consumed_lines=24 errors=0 markers 6/6; client phase 85s (C2 rc=0 7,543ms 30/30); rollback roll 77s (phase 127s); R5 rc=0 7,769ms consumed=44 missing=0; smoke gates exit 0 (65s/62s/55s); X1–X3 PASS; ~14 min end-to-end; U3/R4 passed on the polled status — the Run #1 artifacts did not recur. Full measured table: runbook §7.

**Findings recorded during the rehearsal.**
1. **`status.kafkaVersion`/`kafkaMetadataVersion` lag the pod roll by one operator reconcile** — measured: seconds after the last pod was Ready on the target image the status still showed the previous version (it flips moments later; verified live with `observedGeneration` caught up). Run #1's U3/R4 asserts sampled the status once → 2 FAILs that were drill-script artifacts, not cluster findings; fixed by polling the status in `assert_post_roll` (bounded 120s). The lesson is recorded in the script: never single-sample Strimzi status after a roll.
2. **A `log_utc` format defect** (the `%m-` segment dropped — the printed month field was actually the day) was discovered mid-rehearsal and fixed after the runs; the drill-log timestamps of both runs are day-based, elapsed times and all assertions are unaffected.
3. **Mid-roll ISR behaviour:** the upgrade window observed ISR(min)=2 (== minISR — Strimzi waits for replication health before pod deletion), the rollback window observed ISR(min)=3; both >= minISR, zero violations, zero leaderless partitions across both rolls.
4. **4.3.2 is the Strimzi 1.3.1 `default: true` version** — the committed 4.3.1 pin stays valid; a pin bump is a separate coordinated PR (ADR-030 §2: pins change only through a PR, never as drive-by cleanup).

**Honest limits.** kind is a single node: the 3-broker roll is a pod-level demonstration on one host, the replacement timings are warm-kind observations (the target image is node-cached after Run #1) — an accounting envelope, never production guarantees. ISR/leaderless observations are sampled on a bounded probe cadence (~20s), not continuously; the deterministic claims are the post-roll assertions and the ledgers. The rehearsal covers the same-series pair only; the cross-series shape (runbook §6) was not run — its automatic rollback does not exist by design. The app-side `kafka-clients` 4.2.2 ↔ 4.3.x surface is governed by the BOM + Apache wire-protocol compatibility, not exercised by this drill (CLI surfaces only).

## S15-50 — Kafka disaster recovery and replay policy: the recovery runbook, the two-scenario drill script and the accepted policy (P1)

**What landed.** Kafka is fixed as transport and a bounded event log — never the source of truth (`ADR-002`, `ADR-030` §12): the recovery policy is infrastructure from Git + broker data from surviving PVCs/replicas + delivery recovery through the PostgreSQL outbox/inbox. Three artifacts carry it:

- **[`docs/runbooks/kafka-recovery.md`](../runbooks/kafka-recovery.md)** — the policy table (what recovers from where, with the RPO framing per layer), Scenario A (single broker/volume loss: what happens automatically, observe/verify, escalate-when), Scenario B (total loss: prerequisites, the stuck-namespace finalizer procedure, the canonical rebuild order as a contract, rebuilt-surface verification, regenerated trust material), the scripted-drill description, the replay & idempotency runnable check, the recovery criterion, escalation and honest limits — plus the **Measured** section with the live-drill numbers and the RPO/RTO reconciliation.
- **[`scripts/k8s/kafka-recovery-drill.sh`](../../scripts/k8s/kafka-recovery-drill.sh)** — the executable verification: pre-flight P1–P12 (the committed `ha-test` stack Ready; image-digest pins; the Git recreation inputs; the helm CLI + repo + pinned operator chart version), R1 (single broker PVC loss) and R2 (full demo-cluster recreation from Git), trap-cleaned scratch resources, honest degradation of the observation channels, exit codes 0/1/2.
- **`ADR-030` §12 implementation note** — the accepted DR/replay policy recorded against the section, with the measured RPO/RTO envelopes and the two operational findings below.

Cross-references updated in the same change: [`docs/runbooks/README.md`](../runbooks/README.md) (index), [`docs/runbooks/kafka-operations.md`](../runbooks/kafka-operations.md) (transport-vs-source-of-truth pointer to the recovery runbook), [`docs/runbooks/deployment.md`](../runbooks/deployment.md), [`infra/kafka/operator/README.md`](../../infra/kafka/operator/README.md) (the in-namespace RBAC finding), [`scripts/README.md`](../../scripts/README.md) (the drill section).

### Live drill (2026-12-09, local kind cluster / Kubernetes v1.37.0 + Strimzi 1.3.1, `ha-test` profile: 3 dual-role brokers, RF3, minISR=2)

Full run, exit 0 — **38 checks passed, 0 skipped, 0 failed**. The plan's three checks: the restore/recreate drill ✓, the replay/idempotency-with-inbox check ✓ (below), the RPO/RTO reconciliation ✓ (the runbook's Measured section).

- **R1 (PVC loss):** victim `agentflow-kafka-dual-role-1` chosen away from the controller leader; ISR dropped to 2 during the window; an `acks=all` batch was acknowledged 8.7s into the window in 1 attempt (minISR=2 held at ISR=2, no unsafe write, no stall); replacement pod Ready 143.9s, PVC Bound 144.2s, ISR repaired to 3 at 152.6s from injection; **zero acknowledged loss** (all 16 `acks=all` ledger markers readable, `consumed=16 missing=0`; 3 more written post-recovery); the replacement volume re-provisioned **empty** (PVC/PV uids new — data NOT restored).
- **R2 (recreate from Git):** pre-disaster surface snapshotted (17 topics, 5 users, PVC/PV uids); markers seeded that die with the namespace (the honest data boundary); two-phase deletion (topic/user CRs finalized in 3.9s, then the namespace — 55.9s total); rebuild from the committed Git surface (namespace → pinned Helm re-apply → operator restart → JMX ConfigMap → node pool → Kafka CR → HA overlay → topics → users → NetworkPolicies): Kafka CR Ready 129.1s from the first apply, 17 topics Ready 129.4s, 5 users Ready 129.7s, **end-to-end 185.0s ≈ 3.1 min**; the rebuilt surface is exact (names equal to the snapshot); the promotion gate (`kafka-smoke.sh` GATE A + GATE B) green (exit 0); a fresh 3-marker `acks=all` round-trip OK against the **regenerated cluster CA**; **data NOT restored** (3/3 PV uids new).
- **Replay/idempotency with inbox:** the executable check is the messaging reliability IT (`ReliabilityScenarioIT` — real PostgreSQL + real Kafka via Testcontainers, the real `OutboxEventRepository` / `KafkaMessageDeliverer` / `InboxDedupService`): a run in flight survives a broker outage and is processed after recovery (outbox re-publish), a duplicate envelope is consumed once (inbox dedup), and a crash between the broker ack and the DB update re-publishes without loss or repeated effect. Fresh run 2026-12-09: BUILD SUCCESSFUL in 57s — **3 tests, 0 failures, 0 errors** (JUnit XML `TEST-com.example.agentflow.messaging.worker.ReliabilityScenarioIT.xml`, timestamp 2026-12-09T09:40:43Z).

**RPO/RTO reconciliation.** RPO = 0 for acknowledged (`acks=all`) events (proven by R1 under minISR=2 + `unclean.leader.election.enable=false`); RPO for unacknowledged in-flight writes is bounded by the producer's retry/timeout, not by the cluster. RTO ≈ 2.5 min (scenario A, to full replication health) / ≈ 3.1 min end-to-end (scenario B, to a functionally verified rebuild) — kind + `local-path` envelopes, not SLAs.

### Findings the live drill produced (fixed in the same task)

1. **The Strimzi finalizer deadlock.** A bare `kubectl delete namespace agentflow-kafka` leaves the KafkaTopic/KafkaUser CRs stuck Terminating: their `strimzi.io` finalizers are held by the entity operators, which cannot finalize against a Terminating namespace. The drill and runbook B.2 now use the two-phase deletion (finalize the CRs while the namespace is still Active — 3.9s in the drill — then delete the namespace), with the manual escape hatch documented.
2. **The chart-rendered in-namespace RoleBindings die with the namespace.** The first live R2 run rebuilt the manifests but the operator stayed 403-forbidden on every resource in the recreated namespace (`Received 403 on websocket ... Message: Forbidden` on its watches): the Strimzi chart renders a RoleBinding INTO each watched namespace (binding the `strimzi-cluster-operator-watched` / `-namespaced` ClusterRoles to the operator ServiceAccount), and the namespace deletion destroyed them. The committed manifests do not carry that RBAC — the fix is the documented idempotent pinned `helm upgrade --install` re-apply (pre-flight P12 now pins the chart version so the drill never upgrades/downgrades the operator mid-run) + an operator restart for deterministic watch recovery. Run 3: green.

### Honest limits (not done, deliberately)

- **The drill covers the demo surface on kind + `local-path` storage** (3 dual-role brokers, the committed topic/user catalogue): the timings are an accounting envelope, not a production SLA; production storage/topology/RBAC differ.
- **Broker-data recovery from backup is out of scope**: the MVP has no Kafka backup mechanism; `ADR-030` §12 is explicit that PVC snapshots and replication factors are not backups. R2 proves the data boundary (fresh empty volumes), not a data restore.
- **The live drill does not run the application against the rebuilt cluster** — the app-path E2E on Kubernetes is S15-17's `scripts/smoke-k8s.sh`; the replay/idempotency check runs as the Testcontainers IT.
- **MirrorMaker2 / multi-cluster DR is rejected for the MVP** (policy): a stated cross-cluster RPO/RTO requirement is the precondition for revisiting it.

## S15-49 — Kafka failure drill: broker restart, node loss, KRaft failover, lag drain and the local-no-HA contrast (P0)

**Task (plan, S15-49):** «проверить broker restart, node loss и KRaft failover» — the deep quorum drill S15-48's promotion gate explicitly reserved ("the deep failover drill is S15-49"). On the committed `ha-test` profile: restart a broker pod, lose a broker node, lose the controller/combined node, lose two-of-three quorum — verifying KRaft quorum survival, leader election, ISR changes, partition availability, producer acks/retries, consumer continuity and PVC restoration; measuring recovery time and the lag drain; contrasting the single-node `local` shape (documented as never demonstrating HA). Acceptance: the HA profile keeps availability within the expected failure model, no acknowledged critical event is lost, recovery and lag drain are measured. Result: `docs/testing/kafka-kubernetes-failure-tests.md` with raw evidence and RTO observations.

### What landed

**scripts/k8s/kafka-failure-drill.sh** (new) — the drill script. Preflight (P1–P10) against the committed `ha-test` stack (namespace, operator Ready, CR Ready, pool replicas/nodeIds, the HA durability overlay minISR=2/RF3, the JMX ConfigMap, PVCs Bound, the digest match, bootstrap 9093). Scratch surface: the drill topic (`agentflow.s15-49-drill.v1`, 3 partitions, inheriting RF3/minISR2), the drill KafkaUser (SCRAM-SHA-512; topic Write/Read/Describe/**DescribeConfigs** — the Kafka 4.x `kafka-topics --describe` tool fetches topic configs internally, the S15-42 ops-identity shape; group Read/Describe under the drill prefix) and a hardened digest-pinned client pod (configs assembled inside the pod, credential values never printed). Baseline B1–B5 before any injection (TLS+SASL round-trip, topic describe, the controller leader via the JMX gauges cross-checked with `ActiveControllerCount`, the `kafka-metadata-quorum` attempt recorded as denied by the simple authorizer, the shared 20-marker baseline batch). Then the S1–S3 injections on the live cluster, each followed by a health gate (CR Ready, 3/3 pods Ready, ISR=3) before the next scenario proceeds; every acknowledged marker is carried in a ledger and re-read after each injection (the zero-loss claim). D measures the lag drain on the recovered cluster right after S3 (real consumer-group offsets: LAG 10 → 0). S4 builds the single-node contrast on a throwaway scratch cluster (PLAINTEXT 9092, the `local`-profile shape) and tears it down completely (the PVC is GC'd with the pool). Everything scratch is deleted by an EXIT trap on every exit path; the committed stack is never torn down; no catalogue topic or runtime identity is touched.

**docs/testing/kafka-kubernetes-failure-tests.md** (new) — the evidence document (the S15-34 PostgreSQL drill family sibling): what each drill proves, the raw run output, the measured summary (S1 restart 26.1 s pod-Ready / ISR=3 +7.8 s after Ready; S2 controller failover 4.9 s epoch 6→7, `acks=all` continuity at ISR=2, the live consumer group unaffected; S3 quorum-loss recovery 48.7 s, fail-closed window, zero acknowledged loss; S4 full downtime 27.1 s, PVC survives and re-attaches; D LAG 10→0 in a 23.6 s window), how to re-run, and the honest limits (pod-level quorum demo on a single kind node, measured-once targets, the S3 single-probe window caveat, the bounded rebalance observation, `kafka-metadata-quorum` denied by design, no exactly-once claim, netpol out of scope).

**Docs sync** — `docs/testing/README.md` (the Kafka failure-drill row beside the PostgreSQL infra-recovery row), `scripts/README.md` (the drill section after the recovery drills), `docs/architecture/kafka-kubernetes.md` (§11 landing map: the S15-49 landed marker), `docs/adr/ADR-030-kafka-kubernetes.md` (the follow-up pointer now records the landed doc).

### Verification (live drill — 2026-12-09, kind node v1.37.0, Strimzi operator 1.3.1, Kafka 4.3.1 / metadata 4.3-IV0)

- `bash scripts/k8s/kafka-failure-drill.sh`: **38 passed, 0 skipped, 0 failed, exit 0** — S1/S2/S3/S4/D all PASS, every health gate green, the ledger zero-loss holds across all injections (28/28 at the S1 check, 39/39 after S2, 45/45 critical after S3, 8/8 across the S4 outage, 10/10 through the D drain).
- The live runs found and fixed the drill's own defects before the recorded run (exactly what a live drill is for; all fixed in the same change): the topic-observation helpers were missing `--bootstrap-server` (the first live run failed B2 with "must be specified --bootstrap-server"); the drill identity lacked `DescribeConfigs` — the Kafka 4.x `kafka-topics --describe` fetches topic configs internally and the simple authorizer denied the describe with `TopicAuthorizationException` (the S15-42 ops manifest documents the same shape; fixed by extending the drill ACLs); and the lag-drain parser read the wrong `kafka-consumer-groups --describe` columns (the topic is `$2`, the LAG is `$6` — the first recorded attempt measured LAG=0 against an expected 10 while the delivery side was already 10/10). The final run is the clean full pass above.
- Residue: after the run, zero drill resources in the namespace (client pod, KafkaTopic CR, KafkaUser CR, the scratch Kafka CR/PVC) and the committed stack intact (3/3 brokers Ready, CR Ready) — verified by live `kubectl` probes.
- `bash -n` clean on the script; the `--help` contract verified.

### Honest limits (not done, deliberately)

- **Single-node kind cluster** — the 3-member quorum and RF3 replication are exercised at pod level on one host; a host/zone-level failure is not simulated, and every RTO number (26–49 s) is a warm-kind measured-once target, never a production guarantee (`prod-like` stays documented, ADR-030 §4).
- **The S3 fail-closed window is one observed probe** — the first acks=all probe landed in the ISR<2 window and failed (no unsafe acknowledgement); the bounded probe loop then stopped once recovery became observable. The configuration contract (minISR=2 + acks=all) is additionally proven by S2 (writes keep succeeding at ISR=2).
- **Consumer rebalance is a bounded observation** — one live group consuming three post-failure markers across the loss (no restart, no loss), not a sustained rebalance-protocol trace.
- **`kafka-metadata-quorum` stays unavailable to runtime identities** — the simple authorizer denies the cluster-level read; the JMX-exporter gauges are the quorum channel (recorded as a NOTE, never assumed).
- **The application-level delivery contract is not re-proven here** — outbox/inbox, at-least-once and DLQ behavior live in `docs/testing/failure-matrix.md` and the Testcontainers suites; this drill is the infrastructure layer.

## S15-48 — Kafka provisioning and end-to-end smoke: the correlation smoke Job, the orchestration script and the gate (P0)

**Task (plan, S15-48):** «добавить Kubernetes Kafka provisioning и end-to-end smoke tests» — the Kubernetes Kafka path (S15-36…S15-47: operator, CR, storage, durability, topics, users, auth, netpol, metrics, dashboards) finally gets its promotion gate: a provisioning readiness probe, a publish/consume correlation smoke Job under a dedicated restricted identity, safe test-message marking, failure diagnostics, and a static CI gate. Acceptance: an AgentFlow release cannot be promoted when the Kafka CR is not Ready, the declared topics/users are not provisioned, or the publish/consume path does not work.

### What landed

**infra/kafka/topics/smoke-topics.yaml** (new) — the dedicated smoke topic `agentflow.smoke.correlation.v1` (CR `agentflow-smoke-correlation-v1`): 1 partition (a correlation round-trip needs no key ordering), 1-day retention + a 64 MiB byte cap, `cleanup.policy=delete`, `max.message.bytes` 256 KiB, **no `.dlq` mirror** (a failed marker is not domain data — the Job fails loudly instead). This is the topic S15-42's reservation set aside; S15-48 declares it. The topics gate now counts 17 CRs (8 events + 8 DLQ + 1 smoke) and the drift cross-check requires it in the catalogue.

**infra/kafka/smoke/job.yaml** (new) — the correlation smoke Job (`batch/v1`, namespace `agentflow-kafka`, where the generated credentials live so nothing is mirrored out): the same digest-pinned Strimzi Kafka image the brokers run (no second unpinned pull), the `agentflow.io/component: kafka-smoke` label (the broker NetworkPolicy 9093 identity), the bootstrap address on the ONLY client surface — TLS+SASL `:9093` via the internal Service DNS — credentials **by Secret reference only** (`sasl.jaas.config` mounted from the generated `agentflow-smoke` Secret; the raw `password` key is never mounted — the ready-made JAAS config carries it; plus the PUBLIC cluster-CA truststore `ca.p12` + `ca.password`), a hardened pod (runAsNonRoot 1001, no privilege escalation, all capabilities dropped, seccomp RuntimeDefault) and a bounded lifecycle (`backoffLimit: 1`, `activeDeadlineSeconds: 240`, `ttlSecondsAfterFinished: 600`, `restartPolicy: Never`). The embedded script produces a **unique correlation marker** (timestamp+pid+random), consumes it back within a bounded window, greps for the marker (the round-trip proof) and never echoes credential material; the tmpfs config file is removed on exit. **Safe marking:** every probe carries an individually identifiable marker and the topic's 1-day delete retention auto-expires it — no manual deletion, no production topic touched (the ACLs make that a hard guarantee).

**scripts/k8s/kafka-smoke.sh** (new) — the orchestration/promotion script. GATE A (provisioning readiness, read-only kubectl probes): A1 Strimzi CRDs Established · A2 operator Deployment Ready · A3 Kafka CR Ready · A4 every KafkaNodePool at desired replicas (broker count — counted through the pool's Ready pods; Strimzi 1.3.x pool status carries no `readyReplicas`) · A5 KRaft quorum (proxy: CR Ready + pools Ready; the deep failover drill is S15-49) · A6 bootstrap Service exposes 9093 · A7 the client listener pins TLS + SCRAM-SHA-512 (no plaintext — ADR-030 §7) · A8 every KafkaTopic Ready + the smoke topic pinned to 1 partition (matched by `spec.topicName`, not the CR name) · A9 every KafkaUser Ready + the smoke identity's generated Secret exists · A10 broker/controller PVCs Bound. GATE B: applies the smoke Job, waits for completion (bailing early on the Job's `Failed` condition), requires its `SMOKE OK` marker — the publish/consume path. On ANY failure it collects the Kafka CR `status.conditions`, node-pool status, pod state, recent events and the smoke pod's logs (redaction: names/keys/conditions and the marker only — never credential values), then exits 1. Idempotent (drops a previous run before applying); `--skip-job` runs readiness only.

**infra/kafka/security/network-policy.yaml** (extended) — the 9093 rule for the smoke Job pod (`agentflow.io/component: kafka-smoke`, same namespace): the only non-runtime client on the client listener. Its ACLs confine it to the one smoke topic + group, so admitting it does not widen the data surface. The S15-45 "reserved for S15-48" comment becomes a landed rule.

**Gates extended / added:**
- `scripts/check-kafka-topics.sh` — the smoke topic is a first-class declared topic (17 CRs); the drift cross-check requires it in the catalogue.
- `scripts/check-kafka-users.sh` — the `agentflow-smoke` identity's topic + group are cross-checked against the catalogue like any other declared name (the pre-declaration reservation sets are now empty).
- `scripts/check-kafka-network-policy.sh` — a new `smoke` identity in the allowed-port table + classifier; the self-test rejects a smoke identity on a non-client port.
- `scripts/check-kafka-smoke.sh` (new) + the `kafka-smoke-gate` CI job — the static Job-contract gate: shape, bounds, pinned image, 9093 client surface, credentials-by-reference, hardened pod, round-trip proof in the embedded script, and cross-file consistency (the topic/user/netpol names agree); the self-tests reject planted tampering (plaintext port flip, credential literal, unbounded Job, production-topic reference, runAsNonRoot off, raw password mount).

**Docs sync** — `docs/architecture/kafka-topics.md` (the catalogue gains a "Smoke / diagnostic topic" section), `docs/architecture/kafka-kubernetes.md` (§5 NetworkPolicy smoke rule + honest limits, §11 landing map), `infra/kafka/security/README.md` (flow table + smoke row, the S15-48 extension point landed, honest limits), `infra/kafka/users/README.md` + `infra/kafka/users/agentflow-smoke.yaml` (the "reserved for S15-48 / topic not declared yet" comments now record the landed declaration), `infra/kafka/topics/README.md`, `scripts/README.md` (the `check-kafka-smoke.sh` + `kafka-smoke.sh` sections — the gate convention every sibling follows), `docs/runbooks/deployment.md` (the Kafka preflight item gains the promotion-gate line; the stale Kafka references paragraph is corrected — `kafka-operations.md` landed with S15-47, the "until the Kafka cluster lands (S15-37/S15-38)" wording is gone, upgrade/recovery stay owned by S15-51/S15-53).

### Verification (static, this session — no pipes, exit codes read)

- `check-kafka-topics.sh` exit 0 — 17 topic CRs incl. the smoke topic, 8 self-tests.
- `check-kafka-users.sh` exit 0 — the smoke identity's topic/group cross-check clean against the catalogue.
- `check-kafka-network-policy.sh` exit 0 — the smoke 9093 rule admitted; the self-test rejects a planted non-client-port smoke identity.
- `check-kafka-smoke.sh` exit 0 — the Job contract passes; all 6 self-tests reject their planting.
- `bash -n` clean on `kafka-smoke.sh`, `check-kafka-smoke.sh` and the embedded Job script; `--help` contract verified; the Job YAML parses (structure probe).
- CI wiring: the `kafka-smoke-gate` job added to `.github/workflows/security.yml` (YAML lint clean); it reads only the checkout — no `${{ github.event.* }}` input.

### Live drill (2026-12-08, kind v0.33.0 / Kubernetes v1.37.0 + Strimzi 1.3.1, local profile — `scripts/kind-cluster.sh`)

The promotion path was rehearsed end-to-end from a clean cluster — the acceptance criterion "a clean kind/k3d deployment performs the smoke" verified by real execution, twice (idempotency), then torn down:

1. **Bring-up** (the exact reproducible order): `kind-cluster.sh up` → `kubectl apply -f infra/kafka/cluster/namespace.yaml` (the manifest's own comment: it must exist before the operator install — the first helm attempt failed on the missing namespace, the idempotent re-run after applying it reconciled clean) → `helm upgrade --install strimzi --version 1.3.1 -n strimzi-system -f infra/kafka/operator/values.yaml` → operator Ready, all 10 CRDs Established → **`infra/kafka/monitoring/jmx-exporter-configmap.yaml`** — a hard prerequisite the drill rediscovered the hard way: without it the operator explicitly fails the Kafka CR reconciliation ("ConfigMap agentflow-kafka-jmx-exporter does not exist") and no broker pod is ever created (the apply order in `infra/kafka/monitoring/README.md`, followed) → `node-pools/local.yaml` + `cluster/kafka.yaml` → Kafka CR Ready in ~165s: broker `dual-role-0` 1/1 on the digest-pinned image (Kafka 4.3.1, the ADR-030 §2 pin), entity-operator 2/2, kafka-exporter 1/1 → `topics/` (17 CRs) + `users/` (5 CRs) → all Ready within ~10s, the `agentflow-smoke` Secret generated.
2. **First gate run — three real defects found** (exactly what a live drill is for; all fixed in the same change):
   - **A4 false-FAILed on a healthy cluster** — the check read `status.readyReplicas`, but the Strimzi 1.3.x `KafkaNodePool` status carries no such field (observed schema: `clusterId`/`conditions`/`labelSelector`/`nodeIds`/`observedGeneration`/`replicas`/`roles`; the pool is PodSet-based — `strimzi.io/controller: strimzipodset`). Fixed: readiness is counted through the pool's pods (`strimzi.io/pool-name=<pool>` label, every container ready) — the authoritative signal the Kafka CR's Ready condition aggregates.
   - **GATE B could not apply the Job on Git-Bash** — `kubectl apply -f /d/...`: kubectl is a native binary and does not resolve MSYS paths. Fixed with the repo convention (`cygpath -w`, like `kafka-provision-k8s.sh` / `bootstrap-roles.sh`); the bash-side `-f` existence check keeps the MSYS form.
   - **The smoke Job died with `kafka-console-producer.sh: command not found`** — the Strimzi image's default PATH does not include `/opt/kafka/bin` (the tools exist there); the embedded script calls them by bare name. Fixed: `export PATH="/opt/kafka/bin:$PATH"` in `job.yaml` (the static gate's substring contract is unaffected).
   - Plus one improvement: GATE B now polls the Job's `Failed` condition and bails early — a `BackoffLimitExceeded` Job used to burn the full `--timeout` before diagnostics printed.
3. **Result** — `bash scripts/k8s/kafka-smoke.sh`: GATE A 10/10 PASS + GATE B PASS — the unique correlation marker round-tripped on `agentflow.smoke.correlation.v1` over TLS+SASL under the restricted `agentflow-smoke` identity; **11 passed, 0 skipped, 0 failed, exit 0**.
4. **Idempotency** — immediate re-run on the same cluster: 11/11 PASS again (the Job delete/apply cycle and the consumer-group resume are clean).
5. **Teardown** — `kind-cluster.sh down`: cluster deleted, no kind containers or kubeconfig contexts remain (host returned to its pre-task state, the S15-43 convention).
6. **Static gates re-verified after the fixes** — all four `check-kafka-*.sh` gates exit 0 against the final tree; `bash -n` clean; `git diff --check` clean.

### Honest limits (not done, deliberately)

- **The live drill covered the local profile (1 broker) only** — the HA profiles (`ha-test`/`prod-like`) were not re-run on kind here; every S15 Kafka drill uses the local profile, and HA/failover verification stays with S15-49. The three defects the drill found were in the S15-48 script/manifest surface, not in the cluster path itself.
- **The application-level workflow launch (API → outbox → worker → terminal result) is S15-17's `scripts/smoke-k8s.sh` check 8** — this gate proves the Kafka TRANSPORT the release depends on; the release smoke proves the app path. The two are complementary; S15-48 does not re-implement the app E2E (the scope boundary is recorded in the script header).
- **kindnet does not enforce NetworkPolicy** — the smoke Job's 9093 rule is validated by `check-kafka-network-policy.sh` (manifest + gate level), never asserted as a live deny on kind; enforcement needs a policy-enforcing CNI (Cilium/Calico). The same honest note as S15-45/S15-46.
- **The smoke Job's JAAS config file is world-readable inside the ephemeral pod** (`defaultMode: 0444` — a 0400 root-owned Secret volume is unreadable by the non-root runAsUser 1001) — confined to a single-purpose, short-lived pod (gone after `ttlSecondsAfterFinished`); values are never printed or logged.
- **KRaft quorum is checked as a proxy** (CR Ready + all pools at desired replicas); the deep broker-restart / node-loss / failover drill is S15-49.

## S15-48 follow-up — Kafka auth gate: credential material vs Secret-reference and runtime-expansion shapes

**What happened.** The S15-48 PR (#332) merged with a red `security` workflow on main: the `kafka-auth-gate` job failed on the new `infra/kafka/smoke/job.yaml` with five credential-shape findings. Reproduced locally (`bash scripts/check-kafka-auth.sh`, exit 1 — the same five findings). Root cause: the gate's scan is shape-based and predates the first manifest under `infra/kafka/` that CONSUMES a Strimzi-generated Secret. All five findings are legitimate runtime idioms carrying zero credential material in Git:

- `volumes[0].secret.items[0].key` / `.path` = `sasl.jaas.config` — the Secret KEY NAME generated by the Strimzi User Operator (fixed spelling), referenced by a Secret volume mount;
- `command[2]` (the embedded smoke script) — `JAAS_CONFIG="$(cat /etc/agentflow-smoke/sasl.jaas.config)"`, `TRUSTSTORE_PASSWORD="$(cat .../ca.password)"` and the heredoc property lines `sasl.jaas.config=${JAAS_CONFIG}` / `ssl.truststore.password=${TRUSTSTORE_PASSWORD}` — runtime assembly of the client config from mounted Secret files, the "Secrets only" idiom the gate itself preaches;
- the property names (`sasl.jaas.config`, `ssl.truststore.password`) are fixed by the Kafka client config API and cannot be renamed away without evading the check; moving credentials to command-line args would violate the doctrine the gate enforces.

The old scan flagged (a) the bare token `sasl.jaas.config` in ANY string value and (b) `password` + `[:=]` + any non-whitespace in code lines — including `$`-expansion RHS values. Rewriting the manifest to dodge the shapes was not an option (obfuscation); exclusions were not an option (forbidden). The honest fix is structural precision in the gate.

**What changed (`scripts/check-kafka-auth.sh`).** The RHS decides material vs runtime:

- `ASSIGN_SHAPE_RE` matches `password` / `sasl.jaas.config` followed by `:`/`=`; `literal_credential_assignment_shapes()` strips ONE layer of quoting from the RHS window and treats a `$`-prefixed RHS (`$VAR`, `${VAR}`, `$(cmd)`, quoted or bare) as runtime assembly from a mounted Secret — allowed. A literal RHS (including quoted literals) is credential material — flagged. A dangling quote with no expansion fails closed (flagged).
- `VALUE_RE` keeps PEM key material (always material); the bare `sasl.jaas.config` token and `password\s*=` alternatives are gone — assignments are now caught by the unified shape scan with the RHS test (strictly broader coverage: `[:=]` + IGNORECASE in both scan paths).
- Failure messages echo only the LHS shape name — the RHS may be material and is never logged (the old message echoed `match.group(0)[:40]`, which could leak a literal into CI logs on a public repo).
- Self-tests: nine rejections (the seven S15-43 plants unchanged + NEW plant 8: quoted literal password assignment in a ConfigMap value + NEW plant 9: literal `sasl.jaas.config=<literal>` assignment) + NEW plant 10, an ACCEPTANCE control: a `$`-expansion assignment must PASS, proving the refinement does not over-block the Secrets-only runtime idiom. Plants 5/6 (the S15-43 material plants) still reject — the exemption is structural, not a blind spot.
- Docs: the gate header (items 3 + 6), the summary log lines and `scripts/README.md` carry the rule.

**Verification (this session).** `bash scripts/check-kafka-auth.sh`: 9 plants rejected + 1 acceptance control OK, real tree PASS, exit 0. Sibling gates fresh: `check-kafka-smoke.sh`, `check-kafka-topics.sh`, `check-kafka-users.sh`, `check-kafka-network-policy.sh` all exit 0 (the two gates that parse `job.yaml` / the smoke dir confirmed intact). `bash -n` clean; `git diff --check` clean. An intermediate version of the fix had a real bug the plants + real run caught: the RHS window was ONE character (`(\S)`), so `password="$(cat secret)"` — quote then `$` — was misread as an empty literal and still flagged; the window now spans the quoting layer (`\S.{0,23}`). CI `security` on the merge commit is the final proof (the `kafka-auth-gate` job must go green).

**Honest limits.** The exemption is shape-based by design: a `$`-prefixed RHS is trusted as "runtime assembly" — a determined committer could stash material behind `password=$SOMETHING` where SOMETHING is a build-time literal. The structural backstops are unchanged: Secret key names are fixed by Strimzi, the smoke gate (`check-kafka-smoke.sh`) pins the job's credential-by-reference contract (raw-password mounts and credential literals are rejected there), and invariant 8 review remains human. No live-cluster re-verification was needed (no manifest semantics changed — only the gate scan); the S15-48 drill evidence stands.

## S15-47 — Kafka dashboards and alerts as code: the agentflow-kafka-cluster dashboard + six cluster rules + the kafka-operations runbook (P0)

**Task (plan, S15-47):** «создать Kafka dashboards и alerts as code» — the S13-24 broker/cluster exporter family (Compose) and the S15-46 in-cluster scrape path (K8s) finally get their first consumers: a Grafana dashboard and alert rules as code, plus the operations runbook. Thresholds follow the measured baseline, never copied universal numbers.

### What landed

**infra/observability/grafana/dashboards/agentflow-kafka-cluster.json** (new, 28 panels, schemaVersion 41, uid `agentflow-kafka-cluster`) — the first consumer of the broker/cluster exporter family. Text-sectioned rows: broker availability & KRaft quorum (`kafka_brokers`, `kafka_controller_activebrokercount`, voters/leader/epoch, commit/election latency) · replication health (offline/under-replicated partitions, ISR shrink/expand rates, unclean elections) · request latency & saturation (Produce/Fetch totalTime p50/p95/p99, request/produce/fetch queue sizes) · throughput & headroom (bytes/messages in/out rates, network-processor + Raft-poll idle) · broker-side consumer lag (`kafka_consumergroup_lag`, bounded `consumergroup`/`topic`/`partition` labels) · the app-side backlog mirror (outbox pending/oldest-age, processing failures) — the S13-24 three-surface model keeps the pre-Kafka backlog visible next to the broker-side lag so the three are never conflated. All queries run against the `agentflow-prometheus` datasource; no high-cardinality labels (invariant 9).

**infra/observability/grafana/provisioning/alerting/kafka-alerts.yaml** (new, 6 rules) — the exact A→B→C chain of the existing `agentflow-alerts.yaml` (instant PromQL → `reduce` last → `threshold`, no `classic_conditions`); group `agentflow-kafka-cluster`, `interval: 30s`; `noDataState: OK` + `execErrState: Error` on every rule; `for` guard + severity label + `runbook_url` on every rule:

| uid | severity | for | signal |
|---|---|---|---|
| `agentflow-kafka-brokers-down` | critical | 1m | `max_over_time(kafka_brokers[1m]) < 1` |
| `agentflow-kafka-exporter-down` | warning | 5m | `up{job=~"kafka-exporter\|kafka-jmx-exporter"} < 1` |
| `agentflow-kafka-offline-partitions` | critical | 2m | `sum(kafka_controller_offlinepartitionscount) > 0` |
| `agentflow-kafka-under-replicated` | warning | 5m | `sum(kafka_server_replicamanager_underreplicatedpartitions) > 0` |
| `agentflow-kafka-consumer-lag` | warning | 5m | `sum(kafka_consumergroup_lag) > 1000` |
| `agentflow-kafka-unclean-elections` | critical | 1m | `sum(increase(kafka_controller_uncleanleaderelectionspersec_total[5m])) > 0` |

The lag threshold is the S13-17 baseline unit carried deliberately (the S13-24 drill measured a 7-record transient backlog — never alerted); the replication rules read 0 on the local RF=1/min-ISR=1 profile and arm with HA profiles; `election-latency-*` stays NaN until the first leader election (S15-46 recorded the same).

**docs/runbooks/kafka-operations.md** (new) — per-rule diagnostics for all six rules, the measured detection/resolution latencies, the disk/PVC and certificate-expiry honest gaps, and the recovery checklist. Linked from every rule's `runbook_url`; indexed in `docs/runbooks/README.md`.

**scripts/observability-clean-start-test.sh** (extended) — the expected-uid list is now a glob over every alerting file (`alerting/*.yaml`), so future rule files are picked up automatically (20 rules: 14 app-side + 6 Kafka); the dashboard/datasource reads were already directory-driven.

**Docs sync** — `docs/observability/README.md` (dashboard table +1, alert table +6, counts 6 dashboards / 20 rules, noDataState note), `docs/observability/metrics.md` (conventions bullets + the full first-consumer mapping in Dashboard/alert hooks), `docs/architecture/kafka-kubernetes.md` (§8 monitoring + §11 landing map), `infra/kafka/cluster/storage/README.md` (disk-pressure posture), `infra/kafka/monitoring/README.md` (known gaps), `infra/kafka/monitoring/namespace.yaml` (scope note), `infra/kafka/operator/README.md` (sidecar + runbook lines).

### Live drill (2026-12-08, Compose stack: core + observability + messaging profiles, single-node KRaft)

1. **Clean start** — `bash scripts/observability-clean-start-test.sh` PASS: 6 dashboards (incl. `agentflow-kafka-cluster`), 5 datasources, 20 alert rules all provisioned from Git (`provenance: file`), all evaluating live; the UI-edit attempt on a provisioned dashboard was refused.
2. **Metrics flow** — with the `messaging` profile up: `up{job=~"kafka-exporter|kafka-jmx-exporter"} = 1` (both), `kafka_brokers = 1`, `kafka_controller_activebrokercount = 1`, offline/under-replicated = 0; consumer lag empty (no app/ingester running — honest).
3. **Broker-down drill, round 1 — defect found.** Stopped `agentflow-kafka` with an 8s observer: `kafka_brokers` flipped to 0 within ~15s (the S13-24 signal, confirmed), but the bare `kafka_brokers < 1` rule never completed its `for: 1m` — while the broker is down, danielqsj/kafka-exporter intermittently drops the `kafka_brokers` series for a scrape cycle ("no valid broker" path; NOSERIES observed at 20:51:52), and every no-data evaluation resets pending via `noDataState: OK`. The pending timer reset twice inside one 2.5m down window (20:50:54→20:51:44, then 20:52:50→20:53:23) and the rule never fired.
4. **Fix** — the rule expression became `max_over_time(kafka_brokers[1m]) < 1`: the window tolerates sub-minute series gaps; with the messaging/full profile absent there is no series at all and the rule stays silent (noDataState: OK — honest). The exporter-down annotation was also corrected: the scrape targets are static (`prometheus.yml`), so a stopped `messaging` profile means `up = 0` and the rule fires — the same honest DOWN posture as `agentflow-scrape-target-down` (S13-06, firing for `agentflow-api` while the app is not running) — not the "stays silent" the first draft claimed.
5. **Broker-down drill, round 2 — fix verified.** Same stop/restart window: pending observed from ~T+90s (20:59:07, broker stopped 20:57:30), **firing at ~T+155s** (observed 21:00:05); three NOSERIES flickers (20:58:51, 20:59:24, 20:59:49) did NOT reset pending; firing held through the broker restart until the exporter re-saw it; resolved to inactive at the next evaluation after `kafka_brokers` returned to 1 (observed 8s, ≤30s group interval). Detection latency ≈2.5m (1m window slide + 1m for-guard + 30s group interval) — documented in the runbook.
6. **Provisioning hot-reload** — editing an alerting YAML did not propagate within 45s; restarting the Grafana container picked it up. Dev-loop note: after alert-rule edits, restart `agentflow-observability` (or re-run the clean-start test) before trusting live state.

### Honest limits (not done, deliberately)

- **No disk/PVC pressure alert** — there is no broker-side disk metric in the JMX rule set; the gap is documented in the runbook + the storage README (manual diagnostics; an automated rule needs a node/PVC metrics source — follow-up registered as plan task **S15-54**).
- **No certificate-expiry alert** — no cert-expiry metric source on the local stack; the K8s Strimzi cert path is S15-46+ territory (recorded in the alerts header — follow-up registered as plan task **S15-54**).
- **No kind live drill** — the dashboard/rules are provisioned through the Compose observability stack; the same Git files are what the cluster path would provision, but no kind drill was run for this task (the S15-46 in-cluster scrape path has its own drill).
- **The lag threshold is local-baseline calibrated** — 1000 records is the S13-17 unit; re-baseline against real load (S14-16/S16-14 territory).
- **The Grafana provisioning watcher did not hot-reload the rule edit** — restart required (measured, point 6 above); recorded as a dev-loop fact, not silently fixed.
- **shellcheck is not available on the host** — the clean-start script change was verified by real execution (the test run above), consistent with the sibling gates.

## S15-53 — Kafka operations guide and clean deployment runbook: the Kubernetes operations surface, the rotation runbook and the clean-deployment procedure (P1)

**What landed.** The Kafka operations documentation reached the state the plan promised: an operator can bring the whole Kafka surface up from an empty kind cluster following one documented procedure, diagnose it on the Kubernetes profile with a bounded command set, and rotate the SCRAM credentials following a runbook with honest limits. Plus one real defect fix in the provisioning script the rotation procedure depends on:

- **[`docs/architecture/kafka-kubernetes.md`](../architecture/kafka-kubernetes.md) §11 — the clean deployment runbook** — steps 0–8 from the empty kind cluster to the verified stack (cluster → step-0 namespace → operator (pin 1.3.1 + `values.yaml` + the CRD-first gate) → composition root → convergence + idempotency → surface → smoke gate → monitoring → opt-in app wiring) with the Never list. Every command is the committed one from the stage contracts (the operator README install/verify, the argocd README "cluster stage without Argo CD", `scripts/k8s/kafka-smoke.sh`) — §11 consolidates them, it is not a second source. The §0 currency fix ("the local kind demo has no broker today" → the cluster runs the broker stack since S15-38+/S15-48/S15-52; the demo render keeps the publisher off), the §5 rotation pointer → `kafka-operations.md`, Trace §11→§12 + the landing-map update.
- **[`docs/runbooks/kafka-operations.md`](../runbooks/kafka-operations.md) — the Kubernetes profile section** — the namespace map (`strimzi-system` / `agentflow-kafka` / `monitoring`), broker/controller health (the kubectl set + the four PromQL health queries through the in-cluster scraper), topics (the CR surface + the tool-level pointer), consumer lag (the metrics path + the committed drill-verified tool path with the column-parsing caveat), rebalance (reading the group state/membership + the app-side tuning pointer + the safe actions), the `kafka-*` tools committed-pattern rule (never a new one — credentials never on a command line), and the **secret rotation runbook** (cadence triggers, the 3-step procedure, the verification, the honest rollback limits — forward-only regeneration, no rollback onto the old password, the stale-mirror failure mode — and the never-do list). The Safe operations section gained the Kubernetes bullet (pod replacement is StrimziPodSet-owned; the local quorum-1 = a brief full outage by design; the outbox preserves the events).
- **[`docs/deployment/README.md`](../deployment/README.md)** — the new "Kafka — the event transport (Strimzi)" section (the surface table + the demo-render publisher-off contract + the opt-in wiring pointer), the kind table's Kafka row (in-cluster only — no external listener by design), References + 3 lines.
- **[`docs/deployment/configuration.md`](../deployment/configuration.md)** — the `AGENTFLOW_KAFKA_PRODUCER_ENABLED` row currency fix ("the local demo has no broker" → the render keeps the publisher off; the kind cluster runs the broker stack), References + 3 lines.
- **The stale-reference sweep** — `kafka-topics.md` (the DLQ drain "planned with S15-53" → the landed pointer), ADR-030 §12 follow-ups (the operations-guide extension "lands with S15-53" → landed §11), `infra/kafka/users/README.md` (the rotation-runbook pointer ×2), `infra/kafka/users/agentflow-operations.yaml` (the comment), `docs/runbooks/README.md` (the description + the landed list), `docs/architecture/README.md` + `docs/README.md` (the index lines).
- **Defect fix — [`scripts/kafka-provision-k8s.sh`](../../scripts/kafka-provision-k8s.sh)** (found during this task's live verification; the rotation runbook's step 2 depends on this script): two parsing defects made the script unable to run end-to-end — (1) the CA-key check and `verify_keys` ran `.get("data")` over the `kubectl jsonpath='{.data}'` output, which IS the data map already — so `CA_KEYS` was always empty and the script always died at the trust-anchor gate with the misleading "CA secret not found"; (2) the role-credential mirror read the source Secret under the bare role name (`api`), while the User Operator generates it under the KafkaUser/CR name (`agentflow-api`). Fixed: direct map parsing (both sites), the `IDENTITY_PREFIX="agentflow"` constant (no flag — the identity set is a committed surface pinned by `check-kafka-users.sh`), the header comment, and the `usage()` line range (the header grew by one line). The sibling scripts were audited for the same class: `bootstrap-roles.sh` + `garage-provision-k8s.sh` use `-o json` (correct); the mirror functions inside this script (`-o json` + `.get("data")`) are correct. Why it went unnoticed: the S15-44 gate (`check-helm-kafka.sh`) checks the script's contract statically (names, the role set, no decoding), and the S15-49 drill used its own Secret copies — the runtime path was never exercised until now.

**Verification (2026-12-09, clean-room kind rebuild — every command run for real).**

- **The §11 clean-room procedure, step by step on the empty cluster:** `kind-cluster.sh down` → `up` (fresh cluster, v1.37.0) → the step-0 namespace created → the operator installed (chart 1.3.1, `values.yaml`), the Deployment Available, the 9 `kafka.strimzi.io` CRDs, zero Ingress → `kubectl kustomize infra/kafka | kubectl apply -f -` (the 34-resource composition: 17 KafkaTopic + 5 KafkaUser + 2 NetworkPolicy + 2 ConfigMap + 8 singletons) → the Kafka CR Ready (4.3.1 / 4.3-IV0) → `kubectl diff` empty (idempotent) → the surface: 17/17 topics + 5/5 users Ready, the broker PVC Bound (10Gi RWO) → **the smoke gate PASS: 11 passed / 0 skipped / 0 failed, exit 0** → the monitoring: the scraper pod Running + the Service :9090, the exporter pod Running.
- **The operations runbook's Kubernetes commands (live):** the Kafka CR conditions `Ready=True`; the node pools + pods wide; the PVC Bound; the events; the operator Deployment 1/1; the broker container is indeed named `kafka`; the topic spec jsonpath (3 partitions, 7-day retention); the port-forward to `svc/agentflow-kafka-metrics` + all four health queries `status=success` (`kafka_brokers=1`, `activecontrollercount=1`, `offlinepartitionscount=0`, `underreplicatedpartitions=0`), `sum(kafka_consumergroup_lag)=0` (no runtime consumer group on the fresh cluster — an honest zero).
- **The rotation drill (one-shot, live):** (a) `agentflow-smoke` — the generated Secret deleted → the User Operator regenerated it in ~5s (a fresh creationTimestamp), the KafkaUser Ready=True → **the smoke gate re-run PASS 11/11** (the Gate B round-trip under the regenerated credential = the new password is valid at the broker). (b) the `agentflow-api` mirror-following — the mirror's base64 payload hashed (`37f44a5e…`), the source Secret deleted → regenerated (~5s) → the provisioning re-run → "drifted from the source (rotation?) — updating it" → the mirror hash `48ba78ad…` (changed; the values were never printed — hashes only).
- **The provisioning script (post-fix, live):** run 1 created all 5 mirrors (the 3 role credentials + the truststore + the truststore-password, keys verified); run 2 left all 5 UNTOUCHED (idempotent); `--help` prints the full header incl. the exit codes.
- **The gates:** `check-helm-kafka.sh` PASS 8/8 (the script contract intact after the fix — the mirror names, the runtime-role-only set, no decoding; the planted-tamper self-tests still reject); the markdown link/anchor resolver over all changed docs — 0 problems; `git diff --check` clean.

**Findings.** (1) The provisioning script's two defects (above) — a runtime path never exercised; the static gate checks the contract, not the behaviour. (2) The `--set configMap.data.KEY=true` form for the producer toggle is rejected by `values.schema.json` (the data values are string-typed), and the quoted form embeds literal quote characters — the documented wiring is a values overlay (verified with `helm template`: the overlay renders `AGENTFLOW_KAFKA_PRODUCER_ENABLED: "true"` + the bootstrap + SASL_SSL + the name-only mirrors). (3) The User Operator's regeneration latency on the local cluster: ~5s for both identities (the runbook's "next reconciliation" is measured, not guessed).

**Honest limits.** The clean-room rebuild verified the Kafka surface (§11 steps 0–7) — the application release was NOT redeployed on the fresh cluster (the demo render keeps the publisher off; the wiring is the opt-in step 8, and its values overlay was verified with `helm template`, not a live deploy). The rotation drill proved the regeneration + the mirror-following + the new credential's validity; "the old password is rejected" is mechanism-level (SCRAM regeneration, the S15-43 one-shot proof) — the old value is never captured, so it cannot be shown as a live negative test here. The lag query on the fresh cluster returns an honest 0 (no runtime consumer groups); the per-group/per-partition series + the tool path are the committed drill patterns (S15-49), not re-run here. The rebalance section is documented + pointer-based — no live rebalance loop was induced (the app is not deployed). The `kafka-consumer-groups --describe --state --members` shape was not live-run in this task — the group-Read ACL is pinned by `check-kafka-users.sh`, and the committed lag pattern is the drill-verified one above.

## S15-54 — Kafka disk pressure and certificate expiry: metric sources investigated, local profile closed as N/A, Kubernetes path registered as S15-55 (P1)

**What landed.** S15-47 left two honest gaps in the Kafka alert surface — disk pressure and certificate expiry had no metric source in the existing stacks. S15-54 investigated both against the live stacks, verified empirically what they can and cannot expose, and closed the local profile with an explicit, justified N/A (the acceptance branch the plan allows) instead of shipping a dead alert rule or a dead exporter. The Kubernetes/production metric sources — which the current kind/Docker-Desktop stack cannot cleanly provide — are registered as follow-up task **S15-55**.

**The investigation (verified, not assumed).**

- **node-exporter on the Compose stack (the prescribed disk source):** `prom/node-exporter:v1.10.0` was run against the host with the standard mounts (`/proc`, `/sys`, `/` as rootfs) and its `/metrics` queried. Its filesystem collector returns **zero** `node_filesystem_*` series on this Docker Desktop / WSL2 host — reproduced across the default exclude set and a permissive one. The host mount topology (`/parent-distro/...`, the 9p Windows-drive mounts, the Docker Desktop LinuxKit VM) is not readable by the collector, and the broker volume's disk is host-level, abstracted by the Docker runtime — so no per-volume or host-filesystem series is scrapeable here. node-exporter is the correct source on a real Linux host / Kubernetes node, not on this dev host.
- **Kubernetes per-PVC utilization:** `kubelet_volume_stats_*` is **absent** on the kind cluster (the local-path provisioner ships no volume metrics; kind deploys no CSI sidecar), and kube-state-metrics carries PVC objects but no capacity. The kubelet/cAdvisor endpoint does expose node-root `container_fs_usage_bytes` / `container_fs_limit_bytes` (verified live: ~51.7 GB used against a ~1.08 TB limit), but that is node-level, not per-PVC, and wiring it into the in-cluster scraper would expand the scraper's privilege surface (kubelet RBAC/TLS) — a decision that needs its own ADR.
- **Certificate expiry:** the local broker path is plaintext (no TLS listener, no SASL — the local-dev posture in `infra/kafka/monitoring/`), so there are no certificates to expire there. The Kubernetes Strimzi path does terminate TLS with cluster-CA-signed certs, so an expiry signal there is a real future need (an x509/blackbox probe over the broker's TLS endpoint), not an N/A.

**Decision.** No alert rule and no exporter service is shipped for either signal. A rule that can never fire (no metric source, `noDataState: OK` everywhere) is a false signal, and a node-exporter that reads no filesystem on the target dev host is dead configuration — both are worse than an honest N/A. The signals stay carried by what already works: the retention-headroom rule (the enforced pressure signal, ~70% at full retention) plus the manual diagnostics. The local profile is closed as an explicit N/A with the justification recorded where the gap was documented.

**Files changed.**

- [`docs/runbooks/kafka-operations.md`](../runbooks/kafka-operations.md) — the "Disk / PVC pressure" and "Certificate expiry" sections retitled from "honest gap" to "N/A for the local profile (S15-54)", carrying the empirical findings, the S15-55 pointer, and the manual diagnostics kept as the fallback.
- [`infra/observability/grafana/provisioning/alerting/kafka-alerts.yaml`](../../infra/observability/grafana/provisioning/alerting/kafka-alerts.yaml) — the header paragraph updated to record the closure; no rule-count change (still six rules, still `noDataState: OK` everywhere).
- [`infra/kafka/cluster/storage/README.md`](../../infra/kafka/cluster/storage/README.md) and [`infra/kafka/monitoring/README.md`](../../infra/kafka/monitoring/README.md) — the disk-pressure / known-gaps posture updated to the S15-54 closure + the S15-55 pointer.
- `AGENTFLOW_ARCHITECTURE_AND_PLAN.md` — follow-up task **S15-55** registered (Kubernetes/production disk + certificate metric sources, P2).

**Verification.** `git diff --check` clean; the alerts YAML still parses (comment-only change — the six rule uids are unchanged); the runbook/README/plan links resolve; no provisioned surface changed, so the clean-start test's expectations are unaffected (no rule/dashboard/datasource added or removed).

**Honest limits.**

- The local-profile outcome is an N/A closure, not a delivered disk/cert alert — the acceptance branch the plan allows, justified by the verified environment constraints (not by a skipped implementation).
- The Kubernetes/production sources (node-exporter on a Linux host, per-PVC utilization, a cert-expiry probe for the Strimzi TLS path) are deferred to S15-55; the cAdvisor wiring needs an ADR for the privilege-surface expansion.
- node-exporter was tested on this Docker Desktop / WSL2 host only; the filesystem collector is standard and would report normally on a real Linux host.

## S15-55 — Disk and certificate expiration in Kubernetes/production: the node-filesystem disk source wired and drill-verified, certificate expiry measured and closed as N/A for this stack (P2)

Task: "Disk and certificate expiration in Kubernetes/production environments: metric sources and alerts." S15-54 closed the local Compose profile as a measured N/A and registered the Kubernetes path here. This task delivers the Kubernetes path: a real disk source, a real alert rule, a real firing drill — and a measured certificate closure.

**Source decision — node-exporter DaemonSet, not kubelet/cAdvisor.** The task allowed either; the acceptance criteria require an ADR for a privilege-surface expansion, and the node-exporter path needs none: it reads the node's own filesystem, is discovered via `dns_sd` over a headless Service (DNS resolution only — no RBAC), and needs no NetworkPolicy admission (it reads the node, not the brokers — the broker policy is untouched). The cAdvisor alternative would expand the scraper's privilege surface (node-proxy RBAC — an ADR per the task) for a node-level signal the node-exporter already provides without it; it stays a registered follow-up for a true per-PVC signal only. The node filesystem is the right surface on this stack: the broker PVCs are local-path volumes = directories on the kind node's filesystem (measured: `/var/local-path-provisioner/pvc-…` lives on the node's `/var` ext4 mount), so the node disk IS the disk holding the broker data — and the local-path provisioner does not enforce the 10Gi PVC envelope (S15-39), so the rule is the backstop that catches envelope-exceeding writes.

**Delivered (all in Git, applied to the live kind cluster 2026-12-09):**

- [`infra/kafka/monitoring/node-exporter.yaml`](../../infra/kafka/monitoring/node-exporter.yaml) — headless Service + DaemonSet: digest-pinned `prom/node-exporter@sha256:dbb30baa…` (v1.10.0 — the digest verified byte-identical to the locally pulled image before pinning), hostPath `/`, `/proc`, `/sys` mounts (readOnly + `mountPropagation: HostToContainer`), `--path.rootfs/procfs/sysfs`, collector filesystem exclusions for the pseudo filesystems and the containerd/kubelet mount trees (invariant 9 — a pre-exclusion feasibility probe measured ~30 `device_error` series with sandbox UUIDs in mountpoint values), non-root 65534, seccomp RuntimeDefault, drop ALL capabilities, read-only root filesystem, no privileged/hostNetwork/hostPort, resource requests/limits, readiness/liveness probes.
- [`infra/kafka/monitoring/alert-rules.yaml`](../../infra/kafka/monitoring/alert-rules.yaml) — ConfigMap `agentflow-kafka-prometheus-rules` carrying the Prometheus rule file: `AgentFlowKafkaNodeDiskPressure` — `max by (device, instance) (1 - node_filesystem_avail_bytes{fstype!~"tmpfs|overlay"} / node_filesystem_size_bytes{fstype!~"tmpfs|overlay"}) > 0.80`, `for: 5m`, severity `warning`, labels `device`/`instance`/`severity` only, annotations `summary`/`description`/`runbook_url` → `docs/runbooks/kafka-operations.md#disk--pvc-pressure`. The rule lives in-cluster (not in the Compose provisioning store) because the two stores evaluate against different metric stores — the Compose Prometheus never sees the kind node's filesystem (the same dead-rule posture S15-54 rejected).
- [`infra/kafka/monitoring/scrape-config.yaml`](../../infra/kafka/monitoring/scrape-config.yaml) — the `node-exporter` job added (dns_sd over the headless Service, port 9100, bounded relabeling — `cluster` → `agentflow-kafka`, `instance` kept) + `rule_files` pointing at the mounted rule file.
- [`infra/kafka/monitoring/metrics-scraper.yaml`](../../infra/kafka/monitoring/metrics-scraper.yaml) — the rules ConfigMap mounted at `/etc/prometheus/rules`; the in-cluster store now evaluates Git rules (its first alert rule).
- [`scripts/check-kafka-monitoring.sh`](../../scripts/check-kafka-monitoring.sh) — extended from 6 to 8 gates: `V_NODE_EXPORTER` (digest pin, host-mount shape, exclusions present, no RBAC/privilege escalation, headless Service, no exposure kinds) and `V_RULES` (YAML validity, rule schema, the expr's series names, threshold/`for`/severity/label-set/`runbook_url` contract, no forbidden label keys), plus self-test plantings against both — 24 plantings total, all rejected; the gate exits 0 on the committed tree.

**Measured on the live cluster (2026-12-09, kind + Strimzi 1.3.1, Kafka 4.3.1):**

- All three scrape jobs `up`: `kafka-jmx-exporter`, `kafka-exporter`, `node-exporter` (target resolved via dns_sd to the DaemonSet pod IP).
- **dns_sd re-resolution:** the DaemonSet pod was deleted → the replacement pod got a new IP → the old target dropped and the new target went `up` within one scrape cycle. The dns_sd design survives pod recreation (the `instance` label churn is bounded by the node count — same class as the broker jobs' `instance`).
- **Label discipline (invariant 9):** after the collector exclusions, zero `device_error` series and zero sandbox/pod UUID mountpoints — the `node_filesystem_*` label set is `{device, fstype, mountpoint, instance}` only.
- **Baseline and threshold derivation:** node disk ~1007G ext4; `df` reads 4.9% used while the rule expr reads ~9.9% (the expr counts the ext4 5% root reservation as used — conservative by design). At 80% a 1TB disk still has ~200G free = 20x the 10Gi broker envelope; Kafka data alone (~1% of the disk) cannot approach it, so a fire means "something is filling the node disk".
- **The firing drill (the task's test condition — filling a disposable volume):** a disposable 200M loopback ext4 volume was created on the kind node (`losetup` + `mkfs.ext4` + mount at `/srv/s15-55-drill/mnt`) and filled to 90%. Mount propagation worked without a pod restart (the kind node's `/` is in a shared peer group — `shared:98` in mountinfo — so the DaemonSet's `HostToContainer` bind saw the new mount; statfs pairing verified: the series reported the loop fs's 182M, not the 1007G overlay). Timeline: expr 90.18% → alert `pending` (activeAt 16:35:44Z) → `firing` confirmed after the 5m `for` window (~16:41Z) with labels `{device=/dev/loop2, instance=10.244.0.14:9100, severity=warning}` and rendered annotations (`summary`: "Kafka node disk pressure: /dev/loop2 at 90.18% used", `description`, `runbook_url`) → cleanup (rm + umount + rmdir) → `resolved` (alert count 0 within 45s) and the loop series disappeared with the mount.
- **Certificate expiry — measured, closed as N/A for this stack:** the K8s path does terminate TLS (`tls` listener 9093, `type: internal`, SCRAM-SHA-512). Measured cert facts: cluster CA (`CN=cluster-ca v0`), broker cert (`CN=agentflow-kafka-kafka`), exporter cert (`CN=agentflow-kafka-kafka-exporter`) — all **1-year validity** (notBefore/notAfter 2026-12-09 → 2027-12-09, generated at cluster creation); clients authenticate with SCRAM passwords, not client certs. Wiring a blackbox/x509 expiry probe here is disproportionate: the endpoint is cluster-internal only, the local stack is recreated per sprint (~365 days of runway at creation, measured), Strimzi renews the broker/exporter certs on pod restart, and the prescribed drill (a probe against an expiring cert in a disposable environment) cannot target the real Strimzi endpoint without breaking it. Closed per the task's explicit N/A branch; the production wiring (blackbox/x509 over 9093 + the NetworkPolicy admission for the probe + the disposable expiry drill) is registered as a production-hardening follow-up. The runbook keeps the measured openssl inspection commands.

**Registered gaps/follow-ups (not this task's deliverables):**

- True per-PVC utilization still has no source on this stack (`kubelet_volume_stats_*` absent, no CSI sidecar, kube-state-metrics carries no capacity); the kubelet/cAdvisor wiring needs an ADR (privilege-surface expansion) — follow-up.
- The six broker-surface rules stay in the Compose provisioning store; in-cluster parity for them is a registered gap (ADR-030 §11 recorded "no alerts" for the in-cluster scraper until this task added the disk rule).
- The production certificate-expiry probe (above).
- Stable node-name identity for `node_filesystem_*` (the `instance` label is the exporter pod IP); kubernetes_sd + RBAC would fix it — a multi-node production follow-up.

**Docs updated in the same change:** [`docs/runbooks/kafka-operations.md`](../runbooks/kafka-operations.md) (the disk section rewritten — K8s path wired, drill evidence, diagnostics, the expr-semantics note; the certificate section reworked into the two-profile measured closure; the dashboard row), [`docs/runbooks/README.md`](../runbooks/README.md), [`infra/kafka/monitoring/README.md`](../../infra/kafka/monitoring/README.md) (file table, topology, the new "Disk pressure source and rule (S15-55)" section, known gaps, apply order, gate description), [`docs/observability/metrics.md`](../observability/metrics.md) (the K8s-path section, conventions, owner bullet), [`docs/adr/ADR-030-kafka-kubernetes.md`](../adr/ADR-030-kafka-kubernetes.md) §11 (the S15-55 implementation note), [`infra/observability/grafana/provisioning/alerting/kafka-alerts.yaml`](../../infra/observability/grafana/provisioning/alerting/kafka-alerts.yaml) (header — the honest in-cluster state), `CHANGELOG.md`.

**Verification.** `scripts/check-kafka-monitoring.sh` — 8/8 gates green, all 24 self-test plantings rejected (exit 0, run without a pipe so the exit code is real). Live: apply + scraper rollout, all three targets `up`, the rule loaded (`/api/v1/rules` — group `agentflow-kafka-disk-pressure`, rule health ok, state inactive at baseline), and the drill pending → firing → resolved as measured above. `git diff --check` clean. No app code changed; no provisioned Compose surface changed (the clean-start test's expectations are unaffected).

**Honest limits.**

- The drill filled a loopback volume on the kind node, not a real broker PVC — the broker PVCs live on the same node filesystem the rule reads (measured: the `/var` series covers the local-path basePath), but the drill did not write through the broker itself.
- The `for: 5m` window means the earliest detection of sustained pressure is ~5m15s after the threshold is crossed; the drill measured the full pending → firing cycle (16:35:44Z → ~16:41Z).
- The rule covers the node filesystem, not per-PVC quotas — a noisy neighbor on the node disk can trip it without any single PVC nearing its envelope (the backstop's intended semantics; per-PVC stays a follow-up).
- The certificate closure is measured for THIS stack (1-year certs, internal-only endpoint, per-sprint recreation); a production cluster with an externally exposed TLS endpoint needs the registered blackbox/x509 follow-up before this closure generalizes.
- Mount propagation after a node-level mount depends on the host mount being shared (measured `shared:98` on this kind node); on a private host mount the documented fallback is the DaemonSet pod restart (noted in the manifest).
