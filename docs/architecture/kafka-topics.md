# Kafka Topics — AgentFlow

> **Status:** Accepted
> **Owner:** `messaging` (owner of the `agentflow.*` topic namespace, the envelope,
> topic/versioning, the publisher/consumer, and the DLQ) — with one consuming
> module per topic
> **Task:** `S06-02`
> **Upstream reference:** `AGENTFLOW_ARCHITECTURE_AND_PLAN.md` (§7 Kafka topics and
> event contracts; §8.1 `outbox_events`/`inbox_messages`) · `docs/domain-glossary.md`
> (§6 Events and messaging; canonical topic names) · `docs/architecture/module-map.md`
> (owners, dependency direction) · `docs/architecture/module-api.md` (the `messaging`
> public API: `EventEnvelope`, `EventKey`, `TopicName`/`EventType`) ·
> `docs/adr/ADR-002`, `ADR-003`, `ADR-004` (PostgreSQL source of truth; at-least-once
> + idempotency; transactional outbox) · `contracts/events/json-schema/envelope-v1.json`
> (the envelope every record carries) · root `AGENTS.md` (invariants 1, 3, 7, 9)
> **Purpose:** the canonical catalogue of the AgentFlow Kafka topics — one row per
> topic with its purpose, partition key, consumer owner, retention and partition
> count — so a producer, a consumer, a reviewer, and CI all agree on the *same*
> name, key and semantics. It is the human counterpart to the machine-readable event
> contract family in [`contracts/events/`](../../contracts/events/) and the event
> envelope schema (`S06-01`).

---

## Why a topic catalogue

The durable engine survives a crash between the PostgreSQL commit and the Kafka
publish (`S06-05`…`S06-08`), and every worker re-checks ownership against
PostgreSQL. For that to work, a message that lands on a topic must mean the *same*
thing to the producer that wrote it to the outbox, the publisher that forwarded it,
the consumer that applied it to its `inbox`, and the test that checks the contract:

1. **One name.** A topic is `agentflow.<domain>.<event>.v<N>` everywhere — in the
   outbox row (`outbox_events.topic`), the envelope `eventType`, the producer config
   and the consumer config. A typo that publishes to a differently-named topic is a
   silent new topic with a stranded consumer.
2. **One key.** The partition key decides which partition (and therefore which
   single consumer in a group) a record goes to, and — for an ordered aggregate —
   guarantees that all records of that aggregate hit the *same* partition.
3. **One owner.** Exactly one module owns the topic's contract and, per topic, one
   module owns consuming it. Nobody invents a consumer for an undocumented topic.
4. **One guarantee.** Delivery is **at-least-once with idempotency** (`ADR-003`);
   exactly-once is **never** promised between PostgreSQL and Kafka.

This document is the single source of truth for topics. `module-map.md` says *who
owns* each table and rule; this document extends that to the cross-process (Kafka)
boundary — *who produces, who consumes, and on what key*.

---

## The topics

Eight topics today, all owned by the `messaging` module (envelope + topic namespace).
The consumer column names the module whose worker consumes the topic — with one
honest caveat (`S16-26`): for the four `agentflow.workflow.*` topics
(`run-requested` / `step-ready` / `run-cancelled` / `run-finished`) no in-app Kafka
consumer exists today; the run journey is driven by DB polling and the topic surface
is declared/provisioned (see the consumer-groups note below). The producer column
names the module that publishes it through the outbox (`ADR-004`) — with the mirror
caveat (`S16-27`): for `step-ready` / `run-cancelled` / `run-finished` no in-app
producer exists today; the outbox carries only `run-requested` / `run-resumed` /
`run-rejected` plus the ingestion leg, and those three are a declared surface (see
the correction record below). Every catalogue topic has exactly one `.dlq`
counterpart — the DLQ mirror below.

