# Plan — S16-29: AsyncAPI description of the async contract

> **Status (2026-12-18):** analysis + decomposition delivered; decision gates D1–D5
> **CONFIRMED** at the 2026-12-18 clarify form — all five answered per the recommendations.
> IMPLEMENTATION P0–P5 LANDED (2026-12-18): artifacts validated EXIT=0 (parent re-run),
> markers resolved, records landed; P6 fresh independent review dispatching. Tree was clean
> at `cf1708d` (main) at analysis; the working tree now carries the task changeset; no commits
> until the user commands them.
>
> **Task:** S16-29 (P1, Sprint 16). Prerequisites satisfied: S16-10 landed (envelope + 5 per-event
> payload schemas, producer truth), S16-26/27/28 landed (consumer/producer/ACL truth marked on
> every mirror). Registered as the S16-10 D4 follow-up (`docs/superpowers/plans/2026-12-17-s16-10-api-event-contracts.md:30`).

## Task (verbatim from AGENTFLOW_ARCHITECTURE_AND_PLAN.md:2712-2715)

> ### S16-29 — AsyncAPI-описание асинхронного контракта: у Kafka-топологии и каталога событий нет машиночитаемого AsyncAPI-документа (P1)
> Действия: зарегистрировано по итогам S16-10: OpenAPI-контракт финализирован и сверен с кодом, event-схемы и фикстуры приведены к producer-правде, но асинхронная сторона (топики, события, consumer-стороны) собственного машиночитаемого описания не имеет.
> Результат: contracts/asyncapi/ содержит AsyncAPI-описание, сверенное с каталогом kafka-topics.md, event-схемами и кодом (producer/consumer-сторона); описаны именование топиков, ключи, payload-ссылки на contracts/events/json-schema.
> Приёмка: каждое утверждение описания сверено с кодом/каталогом (file:line или ссылка на схему); link resolver чист; git diff --check чист.

## Decision gates (D1–D5 CONFIRMED 2026-12-18 at the clarify form; recommended option first)

| Gate | Question | Options (recommendation first) | Decision |
|---|---|---|---|
| D1 | AsyncAPI spec version for the new document | (1) **3.1.0** — latest stable (released 2026-01-31; minor, no breaking changes vs 3.0.0; official tooling updated: @asyncapi/specs 6.11.1, parser/converter/studio) — RECOMMENDED · (2) 3.0.0 — conservative, maximum tooling maturity | **CONFIRMED: 3.1.0** |
| D2 | Document file format | (1) **JSON** (`contracts/asyncapi/asyncapi.json`) — every file under contracts/ is JSON today (openapi.json, envelope-v1.json, 10 payload schema/fixture files, workflow-graph.json); cross-check evidence lives in the README table either way — RECOMMENDED · (2) YAML (`asyncapi.yaml`) — AsyncAPI ecosystem convention (CLI examples, Studio, generators are YAML-first), hand-authored document | **CONFIRMED: JSON — `contracts/asyncapi/asyncapi.json`** |
| D3 | Message payload wiring | (1) **Envelope-first (wire truth)**: `message.payload` $refs `../events/json-schema/envelope-v1.json` (the record on the topic IS the envelope); per-event payload schemas linked per message (description + `x-payload-schema`); the 3 declared-surface events carry a "payload schema pending (S16-30)" note — RECOMMENDED · (2) payload-first: `message.payload` $refs the per-event schema (5 events); envelope documented once in info/description; declared events `payload: type object` + S16-30 note | **CONFIRMED: envelope-first** — still subject to the P1.5 spike verdict on external `$ref` resolution (verdict tree below) |
| D4 | DLQ + smoke topic scope | (1) **8 business topics as channels; DLQ mirrors (8) + smoke topic (1) documented in the README as an explicit scope note** (DLQ: no message contract today — no runtime producer, DB-pointer disposition via `dlq_messages`; smoke: the catalogue says "deliberately not part of the business contract surface") — RECOMMENDED · (2) DLQ mirrors also as description-only channels (claims channel surface without a contract) · (3) everything as channels (invents a contract that does not exist — rejected) | **CONFIRMED: 8 business channels + README scope note** |
| D5 | Validation enforcement | (1) **Local validation with the pinned @asyncapi/cli during the task; command + output recorded in the README "Verify" section and the devlog; no CI gate** (the acceptance bar is claims-cross-check + link resolver + diff check; CI docs gating is S16-19 territory) — RECOMMENDED · (2) add `scripts/check-asyncapi.sh` gate now (CI wiring with node in the runner unverified — scope creep into the CI surface) · (3) Gradle unit test validating the doc against the AsyncAPI meta-schema (repo-native, more code) · (4) no automated validation | **CONFIRMED: local pinned-CLI validation, no CI gate** |

