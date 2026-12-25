# AGENTS.md — `contracts/`

Machine-readable integration contracts. General rules are in the root `AGENTS.md`.

## Contents

- `openapi/` — HTTP API (`/api/v1`). Generated from the application or saved deterministically; serves as the baseline for compatibility checks (P1).
- `events/json-schema/` — JSON Schema of envelope v1 and the payload of every event; fixtures for contract tests.
- `asyncapi/` — description of topics and consumer/producer roles (P1).
- The workflow graph JSON Schema (`S05-03`) — [`workflow-graph/`](workflow-graph/): `workflow-graph.json`, the `valid/` and `invalid/` fixtures and a `README.md`. One place only.

## Rules

- A contract changes **in the same PR** as the code. A fixture-vs-schema mismatch fails the local pre-PR gate (`./gradlew check` runs `EventContractTest`). Producer-code drift is caught by review, not by automation: the fixtures mirror the producer literals (S16-10), and no test validates live producer output against the schema.
- **Compatible:** adding an optional field. **Breaking:** changing/removing a field, its meaning or the partition key — a new major schema/topic version (`agentflow.<domain>.<event>.v<N>`), an explicit baseline update, a `CHANGELOG.md` entry (API/event) and an ADR when needed. A published contract is never changed silently.
- Envelope v1 — **required:** `eventId`, `eventType`, `schemaVersion`, `occurredAt`, `tenantId`, `aggregateType`, `aggregateId`, `correlationId`, `payload`; **optional:** `causationId` (null for the first event in a correlation chain). The schema (`events/json-schema/envelope-v1.json`) is the source of truth. Describe `tenantId` as a correlation field, **not** an authorization source.
- Topics and partition keys follow §7: `tenantId:runId` for workflow events, `tenantId:documentId` for documents; each topic's semantics and consumer owner match `docs/architecture/kafka-topics.md` and `docs/architecture/events/README.md`.
- OpenAPI: security schemes, RFC 9457 errors, pagination with a max size, `Idempotency-Key` where needed, and `202` for starting a workflow are all described. Generation order is stable so the diff shows only real changes; never edit the generated file by hand.
- **Examples are safe:** no tokens, secrets, real data, full documents or prompts in payloads and fixtures.
- Contracts are checked in two tiers. **Local pre-PR tier:** `./gradlew check` runs `EventContractTest`; producer fixtures validate against the committed schemas, every required field is enforced, and optional-field compatibility is covered. **CI tier:** the `docs-gate` job runs `scripts/check-docs.sh` (rules R6/R7), checking structural integrity only: JSON parsability, schema-example pairs, the schema-driven envelope shape, and the event-catalog row/schema/channel consistency (8/8/8). No CI job runs Gradle. Avro + Apicurio Registry — later, not a blocker.

## Verifying changes

- A new schema/event → valid and invalid fixtures + a contract test + a row in the topic catalogue.
- Any API/event contract change → check the owning module (`messaging.event`, `*.web`) and update its `AGENTS.md` if the rules change.
