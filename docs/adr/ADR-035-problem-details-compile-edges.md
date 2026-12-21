# ADR-035. Shared error-taxonomy compile edges for API contract annotations

- **Status:** Accepted (decision gate answered 2026-12-21; the user is the reviewer)
- **Date:** 2026-12-17
- **Task:** S16-10 (Sprint 16 — finalize API/event contracts)
- **Supersedes:** none
- **Superseded by:** none

## Context

S16-10 decision D2 normalizes every documented 4xx/5xx response in the OpenAPI contract to
`application/problem+json` with the RFC 9457 `ProblemDetails` schema — the shape the global
exception handler actually renders. Each controller declares this via
`@ApiResponse(... content = @Content(mediaType = "application/problem+json", schema =
@Schema(implementation = ProblemDetails.class)))`.

A class literal inside an annotation is a compile-time dependency: every controller that
declares the error contract now compile-depends on `common.error.ProblemDetails`. The
dependency gate (`ArchitectureBoundaryTest.moduleBoundaries`) encodes the module map's
allowed edges, and `common` was allowed only for `workflowexecution`, `audit`, `messaging`
and `observability` — the modules whose production code already used the shared kernel.
`workflowdefinition` and `knowledgebase` own web controllers, so normalizing their error
responses turned the annotation reference into a nine-violation gate failure.

The forces: the error taxonomy is `common`'s charter responsibility (module map: "every
module classifies its own errors by it"; root `AGENTS.md`: `common` is the minimal shared
kernel holding IDs, `Clock`, the error taxonomy and redaction), while `common` holds no
business logic and owns no table. The published API contract must reference one shared
`ProblemDetails` schema so all controllers document byte-identical error bodies. A new
module-to-module edge therefore needs a decision (root `AGENTS.md`: "a new dependency edge
requires an ADR").

## Decision

Grant the `common` edge to `workflowdefinition` and `knowledgebase` in the dependency map:
the `ArchitectureBoundaryTest` ALLOWED entries and the module map's "Outgoing deps" rows
gain `common` (error taxonomy — the web layer's RFC 9457 `ProblemDetails` contract
references). The grant follows the existing `common` edges (documented in the module map's
outgoing-deps column without numbered arrows) and stays scoped to `common`'s shared-primitive
charter: error-taxonomy types used for API contract and error rendering. `common` still holds
no business logic, and no other module gains the edge by this decision.

## Alternatives considered

- **Blanket grant of `common` to every module.** Codifies the shared-kernel principle in one
  stroke and avoids future per-module decisions, but relaxes the gate beyond the actual need
  (eight modules have no code referencing `common` today). Rejected for now; revisit with a
  one-line ADR amendment when another module's controller appears.
- **Inline error schemas instead of the `ProblemDetails` reference in these two modules.**
  Keeps the map untouched but makes the published contract inconsistent (inline copies instead
  of one `$ref`, drifting from the three controllers outside the granted modules that
  document the shared contract) and
  duplicates the field list across ~9 endpoints. Rejected: contract identity beats map minimalism.
- **Excluding annotation-member dependencies from the boundary gate.** Annotation members are
  real compile-time edges (the class literal is in the bytecode); an exclusion would hide a
  genuine dependency and weaken the gate. Rejected per the repo rule: never fix a failing
  boundary test with exclusions.
- **Moving `ProblemDetails` out of `common`.** The error taxonomy is `common`'s charter;
  moving it would break ownership and force the same edge decision everywhere. Rejected.

## Consequences

- **Positive:** the spec-wide `problem+json` normalization (D2) lands gate-green; the
  shared-kernel contract-reference pattern gets a documented precedent; the boundary gate
  keeps enforcing every other edge unchanged.
- **Negative / operational:** `workflowdefinition` and `knowledgebase` may now compile-depend
  on any `common` type, not only the error taxonomy. Mitigation: `common`'s charter (no
  business logic) is unchanged, and every future edge outside the charter still requires an
  ADR and a map row.
- **Follow-ups:** none — the registry row and architecture-index link for this ADR land with
  the S16-10 records (devlog/CHANGELOG/registry pass).
