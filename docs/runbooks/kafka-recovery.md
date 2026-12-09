# Runbook — AgentFlow Kafka disaster recovery

> **Status:** Accepted
> **Owner:** engineering (on-call)
> **Task:** `S15-50`
> **Upstream reference:** the DR/replay policy decision (ADR-030 §12, [`../adr/ADR-030-kafka-kubernetes.md`](../adr/ADR-030-kafka-kubernetes.md)); the truth/delivery ADRs ([`../adr/ADR-002-postgresql-source-of-truth.md`](../adr/ADR-002-postgresql-source-of-truth.md), [`../adr/ADR-003-at-least-once-idempotency.md`](../adr/ADR-003-at-least-once-idempotency.md), [`../adr/ADR-004-transactional-outbox.md`](../adr/ADR-004-transactional-outbox.md)); the broker-side runbook ([`kafka-operations.md`](kafka-operations.md)); the run-state runbook ([`workflow-recovery.md`](workflow-recovery.md)); the redrive runbook ([`dlq-redrive.md`](dlq-redrive.md)); the outbox runbook ([`outbox-age.md`](outbox-age.md)); the failure-drill record ([`../testing/kafka-kubernetes-failure-tests.md`](../testing/kafka-kubernetes-failure-tests.md)); the topic catalogue ([`../architecture/kafka-topics.md`](../architecture/kafka-topics.md)); the manifests ([`../../infra/kafka/`](../../infra/kafka/)); the drill script ([`../../scripts/k8s/kafka-recovery-drill.sh`](../../scripts/k8s/kafka-recovery-drill.sh)) and the smoke gate ([`../../scripts/k8s/kafka-smoke.sh`](../../scripts/k8s/kafka-smoke.sh)).

This runbook is for the operator who lost part or all of the Kafka cluster and must decide what is recoverable, what is rebuilt from Git, and what is replayed from the guaranteed-retained sources. It never promises the recovery of data that was never durably retained, never suggests a manual broker-log edit, and never treats a volume snapshot as a backup (ADR-030 §12). For broker-side alert triage that stops short of data loss, use [`kafka-operations.md`](kafka-operations.md).

## Policy — what recovers from where

Kafka is the transport and a bounded event log — never the source of truth (ADR-002, invariant 2). The MVP recovery policy (ADR-030 §12) assigns every class of state to exactly one recovery source:

| State | Truth lives in | Recovery source | RPO framing |
|---|---|---|---|
| Operator + CRDs | `strimzi-system` namespace (outside the demo namespace) | the Deployment + CRDs survive a namespace loss — but the chart-rendered **in-namespace RoleBindings do not** (they live inside the watched namespace); a namespace-only loss is repaired by re-applying the pinned Helm release (B.3); if the whole cluster is gone, reinstall from [`infra/kafka/operator/`](../../infra/kafka/operator/) | n/a |
| Cluster infrastructure — Kafka CR, node pool, topics, users, NetworkPolicies, JMX rule set, HA overlay | Git ([`infra/kafka/`](../../infra/kafka/)) | rebuild STRICTLY from the committed manifests (scenario B) | shape + identities are restored; data is not |
| Broker data — the event log itself | the surviving PVCs/replicas only | RF3 + `min.insync.replicas=2`: losing one broker (or its volume) loses nothing acknowledged; the survivors hold the data | RPO for acknowledged (`acks=all`) messages = 0; the lost volume's own copy is NOT restored, by design |
| Delivery state — published vs pending | PostgreSQL `outbox` / `inbox` | the publisher re-publishes pending rows after recovery (ADR-004); inbox dedup absorbs every redelivery (ADR-003) | RPO for app events = 0 — the outbox commits in the same transaction as the state change |
| Workflow/run truth | PostgreSQL run-state machine | the recovery scheduler re-drives expired leases; work is re-executed, not replayed from Kafka ([`workflow-recovery.md`](workflow-recovery.md)) | RPO for runs = 0 (durable execution) |

