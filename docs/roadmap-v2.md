# Roadmap v2 — deferred optional work

> **Status:** Backlog document — per-entry status is `Deferred to v2` or `Decided` (legend below).
> **Task:** `S16-17` (roadmap v2) — `AGENTFLOW_ARCHITECTURE_AND_PLAN.md` §17 (P2 list).
> **Owner:** engineering
> **Purpose:** record the optional work deferred from the v1/P0 MVP with priority and hypothesis, so it never blocks the MVP and never re-enters scope silently.

This document is the v2 backlog of optional enhancements deferred from the v1/P0 MVP, recorded per task `S16-17`. Each entry carries a priority band, a hypothesis — the belief that keeps the item out of v1, plus the evidence that would falsify it — an entry criteria (the observable trigger that moves the item into planning), its P0 impact (why the P0 MVP does not depend on it), evidence and status. Acceptance of `S16-17`: the optional enhancements do not block the P0 MVP; no entry below is claimed as a P0 dependency.

**Scope.** Per the root plan's §17 P2 list, every P2 item becomes a full entry here: the seven items named by `S16-17` (entries 1–7) plus three more — the `GET /runs/{id}` cache (entry 8, recorded as decided by S14-18), multi-agent negotiation (entry 9) and multi-region (entry 10).

**Relationship to product-scope.** [product-scope.md](product-scope.md) owns the scope boundaries — it is the single source of truth for "what v1 does and does not do" — and this document links to it and never copies it. The product-scope §5 exclusions that are NOT §17 P2 items — OCR, billing, multi-org SaaS, custom user-authored graphs — stay owned by product-scope.md and get no roadmap entry here. (The remaining §5 rows are forbidden invariants or never-promised behaviors, not deferred work.)

**Legend.**

- **Priority — relative v2 bands only.** `High` / `Medium` / `Low` rank entries inside this backlog: which deferred item to plan first once its trigger appears. This vocabulary is deliberately NOT the root plan's P1/P2 vocabulary — the bands here say nothing about plan task priorities.
- **Status — two values.** `Deferred to v2`: the entry is backlog; its entry trigger is unmet at writing time. `Decided`: a closed decision is recorded here (entry 8 only); the entry links the decision document and is never reopened without contradicting measurement evidence.

**Honest note.** At writing time (2026-12-23) no entry carries `High`: every recorded entry trigger is unmet — each entry's criteria cite the evidence that keeps it deferred. A band is raised only when its trigger is observed and recorded, never in advance.

---

## Summary

| # | Entry | Priority | Entry criteria (trigger) | Status |
|---|---|---|---|---|
| 1 | Debezium CDC (replacing outbox polling) | Medium | S06-15 CDC gate breached (publish delay / poll load) | Deferred to v2 |
| 2 | Qdrant comparison (standalone benchmark vs pgvector) | Low | End-of-project experiment decision, or measured retrieval-quality pressure | Deferred to v2 |
| 3 | Reranker / eval expansion | Medium | Curated eval corpus shows grounding gaps | Deferred to v2 |
| 4 | Multi-model routing | Low | Second-provider product requirement (plus an ADR) | Deferred to v2 |
| 5 | Semantic cache | Low | Measured repeated-query load justifies embedding-cache complexity | Deferred to v2 |
| 6 | Workflow UI (full panel) | Medium | Persona demand beyond the browser/CLI demo | Deferred to v2 |
| 7 | Advanced autoscaling (queue-lag based) | Low | Sustained load growth eroding the recorded SLO headroom | Deferred to v2 |
| 8 | GET /runs/{id} cache | — (decided) | New measurement evidence contradicting S14-18 | Decided (S14-18) |
| 9 | Multi-agent negotiation | Low | Explicit product requirement for negotiation | Deferred to v2 |
| 10 | Multi-region | Low | Production-scale multi-zone requirement | Deferred to v2 |

---

## Entries

### 1. Debezium CDC (replacing outbox polling)

