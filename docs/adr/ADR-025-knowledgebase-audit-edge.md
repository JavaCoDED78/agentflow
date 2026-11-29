# ADR-025. The document deletion is audited through a new `knowledgebase -> audit` compile edge

- **Status:** Accepted
- **Date:** 2026-11-29
- **Task:** S10-02E (Sprint 10 — document ingestion; the delete path completes the document storage contract). Extended by `S10-04`: the upload path reuses the same edge to write the `UPLOAD` audit record through the same `AuditService` port (see the note below).
- **Supersedes:** none. Extends the audit-edge precedent (`ADR-010`, `ADR-018`, `ADR-022`) to the
  document deletion surface.
- **Superseded by:** none

## Context

Deleting a document is a security-sensitive action: it erases the one piece of durable state that
the `documents` row describes — the object in Garage and the chunk vectors in PostgreSQL — and *who*
deleted *which* document must be recorded on the append-only audit trail (glossary §10, `ADR-010`,
the audit contract `docs/security/audit-contract.md`'s document-lifecycle row). The deletion is owned
by the `knowledgebase` module — it owns the `documents` and `document_chunks` tables and the
`DELETE_REQUESTED`/`DELETED` lifecycle. The audit catalogue's document verbs (`UPLOAD` / `READ`) are
recorded by the same module through the public `audit.application.AuditService` port.

The `knowledgebase` module's allowed compile-dependency set does not include `audit` (module-map
arrows 5–6, 18, 22: `knowledgebase` may compile-depend on `ai`, `messaging`, `storage` and
`workflowexecution`, never on `audit`). Writing the {@code DELETE} audit row through `AuditService`
therefore needs a new compile edge `knowledgebase -> audit`, which the module map forbids without an
ADR (root `AGENTS.md`).

## Decision

**Grant `knowledgebase` a new compile edge to `audit`, recorded here, and record the document-lifecycle
actions through the public `audit.application.AuditService` port.** The deletion path is the {@code
knowledgebase.application.DocumentDeleteService} — it transitions the document to {@code
DELETE_REQUESTED} (the lease drain), deletes the object through the {@code DocumentObjectStorageService}
contract (idempotent), and then invokes the {@code DocumentDeleteCommitter}, which commits the
{@code DELETE_REQUESTED -> DELETED} tombstone, the chunk delete and the {@code DELETE} / {@code
DOCUMENT} audit row in one transaction. The edge is the narrowest possible: `knowledgebase` reaches
`audit` only through its public {@code application}/{@code domain} types (`AuditService`,
`AuditAction`, `AuditResourceType`), never `audit.persistence` or any other internal package.

The audit row is written only for a deletion that actually completed — a successful {@code
DELETE_REQUESTED -> DELETED} transition in the same transaction as the tombstone and the chunk
delete — so an audit record can never diverge from the state it describes (invariant 3, `ADR-004`).
A transient object-delete failure leaves the document in the retryable `DELETE_REQUESTED` state and
writes no audit row; the automatic cleanup sweep (`DocumentCleanupScheduler`) re-drives the pending
row once Garage recovers, and the completion of that row records the single {@code DELETE} row. An
idempotent no-op (a repeated delete of an already-{@code DELETED} document) writes no audit row —
nothing happened. The system actor recorded for a sweep-driven deletion is the same stable principal
the other worker paths use (`agentflow-worker`), never a token.

The {@code DELETE} verb and the existing {@code DOCUMENT} resource type are reused — no new verb, no
new resource type — so the closed catalogue in `docs/security/audit-contract.md` gains exactly one
catalogue line (the document-lifecycle DELETE row) and no other change.

The edge is a compile edge only; the {@code DELETE} audit row is written by the same transaction as
the state it describes, so the record is as durable as the state it records (invariant 3).

### Follow-up: the upload reuses the same edge (S10-04)

The `UPLOAD` verb (`docs/security/audit-contract.md` §4.3) is written by the same module through the
same `audit.application.AuditService` port, in the same transaction as the `documents` row and the
`ingestion-requested` outbox event (`DocumentUploadCommitter.commit`, `S10-04`) — a write boundary,
the security-sensitive half of the document lifecycle — so the edge grants `knowledgebase` exactly one
compile dependency on `audit` and no new ADR is needed. The audit metadata is bounded and content-free
(`sizeBytes=<n>` plus the actor, never the filename, checksum, key or content), exactly like the
`DELETE` row.

## Alternatives considered

1. **Reuse the `UPDATE` verb for a deletion.** Rejected: the catalogue verb is the action; a
   deletion is not an update of the document's fields, it is the erasure of the document and its
   payload. The contract's closed catalogue names a {@code DELETE} action for the one place a
   document action is erased — reusing another verb would falsify the record.
2. **Audit the deletion from the {@code messaging} module or another module that already depends on
   `audit`.** Rejected: no such module owns the deletion; the row would be written under the wrong
   owner, coupling two modules for no reason.
3. **Audit the deletion as a structured log line only (no `audit_events` row).** Rejected: the
   trail is the durable, tamper-evident record the operator needs to answer "who deleted which
   document"; a log line is not the append-only audit and is not queryable as one. The audit
   catalogue explicitly frames the erasure of a document as an audited action.
4. **Add the edge without an ADR.** Rejected: root `AGENTS.md` requires an ADR for every new
   module-to-module dependency edge; the architecture gate (`ArchitectureBoundaryTest`) is updated in
   the same change so the map and the gate never disagree.