**Replay policy.** Replay only from a guaranteed-retained source: the event log inside its retention window (7 days on every event topic — `retention.ms: 604800000` plus the 512 MiB byte cap, [`../architecture/kafka-topics.md`](../architecture/kafka-topics.md)) and the outbox state in PostgreSQL. Consumer offset-reset policies are per-group decisions made in code with the reasoning recorded — [`KafkaConsumerProps`](../../apps/agentflow-app/src/main/java/com/example/agentflow/config/props/KafkaConsumerProps.java) deliberately carries no global `auto.offset.reset`; the ingestion worker replays from `earliest` because every pipeline step is idempotent. **MirrorMaker2 / inter-cluster replication is rejected for the MVP** (ADR-030 §12) — it is adopted only under a separate, stated RPO/RTO requirement. **No exactly-once promise is made anywhere** (invariant 3): recovery is at-least-once delivery plus idempotency.

**Honest boundary — a total loss resets the broker-side window.** After a full rebuild every topic is new and empty: the 7-day retention window is reset by construction and consumer groups start fresh (no committed offsets). Events that were acknowledged to the old cluster but not consumed before the loss are not automatically re-delivered — their outbox rows are already marked published and the rebuilt log is empty. The system still recovers because PostgreSQL is the truth: runs are re-driven by the recovery scheduler, ingestion steps are idempotent, and inbox dedup absorbs every duplicate a redelivery produces. This is the accepted MVP trade-off (ADR-030 §12), stated here so nobody discovers it mid-incident.

## Scenario A — single broker / volume loss (cluster survives)

### What happens automatically (do not touch it)

Strimzi owns the recovery. When a broker pod or its PVC is lost:

1. the PVC deletion is held by the `kubernetes.io/pvc-protection` finalizer until the pod releases it; the StrimziPodSet controller then re-provisions pod + PVC (on `local-path` storage the fresh volume is empty);
2. the lost broker's replicas leave the ISR; `min.insync.replicas=2` is still met by the survivors, so `acks=all` writes keep succeeding; `unclean.leader.election.enable=false` is committed on the CR — an unsafe election is impossible by configuration;
3. replication catch-up rebuilds the ISR to 3; the rebuilt broker streams the segments it missed from the survivors.

The operator's job in scenario A is to observe and verify — never to hand-edit PVCs, pods or broker logs (the operations runbook says the same: [`kafka-operations.md`](kafka-operations.md), "Safe operations").

### Observe and verify

```bash
kubectl get pods -n agentflow-kafka -o wide             # the replacement pod reaches 1/1 Running
kubectl get pvc -n agentflow-kafka                     # the replacement PVC is Bound (a NEW uid — the old volume is gone)
kubectl get kafka agentflow-kafka -n agentflow-kafka   # CR Ready, no warnings
```

The broker-side health signals are the operations runbook's: the `agentflow-kafka-under-replicated` alert must clear once catch-up finishes, and `agentflow-kafka-unclean-elections` must never fire (if it does, the committed CR config has drifted — treat it as an incident, not a recovery step). The drill script demonstrates the full verification channel, including a per-partition ISR describe over a dedicated recovery identity.

### Escalate when

- the ISR does not rebuild to 3 within ~10 minutes of the replacement pod being Ready (the under-replicated alert persists);
- the replacement pod or PVC does not come back (storage-provisioner failure) — check `kubectl get events -n agentflow-kafka`;
- **a second broker is lost inside the window**: with RF3/minISR=2 down to two brokers, one more loss stalls every `acks=all` write — assess scenario B immediately;
- the CR stops being Ready, or the operator logs show reconciliation errors.

## Scenario B — total loss: rebuild strictly from Git

The whole `agentflow-kafka` namespace is gone (or must be decommissioned): brokers, PVCs, topics, users, secrets, NetworkPolicies — everything Strimzi generated inside it. Git is the only source for the surface; PostgreSQL keeps the truth.

### B.1 — prerequisites

```bash
kubectl config current-context                         # the intended cluster
kubectl get crd | grep strimzi                         # CRDs present?
kubectl -n strimzi-system get pods                     # operator Running?
helm repo list | grep strimzi                          # repo added? (helm repo add strimzi https://strimzi.io/charts/)
```

