# ADR-034. Envelope aggregateType vocabulary and pattern widening

- **Status:** Accepted (decision gate answered 2026-12-21; the user is the reviewer)
- **Date:** 2026-12-17
- **Task:** S16-10 (Sprint 16 — finalize API/event contracts)
- **Supersedes:** none
- **Superseded by:** none

## Context

S16-10 aligned the event contracts with the producer code under decision D1 (docs and fixtures
follow the code — producers and IT-pinned literals are truth). Two surfaces contradicted the
producers, found during the WS-B preparation and confirmed by the user at a second clarify gate
(D5):

1. The envelope schema's `aggregateType` pattern `^[a-z][a-z0-9-]{0,63}$` (hyphens only) rejects
   `workflow_run` — the aggregateType every workflow-topic producer actually emits. Evidence
   (verified 2026-12-17): `RunService` wires `workflow_run` for the run events, the
   `OutboxEvent.pending` javadoc cites `workflow.run.requested.v1` + `workflow_run`, and
   `docs/architecture/kafka-topics.md` declares `workflow_run` for all six workflow topics.
   A committed contract fixture passing validation is not proof the schema agrees with the code —
   the fixture carried invented literals (`workflow.run-requested.v1`, aggregateType `run`) that
   no producer emits, and the pattern rejected the real vocabulary.
2. The canonical fixture (`envelope-v1.example.json`), the schema `examples` block and the two
   events READMEs therefore documented an envelope shape that no producer produces.

## Decision

Widen the `aggregateType` pattern to `^[a-z][a-z0-9_-]{0,63}$` — a compatible widening: every
previously valid value stays valid, and the catalogue vocabulary (`workflow_run`, `document`)
now passes. `schemaVersion` stays `1.0.0`: the envelope version bumps only on breaking changes
(a change that invalidates a previously valid envelope), and a widening invalidates nothing.
Align the canonical fixture, the schema `examples` block and both events READMEs to the producer
literals (`workflow.run.requested.v1`, `workflow_run`, `{runId, workflowVersionId}`), and gate
the alignment with `EventContractTest` (example validations + mutation probes).

## Alternatives considered

- **Change the producer wire values to hyphens (`workflow-run`).** Rejected: producers and IT pins
  are truth under D1; changing wire values is a breaking contract change (consumers, stored
  outbox rows, the published catalogue) for zero gain — the underscore vocabulary is already
  committed in `kafka-topics.md` and the S16-27 surface markings.
- **Bump `schemaVersion` to a new major.** Rejected: widening is backward-compatible — no valid
  envelope becomes invalid and no consumer breaks; a major bump would force re-validation of
  every consumer for nothing.
- **Per-aggregateType pattern exceptions or a vocabulary enum.** Rejected as premature: an enum
  in the schema would freeze the vocabulary into a guarded contract file on every new topic; the
  charset rule keeps the schema a format gate while `kafka-topics.md` remains the vocabulary
  source.

## Consequences

- **Positive:** the schema accepts every literal the producers emit; the fixture and docs are
  producer-truth; the contract tests gate both the positive examples and the mutation probes.
- **Negative / operational:** the pattern now admits underscore-containing aggregateTypes; the
  schema is a charset gate, not a vocabulary gate — the vocabulary stays governed by the
  `kafka-topics.md` catalogue, and a new aggregateType still needs a catalogue row.
- **Follow-ups:** none from this decision (the three declared-surface events' payload schemas are
  the separate S16-30 registration).
