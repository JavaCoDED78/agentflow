# Deployment and upgrade — operational runbook

> **Status:** Accepted
> **Owner:** engineering
> **Task:** `S15-18`
> **Upstream reference:** `AGENTFLOW_ARCHITECTURE_AND_PLAN.md` (Sprint 15, `S15-18`) ·
> `infra/helm/README.md` · `README.md` §4 · `scripts/smoke-k8s.sh` (S15-17) ·
> `infra/argocd/README.md` (S15-14)
> **Purpose:** the operator procedure for deploying and upgrading the AgentFlow Helm
> release — image update, migration ordering, rollback limitations and forward fixes.
> The chart renders three stateless role Deployments (api / workflow-worker /
> ingestion-worker) from one image plus one controlled migration Job; this runbook is
> the operational surface on top of it. It is not a replacement for the chart's own
> render gates — those are the CI-time contract, this runbook is the operator
> procedure at release time.

---

## Scope

One command per operator step, in this order: pre-flight → image update → verify →
rollback (when the rollout failed) → forward fix (when the rollout is healthy but the
release is wrong). The local demo cluster (`agentflow-local` via
`bash scripts/kind-cluster.sh up`, namespace `agentflow-local`, release `agentflow`,
image tag `local-2`-style tags, no ingress controller) is the environment this
procedure was verified on; a prod-like profile follows the same procedure with the
prod overlay and the prod image tag.

The chart is **stateless**: it renders no `PersistentVolumeClaim`, no `StatefulSet` and
no `volumeClaimTemplates`. Application data lives in external services (PostgreSQL,
Kafka, Redis, Garage, Keycloak — none of which this chart renders). Do not describe
the chart as a stateful system or delete data to "fix" a deployment — see the
never-do list below.

## Inputs and pre-flight

- The cluster is up: `bash scripts/kind-cluster.sh status` (or `kubectl get nodes`).
- The image is present and is a retag or rebuild of a known-good build — never a
  `latest` tag, never a mix of layers. Tagging discipline is the S15-01 contract
  (`agentflow:local` / release tags / digest pins).
- On a kind cluster the node's containerd must carry the image — see "Image update"
  below. A retag on the host does **not** reach the node by itself; this is the one
  local-kind pitfall that turns a "successful" `helm upgrade` into a string of
  `ImagePullBackOff` pods.
- The secrets the release needs (by **name**, never values) exist out of band:
  `kubectl get secrets -n agentflow-local` — the per-role `secretRef`s (including the
  runtime storage Secret `agentflow-garage-runtime-secret` — the least-privilege runtime
  key, provisioned by `scripts/garage-provision-k8s.sh`) and the migration `secretRef`
  (`FLYWAY_URL` / `FLYWAY_USERNAME` / `FLYWAY_PASSWORD`) as the overlay declares them.
  Never put a credential in a values file, ConfigMap, the repository or CI artifacts.
  Storage credential rotation (a new key + re-point the runtime Secret + rollout restart) is
  documented in [`docs/storage/garage-s3.md`](../storage/garage-s3.md) §3.3.
  A release that enables `kafka.enabled` additionally requires the Kafka client mirrors
  (the per-role credential mirrors + the truststore + its password — REQUIRED refs; a missing
  mirror leaves the pod in `CreateContainerConfigError`), provisioned idempotently by
  `scripts/kafka-provision-k8s.sh` before the deploy (S15-44; the contract lives in
  [`docs/deployment/configuration.md`](../deployment/configuration.md) "Kafka client wiring").
  On a cluster that carries the Strimzi Kafka stack, the Kafka-side promotion gate is
  `bash scripts/k8s/kafka-smoke.sh` (S15-48) — provisioning readiness (CRD/operator/Kafka
  CR/pools/bootstrap/TLS-SASL/topics/users/PVCs) plus the publish/consume correlation Job
  under the restricted smoke identity; a Kafka-dependent release must not be promoted while
  it fails (exit 1 = block, with redacted diagnostics).