**Priority:** Medium
**Hypothesis:** The shipped polling outbox is cheap enough at v1 scale that a CDC stream adds operational complexity without a measurable benefit — falsified when the S06-15 numerical gate shows polling no longer suffices: a propagation-latency requirement the polling worst case exceeds, due-scan poll load becoming a material share of capacity, or a need to react between polls.
**Entry criteria:** The S06-15 CDC justification gate in the [outbox polling benchmark](architecture/observability/outbox-polling-benchmark.md) is breached — any of its three quantitative conditions (propagation latency becomes a requirement; poll load becomes a meaningful, continuous share of worker capacity; the system must act between polls). Re-run the benchmark before any CDC ADR and compare like-for-like.
**P0 impact:** The P0 MVP does not depend on CDC: the polling publisher ([ADR-004](adr/ADR-004-transactional-outbox.md), `OutboxPublisherService#pollOnce` in the `messaging` module) is the shipped, measured mechanism — the benchmark records publish delay and poll load, and the S16-14 final report passes the commit-to-publish SLO with polling in place. CDC is an optimization over a shipped mechanism, not a dependency.
**Evidence:** [outbox polling benchmark](architecture/observability/outbox-polling-benchmark.md) ("Polling outbox — publish delay, poll load and the CDC justification gate"; status Observation — the polling/CDC decision is not made there; "CDC is not connected"); [ADR-004](adr/ADR-004-transactional-outbox.md) ("ADR-004. Transactional outbox between PostgreSQL and Kafka", Accepted); code: `apps/agentflow-app/src/main/java/com/example/agentflow/messaging/application/OutboxPublisherService.java` (method `pollOnce`).
**Status:** Deferred to v2.

### 2. Qdrant comparison (standalone benchmark vs pgvector)

**Priority:** Low
**Hypothesis:** pgvector plus PostgreSQL full-text search is sufficient for the P0 retrieval scenario, so a second vector backend is comparison-only work — falsified when measured retrieval quality or scale shows pgvector+FTS is the binding constraint on the core scenario's citations.
**Entry criteria:** The end-of-project experiment decision is made, or measured retrieval-quality/scale pressure on the pgvector+FTS stack is recorded.
**P0 impact:** The P0 scenario's retrieval ships on pgvector + PostgreSQL FTS only — hybrid search with the tenant filter inside the query, before top-k ([rag/pipeline.md](rag/pipeline.md), S10-14/15/16); no Qdrant code exists in `apps/` or `infra/` (verified by grep at writing time). The P0 MVP depends on neither a comparison nor a second backend.
**Evidence:** [product-scope.md](product-scope.md) §5 ("Qdrant / other vector stores" row: "pgvector + FTS only for MVP; comparison is an end-of-project experiment.") and §7 (Storage row, v2 column: "Qdrant comparison, large-scale indexing"); [rag/pipeline.md](rag/pipeline.md) (the hybrid search halves).
**Status:** Deferred to v2.

### 3. Reranker / eval expansion

**Priority:** Medium
**Hypothesis:** The hybrid pgvector+FTS retrieval plus a curated, deterministic eval corpus keeps the core scenario's citations grounded, so a reranker or a live eval program is not yet needed — falsified when the curated eval corpus shows grounding gaps that hybrid rank fusion cannot fix.
**Entry criteria:** The curated eval corpus shows grounding gaps — the fixed question set exposes retrieval misses or citation gaps that justify a reranker or an expanded eval framework.
**P0 impact:** Current retrieval plus citation validation meets the P0 core scenario: hybrid retrieval, deterministic rank fusion, and the grounding policy that reports insufficient evidence rather than invented citations ([rag/pipeline.md](rag/pipeline.md)); the fixed eval set scores every Planner prompt/model change ([evaluation/README.md](evaluation/README.md)). No reranker code or product documentation exists — the only tree mentions are the task/plan texts and this backlog's own deferral records (verified by grep at writing time).
**Evidence:** [rag/pipeline.md](rag/pipeline.md) (hybridSearch / groundedAnswer / GroundingPolicy); [evaluation/README.md](evaluation/README.md) ("The fixed eval set every Planner prompt or model change is scored against (S09-14)"); [RAG eval corpus](evaluation/rag/corpus.md) (the S10-20 fixtures); [product-scope.md](product-scope.md) §7 (Evaluation row, v2 column: "Live LLM eval programs with SLOs").
**Status:** Deferred to v2.