## Verified facts (re-derived against the tree 2026-12-18 at `cf1708d` — never recall from memory)

| # | Fact | Evidence (file:line) |
|---|---|---|
| 1 | `contracts/asyncapi/` ABSENT; `contracts/` holds `events/`, `openapi/`, `workflow-graph/` (+ `AGENTS.md`). | `ls contracts/` |
| 2 | Task registered as the S16-10 D4 follow-up; S16-30 (P2) is the sibling follow-up for the 3 declared-surface payload schemas. | plan :2712-2720; `docs/devlog/sprint-16-e2e-documentation-release-candidate.md:190`; S16-10 plan :30 |
| 3 | Topic catalogue: 8 business topics + 8 DLQ 1:1 mirrors + 1 smoke topic `agentflow.smoke.correlation.v1` ("deliberately not part of the business contract surface", 1 partition, no DLQ mirror). | `docs/architecture/kafka-topics.md:66-75`, `:90-99`, `:119-139` |
| 4 | Producer truth (code, via outbox): `run-requested` (RunService), `run-resumed` + `run-rejected` (ApprovalService), `ingestion-requested` (DocumentService), `indexed` (IngestionService) — five producers. Declared surface, NO producer: `step-ready`, `run-cancelled`, `run-finished` (S16-27 marking). Line citations from S16-10 fact 7 (RunService.java:577-587 etc.) — RE-DERIVE at dispatch time. | `kafka-topics.md:68-75`; `infra/kafka/topics/README.md:34-39`; S16-10 plan fact 7 |
| 5 | Consumer truth: ONLY `DocumentIndexingWorker` (ingestion/worker/) consumes `ingestion-requested` — KafkaConsumer poll loop, inbox dedup, ack only after a durable outcome. NO in-app consumer for the four `agentflow.workflow.*` topics (run journey is DB-polling driven, ADR-033 Option A). `run-resumed`/`run-rejected`/`indexed` → downstream logical surfaces, no named runtime consumer. | `apps/agentflow-app/src/main/java/com/example/agentflow/ingestion/worker/DocumentIndexingWorker.java:44-60`; `kafka-topics.md:218-283`, `:279-283` |
| 6 | Partition keys: `tenantId:runId` (workflow events), `tenantId:documentId` (document events); the `EventKey` convention; the outbox row stores the same value (`outbox_events.event_key`). | `kafka-topics.md:183-209` |
| 7 | Envelope v1: 10 fields (9 required + optional `causationId`), `additionalProperties: false`, `aggregateType` pattern `^[a-z][a-z0-9_-]{0,63}$` (ADR-034), `$id` `https://agentflow.local/schemas/event-envelope/1.0.0.json`. | `contracts/events/json-schema/envelope-v1.json`; `contracts/events/README.md:11-37` |
| 8 | Five per-event payload schemas + payload-only examples exist (S16-10). The 3 declared-surface events have NO payload schemas — S16-30 pending (P2). | `contracts/events/json-schema/` listing; `contracts/events/README.md:70-97` |
| 9 | Spelling vocabulary: eventTypes use DOTS for workflow events (`workflow.run.requested.v1`), a hyphen inside `document.ingestion-requested.v1`; topic names are kebab-case (`agentflow.workflow.run-requested.v1`). The doc must byte-match both. | S16-10 fact 7; envelope `examples` |
| 10 | Wire headers: `traceparent` + `correlation_id`/`causation_id` travel in the record HEADERS (producer re-asserts them at publish; `KafkaMessageDeliverer`/`MessagingTracing`); the envelope BODY carries its own `correlationId`/`causationId` fields. | `kafka-topics.md:389-395` |
| 11 | KafkaTopic CR config (the topology half): partitions 3 (event) / 1 (DLQ, smoke); `retention.ms` 604800000 / 2592000000; `retention.bytes` 536870912 / 134217728; `max.message.bytes` 262144; `cleanup.policy: delete`; `spec.replicas` + `min.insync.replicas` deliberately ABSENT (profile inheritance); `auto.create.topics.enable: false`. | `infra/kafka/topics/README.md:88-114`, `:139-152`; `kafka-topics.md:159-170` |
| 12 | ⚠ markers to resolve in the same change: `docs/README.md:122` (tree line), `docs/README.md:164` (table line), `kafka-topics.md:457-458` (Related bullet). `contracts/AGENTS.md:9` already describes `asyncapi/` (protected file — its "(P1)" tag needs no edit, no consent gate); root `AGENTS.md:33` already lists it. | greps above |
| 13 | Records anchors: devlog sprint-16 — highest-id sibling section = S16-28 (:192) → the new `## S16-29` heading goes DIRECTLY ABOVE it (between the S16-10 section :176 and S16-28 :192); Contents TOC at :5; `docs/devlog/README.md:7` range line "S16-01 … S16-28" → "… S16-29"; CHANGELOG Unreleased `### Added` is newest-first (current top entry S16-25) → terse entry on top, `[detailed]` anchor derived with the slugger recipe. | `grep -n '^## ' devlog`; `sed` outputs |
| 14 | Verification tooling: node v26.12.1 + npx 11.20.0 present on the host; `@asyncapi/cli` latest 6.3.1, `@asyncapi/specs` latest 6.11.1 (npm view, 2026-12-18); NO AsyncAPI tooling pinned in the repo; NO CI job validates asyncapi/markdown/links (`.github/workflows/security.yml` has no such job); link resolver = the skill script `check-links.py` (`python3 <skill>/scripts/check-links.py <md-files>`). | terminal outputs; skill routing table |
| 15 | AsyncAPI spec facts (official sources, 2026-12-18): 3.1.0 released 2026-01-31 (minor, no breaking changes vs 3.0.0, adds ROS 2 bindings; official tooling updated); 3.0.0 released 2023-12-05. | asyncapi.com release notes; github.com/asyncapi/spec releases |
| 16 | Spotless is a Java-only formatter (root `build.gradle.kts:54-64`, Google Java Format) — new JSON/YAML/MD files are untouched by it; no Gradle gate reads `contracts/asyncapi/` (`EventContractTest` reads `contracts/events/` via `vent.contract.dir`; the OpenApi gate reads `contracts/openapi/`; `build.gradle.kts:309` reads only the workflow-graph fixtures). | `build.gradle.kts` greps |
| 17 | Tree clean at `cf1708d` (main); S16-19 (CI docs gate) NOT landed; `.gitattributes` = `text=auto eol=lf` — new files must land LF. | `git status`; `.gitattributes` |