| Topic (name · `vN`) | Aggregate | Partition key | Producer → Consumer | Purpose |
|---|---|---|---|---|
| `agentflow.workflow.run-requested.v1` | `workflow_run` (`runId`) | `tenantId:runId` | API/outbox → **no in-app consumer** — the run journey is DB-polling driven; declared/provisioned surface (consumer-groups note) | A new run has been created and committed to PostgreSQL; it is ready to be scheduled (`S06-05`). |
| `agentflow.workflow.step-ready.v1` | `workflow_run` (`runId`) | `tenantId:runId` | workflow engine → **no in-app consumer** — the run journey is DB-polling driven; declared/provisioned surface (consumer-groups note); **no in-app producer** — declared surface (`S16-27`; [`ADR-033`](../adr/ADR-033-single-trace-continuity.md), [S16-21 plan](../superpowers/plans/2026-12-14-s16-21-single-trace-continuity.md)) | The next step of a run is ready to execute. |
| `agentflow.workflow.run-cancelled.v1` | `workflow_run` (`runId`) | `tenantId:runId` | API/outbox → **no in-app consumer** — the run journey is DB-polling driven; declared/provisioned surface (consumer-groups note); **no in-app producer** — declared surface (`S16-27`; [`ADR-033`](../adr/ADR-033-single-trace-continuity.md), [S16-21 plan](../superpowers/plans/2026-12-14-s16-21-single-trace-continuity.md)) | A run cancellation was requested and committed; the run must stop on a safe boundary. |
| `agentflow.workflow.run-finished.v1` | `workflow_run` (`runId`) | `tenantId:runId` | workflow execution worker → **no in-app consumer** — the run journey is DB-polling driven; declared/provisioned surface (consumer-groups note); **no in-app producer** — declared surface (`S16-27`; [`ADR-033`](../adr/ADR-033-single-trace-continuity.md), [S16-21 plan](../superpowers/plans/2026-12-14-s16-21-single-trace-continuity.md)) | A run reached a terminal state (`SUCCEEDED` / `FAILED`), including an ambiguous external-call outcome. |
| `agentflow.workflow.run-resumed.v1` | `workflow_run` (`runId`) | `tenantId:runId` | workflow execution worker (approval decision) → downstream | A human approved a `HUMAN_APPROVAL` gate; the run left `WAITING_FOR_APPROVAL` and continues (`S11-05`). |
| `agentflow.workflow.run-rejected.v1` | `workflow_run` (`runId`) | `tenantId:runId` | workflow execution worker (approval decision / expiry sweep) → downstream | A human rejected or an approval expired at a `HUMAN_APPROVAL` gate; the run and the gated step failed without the side effect ever executing (`S11-05`). The payload `cause` is `REJECTED` or `EXPIRED`. |
| `agentflow.document.ingestion-requested.v1` | `document` (`documentId`) | `tenantId:documentId` | API/outbox → **ingestion** worker | A document is committed and ready to be extracted → chunked → embedded → indexed (`S06-05`). |
| `agentflow.document.indexed.v1` | `document` (`documentId`) | `tenantId:documentId` | **ingestion** worker → downstream (workflow execution / API) | A document finished ingestion and is ready for tenant-scoped search. |

> **Naming.** `kebab-case` domain + event, versioned with `.v<N>` — e.g.
> `agentflow.workflow.run-requested.v1` (see the naming table in
> `engineering-conventions.md`). A breaking change to a topic's key or payload
> creates a **new major version** (`...v2`), never an in-place change
> (`contracts/AGENTS.md`). New event types are additive.

### DLQ topics — the 1:1 mirror (S06-11, S15-41)

Every catalogue topic has exactly one dead-letter counterpart, named
`<topic>.dlq` — the uniform mirror rule (the "Retry + DLQ" policy below routes
permanent/malformed messages to a **per-topic** dead letter; ADR-030 §8
commits the DLQ topics as bounded, investigation-only surface):

| Source topic | DLQ topic |
|---|---|
| `agentflow.workflow.run-requested.v1` | `agentflow.workflow.run-requested.v1.dlq` |
| `agentflow.workflow.step-ready.v1` | `agentflow.workflow.step-ready.v1.dlq` |
| `agentflow.workflow.run-cancelled.v1` | `agentflow.workflow.run-cancelled.v1.dlq` |
| `agentflow.workflow.run-finished.v1` | `agentflow.workflow.run-finished.v1.dlq` |
| `agentflow.workflow.run-resumed.v1` | `agentflow.workflow.run-resumed.v1.dlq` |
| `agentflow.workflow.run-rejected.v1` | `agentflow.workflow.run-rejected.v1.dlq` |
| `agentflow.document.ingestion-requested.v1` | `agentflow.document.ingestion-requested.v1.dlq` |
| `agentflow.document.indexed.v1` | `agentflow.document.indexed.v1.dlq` |

