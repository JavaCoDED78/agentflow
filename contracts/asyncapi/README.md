# `contracts/asyncapi/` — asynchronous event contract (AsyncAPI)

The AsyncAPI description of the AgentFlow Kafka contract: the eight business topics, the
event envelope every record carries, the message keys, the wire headers, and the
producer/consumer side. The document is [`asyncapi.json`](asyncapi.json) — AsyncAPI
**3.1.0**, JSON (every file under `contracts/` is JSON today). It is hand-authored —
unlike the generated [`../openapi/openapi.json`](../openapi/README.md) — and every claim
carries a code/catalogue citation in the [cross-check table](#cross-check-table) below.

Scaffolded by **S16-29** (plan:
[`2026-12-18-s16-29-asyncapi-contract.md`](../../docs/superpowers/plans/2026-12-18-s16-29-asyncapi-contract.md);
follow-up to S16-10 D4). The three declared-surface payload schemas were created by
**S16-30** — this document links them.

## Purpose

[`docs/architecture/kafka-topics.md`](../../docs/architecture/kafka-topics.md) (the
"catalogue") is the human source of truth for the Kafka topics; this directory is its
machine-readable counterpart — topics, messages, keys, headers and the runtime sides —
cross-checked against the catalogue, the event schemas ([`../events/`](../events/README.md))
and the code. The contract rules live in [`../AGENTS.md`](../AGENTS.md).

## How to read

- **Envelope-first (the wire truth).** Every message's `payload` `$ref`s
  [`envelope-v1.json`](../events/json-schema/envelope-v1.json) — the record on the topic IS
  the envelope. The per-event payload schema is linked per message via the `x-payload-schema`
  extension + description — all eight events, including the three declared-surface events
  (`StepReady`, `RunCancelled`, `RunFinished`; schemas committed by S16-30).
- **Channels = the eight business topics.** Channel keys and `address` are the topic names,
  byte-exact from the catalogue. The kafka channel binding pins `topic`, `partitions: 3` and
  `topicConfiguration` (`cleanup.policy: ["delete"]`, `retention.ms: 604800000`,
  `retention.bytes: 536870912`, `max.message.bytes: 262144`) — the `KafkaTopic` CR values.
  `replicas` is deliberately absent (profile inheritance — see
  [Observations](#observations)).
- **Operations.** A `send` operation exists ONLY for the five producer-backed topics — each
  cites the real outbox write site (code is the producer truth — the S16-26/27 method). ONE
  `receive` operation: `agentflow.document.ingestion-requested.v1` → `DocumentIndexingWorker`,
  group `agentflow.ingestion-worker` (kafka operation binding `groupId`). The three
  declared-surface topics carry NO operations (no in-app producer today — S16-27 marking; the
  channel + message document the declared surface). `run-requested` has NO receive operation
  (the run journey is DB-polling driven —
  [ADR-033](../../docs/adr/ADR-033-single-trace-continuity.md)); `run-resumed` /
  `run-rejected` / `indexed` go downstream with no named in-app consumer.
- **Keys + headers.** The kafka message binding `key` carries the partition-key schema
  (`tenantId:runId` / `tenantId:documentId`); `headers` describes the three correlation-only
  wire headers. See [Partition keys and headers](#partition-keys-and-headers).

## Scope — what is deliberately NOT a channel

The eight business topics only. Two surfaces are documented here but are explicitly NOT
channels:

- **The 8 DLQ mirrors (`<topic>.dlq`).** No runtime producer publishes to a `.dlq` topic
  today; the disposition path is the database `dlq_messages` table — a pointer (`event_id`)
  to the original event, never the payload inline (S06-11, S12-10).
  [ADR-030](../../docs/adr/ADR-030-kafka-kubernetes.md) §8 commits the DLQ topics as
  bounded, investigation-only surface. Claiming a channel/message contract for them would
  invent a contract that does not exist. Catalogue: the DLQ section (mirror table +
  disposition path).
- **The smoke topic `agentflow.smoke.correlation.v1`.** The catalogue says it is
  deliberately **not** part of the business contract: a bounded probe (the smoke Job
  round-trip), 1 partition, no DLQ mirror, short retention. Catalogue: the smoke / diagnostic
  section.

## Naming conventions

(per [`../AGENTS.md`](../AGENTS.md) + the catalogue naming note)

- **Topics:** `agentflow.<domain>.<event>.v<N>` — kebab-case domain + event, versioned
  (`agentflow.workflow.run-requested.v1`;
  [`engineering-conventions.md`](../../docs/architecture/engineering-conventions.md)).
- **`eventType` vocabulary:** dots for the workflow events (`workflow.run.requested.v1` —
  producer literal), a hyphen inside `document.ingestion-requested.v1`; the three
  declared-surface eventTypes use the catalog hyphenated spelling —
  `workflow.step-ready.v1`, `workflow.run-cancelled.v1`, `workflow.run-finished.v1`
  (settled by S16-30 decision D1: the catalog is the vocabulary source, ADR-034; the
  spelling matches the provisioned kebab-case topic names) — not code literals (no
  producer today — S16-27 marking). See [Observations](#observations).
- **Payload-schema filenames are dot-spelled** (`workflow.run.requested.v1.payload.json`)
  while topic names are kebab-case (`agentflow.workflow.run-requested.v1`) — both spellings
  appear in this document; byte-match both.
- **Breaking change → new major version** (`...v2`), never an in-place change; new event
  types are additive ([`../AGENTS.md`](../AGENTS.md); catalogue versioning section).

## Partition keys and headers

- **Partition key:** `tenantId:runId` (workflow events), `tenantId:documentId` (document
  events) — the stable aggregate key; per-aggregate ordering, deliberately not per-tenant
  (catalogue partition-key section; `OutboxEvent.java:166` builds
  `tenantId + ":" + aggregateId`; the outbox row stores the same value in
  `outbox_events.event_key`).
- **`tenantId` is correlation/routing only — never an authorization source** (invariant 1):
  the consumer re-checks `(tenantId, resourceId)` against PostgreSQL before applying anything.
- **Wire headers:** `traceparent`, `correlationId`, `causationId` — camelCase, the exact keys
  the producer writes (`KafkaMessageDeliverer.java:356-361`) and the consumer reads
  (`DocumentIndexingWorker.java:356-358`). All three are optional (the producer emits only
  non-blank values). The envelope body carries its own `correlationId`/`causationId` fields.
  See [Observations](#observations) for the snake_case span-attribute names.

## Delivery guarantees

**At-least-once with idempotent consumers — never exactly-once** (invariant 3;
[ADR-003](../../docs/adr/ADR-003-at-least-once-idempotency.md),
[ADR-004](../../docs/adr/ADR-004-transactional-outbox.md)): the state change and the
`outbox_events` row commit in one transaction; the publisher publishes with `acks=all` and
is idempotent by `event_id`; consumers deduplicate with `(consumer_name, event_id)` in
`inbox_messages` in the same transaction as the business change and commit the offset only
after a durable outcome. A crash between the PostgreSQL commit and the broker ack can
re-deliver a record; it changes business state only once.

## Cross-check table

Acceptance evidence for S16-29: one row per claim in `asyncapi.json`; every evidence cell was
re-derived by reading the cited file (2026-12-18, tree at `cf1708d` — none of the cited
files is modified by this task). Java paths are relative to
`apps/agentflow-app/src/main/java/com/example/agentflow/`. "catalogue" =
[`docs/architecture/kafka-topics.md`](../../docs/architecture/kafka-topics.md).

| # | Claim (in `asyncapi.json`) | Evidence (re-derived 2026-12-18) |
|---|---|---|
| 1 | Eight business topic names (channel keys + `address`, byte-exact) | catalogue topic table (:66-75); `topicName` lines `infra/kafka/topics/workflow-topics.yaml:52,76,100,124,144,164`, `infra/kafka/topics/document-topics.yaml:24,44` |
| 2 | `partitions: 3` on all eight event-topic bindings | `infra/kafka/topics/workflow-topics.yaml:51,75,99,123,143,163`; `infra/kafka/topics/document-topics.yaml:23,43`; `infra/kafka/topics/README.md:95` |
| 3 | `topicConfiguration`: `cleanup.policy ["delete"]`, `retention.ms 604800000`, `retention.bytes 536870912`, `max.message.bytes 262144` | `infra/kafka/topics/workflow-topics.yaml:54-57,78-81,102-105,126-129,146-149,166-169`; `infra/kafka/topics/document-topics.yaml:26-29,46-49`; `infra/kafka/topics/README.md:96-99` |
| 4 | `replicas` deliberately absent (profile inheritance) | `infra/kafka/topics/README.md:101-114`; catalogue :164-170 |
| 5 | Envelope-first payload wiring (`payload` `$ref`s the envelope) | [`envelope-v1.json`](../events/json-schema/envelope-v1.json) :1-97; [`../events/README.md`](../events/README.md) :11-37 |
| 6 | `x-payload-schema` links (five producer-backed events) | [`workflow.run.requested.v1.payload.json`](../events/json-schema/workflow.run.requested.v1.payload.json), [`workflow.run.resumed.v1.payload.json`](../events/json-schema/workflow.run.resumed.v1.payload.json), [`workflow.run.rejected.v1.payload.json`](../events/json-schema/workflow.run.rejected.v1.payload.json), [`document.ingestion-requested.v1.payload.json`](../events/json-schema/document.ingestion-requested.v1.payload.json), [`document.indexed.v1.payload.json`](../events/json-schema/document.indexed.v1.payload.json) — each `$id`/`title` at :3-4 |
| 7 | Three declared-surface events: payload schemas committed and linked (S16-30) | [`workflow.step-ready.v1.payload.json`](../events/json-schema/workflow.step-ready.v1.payload.json), [`workflow.run-cancelled.v1.payload.json`](../events/json-schema/workflow.run-cancelled.v1.payload.json), [`workflow.run-finished.v1.payload.json`](../events/json-schema/workflow.run-finished.v1.payload.json) — each `$id`/`title` at :3-4; declared-surface marking: [`../events/README.md`](../events/README.md) (Declared-surface events section); instances stay illustrative until a producer appears: [`events/README.md`](../../docs/architecture/events/README.md) (Per-event payloads section) |
| 8 | `RunRequested` eventType + producer (send) | `workflowexecution/application/RunService.java:576-587` (eventType :580, topic :581, `outboxService.enqueue` :587); catalogue :68 |
| 9 | `RunResumed` eventType + producer (send) | `workflowexecution/application/ApprovalService.java:496-504` (`resumeAfterApproval` → enqueue :504), :529-541 (`resumedEvent`; eventType :533, topic :534); catalogue :72 |
| 10 | `RunRejected` eventType + producer (send) | `workflowexecution/application/ApprovalService.java:514-520` (`refuseSideEffect` → enqueue :520), :548-560 (`refusedEvent`; eventType :553, topic :554); catalogue :73 |
| 11 | `IngestionRequested` eventType + producer (send; two enqueue sites) | `knowledgebase/application/DocumentService.java:210-225` (upload finalize; eventType :215, topic :216, commit :225), :306-318 (retry; eventType :311, topic :312, enqueue :318); catalogue :74 |
| 12 | `DocumentIndexed` eventType + producer (send) | `ingestion/application/IngestionService.java:360-382` (`complete`; enqueue :370, eventType :374, topic :375); catalogue :75 |
| 13 | Three declared-surface eventTypes convention-derived (no code literal) | [`events/README.md`](../../docs/architecture/events/README.md) :214-219, :234-239, :251-256; no in-app producer: catalogue :59-63 + S16-27 correction record :258-269 |
| 14 | Consumer `DocumentIndexingWorker`, group `agentflow.ingestion-worker` (receive) | `ingestion/worker/DocumentIndexingWorker.java:50-52` (javadoc), :108 (class), :113 (`CONSUMER_NAME`), :116 (`TOPIC`), :465 (`GROUP_ID_CONFIG`); catalogue :74, :221; ACL `infra/kafka/users/agentflow-ingestion-worker.yaml:49` |
| 15 | No in-app consumer for the workflow topics (DB-polling run journey) | catalogue :55-58, :220, :227-232 + S16-26 correction record :238-252; [ADR-033](../../docs/adr/ADR-033-single-trace-continuity.md) |
| 16 | `run-resumed` / `run-rejected` / `indexed` downstream — no named in-app consumer | catalogue :72-73, :75, :222, :279-283 |
| 17 | Wire headers `traceparent`, `correlationId`, `causationId` (camelCase; optional) | write: `messaging/worker/KafkaMessageDeliverer.java:356-361`; read: `ingestion/worker/DocumentIndexingWorker.java:356-358`; boundary + blank-filter: `messaging/application/CorrelationHeaders.java:61-63,73-76,85-86`; span attributes (snake_case — see Observations): `messaging/application/MessagingTracing.java:33,36` |
| 18 | Key format `tenantId:runId` / `tenantId:documentId` | `messaging/domain/OutboxEvent.java:149-166` (`eventKey = tenantId + ":" + aggregateId` at :166); `messaging/worker/KafkaMessageDeliverer.java:366` (record key = `event.eventKey()`); catalogue :183-209 |
| 19 | `tenantId` correlation/routing only, never authorization | [`envelope-v1.json`](../events/json-schema/envelope-v1.json) :46-50; catalogue :203-205, :384-385; invariant 1 |
| 20 | `contentType: application/json`; envelope body fields | [`envelope-v1.json`](../events/json-schema/envelope-v1.json) :8-18, :19-79; `messaging/worker/KafkaMessageDeliverer.java:392` (`envelopeJson`) |
| 21 | Server: one internal TLS+SASL listener (port 9093), bootstrap Service, SASL_SSL, no plaintext | `infra/kafka/cluster/kafka.yaml:32-44` (listener surface), :149-154 (listener `tls`: internal, 9093, `scram-sha-512`), :126 (cluster name) |
| 22 | Compose dev surface PLAINTEXT (`kafka:9092` / loopback `localhost:10092`); app bootstrap from env | `infra/compose/docker-compose.yml:170-183` (image :171, listeners :179, advertised :180, protocol map :183), :200, :203 (ports); `apps/agentflow-app/src/main/resources/application-local.yml:67`; `application-kubernetes.yml:73` |
| 23 | DLQ mirrors + smoke topic out of scope (README scope note) | catalogue :83-117 (DLQ; disposition :112-117), :119-139 (smoke); [ADR-030](../../docs/adr/ADR-030-kafka-kubernetes.md) §8 (:145-152) |
| 24 | At-least-once + idempotency, never exactly-once | catalogue :287-343; [ADR-003](../../docs/adr/ADR-003-at-least-once-idempotency.md), [ADR-004](../../docs/adr/ADR-004-transactional-outbox.md); invariant 3 |
| 25 | ADR citations (002/003/004/030/033/034) | files exist under `docs/adr/`: `ADR-002-postgresql-source-of-truth.md`, `ADR-003-at-least-once-idempotency.md`, `ADR-004-transactional-outbox.md`, `ADR-030-kafka-kubernetes.md`, `ADR-033-single-trace-continuity.md`, `ADR-034-event-aggregate-type-vocabulary.md` |

## Verify

```bash
npx -y @asyncapi/cli@6.3.1 validate contracts/asyncapi/asyncapi.json
```

- Pinned CLI: `@asyncapi/cli@6.3.1` (latest at authoring time — `npm view @asyncapi/cli
  version`, 2026-12-18). No CI gate (S16-29 D5): validation runs locally during the task;
  the command and its result are recorded here.
- Expected: exit code `0` — "File contracts/asyncapi/asyncapi.json is valid! … and
  referenced documents don't have governance issues." The external relative `$ref`s to
  `../events/json-schema/` resolve.
- Result at authoring time (2026-12-18): EXIT=0. One iteration was needed: the kafka
  operation binding's `groupId` must be a JSON Schema object — a bare string fails
  validation — it is pinned as `const`.

## Versioning

This document is versioned itself (`info.version`, currently `1.0.0`): a breaking change — a
removed/renamed channel, message, header or key format, or a changed topic name — creates a
new major version; new event types are additive. The underlying topic/event versioning
follows the catalogue (versioning section) and [`../AGENTS.md`](../AGENTS.md).

## Observations

- **Header names (catalogue-vs-code conflict — code wins).** The S16-29 planning text named
  the wire headers `correlation_id` / `causation_id`; those snake_case names are the OTel
  *span attribute* names (`MessagingTracing.java:33,36`), not the record header keys. The
  record headers are camelCase — `correlationId` / `causationId` / `traceparent` — written by
  the producer (`KafkaMessageDeliverer.java:359-361`) and read by the consumer
  (`DocumentIndexingWorker.java:356-358`); `CorrelationHeaders` fixes the boundary ("only …
  ever cross the Kafka boundary", :85-86). The catalogue's trace-context section
  (kafka-topics.md:389-395) says correlation/causation ids travel in the headers without
  naming the keys — consistent with the code. This document describes the code-verified
  camelCase keys (S16-26/27 method).
- **eventType spelling — settled (S16-30 decision D1).** The producer-backed multi-word
  workflow eventTypes use dots between words (`workflow.run.requested.v1` — code literal),
  while the declared-surface eventTypes keep the catalog hyphenated spelling
  (`workflow.step-ready.v1`, `workflow.run-cancelled.v1`, `workflow.run-finished.v1`): the
  catalog is the vocabulary source (ADR-034), the spelling matches the provisioned
  kebab-case topic names, and the schema/example filenames mirror the eventType
  byte-exact.
- **`replicas` omission is deliberate.** The `KafkaTopic` CRs omit `spec.replicas` and
  `min.insync.replicas` (profile inheritance — local 1 / HA 3;
  `infra/kafka/topics/README.md:101-114`); a topic-level pin would bake a profile-specific
  value into a profile-agnostic manifest. The channel bindings mirror that: no `replicas`.