## Spike gate (P1.5 — evidence-first, ORCH, before any dispatch)

Settles two facts the plan depends on; the verdict tree is pre-written so the executor follows a
recorded branch instead of re-deriving:

1. Pin the CLI: `npm view @asyncapi/cli version` (6.3.1 as of 2026-12-18 — re-check at run time).
2. Write a MINIMAL AsyncAPI document (JSON, D2 CONFIRMED) in the native scratch dir at spec
   version 3.1.0 (D1 CONFIRMED), carrying a relative external `$ref` to
   `contracts/events/json-schema/envelope-v1.json` (or a per-event payload schema); run
   `npx -y @asyncapi/cli@<pin> validate <file>` foreground → log → `echo EXIT=$?`.

**Verdict tree:**

- **PASS** (doc validates + the external `$ref` resolves) → proceed with the D3 chosen branch; pin
  the CLI version in the WS-A brief and the README "Verify" section.
- **`$ref` FAILS** → STOP and escalate to the user with options (do NOT improvise; do NOT copy
  schemas into `contracts/asyncapi/` — one source of truth): (i) an alternative ref form the
  pinned CLI supports, (ii) restructure the D3 wiring to description-only links, (iii) a different
  validation tool. The dependent workstream (WS-A) stays conditional until the verdict lands.
