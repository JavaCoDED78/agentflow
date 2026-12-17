# AgentFlow Kafka topics — the declared topic surface (S15-41)

The `KafkaTopic` CRs that provision the AgentFlow topic namespace on the
`agentflow-kafka` cluster. This directory is the GitOps half of the topic
catalogue; [`docs/architecture/kafka-topics.md`](../../../docs/architecture/kafka-topics.md)
(S06-02) is the semantic half — one row per topic with its purpose, partition
key, producer/consumer owners and retention policy. The mapping below is the
task deliverable "topic catalogue mapping": every CR traced to its catalogue
row, every value traced to its rule.

```text
infra/kafka/topics/
├── README.md              ← this file — the catalogue mapping + decisions
├── workflow-topics.yaml   ← the six workflow-event topics
├── document-topics.yaml   ← the two document-ingestion topics
└── dlq-topics.yaml        ← the eight per-topic DLQ topics (1:1 mirror)
```

Apply order (ADR-030 sequencing contract —
[`infra/kafka/operator/README.md`](../operator/README.md)): the CRDs and the
operator are Ready (stage 1), the node pools + `Kafka` CR are applied and the
cluster is Ready (stages 2/38–40), THEN these CRs (stage 3) — the Topic
Operator reconciles them into real Kafka topics **before any application
rollout** (the acceptance criterion "все используемые приложением topics
provisioned до rollout приложения"). The watched namespace is the cluster's
namespace (`agentflow-kafka`) — where these CRs live.

## The mapping — event topics

Source of truth for names/keys/owners: [`kafka-topics.md`](../../../docs/architecture/kafka-topics.md)
("The topics" + "Partition key" + "Consumer groups and owners"). The plan §7
table lists six topics; the catalogue is the evolved contract (S11-05 added
`run-resumed`/`run-rejected`) — eight declared topics. "Declared" is not
"produced": the application produces five of them today (`run-requested`,
`run-resumed`, `run-rejected`, `ingestion-requested`, `indexed`), while
`step-ready` / `run-cancelled` / `run-finished` are a declared surface with
no in-app producer, and no in-app Kafka consumer exists for the four
`agentflow.workflow.*` topics — the run journey is DB-polling driven
(S16-26 / S16-27; catalogue correction record).

| CR (`metadata.name`) | Topic (`spec.topicName`) | Partition key | Producer → consumer | Partitions |
|---|---|---|---|---|
| `agentflow-workflow-run-requested-v1` | `agentflow.workflow.run-requested.v1` | `tenantId:runId` | API/outbox → workflow execution worker | 3 |
| `agentflow-workflow-step-ready-v1` | `agentflow.workflow.step-ready.v1` | `tenantId:runId` | workflow engine → workflow execution worker — **declared surface**: no in-app producer or consumer today (`S16-26` / `S16-27`; [catalogue](../../../docs/architecture/kafka-topics.md)) | 3 |
| `agentflow-workflow-run-cancelled-v1` | `agentflow.workflow.run-cancelled.v1` | `tenantId:runId` | API/outbox → workflow execution worker — **declared surface**: no in-app producer or consumer today (`S16-26` / `S16-27`; [catalogue](../../../docs/architecture/kafka-topics.md)) | 3 |
| `agentflow-workflow-run-finished-v1` | `agentflow.workflow.run-finished.v1` | `tenantId:runId` | workflow execution worker → downstream — **declared surface**: no in-app producer or consumer today (`S16-26` / `S16-27`; [catalogue](../../../docs/architecture/kafka-topics.md)) | 3 |
| `agentflow-workflow-run-resumed-v1` | `agentflow.workflow.run-resumed.v1` | `tenantId:runId` | workflow execution worker (approval) → downstream | 3 |
| `agentflow-workflow-run-rejected-v1` | `agentflow.workflow.run-rejected.v1` | `tenantId:runId` | workflow execution worker (decision/expiry) → downstream | 3 |
| `agentflow-document-ingestion-requested-v1` | `agentflow.document.ingestion-requested.v1` | `tenantId:documentId` | API/outbox → ingestion worker | 3 |
| `agentflow-document-indexed-v1` | `agentflow.document.indexed.v1` | `tenantId:documentId` | ingestion worker → downstream | 3 |

All eight are owned by the `messaging` module (the catalogue's owner rule —
envelope, topic namespace, versioning, publisher, consumer, DLQ). Partition
keys are a **producer-side** convention (the outbox `event_key`); a topic does
not store its key — the key column above is the catalogue mapping the gate and
reviewers check against, not a CR field.

## The mapping — DLQ topics

One `.dlq` counterpart per catalogue topic (the 1:1 mirror rule — the
catalogue routes permanent/malformed messages to a **per-topic** dead letter,
S06-11; ADR-030 §8 commits the DLQ topics as bounded, investigation-only
surface). The uniform mirror needs no per-topic exclusion decisions.

| CR (`metadata.name`) | Topic (`spec.topicName`) | Partitions | Retention |
|---|---|---|---|
| `agentflow-workflow-run-requested-v1-dlq` | `agentflow.workflow.run-requested.v1.dlq` | 1 | 30 days / 128 MiB |
| `agentflow-workflow-step-ready-v1-dlq` | `agentflow.workflow.step-ready.v1.dlq` | 1 | 30 days / 128 MiB |
| `agentflow-workflow-run-cancelled-v1-dlq` | `agentflow.workflow.run-cancelled.v1.dlq` | 1 | 30 days / 128 MiB |
| `agentflow-workflow-run-finished-v1-dlq` | `agentflow.workflow.run-finished.v1.dlq` | 1 | 30 days / 128 MiB |
| `agentflow-workflow-run-resumed-v1-dlq` | `agentflow.workflow.run-resumed.v1.dlq` | 1 | 30 days / 128 MiB |
| `agentflow-workflow-run-rejected-v1-dlq` | `agentflow.workflow.run-rejected.v1.dlq` | 1 | 30 days / 128 MiB |
| `agentflow-document-ingestion-requested-v1-dlq` | `agentflow.document.ingestion-requested.v1.dlq` | 1 | 30 days / 128 MiB |
| `agentflow-document-indexed-v1-dlq` | `agentflow.document.indexed.v1.dlq` | 1 | 30 days / 128 MiB |

**What a DLQ topic is not:** not a retry queue. Retention is bounded by time
AND bytes (30 days / 128 MiB) — evidence expires by design, and draining or
reprocessing is an explicit operator action (`docs/runbooks/kafka-operations.md`
— planned with S15-53), never automatic. **Not public:** the cluster exposes one internal TLS listener
(S15-38); the access restriction landed with S15-42 (KafkaUser ACLs — no
runtime identity holds DLQ access, the operations identity is the bounded
investigation scope). **Current disposition path:**
the database `dlq_messages` table (S06-11, S12-10) stores a pointer
(`event_id`) to the original event, never the payload inline; no runtime
producer publishes to these topics today, and auto topic creation is disabled
cluster-wide, so an undeclared write can never materialise a topic.

## Per-topic configuration and where each value comes from

Every CR in this directory pins exactly four config keys — the gate rejects
anything else:

| Key | Event topics | DLQ topics | Rule / source |
|---|---|---|---|
| `partitions` | 3 | 1 | Catalogue: dev/local `1`–`3`, MVP `3`–`6` — `3` is the intersection (plan §7: "Для MVP достаточно 3–6 partitions локально"). DLQ: dead letters are rare and investigation-only; one partition preserves any per-key order trivially. A partition-count change requires the catalogue + manifest + gate update in the same PR, after a key-ordering assessment (the gate rejects an undocumented change). |
| `retention.ms` | 604800000 (7 days) | 2592000000 (30 days) | Catalogue retention table: workflow/document topics — bounded window, e.g. 7 days (consumer catch-up + ordered replay); DLQ — longer window, e.g. 30 days, drained by an operator. |
| `retention.bytes` | 536870912 (512 MiB) | 134217728 (128 MiB) | The storage headroom rule ([`../cluster/storage/README.md`](../cluster/storage/README.md)): the per-broker log volume must stay below ~70% of the PVC at full retention. Time-only retention cannot be sized against a fixed volume without traffic guesses; the byte cap makes the bound arithmetic (below). |
| `cleanup.policy` | `delete` | `delete` | An event log and an evidence log — never a compacted key-value store (catalogue: "an event-log, not a compacted key-value store"). Kafka's default; pinned explicitly. |
| `max.message.bytes` | 262144 (256 KiB) | 262144 (256 KiB) | The bounded JSON envelope is KB-scale — no secrets, full prompts, full documents or API keys (plan §7, invariants 7/8; the payload is a typed field allowlist). 256 KiB is ~100–250x a typical record, 4x tighter than the broker `message.max.bytes` (1 MiB — `../cluster/kafka.yaml`) and far below `replica.fetch.max.bytes` (broker default 1 MiB), so replication never fetches a record the topic would not accept. |

**Deliberately absent — replication factor and min ISR.** `spec.replicas` and
`spec.config.min.insync.replicas` are NOT set on any CR:

- The pinned 1.3.1 CRD documents the inheritance: "When absent this will
  default to the broker configuration for `default.replication.factor`"
  (same for `partitions`, which IS pinned here for sizing reasons).
- The profile split (S15-40, ADR-030 §9) lives in the broker config: local
  baseline RF/min-ISR `1/1`, HA overlay `3/2`. A topic-level pin would bake a
  profile-specific value into a profile-agnostic manifest — `min.insync.replicas: 2`
  would break every acks=all write on the single-node local profile (an RF-1
  topic's ISR can never exceed 1), and `replicas: 1` would silently
  under-replicate the HA profiles.
- The gate enforces both absences (a planted `spec.replicas` or a planted
  `min.insync.replicas` fails CI).

HA inheritance note: the local profile is verified live (the S15-41 drill
describes the created topics); the HA-profile inheritance (RF 3 / min ISR 2 on
these CRs) follows the same broker-config mechanism the S15-40 drill verified
with an explicit topic config, and is re-verified when an HA profile is drilled.

## Storage headroom arithmetic (the ~70% rule)

Worst case at full retention — every event topic at its byte cap, every DLQ at
its cap: `8 × 512 MiB + 8 × 128 MiB = 4 GiB + 1 GiB = 5 GiB` of topic data per
broker replica.

| Profile | Broker PVC | 70% budget | Topic data worst case | Fits |
|---|---|---|---|---|
| `local` (1 broker, RF 1) | 10 Gi | 7 Gi | 5 Gi | yes |
| `ha-test` (3 brokers, RF 3 — every broker holds every replica) | 10 Gi | 7 Gi | 5 Gi | yes |
| `prod-like` (3 dedicated brokers, RF 3) | 50 Gi | 35 Gi | 5 Gi | yes |

Internal topics (`__consumer_offsets` — RF per the baseline/overlay, and the
transaction state log when used) are broker-managed, carry only offsets and
commit markers, and sit outside the declared surface; their replication factor
is verified separately in the drill (the task's "проверить внутренние Kafka
topics и их replication factor отдельно").

## No automatic topic creation

`auto.create.topics.enable: false` is pinned in the `Kafka` CR
(`../cluster/kafka.yaml`, shared safety keys — correct for every profile).
Consequences, verified in the drill:

- A runtime producer referencing an undeclared topic fails (no metadata-driven
  auto-creation) and the topic never appears in `kafka-topics --list` — the
  task's "не создавать topic автоматически из runtime producer".
- The Topic Operator is unaffected: it creates topics through explicit admin
  `createTopics` calls from these CRs (declarations, not auto-creation).
- An ad-hoc undeclared topic can never materialise from a typo'd producer
  config — a silent new topic with a stranded consumer (catalogue failure mode
  "One name") is impossible by construction.

## Verify

```bash
# The gate — catalogue coverage, CR shape, config values, cross-file consistency,
# planted-tampering self-tests (exit 0 pass / 1 fail / 2 tooling).
bash scripts/check-kafka-topics.sh

# Server-side validation against the pinned 1.3.1 CRDs (cluster required):
kubectl apply --dry-run=server -f infra/kafka/topics/

# Apply (after the cluster is Ready) and watch the Topic Operator reconcile:
kubectl apply -f infra/kafka/topics/
kubectl -n agentflow-kafka get kafkatopic
kubectl -n agentflow-kafka describe kafkatopic agentflow-workflow-run-requested-v1

# Re-apply is idempotent — the Topic Operator reconciles to the same state;
# an unexpected policy change after a no-op re-apply is a gate/reconcile defect.
```

The live verification record (Topic Operator created all 16 CRs,
`kafka-topics --describe` matches these manifests, a TLS producer/consumer
round trip with `acks=all`, the undeclared-topic negative check, internal
topics RF, re-apply idempotence) is in the S15-41 devlog section
([`docs/devlog/sprint-15-containers-helm-kubernetes-gitops.md`](../../../docs/devlog/sprint-15-containers-helm-kubernetes-gitops.md)).

## Related

- [`docs/architecture/kafka-topics.md`](../../../docs/architecture/kafka-topics.md) — the semantic catalogue (names, keys, owners, retention policy).
- [`docs/architecture/kafka-kubernetes.md`](../../../docs/architecture/kafka-kubernetes.md) §6 — topics/users/durability policy on Kubernetes.
- [`../cluster/README.md`](../cluster/README.md) — the cluster stage (node pools, `Kafka` CR, durability overlay).
- [`../cluster/storage/README.md`](../cluster/storage/README.md) — the capacity envelope and the ~70% headroom rule.
- [`../operator/README.md`](../operator/README.md) — the operator install surface and the stage sequencing contract.
- ADR-030 §8 (topic namespace, DLQ topics), §9 (durability split).
- `scripts/check-kafka-topics.sh` + CI `kafka-topics-gate` — the gate.