- The operator Deployment + CRDs live in `strimzi-system`, outside the demo namespace — they survive a namespace loss. **The chart-rendered in-namespace RoleBindings do not survive**: the Strimzi chart renders a RoleBinding INTO each watched namespace (binding the `strimzi-cluster-operator-watched` / `-namespaced` ClusterRoles to the operator ServiceAccount), so after a namespace-only loss the operator is 403-forbidden on every resource in it (`Received 403 on websocket ... Message: Forbidden` on its watches) and cannot reconcile the rebuilt CR. The rebuild restores them first (B.3 — the pinned Helm re-apply + operator restart; found by the first live drill run). If the **entire cluster** is gone, reinstall the operator first ([`infra/kafka/operator/README.md`](../../infra/kafka/operator/README.md)) and wait for the CRDs before anything below.
- Git access at the commit that defines the desired surface, plus the `helm` CLI with the `strimzi` repo added (the rebuild re-applies the pinned operator release — `values.yaml` and the command are committed).
- If the old namespace still exists and is stuck in `Terminating`, do B.2 first — a rebuild cannot apply into a Terminating namespace.

### B.2 — a stuck namespace: the Strimzi finalizer deadlock

**Symptom.** `kubectl get ns agentflow-kafka` stays `Terminating` although every pod and PVC is gone; `kubectl get ns agentflow-kafka -o jsonpath='{.status.conditions}'` shows `NamespaceContentRemaining=True` / `NamespaceFinalizersRemaining=True`.

**Cause (found by the first live drill run, 2026-12-09).** The KafkaTopic/KafkaUser CRs carry the `strimzi.io/topic-operator` / `strimzi.io/user-operator` finalizers. A bare `kubectl delete namespace` sweeps the Kafka CR and those CRs in the same GC pass; the entity operators then receive **403 on their watches of the Terminating namespace** (`AbstractWatchManager: Watch connection error received N times without progress` in the operator log) and can never run the cluster-side topic/user deletion their finalizers require. The namespace deadlocks.

**Graceful prevention (the canonical deletion order).** Finalize the finalizer-bearing CRs **while the namespace is still Active**, then delete it:

```bash
kubectl delete kafkatopic --all -n agentflow-kafka --wait=false
kubectl delete kafkauser  --all -n agentflow-kafka --wait=false
kubectl get kafkatopic,kafkauser -n agentflow-kafka    # wait until both lists are empty
kubectl delete namespace agentflow-kafka --wait=true
```

The recovery drill performs exactly this two-phase deletion (phase A = CR finalization against the live cluster, phase B = the namespace) and records the timings.

**Emergency escape hatch (test environments / last resort).** If the namespace is already stuck, strip the finalizers so the GC can finish. The data on the dead cluster is unreachable by construction, so stripping loses nothing recoverable:

```bash
for r in $(kubectl get kafkatopic,kafkauser -n agentflow-kafka -o name); do
  kubectl patch "$r" -n agentflow-kafka --type merge -p '{"metadata":{"finalizers":[]}}'
done
kubectl get ns agentflow-kafka -w                      # disappears within seconds once the CRs are gone
```

If the namespace survives the strip, collect the diagnostics (`kubectl get events -n agentflow-kafka`, the operator log) and escalate — do not reach for a `--force` namespace deletion or API-server surgery.

### B.3 — rebuild (the canonical order is the contract)

From the repository root. The order matters: the namespace **before** the operator re-apply (the chart renders the in-namespace RoleBindings INTO it), the JMX ConfigMap **before** the Kafka CR reconciles (the operator fails the reconciliation loudly when it is missing — [`infra/kafka/cluster/kafka.yaml`](../../infra/kafka/cluster/kafka.yaml)), the node pool before the CR's pods can schedule, and the HA durability overlay **on top of** the CR:

```bash
kubectl apply -f infra/kafka/cluster/namespace.yaml

# Restore the operator's in-namespace RBAC: re-apply the PINNED release (the
# documented idempotent command — infra/kafka/operator/README.md). The namespace
# deletion destroyed the chart-rendered RoleBindings inside it; without them the
# operator is 403-forbidden on every resource in the namespace and cannot
# reconcile. Then restart it — its watches died with the old namespace generation.
helm upgrade --install strimzi \
  --version 1.3.1 \
  --namespace strimzi-system \
  --create-namespace \
  -f infra/kafka/operator/values.yaml \
  strimzi/strimzi-kafka-operator
kubectl -n strimzi-system rollout restart deploy/strimzi-cluster-operator
kubectl -n strimzi-system rollout status deploy/strimzi-cluster-operator --timeout=180s

kubectl apply -f infra/kafka/monitoring/jmx-exporter-configmap.yaml
kubectl apply -f infra/kafka/cluster/node-pools/ha-test.yaml
kubectl apply -f infra/kafka/cluster/kafka.yaml
kubectl patch kafka agentflow-kafka -n agentflow-kafka --type merge \
  --patch-file infra/kafka/cluster/ha-durability-overlay.yaml
kubectl apply -f infra/kafka/topics/dlq-topics.yaml
kubectl apply -f infra/kafka/topics/document-topics.yaml
kubectl apply -f infra/kafka/topics/smoke-topics.yaml
kubectl apply -f infra/kafka/topics/workflow-topics.yaml
kubectl apply -f infra/kafka/users/agentflow-api.yaml
kubectl apply -f infra/kafka/users/agentflow-ingestion-worker.yaml
kubectl apply -f infra/kafka/users/agentflow-operations.yaml
kubectl apply -f infra/kafka/users/agentflow-smoke.yaml
kubectl apply -f infra/kafka/users/agentflow-workflow-worker.yaml
kubectl apply -f infra/kafka/security/network-policy.yaml
kubectl apply -f infra/kafka/security/exporter-network-policy.yaml

kubectl wait --for=condition=Ready kafka/agentflow-kafka -n agentflow-kafka --timeout=600s
```

The same order is executed by the drill script (the namespace first, then the pinned Helm re-apply + operator restart, then its `GIT_RECREATE_FILES` remainder / overlay / `GIT_TOPIC_FILES` / `GIT_USER_FILES` / `GIT_NETPOL_FILES` inputs).

### B.4 — verify the rebuilt surface

```bash
kubectl get pods -n agentflow-kafka -o wide            # 3/3 broker pods Ready
kubectl get pvc -n agentflow-kafka                     # 3 PVCs Bound — and every PV/PVC uid is NEW (data NOT restored)
kubectl get kafkatopic -n agentflow-kafka              # every committed topic CR Ready
kubectl get kafkauser -n agentflow-kafka               # every committed user CR Ready
kubectl get kafka agentflow-kafka -n agentflow-kafka \
  -o jsonpath='{.spec.kafka.config}'                   # the overlay is effective (RF3 defaults, minISR=2, no unclean election)
bash scripts/k8s/kafka-smoke.sh                        # GATE A (provisioning) + GATE B (publish/consume) green
```

What "verified" means here: the **shape and the identities** are restored exactly (the committed topic set, user set, durability overlay, NetworkPolicies); the **data is not** — fresh empty volumes, new topics, new groups. The pre-disaster messages are unreachable by construction; recovery of business state goes through PostgreSQL (see "Replay & idempotency" below).

### B.5 — regenerated trust material (clients must re-fetch)

The rebuild regenerates **both** credential layers:

- **User credentials.** No password lives in Git — the User Operator generates the SCRAM credentials into the Secret named after each user (`password`, `sasl.jaas.config`). Fresh users mean fresh Secrets and fresh passwords. Clients pick them up per [`infra/kafka/users/README.md`](../../infra/kafka/users/README.md): `secretKeyRef` env needs a pod restart; mounted volumes refresh on their own.
- **The cluster CA.** The regenerated cluster gets a new CA; the old trust material (`ca.p12`) is stale. Every client that mounts the cluster CA must re-mount the new Secret and restart.

The drill script proves the round-trip end to end: it creates a fresh recovery identity after the rebuild and completes a TLS+SASL produce/consume round-trip against the regenerated CA.

## The drill — scripted verification