- **Spec version FAILS** (the pinned CLI rejects the D1 version) → pin a CLI version that supports
  it, or re-gate D1 with the user.

Scope-conflict rule for every conditional workstream: when a verdict demands work outside the
confirmed scope, it stops before any out-of-scope edit and escalates — the narrower confirmed
decision wins; the out-of-scope fix becomes a registered follow-up carrying the spike's evidence.

**Spike result (2026-12-18, PASS):** pin `@asyncapi/cli@6.3.1` (re-checked via `npm view`); the
minimal JSON document at spec 3.1.0 validated **EXIT=0** with the external relative `$ref`
`../events/json-schema/envelope-v1.json` resolving cleanly ("File ... and referenced documents
don't have governance issues") — D3 envelope-first wiring is UNBLOCKED. The first attempt failed
on document STRUCTURE, not `$ref`: 3.x removed channel-level `publish`/`subscribe`. Verified
3.1.0 structure (read from the @asyncapi/specs 6.11.1 schemas bundled in the npx cache — the
exact schemas the pinned CLI validates against):

- Root: `asyncapi` + `info` required; top-level `channels`, `operations`, `servers`, `components`,
  `defaultContentType`, `id`.
- Channel props: `title`, `description`, `address` (the topic name), `bindings`, `externalDocs`,
  `messages`, `parameters`, `servers`, `summary`, `tags` — `additionalProperties: false`, no
  required fields. NO channel-level operations in 3.x.
- Operation (top-level `operations` map): required `action` (`send`|`receive`) + `channel` ($ref,
  e.g. `#/channels/agentflow.workflow.run-requested.v1`); optional `title`, `description`,
  `bindings`, `externalDocs`, `messages`, `reply`, `security`, `summary`, `tags`, `traits`.
- Message props: `title`, `description`, `examples`, `deprecated`, `bindings`, `contentType`,
  `correlationId`, `externalDocs`, `headers`, `name`, `payload`, `summary`, `tags`, `traits`
  (no required fields).
- Server: required `host` + `protocol` (free string); kafka server binding carries
  `schemaRegistryUrl` etc. (unused here).
- Kafka binding 0.5.0: channel `{topic, partitions, replicas, topicConfiguration{cleanup.policy,
  retention.ms, retention.bytes, delete.retention.ms, max.message.bytes, confluent.*}}`; message
  `{key (Reference|schema), schemaIdLocation, schemaIdPayloadEncoding, schemaLookupStrategy,
  bindingVersion}` — the partition key IS expressible via `message.bindings.kafka.key`; operation
  `{groupId, clientId, bindingVersion}` — consumer groups ARE expressible on receive operations.
- Schema cache path (same machine): `C:\Users\andro\AppData\Local\npm-cache\_npx\75634bd08fbee308\node_modules\@asyncapi\specs`
  (`definitions\3.1.0\*.json`, `bindings\kafka\0.5.0\*.json`). The npx cache is warm — validate
  runs take seconds.

## Decomposition — phases and workstreams

Owners: ORCH = orchestrator (this session), SUB = subagent via `delegate_task`. ∥ = may run in
parallel; Gradle-owning workstreams are strictly SEQUENTIAL (not applicable here — no child runs
Gradle; the full `check` gate runs once in P4, orchestrator-owned).

| Phase | WS | Owner | Workstream | Files (ownership) | Deliverable | Verification |
|---|---|---|---|---|---|---|
| P0 | Recon | ORCH | Verify state; catalogue surfaces, markers, tooling | — (read-only) | fact table above | done 2026-12-18 |
| P1 | Gates | ORCH+user | D1–D5 decisions | this file | CONFIRMED decisions | done 2026-12-18 — all five answered; plan patched same turn |
| P1.5 | Spike | ORCH | Pinned CLI validates a minimal doc + external `$ref` | native scratch | CLI pin + `$ref` verdict | spike log + EXIT code |
| P2 | WS-A | SUB | Author `contracts/asyncapi/asyncapi.json` + `README.md` (cross-check table: every claim → file:line or schema link) | `contracts/asyncapi/**` only | valid doc + README | CLI validate EXIT=0; per-claim evidence |
| P3 | Markers | ORCH | Resolve the ⚠ markers (`docs/README.md:122`, `:164`; `kafka-topics.md:457-458`) → real links to the landed doc | those 2 files | no stale planned markers | grep `⚠ planned` near asyncapi → 0 live hits |
| P4 | Parent verify | ORCH | Re-run CLI validate; link resolver over changed/new md; `git diff --check`; spot re-derive ≥3 claim citations; changeset vs ownership; HEAD unmoved; ONE full `check --rerun-tasks` (PR-gate insurance — no Java surface changed, expected green) | — | green-gate evidence | commands + logs |
| P5 | Records | ORCH | devlog `## S16-29` section (directly above the S16-28 heading) + Contents line; devlog README range line → S16-29; CHANGELOG `### Added` terse entry (newest-first, anchor via slugger, sanity-checked against two shipped sibling anchors) | devlog, `docs/devlog/README.md`, `CHANGELOG.md` | records landed | placement grep; anchor sanity; `git diff --check` |
| P6 | Review | SUB (fresh, read-only) | Changeset conformance + re-derive EVERY claim against the tree/code (records are claims, not evidence); invariants sweep | — (no edits, no Gradle, no commits) | verdict + severity-graded findings | structured output schema; parent re-derives citations before applying |
| P7 | Report | ORCH | Final report in Russian | — | status / evidence / acceptance table | — |

Sequencing: P1 → P1.5 → P2 → P3 → P4 → P5 → P6 → P7. ONE implementation child (WS-A): the task is
a single cohesive artifact and splitting authorship across children forces contract renegotiation
— the parent owns every cross-cutting shape (payload wiring, key representation, honesty
markings). P3 stays orchestrator-inline: three small edits whose link text depends on WS-A's
final filenames. P6 is the fresh independent reviewer (implementer context breeds
self-confirmation).

## Subagent dispatch contracts (parent owns; each brief is self-contained)

Every brief carries: repo root (`D:\Project\AI\AGENTFLOW`), task id, this plan's verbatim task
text, the CONFIRMED D1–D5 decisions, the spike verdict + pinned CLI version + exact validate
command, the relevant VERIFIED FACTS rows (re-checked at dispatch time — line citations re-derived
with fresh greps, never recalled), the ownership ALLOWLIST and the do-not-touch list, repo
conventions a child cannot infer, exit-code discipline (foreground command → log file → `echo
EXIT=$?` → read the log; never a piped exit code), and the report schema: files changed,
validation result with an `actual_exit_code` integer, `docs_summary_for_changelog` (one terse
entry), follow-ups discovered, observed spec facts.

- **WS-A brief additions:**
  - ALLOWLIST: create/modify `contracts/asyncapi/**` ONLY. Do-not-touch: everything else —
    `docs/`, `infra/`, `contracts/events/**`, `contracts/openapi/**`, ALL `AGENTS.md` files
    (protected targets), devlog, CHANGELOG, plan files, `.github/`, build files. NO Gradle. NO
    git commits or any git write.
  - Conventions: English artifacts; LF line endings (`.gitattributes`); exact spellings byte-matched
    against the catalogue (kebab topics; dotted workflow eventTypes; hyphen inside
    `document.ingestion-requested.v1`); NO secrets/real data/full prompts in examples
    (`contracts/AGENTS.md:19`); `tenantId` = correlation/routing only, never an authorization
    source (invariant 1); at-least-once + idempotency, NEVER exactly-once (invariant 3);
    declared-surface honesty — never claim a producer/consumer that does not exist in code
    (S16-26/27 markings; ADR-033 DB-polling decision); mirror the structure of
    `contracts/openapi/README.md` + `contracts/events/README.md` for the new README.
  - Parent-owned design contracts (the child does NOT renegotiate these): servers block = one
    Kafka server entry, url/description derived from `infra/kafka/cluster/kafka.yaml` + the compose
    listener (verify against the files; no credentials); partition-key representation — verify
    against the AsyncAPI 3.x kafka-binding spec whether a key field exists (do not guess from
    memory); if not, description/`x-` extension; message headers = `traceparent`,
    `correlation_id`, `causation_id` (fact 10); info block = title, doc version `1.0.0`,
    description linking the catalogue + envelope + ADR-002/003/004/033/034.
  - D3/D4/D2 branches exactly as CONFIRMED at the gate; the 3 declared-surface events carry the
    S16-30 pending note (do NOT create their payload schemas — S16-30 owns them).
- **P6 reviewer brief additions:** expected changeset = `contracts/asyncapi/**` + `docs/README.md`
  + `docs/architecture/kafka-topics.md` + devlog + `docs/devlog/README.md` + `CHANGELOG.md` + this
  plan file (any deviation is itself a finding); READ-ONLY (no file edits, no Gradle, no commits;
  `npx validate` allowed as a read-only re-check); re-derive every cross-check-table row against
  the tree/code (the file:line resolves to the claimed fact; spellings byte-compared); invariants
  sweep (tenantId correlation-only, at-least-once, declared-surface honesty, no secrets, markers
  removed); records placement (devlog heading directly above S16-28, Contents line, CHANGELOG
  newest-first, anchor); structured verdict schema (verdict enum + severity-graded findings with
  file/location/issue/suggestion).

## Verification commands (exact, exit-code discipline)

```bash
# P1.5 spike (ORCH, native scratch)
npm view @asyncapi/cli version    # the pin
npx -y @asyncapi/cli@<pin> validate "$TMPDIR/s16-29-spike.json" > "$TMPDIR/s16-29-spike.log" 2>&1; echo EXIT=$?

# P2 WS-A (child)
npx -y @asyncapi/cli@<pin> validate contracts/asyncapi/asyncapi.json > <absolute-native-log> 2>&1; echo EXIT=$?

# P4 (ORCH)
# re-run the validate command above
python3 "C:/Users/andro/AppData/Local/hermes/skills/software-development/agentflow-sprint-execution/scripts/check-links.py" \
  contracts/asyncapi/README.md docs/README.md docs/architecture/kafka-topics.md \
  docs/devlog/sprint-16-e2e-documentation-release-candidate.md CHANGELOG.md
git diff --check
# spot re-derive >=3 cross-check citations with fresh greps; git status --short vs the changeset;
# git rev-parse HEAD must be unmoved (cf1708d)
# PR-gate insurance (no Java surface changed — expected green):
./gradlew :apps:agentflow-app:check --rerun-tasks > "$TMPDIR/s16-29-check.log" 2>&1; echo EXIT=$?
```

Never trust a piped exit code; read the log. `--rerun-tasks` everywhere: a cached green is a false
green. A green `BUILD SUCCESSFUL` tail without reading the JUnit XML proves nothing (P4 reads the
XML aggregates for the record).

## Acceptance criteria map

| Criterion (plan text :2714-2715) | Evidence path |
|---|---|
| Результат: "contracts/asyncapi/ содержит AsyncAPI-описание, сверенное с каталогом kafka-topics.md, event-схемами и кодом (producer/consumer-сторона)" | WS-A artifact (producer/consumer side follows the S16-26/27 truth, fact 4/5); P4 citation spot re-derive; P6 reviewer re-derives every cross-check row |
| Результат: "описаны именование топиков, ключи, payload-ссылки на contracts/events/json-schema" | WS-A: topic names byte-matched against the catalogue (fact 3/9); partition keys per fact 6 + the D3/wiring decision; payload $refs/links to `envelope-v1.json` + the 5 per-event schemas; the 3 declared events → S16-30 pending note |
| Приёмка: "каждое утверждение описания сверено с кодом/каталогом (file:line или ссылка на схему)" | The README cross-check table (one row per claim) + P6 re-derivation |
| Приёмка: "link resolver чист" | P4 `check-links.py` over every changed/new md → 0 broken |
| Приёмка: "git diff --check чист" | P4 |

## Scope guards

- NO S16-30 payload schemas (separate P2 task) — the doc references them as pending.
- NO CI gate / `security.yml` edit unless D5 chooses one.
- NO ADR: the doc DESCRIBES existing contracts — no guarded-contract change, no new module edge,
  no invariant abandoned (no AGENTS.md trigger fires). The doc's own versioning rule (breaking
  change → new major version) is noted in `contracts/asyncapi/README.md`.