### 4. Multi-model routing

**Priority:** Low
**Hypothesis:** One provider behind a port is a deliberate v1 constraint that keeps CI deterministic and the scope bounded — falsified when a product requirement for a second provider or model routing appears (which, per product-scope, is a scope change requiring an ADR).
**Entry criteria:** An explicit product requirement for a second provider or model routing; per [product-scope.md](product-scope.md) §6 and §9, such a request before go-live is a scope change that needs an ADR, not a v1 change.
**P0 impact:** The P0 MVP is single-provider by design: exactly one OpenAI-compatible `ChatModel` behind the provider port, with the deterministic fake provider serving CI ([product-scope.md](product-scope.md) §6; [provider-configuration.md](ai/provider-configuration.md)). Nothing in the P0 scenario requires routing between models.
**Evidence:** [product-scope.md](product-scope.md) §5 ("Second provider / model routing" row: "v1 = one provider; the port exists so a second is a later, isolated change."), §6 (one-provider constraint), §9 (a §7 item added before go-live is a scope change requiring an ADR); [provider-configuration.md](ai/provider-configuration.md) ("the deterministic fake provider every CI run uses"; the port-not-provider rule).
**Status:** Deferred to v2.

### 5. Semantic cache

**Priority:** Low
**Hypothesis:** An embedding/semantic cache adds invalidation and consistency complexity the v1 read path does not need — even the plain `GET /runs/{id}` read cache was measured as unnecessary — falsified when measured repeated-query load justifies the complexity.
**Entry criteria:** Measured repeated-query load (redundant identical or near-identical retrievals/reads at scale) justifies embedding-cache complexity. Note the Redis purpose enum is closed — any use beyond `{ratelimit, cache}` needs a design change first.
**P0 impact:** Not live and not needed: the closed `RedisPurpose` set is `{ratelimit, cache}` and the cache purpose is recorded as not needed ([redis-usage.md](architecture/redis-usage.md)); the P0 path needs no cache — the uncached `GET /runs/{id}` read path meets its target with ~6.3× headroom (S14-18). Distinct-decision note: S14-18 decided the plain `GET /runs/{id}` read cache not needed — that is a related but distinct decision from a semantic/embedding cache; this entry does not conflate them and does not reopen S14-18 (see entry 8).
**Evidence:** [redis-usage.md](architecture/redis-usage.md) (cache-purpose row: "Not live — S14-18 decided: not needed"; the closed-enum row); [S14-18 cache decision](load-tests/s14-18-cache-decision.md).
**Status:** Deferred to v2.

### 6. Workflow UI (full panel)

**Priority:** Medium
**Hypothesis:** The v1 persona operates through the REST API and a browser/CLI demo, so a full authoring/ops panel can wait without hurting the core journey — falsified when persona demand exceeds what the demo surface can serve.
**Entry criteria:** Persona demand beyond the browser/CLI demo — the analyst persona (or a later product-scope persona) needs authoring/ops workflows the REST + demo surface cannot serve.
**P0 impact:** The P0 release-gate scenario runs on REST + demo: the persona's primary surface is the REST API, the demo runs from a browser/CLI, and a full UI panel is explicitly v2 ([product-scope.md](product-scope.md) §2, §5, §7). The S16-14 final benchmark measured the HTTP create-run/status-polling path — no panel is involved.
**Evidence:** [product-scope.md](product-scope.md) §2 (Interface bullet: "A full UI panel is explicitly v2."), §5 ("Complex UI panel" row: "REST API + demo UI only; panel is v2."), §7 (Interface row, v2 column: "Full web authoring/ops panel").
**Status:** Deferred to v2.

### 7. Advanced autoscaling (queue-lag based)