What a DLQ topic is **not**: not a retry queue. Its retention is bounded by
time AND bytes (30 days / 128 MiB — the table below), evidence expires by
design, and draining/reprocessing is an explicit operator action, never
automatic (the disposition path is below; reading `.dlq` topic contents is the
operations identity's bounded investigation scope —
[`kafka-operations.md`](../runbooks/kafka-operations.md), S15-53). What it is **not**
either: public — the cluster exposes one internal TLS listener (S15-38), and
the access restriction is real with S15-42 (KafkaUser ACLs pinned by
`scripts/check-kafka-users.sh`: no runtime identity holds any ACL on the
`.dlq` topics — the operations identity is the bounded investigation scope,
`Read`+`Describe` on the `agentflow.` prefix; matrix:
`docs/architecture/kafka-kubernetes.md` §5). The **current disposition path** is the
database `dlq_messages` table (S06-11, S12-10 — a pointer (`event_id`) to the
original event, never the payload inline); no runtime producer publishes to
the `.dlq` topics today, and auto topic creation is disabled cluster-wide
(`auto.create.topics.enable: false` in the `Kafka` CR), so an undeclared write
can never materialise a topic.

### Smoke / diagnostic topic (S15-48)

One **test topic** sits outside the business event surface — a bounded probe,
not a domain event:

| Topic | Partitions | Producer → Consumer | Purpose |
|---|---|---|---|
| `agentflow.smoke.correlation.v1` | 1 | smoke Job → smoke Job (round-trip) | The Kubernetes smoke Job ([`infra/kafka/smoke/job.yaml`](../../infra/kafka/smoke/job.yaml)) publishes a unique correlation marker and reads it back, proving on a clean cluster that the broker's TLS+SASL listener, the restricted `agentflow-smoke` identity's ACLs and the broker quorum work together (`scripts/k8s/kafka-smoke.sh`). |

It is deliberately **not** part of the business contract:

- **No `.dlq` mirror** — a failed smoke marker is not domain data; the Job fails
  loudly rather than routing a dead letter.
- **1 partition** — a correlation round-trip has no key-ordering requirement.
- **Short retention** (1 day / 64 MiB) — stale markers expire on their own, and
  every marker carries a unique correlation id, so a stale marker can never be
  mistaken for the current run's.
- Its **only** producer and consumer is the `agentflow-smoke` identity, holding
  a literal ACL on this topic (`Write`+`Read`+`Describe`) and on its own
  consumer group `agentflow.smoke` (`Read`) — no runtime identity holds any ACL
  here, and the Job never reads a production topic.

---

## Declared surface — the KafkaTopic CRs (S15-41)

The topics above are provisioned on the Kubernetes cluster **only** as
declared `KafkaTopic` CRs in [`infra/kafka/topics/`](../../infra/kafka/topics/)
(README there carries the full catalogue mapping: CR ↔ row, key, owner, every
pinned value and its rule). The contract this creates:

- **Provisioned before the app rollout.** The GitOps stage applies the CRs
  after the cluster is Ready and before any application workload (ADR-030
  sequencing; `infra/kafka/operator/README.md`). "Все используемые
  приложением topics provisioned до rollout приложения" holds by construction.
- **No automatic topic creation.** `auto.create.topics.enable: false` in the
  `Kafka` CR — a runtime producer referencing an undeclared topic fails
  instead of silently creating a new topic with a stranded consumer (failure
  mode "One name" above). The Topic Operator creates topics through explicit
  admin calls from the CRs — declarations, not auto-creation.
