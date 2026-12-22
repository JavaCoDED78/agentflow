# `docs/runbooks/` — operational runbooks

Recovery and troubleshooting procedures for alerts and failures: worker
hangs/stuck runs, Kafka outage during create-run, Redis down, DLQ redrive.
Every P0 alert has a runbook.

Runbooks reference real metrics, logs and APIs; they never suggest manual
database updates without a controlled path. Redrive respects idempotency.

The durable-execution **model** (run/step lease, fencing, recovery) lives in
[`../architecture/durable-execution.md`](../architecture/durable-execution.md)
(S07-17). These runbooks are the operational surface on top of it.

- **`workflow-recovery.md`** (S07-17) — worker hangs/stuck runs, crashed runs,
  approval-parked runs, and failed runs: what to look for (metrics/logs), how to
  confirm what happened (SQL/API), and how to act (cancel, retry, force a lease).
- **`local-auth.md`** (S04-14) — log in locally against the secured `/api/v1`
  API with a real Keycloak token: the machine-to-machine and the Authorization
  Code + PKCE flows, the `curl`/token commands, and issuer/audience
  troubleshooting.
- **`dlq-redrive.md`** (S12-12) — when and how to redrive a held DLQ message: the fresh-id
  re-publish, the inbox `409` guard, idempotency, the audit record, how to confirm it landed,
  and when to escalate.
- **`redis-outage.md`** (S12-21) — what a Redis outage looks like, how to confirm it (health
  groups, fail-open limiter), what is safe to do (restart Redis, leave the app running, never
  flush) and when recovery is complete.
- **`deployment.md`** (S15-18) — the deployment/upgrade runbook: image update, migration
  ordering (the controlled Job), rollback limitations and forward fixes, the never-do list.
  Verified live on the kind cluster (baseline → tag bump → rollback). The onboarding entry point —
  Compose profiles, the one image, roles, budgets, probes, the migration Job, rollout/rollback and
  local URLs — is the [deployment guide](../deployment/README.md) (S15-19); the full configuration
  reference lives in [`../deployment/configuration.md`](../deployment/configuration.md).