[`scripts/k8s/kafka-recovery-drill.sh`](../../scripts/k8s/kafka-recovery-drill.sh) executes both scenarios against a live test cluster and writes a pass/fail summary:

- **R1 — single broker PVC loss.** Seeds `acks=all` markers, deletes one broker's PVC + pod (the victim is chosen away from the controller leader), then proves: the replacement volume is re-provisioned **empty** (PVC/PV uid identity), the ISR repairs to 3, every acknowledged marker is still readable (zero acknowledged loss), `acks=all` writes keep succeeding inside the loss window, and the health gate is green afterwards.
- **R2 — full recreation from Git.** Snapshots the surface (topic/user sets, PVC/PV uids), seeds markers that die with the namespace (the honest data boundary), performs the two-phase deletion (B.2), rebuilds from the committed Git surface (B.3 — namespace, the pinned operator Helm re-apply that restores the in-namespace RBAC, operator restart, then the manifests), verifies the rebuilt surface (B.4), runs the repo's own promotion gate (`scripts/k8s/kafka-smoke.sh`, GATE A + GATE B) and a fresh drill-identity round-trip against the regenerated CA (B.5), and proves the data was NOT restored (3/3 PV uids new).

```bash
bash scripts/k8s/kafka-recovery-drill.sh                 # full drill (R1 + R2)
bash scripts/k8s/kafka-recovery-drill.sh --skip-recreate # R1 only
```

Prerequisites: the committed `ha-test` stack applied and Ready (the drill refuses to start otherwise), a `kubectl` context pointing at the test cluster, the `helm` CLI with the `strimzi` repo added and the live operator release at the pinned chart version (the pre-flight checks all three; `--skip-recreate` does not need helm), and the drill's observation channels available (it degrades honestly and says so when one is not). Exit codes: 0 = all checks passed, 1 = a drill check failed (diagnostics printed), 2 = usage/precondition error. Safe to re-run: scratch resources are trap-cleaned, and R2 recreates the namespace from Git by design.

## Measured — the live drill (2026-12-09, local kind cluster / Kubernetes v1.37.0 + Strimzi 1.3.1, `ha-test` profile: 3 dual-role brokers, RF3, minISR=2)

A full run — `bash scripts/k8s/kafka-recovery-drill.sh`, exit 0: **38 checks passed, 0 skipped, 0 failed**.

| Scenario | Injected | Measured | Verdict |
|---|---|---|---|
| R1 — PVC loss | `kubectl delete pvc + pod` on `agentflow-kafka-dual-role-1` (the victim is chosen away from the controller leader); ISR drops to 2 during the window | replacement pod Ready 143.9s / PVC Bound 144.2s / ISR repaired to 3 at 152.6s from injection (**RTO_pvc_loss ≈ 2.5 min**, replication catch-up included) | **zero acknowledged loss** — all 16 `acks=all` ledger markers readable after the rebuild (`consumed=16 missing=0`); an `acks=all` batch was acknowledged 8.7s into the window in 1 attempt (minISR=2 held at ISR=2, no unsafe write, no stall); 3 more markers written post-recovery; the replacement volume is re-provisioned **empty** (PVC/PV uids new) |
| R2 — recreate from Git | two-phase deletion (B.2): topic/user CRs finalized in 3.9s, then the namespace (delete 55.9s total) | rebuild from the first Git apply: Kafka CR Ready 129.1s, 17 topics Ready 129.4s, 5 users Ready 129.7s; **end-to-end (injection → CR Ready) 185.0s ≈ 3.1 min** | the rebuilt surface is **exact** (17 topic names + 5 user names equal to the pre-disaster snapshot); the promotion gate (`kafka-smoke.sh`, GATE A + GATE B) is green (exit 0); a fresh 3-marker `acks=all` round-trip succeeds under the drill identity against the **regenerated cluster CA**; data NOT restored (3/3 PV uids new) |