- **Pinned sizing.** Partitions: event topics `3` (the intersection of the
  catalogue's dev/local `1`–`3` and MVP `3`–`6` ranges), DLQ topics `1`
  (investigation-only). A partition-count change requires this document + the
  manifest + `scripts/check-kafka-topics.sh` in the same PR, after a
  key-ordering assessment — the gate rejects an undocumented change.
- **RF / min ISR inherit the profile.** `spec.replicas` and a per-topic
  `min.insync.replicas` are deliberately absent on every CR: the replication
  factor follows the profile broker config `default.replication.factor`
  (`local` 1 / HA overlay 3 — S15-40, ADR-030 §9; the pinned 1.3.1 CRD
  documents the inheritance), and min ISR follows the broker value (local 1 /
  HA 2). A topic-level pin would bake a profile-specific value into a
  profile-agnostic manifest.
- **Gate-enforced.** `scripts/check-kafka-topics.sh` (CI `kafka-topics-gate`)
  checks catalogue coverage (one CR per topic + the 1:1 DLQ mirror, no
  extras), the CR shape and labels, the pinned config values, the
  cross-file `auto.create.topics.enable: false` and the per-topic cap below
  the broker cap, plus planted-tampering self-tests.
- **Internal topics are separate.** `__consumer_offsets` and the transaction
  state log are broker-managed (their replication follows the same baseline /
  overlay) and sit outside the declared surface; their replication factor is
  verified separately in the cluster drills.

---

## Partition key (stable aggregate key)

The partition key is `tenantId:<aggregateId>` — a **stable aggregate key**: the
aggregate and its id do not change for the life of the aggregate.

| Aggregate | Key | Applied to |
|---|---|---|
| `workflow_run` | `tenantId:runId` | `run-requested`, `step-ready`, `run-cancelled`, `run-finished` |
| `document` | `tenantId:documentId` | `ingestion-requested`, `indexed` |

Consequences:

- **Per-aggregate ordering.** All state events of one **run** hash to the same
  partition, so they are seen by one consumer in one group and arrive in order —
  `run-requested → step-ready → … → run-finished`. The key is stable because `runId`
  is fixed when the run is created (`outbox_events.event_key = tenantId:runId`), so a
  re-published or retried record of the same run still lands in the same partition.
- **Not per-tenant.** The key orders a **run**, not a tenant. A tenant with many runs
  is intentionally spread across partitions for parallelism — one tenant does not
  monopolise one partition (`AGENTFLOW_ARCHITECTURE_AND_PLAN.md` §7).
- **Tenant isolation travels with the key**, but the key is **not** authorization.
  The consumer still re-checks `(tenantId, resourceId)` against PostgreSQL before it
  applies anything (invariant 1); the envelope `tenantId` is routing/correlation only.

The `EventKey` public type (`messaging`) carries `tenantId:<aggregateId>`; the
outbox row stores the same value in `outbox_events.event_key` so a re-published
record is idempotent and re-routable (`ADR-003`).

---

## Consumer groups and owners

Each independent consumer runs in its own group; Kafka delivers a record to only one
member of a group, and a committed offset is per-group.

| Consumer group | Consumes | Owning module | Re-checks ownership against PostgreSQL |
|---|---|---|---|
| `agentflow.workflow-worker` (group ACL trimmed by S16-28 — no in-app consumer; the topics remain a declared surface) | declared/provisioned surface — **no in-app consumer**: `run-requested`, `step-ready`, `run-cancelled`, `run-finished`; the run journey is DB-polling driven (`WorkflowWorker.pollOnce` → `findClaimableRuns`, gate `agentflow.worker.loop-enabled`) | `workflowexecution` (the worker role) | n/a — no runtime consumer |
| `agentflow.ingestion-worker` | `ingestion-requested` | `ingestion` (the worker role) | yes |
| `agentflow.run-await` / API poller | `indexed` (downstream) | `workflowexecution` / API | yes |
| `agentflow.dlq` (S06-11) | per-topic dead letters | `messaging` (`DlqService`) | n/a — investigation only |

Notes:

- No in-app Kafka consumer applies `run-requested`/`step-ready`: the run/step state
  machine advances on the worker's DB poll (`WorkflowWorker.pollOnce` →
  `findClaimableRuns`, gate `agentflow.worker.loop-enabled`) through the single
  transition service (`S05-11`); the domain events are recorded in `workflow_events`,
  and the outbox carries `run-requested`/`run-resumed`/`run-rejected` plus the
  ingestion leg (`ingestion-requested`/`indexed`).
- `run-finished` and `indexed` are **downstream** triggers: a step awaiting a document,
  or a client polling document status, reacts to them. They carry no side effect of
  their own — the consumer performs its own tenant-scoped work. Caveat (`S16-26`):
  `run-finished` has no in-app consumer today — a declared/provisioned surface (the run
  journey is DB-polling driven).
