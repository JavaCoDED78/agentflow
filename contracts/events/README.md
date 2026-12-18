# `contracts/events/` — event contracts

JSON Schema and examples for the Kafka event envelope and the documented topics.
Contracts are versioned; breaking changes create a new major version rather than
changing an applied contract in place.

Scaffolded in **S01-03**. Envelope v1 was added in **S06-01**; the topic catalogue followed in
**S06-02**; the per-event payload schemas for the five producer-backed events were added in
**S16-10** (the three declared-surface events are pending under **S16-30**).

## Envelope v1 (S06-01)

- [`json-schema/envelope-v1.json`](json-schema/envelope-v1.json) — the JSON Schema
  (draft 2020-12, `$id` `.../event-envelope/1.0.0.json`) for the envelope every Kafka
  record carries. Fields (glossary §6): `eventId`, `eventType`, `schemaVersion`,
  `occurredAt`, `tenantId`, `aggregateType`, `aggregateId`, `correlationId`,
  `causationId`, `payload`.
  - **Required:** `eventId`, `eventType`, `schemaVersion`, `occurredAt`, `tenantId`,
    `aggregateType`, `aggregateId`, `correlationId`, `payload`.
  - **Optional:** `causationId` (null for the first event in a correlation chain).
  - `additionalProperties: false` on the envelope; `tenantId` is correlation/routing
    only — never an authorization source (invariant 1).
  - The `aggregateType` pattern admits underscores (`^[a-z][a-z0-9_-]{0,63}$`) — a
    compatible widening so the catalogue vocabulary (`workflow_run`) passes; the
    decision is recorded in [ADR-034](../../docs/adr/ADR-034-event-aggregate-type-vocabulary.md)
    (S16-10).
  - **No secret, full prompt or full document** in the payload or the headers; the
    per-event `payload` is a typed object with an explicit field allowlist, defined per
    event below.
- [`json-schema/envelope-v1.example.json`](json-schema/envelope-v1.example.json) — a
  canonical valid instance (`workflow.run.requested.v1`), used as the producer fixture. Its
  `eventType`, `aggregateType` (`workflow_run`) and `payload` (`runId` + `workflowVersionId`)
  mirror the producer literals in `RunService` exactly (S16-10: docs and fixtures follow the code).

The envelope schema was validated against the example with `ajv` (draft 2020-12) before
commit: the example passes, and a missing `eventId`, an extra property, a non-UUID id, a
wrong `schemaVersion`, and a non-object payload are all rejected.

## Envelope contract tests (S06-13)

Producer fixtures validate against the committed schema in CI; a breaking schema change fails
`./gradlew check`. The `EventContractTest` suite loads
[`envelope-v1.json`](json-schema/envelope-v1.json) (draft 2020-12) once and asserts, against the
canonical producer fixture [`envelope-v1.example.json`](json-schema/envelope-v1.example.json) and
mutated variants:

- the fixture is accepted;
- every required field is enforced (one is removed at a time and the validation is expected to fail);
- an unauthorized property is rejected (`additionalProperties: false`);
- the `schemaVersion` `const` is enforced — the envelope version-bump gate;
- a non-object payload and a non-UUID `tenantId` are rejected;
- the optional `causationId` is valid when absent or `null`.

The validator is a test-only helper on the application's Jackson 3 (`tools.jackson`) line
(`com.networknt:json-schema-validator:3.0.8`, excluded against `com.fasterxml.jackson` on the
test classpath). It reads the committed schema directory from `-Pvent.contract.dir`, which
defaults to this directory when the Gradle property is absent (and skips the suite, via
`@EnabledIfSystemProperty`, on an IDE run). See `contracts/AGENTS.md` for the compatibility
rule: adding an optional field is compatible; changing, renaming or removing a field — or
bumping `schemaVersion` — is breaking and needs a new major schema.

## Topic catalogue (S06-02)

`docs/architecture/kafka-topics.md` is the canonical catalogue of the six `agentflow.*`
topics. Each row names the purpose, the partition key, the consumer owner and the
retention/partition policy; the envelope every record carries is defined here (`S06-01`).
The topic names, key strategy (`tenantId:runId` / `tenantId:documentId`), retention and
consumer owners in that doc are the source the contract tests and the workers agree on.

## Per-event payload schemas (S16-10)

One JSON Schema per producer-backed event (draft 2020-12, `additionalProperties: false`,
explicit field allowlist mirroring the producer builder), plus a payload-only example
fixture each. The event-type spellings in the file names are exactly the producer
literals: dots for the workflow events, a hyphen inside `ingestion-requested` for the
document event.

| Event | Schema | Example |
|---|---|---|
| `workflow.run.requested.v1` | [`workflow.run.requested.v1.payload.json`](json-schema/workflow.run.requested.v1.payload.json) | [`.payload.example.json`](json-schema/workflow.run.requested.v1.payload.example.json) |
| `workflow.run.resumed.v1` | [`workflow.run.resumed.v1.payload.json`](json-schema/workflow.run.resumed.v1.payload.json) | [`.payload.example.json`](json-schema/workflow.run.resumed.v1.payload.example.json) |
| `workflow.run.rejected.v1` | [`workflow.run.rejected.v1.payload.json`](json-schema/workflow.run.rejected.v1.payload.json) | [`.payload.example.json`](json-schema/workflow.run.rejected.v1.payload.example.json) |
| `document.ingestion-requested.v1` | [`document.ingestion-requested.v1.payload.json`](json-schema/document.ingestion-requested.v1.payload.json) | [`.payload.example.json`](json-schema/document.ingestion-requested.v1.payload.example.json) |
| `document.indexed.v1` | [`document.indexed.v1.payload.json`](json-schema/document.indexed.v1.payload.json) | [`.payload.example.json`](json-schema/document.indexed.v1.payload.example.json) |

`EventContractTest` validates every example against its schema, probes the removal of
every required field (expected: invalid) and the addition of an undeclared field
(expected: invalid), and cross-checks the canonical envelope fixture's `payload` node
against the `workflow.run.requested.v1` payload schema.

## Pending (not yet created)

- **Per-event payload schemas for the three declared-surface events (`workflow.step-ready.v1`,
  `workflow.run-cancelled.v1`, `workflow.run-finished.v1`):** no code producer exists
  today (declared surface, S16-27), so their illustrative instances in
  `docs/architecture/events/README.md` stay as they are; the payload schemas are a
  registered follow-up (**S16-30**).