**RPO/RTO reconciliation against the policy section.** RPO for acknowledged (`acks=all`) events is **0** — proven by R1 (zero acknowledged loss while `min.insync.replicas=2` and `unclean.leader.election.enable=false` held). RPO for unacknowledged in-flight writes is bounded by the producer's retry/timeout, not by the cluster — consistent with the policy. RTO (scenario A) ≈ 2.5 min to full replication health; RTO (scenario B) ≈ 3.1 min end-to-end to a functionally verified rebuild — both measured on kind + `local-path` storage and are an accounting envelope, not an SLA (see Honest limits). The R2 window also absorbed the two operational findings the first live run produced and this runbook now carries: the Strimzi finalizer deadlock (B.2) and the destroyed in-namespace RoleBindings (B.1/B.3 — the pinned Helm re-apply).

## Replay & idempotency — the runnable check

The S15-50 acceptance includes verifying replay/idempotency with the inbox. The executable check is the messaging reliability IT (real PostgreSQL + real Kafka via Testcontainers + the real `OutboxEventRepository` / `KafkaMessageDeliverer` / `InboxDedupService`):

```bash
./gradlew :apps:agentflow-app:integrationTest --tests '*ReliabilityScenarioIT*'
```

| Test | What it proves |
|---|---|
| `run_survives_a_kafka_outage_and_is_processed_after_recovery` | A run in flight survives a broker outage: the outbox row is retained, the publisher re-publishes after recovery, and the run is processed to completion. |
| `a_duplicate_envelope_is_consumed_only_once` | Inbox dedup: the same envelope delivered twice produces exactly one business transition. |
| `a_crash_between_broker_ack_and_db_update_republishes_without_loss_or_repeat` | The publisher crashes after the broker ack but before the outbox mark: the event is re-published (at-least-once on the wire) and the inbox keeps the business effect exactly-once — no loss, no repeated effect. |

After any recovery the manual verification chain is the alert runbooks': the outbox drains (`agentflow_messaging_outbox_pending_events` → 0, [`outbox-age.md`](outbox-age.md)), the DLQ depth is investigated only via [`dlq-redrive.md`](dlq-redrive.md) (never a raw replay), and the broker-side lag recovers ([`kafka-operations.md`](kafka-operations.md)).

## Recovery criterion

The incident is over when all of the following hold:

1. the Kafka CR is Ready, 3/3 broker pods Ready, every committed KafkaTopic/KafkaUser CR Ready;
2. the HA durability overlay is effective (RF3 defaults, `min.insync.replicas=2`, no unclean election);
3. every PVC is Bound and the smoke gate (`scripts/k8s/kafka-smoke.sh`, GATE A + GATE B) is green on the cluster;
4. the outbox is draining (pending events → 0, oldest age clear) and consumer lag is receding;
5. `agentflow-kafka-unclean-elections` never fired and under-replicated partitions are 0;
6. (scenario A) the drilled topics' ISR is back to 3 on every partition.

## Escalation

Escalate to platform engineering (do not improvise) when:

- a second broker is lost during scenario A, or the ISR does not rebuild within ~10 minutes;
- the namespace survives the B.2 finalizer strip;
- the operator itself is unrecoverable after a whole-cluster loss (CRDs gone, reinstall fails);
- clients keep failing authentication/TLS after the B.5 re-fetch (a credential or CA mismatch a restart does not clear);
- the smoke gate fails on a rebuilt cluster (the surface is not functionally whole).

## Honest limits

- **Measured on kind + `local-path` storage** (a test environment): the drill's timings are an accounting envelope for the demo surface (3 brokers, the committed topic/user catalogue), not a production SLA. Production storage (network disks), node topology and RBAC differ.
- **PVC snapshots and replication factors are not backups** (ADR-030 §12): they protect against pod/node loss, not logical corruption or deletion. The Git rebuild restores shape + identities, never data.
- **MirrorMaker2 / multi-cluster is rejected for the MVP**; a stated RPO/RTO requirement is the precondition for revisiting it.
- **No exactly-once promise** anywhere (invariant 3): every recovery path is at-least-once + idempotency; duplicates on the wire are absorbed by the inbox, never by a delivery guarantee.
- The 7-day retention window bounds broker-side replay; after a total-loss rebuild the window is empty by construction (see the honest boundary in the policy section).