- **Correction record (`S16-26`, 2026-12-16).** The `agentflow.workflow-worker` row above
  is a **declared/provisioned surface, not a runtime consumer**: the table-vs-code
  divergence was real and is corrected here — the table now matches the code. The group
  identity is provisioned on the ACL surface (`kafka-kubernetes.md` §5,
  `infra/kafka/users/`) ahead of any consumer implementation. The DB-polling drive model
  is a confirmed decision, not an oversight: S16-21 Option A keeps the worker DB-polling
  and never converts it to a Kafka consumer
  ([S16-21 plan](../superpowers/plans/2026-12-14-s16-21-single-trace-continuity.md),
  [`ADR-033`](../adr/ADR-033-single-trace-continuity.md)); the live proof is the S16-06
  spike — the failure run reached terminal state while the delivery span showed
  publish-only Kafka activity and the pickup timing aligned with the poll cycle, not event
  arrival ([spike report §9.2](../superpowers/plans/2026-12-14-s16-06-spike-report.md),
  [S16-06 plan §4.2](../superpowers/plans/2026-12-14-s16-06-tracing-walkthrough.md)). The
  workflow topics are exercised only by IT test consumers, and those exercise
  `run-requested` only. **Update (`S16-28`, 2026-12-17):** the ACL-surface
  sentence above is historical — S16-28 trimmed the identity's unused Read
  rules and its group Read rule (least privilege, ADR-030 §7; ADR-033
  rejected the Kafka-consumer option, so no sanctioned consumer path existed).
  The topics remain a declared KafkaTopic surface (untouched); re-adding an
  ACL consumer is one reviewed PR landing the rules + the gate pin + the
  matrix row together. **Update (`S16-27`, 2026-12-17):** the producer side of
  the same divergence is corrected here — the Producer column named producers
  that do not exist in code: nothing under `apps/agentflow-app/src` enqueues
  `step-ready` / `run-cancelled` / `run-finished` (the outbox carries
  `run-requested` / `run-resumed` / `run-rejected` plus the ingestion leg; the
  cancel endpoint transitions the DB without enqueueing). Those three rows are
  now marked a declared surface — no in-app producer today; the DB-polling
  decision stands and the revisit stays event-driven-worker territory
  ([`ADR-033`](../adr/ADR-033-single-trace-continuity.md),
  [S16-21 plan](../superpowers/plans/2026-12-14-s16-21-single-trace-continuity.md)).
  The mirror surfaces (`events/README.md`, `module-api.md`, `infra/kafka/topics/`)
  carry the same marking.
- **Workers are a separate runtime role from the API.** The API pods never consume
  worker topics (`infra` / deployment rule); the worker Deployment is scaled
  independently.
- The `messaging` module owns every `agentflow.*` topic's contract (envelope, key,
  versioning, publisher, consumer, DLQ) — no other module publishes or consumes a
  topic directly.
- **Broker-side ACL scoping landed with S15-42:** each runtime identity may read
  only its own consumer group — the pinned matrix lives in
  [`kafka-kubernetes.md`](./kafka-kubernetes.md) §5 (`infra/kafka/users/`, gate
  `scripts/check-kafka-users.sh`). The `agentflow.run-await` / API poller and
  `agentflow.dlq` rows above are logical/investigation surfaces with no runtime
  Kafka consumer (the API never consumes; `DlqService` is the `dlq_messages` DB
  path) — no runtime identity holds an ACL for them; DLQ investigation goes
  through the operations identity.

---

## Delivery and idempotency (the reason the topics exist)

The topics exist to carry the boundary that the durable engine closes (`S06-05`…`S06-12`,
`ADR-003`):

- **Transactional outbox.** A run/step state change and its `outbox_events` row are
  written in **one transaction**; the publisher polls `outbox_events` and publishes —
  it never writes the row and publishes later. Publish is **idempotent by `event_id`**
  (`outbox_events.event_id`), so a publisher restart after a crash is safe. The poll loop
  has a production driver (`messaging.worker.OutboxPublisherLifecycle`, S06-07): a
  daemon `SmartLifecycle` gated by `agentflow.kafka.producer.enabled` +
  `agentflow.database.enabled` (both off by default) that calls the publisher every
  `agentflow.outbox.publisher.poll-interval-ms` (default 1 s, floor 100 ms, oldest-first
  bounded batches of `batch-size`); a failing pass is logged and swallowed so the loop
  survives, and shutdown is a stop flag plus a bounded join. Without a role enabling both
  gates, nothing polls — the rows simply accumulate (PostgreSQL is the source of truth).