- The smoke gate is present and executable: `bash scripts/smoke-k8s.sh --help`.

## Image update (the normal upgrade path)

The default chart (`values.yaml`) carries `migrations.enabled: true` and the
`local` overlay (`values-local.yaml`) also enables it (S15-31 — the migration Job is the release step, not a per-replica concern) —
the procedure is the same either way, with the one honest difference in the
migration step called out below.

```bash
# 1. Build or retag the image (local: docker tag <prev> <next>); pin it by tag or digest.
# 2. Make the new tag reachable from the kind node — BEFORE the upgrade, not after:
docker tag agentflow:<prev-tag> agentflow:<new-tag>          # or reuse an already-built tag
kind load docker-image agentflow:<new-tag> --name agentflow-local    # kind/local only
# 3. Render the upgrade — the --set overrides the overlay's image.tag, keep -f in place:
helm upgrade agentflow infra/helm/agentflow -n agentflow-local \
  -f infra/helm/agentflow/values-local.yaml --set image.tag=<new-tag>
#    A prod-like profile pins by digest instead:
#      --set image.digest=sha256:<digest>   (the digest wins when set — the tag is ignored)
```

Step 2 is the one that is easy to forget: the chart's `pullPolicy` is `IfNotPresent`,
and a host-side `docker tag` does **not** put the image in the kind node's containerd.
The symptom is `ErrImagePull` / `ImagePullBackOff` on the new pods while the old
ReplicaSet keeps serving — the release looks deployed, Helm reports `deployed`, and
the new pods are never ready. `helm upgrade` never rolls back by itself, so the
failure is visible only through readiness, not through the Helm report.

**Verify, in order** — do not stop at "helm says deployed":

```bash
kubectl rollout status deploy/agentflow-agentflow-api -n agentflow-local --timeout=180s
kubectl rollout status deploy/agentflow-agentflow-workflow-worker -n agentflow-local --timeout=180s
kubectl rollout status deploy/agentflow-agentflow-ingestion-worker -n agentflow-local --timeout=180s
bash scripts/smoke-k8s.sh
```

Expected: all three Deployments ready (1 replica each), probes 200, the API answering
`401` unauthenticated, workers past the startup marker, and `SMOKE TEST: PASS` with
zero failed checks. A `SKIP` — e.g. the migration Job absent in an overlay that disables it, or
the DB-access / deterministic-workflow checks without a token — means that check is
honestly not exercised in this environment, never faked.

A failed rollout — new pods never becoming ready within the timeout — is a **failed
release**, not a warning. The old ReplicaSet may still be serving and the Helm report
still says `deployed`; only the readiness + smoke-gate verdict discriminates (see
"Rollback" and "Forward fix" below).

## Migration ordering (the Job contract)

Migrations are **one controlled step per release**, rendered by the chart as a
`batch/v1` Job (`<release>-migrations`), and never appear in the app startup path:

- The Job is a Helm **`pre-install,pre-upgrade` hook** with **`hook-weight: "-10"`** —
  it runs **before** any Deployment is created or updated. It carries
  **`hook-delete-policy: before-hook-creation`** — the old Job is deleted before the
  new one is created, so upgrades never leave stale finished Jobs behind.
- The app itself never migrates: `spring.flyway.enabled=false` pins it out of the
  migration path, and the chart ships no migration init-containers — never add them.
- The Job is **bounded**: `backoffLimit` 2 (failed attempts), `activeDeadlineSeconds`
  600 (wall-clock budget), `ttlSecondsAfterFinished` 86400 (retention window keeping
  the finished Job and its logs inspectable, then cleaned up). All three are
  schema-validated (`backoffLimit` 0–10, `activeDeadlineSeconds` 1–3600,
  `ttlSecondsAfterFinished` ≥ 1).