- **`garage-backup-restore.md`** (S15-24) — the Garage backup/restore strategy for the local demo cluster: what is backed up (PostgreSQL references, metadata snapshot, object-level export), where it lives (off the PVC), the restore order (metadata → PostgreSQL → marker → Garage up → objects → verification), and the honest limits (no PVC replication, no zero-downtime restore, no real PostgreSQL in the demo cluster). Live-drilled by deleting the meta/data PVCs and restoring from the backup set.
- **`postgresql-bootstrap.md`** (S15-29) — the PostgreSQL bootstrap/rotation runbook: the idempotent bootstrap (roles, credentials, grants via `scripts/bootstrap-roles.sh`), the rotation procedure for the app/migrator credentials (Secret replacement + operator re-apply, never the bootstrap script), and the failure-diagnosis table (cluster not ready, roles not reconciled, grants missing, app DDL allowed = security failure, rotation hash unchanged). Design record: ADR-029; manifest contract: `infra/postgresql/bootstrap/README.md`.
- **`postgresql-backup-restore.md`** (S15-32) — the PostgreSQL backup/WAL/PITR runbook: the backup contract (base backups, WAL archiving, retention 30d), the healthy-status check (`kubectl cnpg status` + the signals to investigate), the failure-diagnosis table (trailing-newline Key ID, short service name across namespaces, status-refresh race, no-transaction-after-target), and the verified PITR drill evidence (schema/extensions/row counts/control records, target 14:10:30Z). Design record: ADR-028; manifest contract: `infra/postgresql/backup/README.md`.
- **`postgresql-security.md`** (S15-33) — the PostgreSQL network/TLS security runbook: the ingress contract (`agentflow-postgresql` NetworkPolicy in `agentflow-data`, admitting only the release-namespace workload identities on 5432 + the monitoring scraper on 9187), the server/client TLS contract (operator-generated self-signed CA, `verify-full` client-side, evidence in the devlog), the admin/application secret split, the rotation procedures (app/migrator credential rotation, operator-managed CA, backup credential), the secret-scan posture and the honest limits (kindnet does not enforce packet-level denial). Design record: ADR-028; manifest contract: `infra/postgresql/networkpolicy/README.md`.
- **`postgresql-operations.md`** (S15-35) — the everyday PostgreSQL operations surface for the `agentflow` CloudNativePG Cluster: the cluster status check (phase/`cnpg status`/pods+services/events), the primary/replica contract (service routing, `ha-test` replicas), the connections/pool contract (host, TLS, the per-role budget, capacity threshold), WAL/backup (the `cnpg status` backup block, on-demand backup), the failure table, and the day-to-day procedures (status, restart/reconnect, capacity, secret rotation pointer, scale-change manifest swap, maintenance window, restore drill pointer, upgrade pointer), never-do list and the honest limits.
- **`postgresql-upgrade.md`** (S15-35) — the PostgreSQL stack changes: the operator chart upgrade (compatibility, re-apply, downgrade-by-pin), the minor image update (tag + index digest re-check, extension gate, rolling restart, rollback by re-apply), the major image update (pre-upgrade backup + extension gate + rehearsal + maintenance window, the declarative offline pg_upgrade, post-upgrade validation incl. `VACUUM ANALYZE`, the honest rollback limits: no Flyway undo, no PVC delete, revert-by-pin, forward fix), and the maintenance-window checklist.
- **`postgresql-monitoring.md`** (S13-23) — the PostgreSQL server-metrics runbook: what the exporter reports (bounded set, no identifiers), how to confirm the failure (exporter health, scrape target, bounded Prometheus queries), what is safe to do (restart the exporter, never PostgreSQL by hand) and when recovery is complete. It is also the runbook for the five S13-23 server-side alert rules (`agentflow-db-primary-unreachable`, `agentflow-db-connection-saturation`, `agentflow-db-database-size`, `agentflow-db-backup-archive-failure`, `agentflow-db-replication-lag`) — the app-side pool rules (`agentflow-db-saturation`, S13-17) stay on the request path and keep their own runbook.
- **`kafka-operations.md`** (S15-47) — the Kafka cluster operations surface: the six cluster alert rules (`agentflow-kafka-brokers-down`, `agentflow-kafka-exporter-down`, `agentflow-kafka-offline-partitions`, `agentflow-kafka-under-replicated`, `agentflow-kafka-consumer-lag`, `agentflow-kafka-unclean-elections`), the `agentflow-kafka-cluster` dashboard (broker/KRaft quorum, replication health, Produce/Fetch latency and queues, throughput/headroom, broker-side lag), the three-surface backlog model (pre-Kafka outbox vs broker-side lag vs processing failures — never conflate), the disk/PVC pressure surface (the Kubernetes-path node-filesystem rule `AgentFlowKafkaNodeDiskPressure`, S15-55; N/A for the local Compose profile, S15-54) with the per-PVC manual diagnostics, the certificate-expiry measured closures (local Compose N/A — S15-54; K8s path N/A for this stack with a registered production follow-up — S15-55), and the measured detection/resolution latencies from the 2026-12-08 broker-down drill. Extended by **S15-53**: the Kubernetes-profile operations surface (the safe `kubectl`/`kafka-*` command set, broker/controller health, consumer lag + rebalance diagnostics through the in-cluster metrics Service and the drill-verified tool pattern) and the secret-rotation runbook (cadence, verification, rollback).
- **`kafka-recovery.md`** (S15-50) — the Kafka disaster-recovery runbook: the state-to-recovery-source policy table (infrastructure from Git, acknowledged broker data from the surviving replicas, delivery state from the PostgreSQL outbox/inbox, run truth from the state machine — an RPO framing per class), the replay boundary (the 7-day retention window + the outbox state only; never an exactly-once promise), scenario A (single broker/volume loss — Strimzi owns the recovery; observe + verify; the second-loss escalation), scenario B (total loss — the two-phase deletion that avoids the Strimzi finalizer deadlock, the strict Git rebuild order, the surface-vs-data verification, the regenerated trust material), the scripted drill (`scripts/k8s/kafka-recovery-drill.sh`: R1 PVC loss + R2 Git recreation), the runnable replay/idempotency check (`ReliabilityScenarioIT`), the recovery criterion and the honest limits (kind/local-path timings are an accounting envelope; PVC snapshots and the replication factor are not backups; MirrorMaker2 rejected for the MVP). Design record: ADR-030 §12.
- **`kafka-upgrade.md`** (S15-51) — the Kafka stack change procedure: the three-layer upgrade order in the only officially supported sequence (operator/CRD → Kafka version + digest-pinned image → `metadataVersion`, client applications last), the version compatibility matrix (Strimzi 1.3.1 supported versions 4.2.0–4.3.2 with per-version metadata defaults and image digests, the committed 4.3.1/4.3-IV0 pin, the BOM-pinned `kafka-clients` 4.2.2 and the Java floors), the pre-upgrade entry gate and the maintenance-window guidance (same-series rolling upgrade = a normal change window; a cross-series metadata boundary = a planned window with a forward-fix-only rollback), the post-upgrade verification checklist and the honest rollback limits (binary-only rollback within one metadata series is supported and rehearsed; a metadata downgrade across a boundary is never automated — the drill's R1 guard refuses it). Scripted rehearsal: `scripts/k8s/kafka-upgrade-drill.sh` (4.3.1 → 4.3.2 → supported rollback on ha-test); measured evidence: the runbook §7. Design record: ADR-030 §2 (pins) and §12 (follow-ups).
- **`stuck-uploaded-documents.md`** (S16-02 follow-up) — documents stuck `UPLOADED` while ingestion neither advances nor fails them: the diagnostics (the outbox state vs the consumer-group offsets), the causes (publisher not running, offsets committed past an unpublished-at-the-time message — a restart does not replay skipped messages, the ingestion loop gated off), the controlled re-trigger via a fresh outbox row (new event ids, inbox-dedup safe, the payload/event-key template) and the controlled-delete fallback, the recovery criterion, and the verified live instance (three documents re-triggered to `INDEXED`, 2026-12-11).
- **`kubernetes-clean-room.md`** (S16-08) — the clean-room Kubernetes gate: deploy the whole stack to a FRESH kind cluster from an empty host (wipe → cluster → out-of-band Secrets → infra charts (redis/keycloak/garage) → data platform (CNPG + cert-manager + Barman plugin + backup chain) → Kafka/Strimzi → image build+load → app release (live Argo CD or drill) → rollout → smoke); the procedure doc that `scripts/clean-room-k8s.sh` encodes; the live record lands in `docs/testing/kubernetes-clean-room-report.md`.
- **The nine observability alert runbooks** (S13): **`observability-scrape-target-down.md`** (S13-06) and the eight operational runbooks — **`api-error-rate.md`**, **`db-saturation.md`**, **`outbox-age.md`**, **`kafka-lag.md`**, **`expired-leases.md`**, **`provider-failures.md`**, **`ingestion-failures.md`** (S13-17) and **`redis-outage.md`** (S13-22). Every runbook carries the impact, the diagnostic queries, the probable causes, the safe mitigations, the recovery criterion and an idempotency-aware redrive/rollback note (standardized in **S13-18**); every rule is provisioned from Git with a `runbook_url` annotation and every runbook links back to its rule and the upstream docs.

Scaffolded in **S01-03**. Durable execution design (`durable-execution.md`) and
the recovery runbook (`workflow-recovery.md`) are added in **S07-17**;
the DLQ redrive runbook (`dlq-redrive.md`) in **S12-12**;
the Redis outage runbook (`redis-outage.md`) in **S12-21**;
observability runbooks in **S13**;
the deployment/upgrade runbook (`deployment.md`) in **S15-18**;
the Garage backup/restore runbook (`garage-backup-restore.md`) in **S15-24**;
the PostgreSQL monitoring runbook (`postgresql-monitoring.md`) in **S13-23**;
the PostgreSQL backup/restore runbook (`postgresql-backup-restore.md`) in **S15-32**;
the PostgreSQL network/TLS security runbook (`postgresql-security.md`) in **S15-33**;
the PostgreSQL operations/upgrade runbooks (`postgresql-operations.md`,
`postgresql-upgrade.md`) in **S15-35**;
the Kafka cluster operations runbook (`kafka-operations.md`) in **S15-47**, extended by **S15-53**
(the Kubernetes-profile operations surface + the secret-rotation runbook);
the Kafka disaster-recovery runbook (`kafka-recovery.md`) in **S15-50**;
the Kafka upgrade runbook (`kafka-upgrade.md`) in **S15-51**;
the stuck-`UPLOADED`-documents runbook (`stuck-uploaded-documents.md`) in **S16-02** (follow-up round 2); the Kubernetes clean-room runbook (`kubernetes-clean-room.md`) in **S16-08**.

The eight operational runbooks verified in **S16-13** (`kafka-lag.md`, `outbox-age.md`,
`workflow-recovery.md`, `expired-leases.md`, `provider-failures.md`, `dlq-redrive.md`,
`db-saturation.md`, `deployment.md`) each carry a `## Verification` section recording
which procedures are verified with evidence pointers and which are explicitly marked
unverified with the reason.