- **Reliable producer (S06-09).** The outbound adapter
  (`com.example.agentflow.messaging.worker.KafkaMessageDeliverer`) builds its client from
  `KafkaProducerProps`. `acks=all` means the broker confirms only once every
  in-sync replica holds the record, so a row is marked `SENT` only on a durable send. A send
  that does not confirm within `delivery-timeout-seconds` is **ambiguous** (the broker may or
  may not hold the envelope): it is re-published at a bounded-backoff instant, never treated as
  delivered — a duplicate, never a loss. `retries`/`retry-backoff-ms` bound the producer's own
  request-fault retries; `batch-size`/`linger-ms`/`buffer-memory` bound batching so a poll never
  buffers unbounded work. The producer is disabled by default (the skeleton boots without Kafka)
  and enabled in the `local`/`kubernetes` profiles; Kafka transactions are deliberately **not**
  used as the end-to-end safety net — delivery is at-least-once, and correctness comes from the
  outbox (`ADR-004`) plus inbox dedup (`S06-10`), never from exactly-once Kafka.
- **Ack-bound publish (S06-08).** The publisher records the row as delivered — and stamps
  `published_at` — only when the broker **confirms** the envelope; an **ambiguous** broker
  outcome (a timeout or missing producer confirmation) is re-published at a bounded-backoff
  instant, so a re-publish can duplicate a delivered envelope (inbox-deduped, `S06-10`) but
  never loses it. A publisher that crashes after claiming a row but before recording the
  outcome leaves it `CLAIMED`; the poll re-selects a **stale** claim (older than
  `claim-timeout-seconds`) and re-publishes it. No row is ever marked published or deleted
  before the broker confirms (invariant 6).
- **At-least-once, never exactly-once.** A crash between the PostgreSQL commit and the
  broker `ack` can re-deliver a record. Consumers **deduplicate** with
  `(consumer_name, event_id)` in `inbox_messages`, written in the **same transaction**
  as the business change (`S06-10`), so a duplicate changes business state only once.
- **Ack only after durable commit.** The consumer commits the Kafka offset only after
  the inbox dedup + business change commit. No ack gap means no lost or double work.
- **Ambiguous external calls are honest.** A step that calls a model/tool and crashes
  before recording the outcome may be retried; the attempt and its ambiguous outcome are
  marked in usage/history (`ADR-003`, invariant 6). `run-finished` therefore records
  success *and* ambiguous/failed completion.
- **Retry + DLQ.** Transient faults retry with bounded backoff; permanent/malformed
  messages go to a per-topic DLQ for investigation, **not** unbounded retry (`S06-11`).
  The DLQ record (`dlq_messages`) carries the disposition (`RETRY` / `DEAD_LETTER`) plus
  `error_class` (`PERMANENT` / `TRANSIENT`, `S12-10`) — the failure's classification recorded
  alongside the disposition — and stores a **pointer** (`event_id`) to the original event
  rather than the payload inline, so the investigation view never discloses the payload
  (`S12-10`, invariants 7/8/9).

The per-run partition key supports this: because a run's records stay ordered in one
partition, a duplicate `step-ready` arrives behind the original and is dropped by the
inbox dedup before the step re-executes.

---

## Retention and partitioning

Retention and partition count are **topic-level configuration set by the owning
module (`messaging`)**, sized for consumer catch-up, replay and DLQ investigation —
**never guessed**. The concrete values are configuration, not code, and change with a
PR that updates this document.

| Concern | Default policy (tunable) | Reason |
|---|---|---|
| **Partitions — dev / local** | `1`–`3`, replication factor `1` (single-node KRaft) | enough to exercise key-based routing without over-provisioning; the S01-14 compose acceptance smoke used `--partitions 1`. |
| **Partitions — MVP** | `3`–`6` | the plan's MVP target (§7); a small non-zero count so partition key behaviour is real. |
| **Partitions — production** | derived from a load test + distribution keys (not hard-coded) | distribution is by `tenantId:runId` / `tenantId:documentId`; the count follows measured throughput and even-ness. |
| **Retention — workflow & document topics** | bounded window, e.g. `7 days` (default) — declared as `retention.ms: 604800000` + a `512 MiB` byte cap on every event CR | long enough for a consumer to catch up after an outage and for ordered replay of a run; an event-log, not a compacted key-value store. The byte cap keeps the per-broker log volume inside the ~70% storage headroom at full retention (`infra/kafka/topics/README.md`). |
| **Retention — DLQ topics** | longer window, e.g. `30 days` (default), drained by an operator — declared as `retention.ms: 2592000000` + a `128 MiB` byte cap on every `.dlq` CR | messages are evidence for investigation, not to be reprocessed by default. Bounded by time AND bytes — a DLQ topic can never become an infinite retry queue. |