**Priority:** Low
**Hypothesis:** A single kind-cluster/Compose topology with recorded SLO headroom is sufficient for the measured load, so queue-lag autoscaling (HPA) is premature — falsified when sustained load growth erodes the recorded headroom.
**Entry criteria:** Sustained load growth eroding the headroom recorded in the S16-14 final report; the infra rule is "HPA only after measurements" ([infra/AGENTS.md](../infra/AGENTS.md)).
**P0 impact:** The P0 MVP depends on no autoscaling: no HPA/autoscaling manifests exist in `infra/` (verified by grep at writing time); the release gate scopes a single kind-cluster/Compose topology, and the S16-14 final benchmark re-confirmed all five §12.3 SLO targets with headroom ("Achieved: all five targets. Unachieved: none.").
**Evidence:** [infra/AGENTS.md](../infra/AGENTS.md) ("HPA only after measurements"); [S16-14 final benchmark report](load-tests/final-report.md) §8 (verdicts: all five targets pass); [product-scope.md](product-scope.md) §7 (Deployment row, v2 column: "Multi-cluster GitOps, HPA").
**Status:** Deferred to v2.

### 8. GET /runs/{id} cache — DECIDED (S14-18)

**Priority:** — (decided item, no band)
**Hypothesis:** The S14-18 decision stands — the uncached `GET /runs/{id}` read path meets its target with headroom ("Decision recorded — the cache is NOT needed."; "the uncached read path is far under the ceiling"; p95 "met with ~6.3× headroom"), so no cache is built. This entry records the closed decision and links it; it is reopenable only by new measurement evidence contradicting S14-18 (the read path approaching its 250 ms target under sustained load), never by preference.
**Entry criteria:** New measurement evidence contradicting S14-18 — e.g. the uncached read path's p95 approaching its 250 ms target under sustained load. Absent such evidence the decision stays closed.
**P0 impact:** The P0 MVP does not depend on this cache: the decision doc records that the §12.3 target is reached without a cache, and the vacuous "warm cache" caveat was removed from the target wording by S14-18 itself.
**Evidence:** [S14-18 cache decision](load-tests/s14-18-cache-decision.md) ("Decision recorded — the cache is NOT needed."; "met with ~6.3× headroom"); [redis-usage.md](architecture/redis-usage.md) (cache purpose: "Not live — S14-18 decided: not needed").
**Status:** Decided (S14-18) — see [S14-18 cache decision](load-tests/s14-18-cache-decision.md); never reopened.

### 9. Multi-agent negotiation

**Priority:** Low
**Hypothesis:** The P0 shape is single-agent orchestration — one typed plan per run from the Planner, executed by allowlisted tools — so negotiation between agents is out of v1; falsified when an explicit product requirement for multi-agent negotiation appears, or when the single-agent shape is shown to be the binding constraint on a required scenario. Honest note: this is the thinnest-evidenced entry of the ten — the only recorded grounding is the root plan's §17 P2 list; no other repository document mentions negotiation (verified by grep at writing time).
**Entry criteria:** An explicit product requirement for multi-agent negotiation — a scenario the single-agent orchestration cannot serve.
**P0 impact:** Nothing in the P0 MVP depends on negotiation: the core scenario runs one Planner-produced typed plan per run through allowlisted tools ([product-scope.md](product-scope.md) §3, step 4).
**Evidence:** `AGENTFLOW_ARCHITECTURE_AND_PLAN.md` §17 (P2 list — "Multi-model routing, semantic cache, multi-agent negotiation." appears there only); zero hits for "multi-agent negotiation" in tracked `docs/`, `apps/` and `infra/` at writing time.
**Status:** Deferred to v2.

### 10. Multi-region

**Priority:** Low
**Hypothesis:** The MVP ships a single-cluster topology (Docker Compose / a single kind-cluster), so production-scale multi-zone HA can wait without affecting the core scenario — falsified when a production-scale multi-zone requirement appears.
**Entry criteria:** A production-scale multi-zone requirement — the product-scope §5 exclusion describes the deferred shape as "Production-scale multi-zone clusters with dozens of replicas".
**P0 impact:** The release gate is scoped to a single-cluster deployment: product-scope §5 excludes multi-region/multi-cluster HA from the MVP ("local Compose / single-kind-cluster only."), and the S16-14 final benchmark was measured on the local api-only stand — no multi-zone dependency exists in the P0 path.
**Evidence:** [product-scope.md](product-scope.md) §5 ("Multi-region / multi-cluster HA" row) and §7 (Deployment row, v2 column: "Multi-cluster GitOps, HPA"); [S16-14 final benchmark report](load-tests/final-report.md) (the single local stand).
**Status:** Deferred to v2.