- The Job runs the in-repo `com.example.agentflow.tooling.FlywayMigrate` entry point
  with the same image and the same non-root / read-only-rootfs contract as the
  Deployments — the `command:` overrides the image entrypoint, so a migration never
  boots the HTTP service. A migration failure (wrong credentials, unreachable
  database, checksum mismatch) exits **`1`** and fails the Job; a missing `FLYWAY_*`
  connection exits **`2`** with the exact missing-key message. Both are visible in the
  pod log and in `kubectl get jobs -n <ns>`.
- The Job's secret flows **name-only** via `migrations.secretRef` (never a value) —
  the three `FLYWAY_*` variables are injected by environment, never hard-coded.
  Leave the key absent and the Job renders with no secret `envFrom` and fails loudly
  with the missing-key message instead of booting against a missing database.
- The Job is **self-sufficient** (S15-31): it renders only the `migrations.secretRef`
  envFrom — never the app ConfigMap, which is not guaranteed to exist when a
  `pre-install` hook runs. The migrations ServiceAccount (`<release>-migrations`) is a
  `pre-install,pre-upgrade` hook (`hook-weight: "-20"`) so the SA exists before the
  Job (`hook-weight: "-10"`) starts — a Job that references a not-yet-existing SA
  would hang the release with `ServiceAccount "<release>-migrations" not found`.

**A failed migration aborts the rollout** — the hook fails and the `helm upgrade`
fails, the Deployments are not updated, and the release stays on its previous
revision. Do **not** bypass a failing migration (no `--skip-hooks`, no disabling
`migrations.enabled` in the overlay, no deleting the Job) — a broken migration fails
loudly by design. Diagnose from the Job:

```bash
kubectl get jobs -n <ns>
kubectl logs job/<release>-migrations -n <ns>            # pod log: exit 1 = migration failed, exit 2 = missing FLYWAY_*
kubectl describe job/<release>-migrations -n <ns>
```

Fix the cause (credentials, database reachability, a real checksum mismatch) and
re-run the same `helm upgrade` — the pre-upgrade hook re-runs with the new tag. If the
release carries no database (an overlay disables the Job), say so honestly —
"migration ordering verified at the render level", never "migration ran".

The migration Job is **one step per release**, never per-replica, and it is not part
of readiness — the app is expected to pass readiness without it (the local demo runs
without any database by design). Every `helm upgrade` re-runs the pre-upgrade hook;
every rendered revision carries exactly one such Job (`hook-delete-policy:
before-hook-creation` removes the stale one).

## Rollback

`helm rollback` restores the **rendered content of a previous revision** — the
Deployments, Services, ServiceAccounts, ConfigMaps, NetworkPolicies and Ingress — not
any schema or data. It is the right tool when the release did not make its readiness
bar and the previous revision is known good.

```bash
helm history agentflow -n agentflow-local
helm rollback agentflow <revision> -n agentflow-local     # pick the last deployed, known-good revision
# then re-verify exactly like the upgrade path
kubectl rollout status deploy/agentflow-agentflow-api -n agentflow-local --timeout=180s
bash scripts/smoke-k8s.sh
```

What `helm rollback` **does not** do — the limitations, stated honestly:

- **It does not reverse migrations.** Flyway is forward-only; a rollback re-rolls the
  application image, never a schema. If a migration already ran on the release you are
  rolling back from, rolling back the app to an older revision does **not** restore the
  schema to what the old app expected — this is the case for a **forward fix** instead
  (below). Check the Job state before choosing.
- **It does not restore data** — this chart renders no persistent volumes and no
  StatefulSets; data lives in external services, and a rollback touches nothing there.
- **It does not undo an Argo CD sync.** Argo CD (S15-14) syncs desired state from Git;
  an out-of-band `helm rollback` of a GitOps-managed release is re-applied by the next
  sync, silently reverting the rollback. On a GitOps-managed release the correction is
  a **commit + sync** (or an explicitly documented exception), not a bare rollback. On
  the local demo cluster (no Argo CD), a bare `helm rollback` is the correct and
  verified operator action.