The per-run ordering guarantee raises the retention floor: retention must cover the
worst-case consumer catch-up window, or a restarted consumer could replay an event
outside the window it was designed for. `run-requested`/`step-ready`/`run-cancelled`
share a run's partition and a run's retention window.

---

## Envelope identity

Every record on these topics carries the same envelope
([`contracts/events/json-schema/envelope-v1.json`](../../contracts/events/json-schema/envelope-v1.json),
`S06-01`): `eventId`, `eventType`, `schemaVersion`, `occurredAt`, `tenantId`,
`aggregateType`, `aggregateId`, `correlationId`, `causationId`, `payload`.

- `eventType` + `aggregateId` identify *which* topic and *which* aggregate instance the
  record belongs to; `eventId` is the idempotency/dedup key across outbox and inbox.
- The `payload` is a typed object with a redacted field allowlist (defined per event,
  `S06-16`).

**No secret, full prompt, full document, API key or access token** in a payload or the
headers by default (`AGENTS.md` invariant 8). Correlation / trace context
(`traceparent`, correlation id, causation id) travels in the **headers**, and message
size is bounded (`AGENTFLOW_ARCHITECTURE_AND_PLAN.md` §7). `tenantId` in the envelope
is routing/correlation only — never an authorization source (invariant 1).

---

## Trace context propagation

Every event out of the outbox now carries the W3C trace-context header end to end, so a trace view shows the API request → outbox publish → worker processing as one trace (`S13-10`). The trace is carried in the record's `traceparent` header — read from the `headers` JSON the producer wrote into the outbox row — never in the envelope `payload` (which stays payload-only, redacted, and bounded) and never in the headers as a secret. Correlation and causation ids travel in the headers too (the producer re-asserts them at publish time), and each leg records them as span attributes.