- NO protected-file edits (any `AGENTS.md`): `contracts/AGENTS.md:9` stays accurate as-is.
- One PR = one problem; no commits/push/merge until the user commands them.

## Execution log

- **2026-12-18 P0 (recon):** done — fact table above; tree clean at `cf1708d`; markers located
  (fact 12); tooling surveyed (fact 14: node/npx present, CLI 6.3.1 latest, no CI asyncapi job);
  spotless confirmed Java-only (fact 16).
- **2026-12-18 P1 (gates):** done — one clarify form, all five answered per the recommendations:
  D1=3.1.0, D2=JSON (`asyncapi.json`), D3=envelope-first, D4=8 business channels + README scope
  note, D5=local pinned-CLI validation (no CI gate). This plan patched in the same turn.
- **2026-12-18 P1.5 (spike):** PASS — pin `@asyncapi/cli@6.3.1`; minimal 3.1.0 JSON document
  validates EXIT=0; external relative `$ref` to `envelope-v1.json` resolves (D3 unblocked).
  First attempt failed on 3.x STRUCTURE (no channel-level `publish`) — the corrected structure was
  verified against the bundled @asyncapi/specs schemas and recorded under the spike gate. The
  temporary spike file was deleted after the verdict.
- **2026-12-18 P2 (WS-A):** done — subagent authored `contracts/asyncapi/asyncapi.json` (47,103 bytes) +
  `README.md` (16,437 bytes, 25-row cross-check table); child validate EXIT=0 (one iteration: the kafka
  operation binding's `groupId` must be a JSON Schema object — pinned as `const`, a bare string fails).
  Two conflicts recorded in the README Observations (wire headers camelCase vs span attributes snake_case
  — code wins; the eventType spelling split — S16-30 settles it).
- **2026-12-18 P3 (markers):** done — `docs/README.md:122` (tree line) + `:164` (table line) and
  `kafka-topics.md:457-458` (Related bullet) flipped from ⚠ planned to real links; the resolver caught
  one wrong relative path in the `docs/README.md` patch (`contracts/…` instead of `../contracts/…`)
  — fixed same turn; ⚠ planned near asyncapi → 0 live hits.
- **2026-12-18 P4 (parent verify):** done — validate re-run EXIT=0; HEAD unmoved (`cf1708d`); changeset
  = ownership; `git diff --check` clean; LF/no-CR/no-trailing-ws/final-LF on both artifacts; citations
  spot-re-derived (RunService.java:580-587; ApprovalService.java:504/520/533/553; DocumentIndexingWorker.java
  :113/116/356-358/465; KafkaMessageDeliverer.java:356-361/366; CorrelationHeaders.java:61-63/73-76/85-86;
  MessagingTracing.java:33/36; OutboxEvent.java:166; kafka.yaml:32-44/126/149-154; agentflow-ingestion-worker
  .yaml:49; topic names/partitions/config in both topic yamls; the six ADR files) — all land on the
  cited lines; link resolver over the changed non-record docs: 81 links, 0 broken; full `check --rerun-tasks`:
  BUILD SUCCESSFUL, 8 tasks, EXIT=0; JUnit XML 296 classes / 2476 tests / 0 failures / 0 errors / 0 skipped.
- **2026-12-18 P5 (records):** done — devlog `## S16-29` section inserted directly above the S16-28
  heading (line 193) + Contents line above the S16-28 TOC line; `docs/devlog/README.md:7` range →
  S16-29; CHANGELOG terse entry on top of Unreleased/Added (above S16-25); anchor derived with the slugger
  recipe (sanity-checked byte-exact against the shipped S16-27/S16-28 anchors); resolver over the records:
  430 links, 0 broken; corruption greps clean; `git diff --check` clean.
- **2026-12-18 P6 (fresh review):** done — read-only subagent (no shared context): APPROVE. All 25
  cross-check rows re-derived; validate re-run EXIT=0; D1–D5 honored; invariants clean; records +
  anchors verified; hygiene clean. Findings: 4 MINOR citation-range (rows 1/13/15/23) + 1 NIT (plan
  EOF newline) — parent re-derived each claim; all applied in this change (row 15 corrected to
  :238-252 — the record text's own end; the reviewer's :238-257 approximation
  landed mid-sentence).
- **Next:** P7 final report delivered (2026-12-18). Nothing committed until the user commands it.