- **It does not make stale pods leave.** During a failed rollout the old ReplicaSet
  keeps serving; only readiness and the smoke gate discriminate, not the Helm report.
- The old and new revisions remain visible in `helm history` — that is by design
  (the S15-15/16/17 convention) and is deliberate.

## Forward fix

When the release is healthy but wrong — a broken behaviour verified after a successful
rollout, or a schema that is now ahead of the app — do **not** roll back. Fix the
cause, retag the image, and upgrade again:

```bash
docker tag agentflow:<known-good> agentflow:<fixed-tag>
kind load docker-image agentflow:<fixed-tag> --name agentflow-local   # kind/local
helm upgrade agentflow infra/helm/agentflow -n agentflow-local \
  -f infra/helm/agentflow/values-local.yaml --set image.tag=<fixed-tag>
kubectl rollout status deploy/agentflow-agentflow-api -n agentflow-local --timeout=180s
bash scripts/smoke-k8s.sh
```

This is the answer to "the release is deployed but broken" where a rollback would put
the app in an incompatible state with an already-migrated schema.

## Never do

- **Never delete stateful volumes** to "fix" a deployment. The chart renders none, and
  the database/Garage/Kafka live outside it — if data looks corrupt, that is an
  incident (escalate per the database/runbook contract), never a delete. Deleting data
  to make a release pass is not a fix.
- **Never bypass a failing migration** — no `--skip-hooks`, no `migrations.enabled=false`
  flip, no deleting the Job.
- **Never roll back the schema** — there is no Flyway undo; forward fixes only.
- **Never disable probes, lower resource limits, or skip the smoke gate** to make a
  rollout look healthy — a green gate on a not-ready release is worse than no gate.
- **Never gate on stale pods** — readiness and the smoke gate are the discriminator;
  `helm status` saying `deployed` is not.
- **Never put credentials in values, ConfigMap, the repository or CI artifacts** —
  secrets flow through name-only secretRefs created out of band.
- **Never gate a release on the migration Job being green while the Deployments are
  not** — the hook verifies the migration; the readiness + smoke gate verifies the
  release. Both must pass.

## References

- `infra/helm/README.md` — the chart contract: roles, budgets, probes, the migration
  Job (hooks, bounds, the Flyway entry point), the ingress, the secret gate.
- `scripts/smoke-k8s.sh` — the release smoke gate (release deployed, every role
  Deployment ready, probes, the secured chain, worker startup markers, the migration
  Job when present, DB access and the deterministic workflow when the environment
  carries them).
- `README.md` §4 — the chart overview and the verify commands.
- `infra/argocd/README.md` — the GitOps manifests and their apply order (S15-14);
  the sync evidence remains un-landed — do not describe a live Argo CD rollout as
  done.
- `docs/runbooks/README.md` — the runbook index.
- Database runbooks — [`postgresql-operations.md`](postgresql-operations.md)
  (operations and upgrades), [`postgresql-upgrade.md`](postgresql-upgrade.md) and
  [`postgresql-backup-restore.md`](postgresql-backup-restore.md): the data plane this
  chart never owns — escalate there, never delete data to "fix" a release.
- Kafka — [`kafka-lag.md`](kafka-lag.md) (consumer lag today) and
  [`kafka-operations.md`](kafka-operations.md) (broker/cluster health and the S15-47
  alert diagnostics). The Strimzi operator landed with S15-36 — its install/verify
  contract lives in [`infra/kafka/operator/README.md`](../../infra/kafka/operator/README.md);
  the Kafka-side promotion gate is `scripts/k8s/kafka-smoke.sh` (S15-48 — readiness +
  the publish/consume correlation Job). The disaster-recovery procedures landed with
  S15-50 ([`kafka-recovery.md`](kafka-recovery.md) — live-drilled on the local kind
  node by `scripts/k8s/kafka-recovery-drill.sh`); the upgrade order
  (`kafka-upgrade.md`) remains owned by S15-51, so upgrade-only procedures stay out
  of this runbook until that rehearsal lands.