- **Producer (`KafkaMessageDeliverer`).** The outbox append path (`OutboxService#enqueue`) is the one place a new event enters the pipeline: it threads the active span's W3C `traceparent` into the event's `headers` JSON when the producer did not set one (the HTTP create-run path threads the request traceparent explicitly; every other traced enqueue gets it automatically — e.g. the ingestion worker's `indexed` event queued from its own span). The publish itself runs inside a `KafkaMessageDeliverer#deliver` span parented on that `traceparent` and attributed `correlation_id` / `causation_id` when present; the record carries the headers verbatim — never a secret / never `tenantId`.
- **Consumer (`DocumentIndexingWorker`, and the other workers).** Each `handle()` runs inside a span (e.g. `DocumentIndexingWorker#handle`) parented on the record's `traceparent` header — the context the producer wrote — never on the consumer's own poll, which groups unrelated work. The span is closed in a `finally` block and records `correlation_id` / `causation_id` as attributes.
- **The boundary rules.** An explicit `traceparent` in the event's `headers` always wins (the HTTP create-run path always supplies one); a blank payload yields the threaded traceparent; a corrupt payload is left untouched (the deliverer warns and drops it, never silently replaced); a `traceparent` the producer cannot parse is detected and logged, never silently overwritten. Both legs are built on the one shared `MessagingTracing` builder (`messaging.application`) — the same cross-cutting tracer the `observability` module documents (`S13-01`) — never a bespoke per-class propagation scheme, and tenant / run / document ids never appear as span attributes (invariant 9).

---

## Monitoring (S13-24)

The topics above are observed through two repo-owned local exporters — configuration as code under [`infra/kafka/monitoring/`](../../infra/kafka/monitoring/), wired in the `messaging`/`full` compose profiles (never host-published, gated on a healthy broker):

- **`kafka-exporter`** (client-side view, `danielqsj/kafka-exporter`) — consumer-group lag, topic offsets and per-partition replication shape for the `agentflow.*` namespace. Bounded by the exporter's own filters (`--topic.filter=^agentflow\.`, `--group.filter=^agentflow\.`): the `topic`/`partition`/`consumergroup` label space is exactly the catalogue above — a new topic enters monitoring the same way it enters the catalogue (a PR that updates this document).
- **`kafka-jmx-exporter`** (broker-side view — the broker's JMX endpoint `:9997`, internal-only) — controller/KRaft quorum health, replication (under-replicated partitions, ISR churn), Produce/Fetch latency percentiles and broker-wide throughput, via the closed rule set in `infra/kafka/monitoring/jmx-exporter-kafka.yaml` (verified against the live `apache/kafka:4.3.1` MBean surface).

What is **never** monitored through these: no `tenantId`, `runId`, `documentId` or payload in any metric label or JMX attribute — the exporter surface is bounded exactly like the app's own telemetry (invariant 9). Application-level messaging signals (the outbox backlog, the ingester's lag gauge, processing failures) live in the `agentflow.messaging.*` family and are deliberately distinct from the broker/cluster surface — see [`docs/observability/metrics.md`](../observability/metrics.md) §Kafka broker/cluster metrics.

---

## Event and contract versioning

- **Topics and partition keys are versioned** (`topic.vN`). Changing/removing a field,
  its meaning, or the partition key is **breaking** and creates a new major topic
  version (`agentflow.<domain>.<event>.v<N>`), an explicit baseline update, a
  `CHANGELOG.md` entry and an ADR when needed (`contracts/AGENTS.md`).
- **Schema evolution is additive** while an envelope/payload is published: adding an
  optional field is compatible; anything else bumps the version.
- **MVP uses JSON + JSON Schema validation in tests.** A Schema Registry
  (Avro + Apicurio) is a later, separate increment after a stable envelope — not a
  blocker for the durable workflow.

---

## Security

- **Tenant isolation is enforced at the consumer, not the partition key.** The key
  carries the tenant, but the consumer re-checks `(tenantId, resourceId)` against
  PostgreSQL before applying the record (invariant 1); a foreign tenant's resource is
  indistinguishable from a missing one (`404`/`403` policy, `ADR-007`).
- **The model is an untrusted planner, not an authorization authority** (invariant 7).
  A topic's presence or a payload's contents never grant a permission; the allowlist
  and permissions are decided by the backend before any tool/step runs.
- **No secrets or high-cardinality identifiers in telemetry.** Metrics and logs use the
  topic name and `error_class` only — never `tenantId`, `runId`, `documentId` or a
  payload (invariant 9).

---

## Related

- [`infra/kafka/topics/`](../../infra/kafka/topics/) — the declared topic surface:
  the `KafkaTopic` CRs (S15-41) and the catalogue mapping (CR ↔ row, every pinned
  value and its rule); gate `scripts/check-kafka-topics.sh` (CI `kafka-topics-gate`).
- [`infra/kafka/users/`](../../infra/kafka/users/) — the identity surface: the
  `KafkaUser` CRs (S15-42), the Secret contract and the rotation mechanics; gate
  `scripts/check-kafka-users.sh`.
- [`module-map.md`](./module-map.md) — the module that owns each topic (`messaging`) and
  each consumer (`workflowexecution`, `ingestion`) and the allowed dependency edges.
- [`module-api.md`](./module-api.md) — the `messaging` public API boundary
  (`EventEnvelope`, `EventKey`, `TopicName`/`EventType`); `worker.*` listeners are
  internal, not part of the public API.
- [`domain-glossary.md`](../domain-glossary.md) §6 — the canonical topic names and the
  at-least-once + idempotency guarantee.
- [`events/README.md`](./events/README.md) — the event catalogue, per-event payloads, retry/DLQ
  and the safe-contract-change rules (`S06-16`).
- [`../../contracts/events/json-schema/envelope-v1.json`](../../contracts/events/json-schema/envelope-v1.json) — the envelope every record carries (`S06-01`).
- [`../../contracts/asyncapi/README.md`](../../contracts/asyncapi/README.md) — the machine-readable
  AsyncAPI description of the same topics and producer/consumer roles (`S16-29`).
- [`ADR-002`](../adr/ADR-002-postgresql-source-of-truth.md),
  [`ADR-003`](../adr/ADR-003-at-least-once-idempotency.md),
  [`ADR-004`](../adr/ADR-004-transactional-outbox.md) — PostgreSQL is the source of
  truth, at-least-once + idempotency, transactional outbox.
- [`../observability/metrics.md`](../observability/metrics.md) §Kafka broker/cluster metrics
  and [`../../infra/kafka/monitoring/README.md`](../../infra/kafka/monitoring/README.md) — the
  exporter surface for these topics (S13-24): lag, KRaft/quorum, replication, latency.
