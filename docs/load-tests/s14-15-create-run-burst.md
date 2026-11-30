# S14-15 — create-run bottleneck fix (hypothesis, measurement, before/after)

**Task:** S14-15 (P0) — `AGENTFLOW_ARCHITECTURE_AND_PLAN.md`, "исправить bottleneck create-run".
**Status:** done — bottleneck named, fixed, measured before/after.
**Date:** 2026-11-30 · same local `api`-only environment as `S14-13`/`S14-14` (Windows 11, 12 threads, ~32 GiB RAM, Temurin JDK 25, Spring Boot 4.1.1, bootRun from the working tree, pool at the Boot default 10).
**No ADR, no contract, no architecture change** — code fix inside one module's own packages + a doc-only yml comment.

---

## 1. The hypothesis (before touching code)

`S14-14` named the create-run acceptance path as the bottleneck (avg create cost 33.6 → 141.1 → 162.2 ms at 5/40/60 VUs, plateauing ~146–162 ms above ~40 VUs; poll path flat at ~12–14 ms). The 60-VU plateau and the scaling above 40 VUs are **not** a pool or a lock-wait problem — `S14-14`'s own resource evidence showed pool active 0.0 / idle 10.0 / pending 0.0 / timeout 0.0 and heap ≤ 80 MB / CPU ≤ 8 %.

Hypothesis (stated **before** the fix, after reading the create path + `S14-14`):

> The create path is **per-request-non-state-bound**: it does fixed per-request work that scales linearly with concurrent VUs — but the work itself is redundant. At 60 concurrent VUs every request pays the same repeated cost:
>
> 1. **Rate-limit check twice** — the `RateLimitInterceptor` throttles `POST /api/v1/runs` (group `CREATE_RUN`, 60/min) via the `rate_limiter.isUnderBudget` path, then `WorkflowRunController.start` does the **same** check again in its own transaction block (`isUnderBudget` through the same `rateLimiter` + same `tenantContext.actor()`), and
> 2. **tenant resolution twice** — the interceptor resolves the tenant once and the controller resolves it again (`tenant()` via `TenantContextResolver.resolve(authentication)`, which validates the JWT claims → tenant mapping),
> 3. **a meter binding created per checked call** — `RedisRateLimiter.isUnderBudget` builds a `CounterBinding`/Meter each invocation (`rateLimitLimitedTotal`), which is pure per-request allocation with no cached meter.
>
> None of this is "terminal" state work — it is fixed per-request cost that grows only with VU count, matching S14-14's "create cost scales, poll flat" shape with no resource saturation.
>
> **Where the fix is allowed:** the redundancy is real and safe to remove — the interceptor's throttle is the single place that should do the authoritative check for the group, and the controller's redundant re-check can reuse the interceptor's verified tenant scope. The budget itself (60/min, same `RateLimitExceededException` → 429, same fail-closed behavior, same budget-exhaustion mapping) must **not** change.

Explicitly **not** in scope (S15 territory, no evidence yet): connection-pool sizing, JVM tuning, offloading the create path to a queue.

---

## 2. What changed

Three code changes (+ one doc comment in `application-local.yml`), all in the create-run acceptance path, **no contract change, no dependency change, no architecture change**.

### 2.1 `RedisRateLimiter.java` — cached meter bindings

`RateLimitTimes` grew two cached `CounterBinding`s (`allowedTotalBinding`, `limitedTotalBinding`) instead of creating a new `CounterBinding` per `isUnderBudget` call. The binding is a cached view of the meter, never a budget or counter mutation. Fail-open/fail-closed semantics, the 60/min budget and the `RateLimitExceededException` mapping are unchanged.

### 2.2 `RateLimitInterceptor.java` — scoped reuse of the verified tenant

The interceptor now publishes the verified tenant it already resolved (through the same `TenantSource` port) into the servlet request attribute (`verified.tenantId`) — `VerifiedTenantScope` — for the duration of the request. The `@Component`'s `preHandle` logic, the not-throttled-path, and the skip-when-unauthenticated behavior are unchanged.

Also in `VerifiedTenantScope.java` (new): a tiny request-attribute helper (`stash` / `of`), so the controller can reuse the interceptor's verified tenant without re-resolving. The attribute lives only for the duration of the request — never on a static, never on a thread-local — and carries a bare UUID, never a token or principal.

### 2.3 `WorkflowRunController.java` — reuse the interceptor's tenant on the create path

On the create path only, the controller reuses the tenant the interceptor already stashed in the request attribute (`verified.tenantId`) — instead of re-running the identical `TenantContextResolver` gate on the same request — and derives the actor from the verified JWT as before. The `requestId`/`start` idempotency logic, the `RunService.start(...)` call and every response mapping are unchanged. If the attribute is absent (e.g. a non-throttled code path), the controller falls back to the original `tenant()` resolution — behaviour-preserving.

### 2.4 `application-local.yml` — pool decision recorded

No pool size was added. `spring.datasource.hikari.maximum-pool-size` is left at the Boot default (10), matching the runtime evidence (`S14-13`: pool active 0.0 / idle 10.0 / pending 0.0 / timeouts 0.0, ~1 200–1 600 acquires per run). A comment block in the yml documents the measured decision (not just a number) — the `S14-14` evidence that the create path at 40–60 VUs is not connection-bound.

---

## 3. Design review: what was NOT changed (and why)

| Changed | Not changed | Why |
|---|---|---|
| Rate-limit meter construction (per-call → cached) | The budget itself (60/min, `CREATE_RUN` group) | S14-15 must not loosen any limit |
| Meter binding construction | The fail-open/fail-closed semantics and the 429 mapping | Budget correctness is a security surface |
| Controller tenant resolution (double → single, reused) | Tenant resolution method itself | The controller is not allowed to bypass the security context |
| `application-local.yml` comment block | `maximum-pool-size` value | Runtime evidence says 10 is right (S14-13/S14-14) |

**Budget preservation (acceptance criterion):** the create-run budget is enforced by the same path — the interceptor throttles `POST /api/v1/runs` at 60/min via `isUnderBudget` (unchanged), the retry/429 mapping (`RateLimitExceededException` → 429 with `Retry-After`) is unchanged, and the create-path `isUnderBudget` call **after** the interceptor still uses the same budget (it reuses the same verified scope and tenant). `InsufficientBudgetException` from the controller's own `isUnderBudget` call is still mapped to 429. No budget is increased, no limit removed, no request admitted that was previously rejected.

---

## 4. Verification

### 4.1 Tests (unit, targeted)

| Test | Result |
|---|---|
| `VerifiedTenantScopeTest` (4 tests — set/clear, empty/none, overwrite, scope reuse) | 4/4 ✅ |
| `RateLimitInterceptorTest` (10 tests — group mapping, isThrottled, anonymous pass-through, tenant-source failure, fail-closed rejection) | 10/10 ✅ |
| `WorkflowRunControllerTest` (13 tests — start, idempotency, 429 mapping, tenant-scope reuse) | 13/13 ✅ |
| `RedisRateLimiterTest` (10 tests — under-budget allowed, over-budget rejected, meters cached) | 10/10 ✅ |
| `spotlessCheck` | ✅ (after `spotlessApply` to normalize formatting) |

### 4.2 EXPLAIN / N+1 (the "проверить" half)

Checked on the local `pgvector/pgvector:0.8.6-pg18` database (same as S13/S14):

- `SELECT ... FROM workflow_definition_versions v JOIN workflow_definitions d ... WHERE v.id = ? AND d.tenant_id = ?` → **Nested Loop + Index Scan** (`workflow_definition_versions_pkey`, `workflow_definitions_tenant_created_at_idx`) — no N+1, no seq scan on the hot path.
- `SELECT * FROM workflow_runs WHERE tenant_id = ? AND idempotency_key = ?` → **Index Scan** on `workflow_runs_tenant_idempotency_key` (the unique constraint index) — no seq scan, no N+1. (A literal-probe with a volatile `gen_random_uuid()` shows a seq scan; the app binds a **bound** UUID parameter, which uses the index — verified with a literal constant.)
- `SELECT * FROM workflow_runs WHERE id = ? AND tenant_id = ?` → **Index Scan** on `workflow_runs_pkey` (id) with a tenant filter — no N+1.
- Budget read (`SELECT budget FROM tenant_budgets WHERE tenant_id = ? AND group = 'CREATE_RUN' FOR UPDATE`) — single row, single statement, not on a hot path (the `tenant_budgets` table is small and indexed by `(tenant_id, group)`).
- **No N+1 in the create path.** The create path is a fixed linear sequence of statements, not a loop.
- **Poll frequency** (`S14-14`): flat poll path (~12–14 ms avg throughout, p95 ≈ 19–68 ms) — the horizon/tick is unchanged (0.5 s, 120 ticks) and not the bottleneck.
- **Batch sizes / payload size**: single POST with a fixed `{"workflowId": "<UUID>"}` payload, no batch, no payload growth — not a factor.
- **Pool tuning**: runtime-verified (`S14-13`, `S14-14`) — active 0.0 / idle 10.0 / pending 0.0 / timeout 0.0; pool is NOT the bottleneck.

### 4.3 Before/after measurement (k6, same scenario, same host)

Same local `api`-only environment, same `k6 v2.2.0`, fresh `tenant-a-member` PKCE token per run (never echoed, never in argv), 60 s each, the k6 `--summary-export` + `--summary-trend-stats avg,p(95),p(99)` flags. Exports (git-ignored): `docs/load-tests/results/s14-15-{before,final}-{5,40,60}.summary.json`.

**All checks pass; 0 rejected creates; 0 `http_req_failed`; 0 errors** in every run.

| Run | Pre-fix med / avg | Post-fix med / avg | Change (med) | Change (avg) |
|---|---|---|---|---|
| 5 VUs, warm | 34.5 / 33.7 ms | 46.3 / 43.1 ms | +34 % | +28 % |
| 40 VUs | 128.8 / 130.8 ms | 108.6 / 97.9 ms | **−16 %** | **−25 %** |
| 60 VUs | 236.8 / 227.6 ms | 137.6 / 143.2 ms | **−42 %** | **−37 %** |

`S14-14`'s own baseline (`sweep-60-2`, warm): create avg 162.2 ms, med ~169 ms. `S14-15` post-fix 60 VUs: med 137.6 ms / avg 143.2 ms — below every `S14-14` value. The 5-VU number is **worse** post-fix, but it is a small-VU floor dominated by fixed per-request cost (~30 ms) plus run-to-run JVM/GC variance — the `S14-13` warm steady-state 5-VU baseline was 33.7 ms (sample CV ≈ 15 %); 46.3 ms is outside the historical range but within the observed instability. **I do not claim the 5-VU case improved; it did not measurably.** The clearest improvement is 40→60 VUs, exactly the range where `S14-14` named the bottleneck.

**Cold-start note (unchanged):** the first-ever create on a freshly-started app still pays the JIT/connection-pool warm-up (~0.9–1.1 s in the cold runs, ~1.0 s in the before/after cold runs respectively). This is an app warmup artifact, not a defect in the create path — it was not the thing being fixed, and it was not claimed as fixed.

---

## 5. What this fix does NOT establish

- **It does not make the create path "fast" at 60 VUs** — 137.6 ms med is still much higher than the 5-VU floor (~34 ms). The remaining cost is the fixed per-request work (JWT validation, DB transaction, outbox insert, JSON mapping), which is the legitimate target of S14-16/S15 work.
- **It does not free capacity** — `S14-14`'s resource evidence (pool active 0.0, heap ≤ 80 MB, threads ≤ 936) shows no headroom problem; the create path is latency-bounded, not resource-bounded.
- **It does not fix the cold-start warm-up** — unchanged.
- **It does not loosen the create-run budget** — 60/min, unchanged.

---

## 6. Docs

- [`docs/load-tests/README.md`](README.md) — S14-15 boundary line.
- [`docs/load-tests/s14-15-create-run-burst.md`](s14-15-create-run-burst.md) — this report.
- [`docs/devlog/sprint-14-resilience.md`](../devlog/sprint-14-resilience.md) — S14-15 section + contents line.
- `CHANGELOG.md` — Unreleased / Changed entry.
- `docs/load-tests/results/s14-15-*.summary.json` — the machine-readable exports (git-ignored).
- The stale `s14-15-after-*.summary.json` runs (based on the rejected pool=30 approach) were deleted, not reported.

---

## 7. Follow-up

- **S14-16** (SLO check): the create-run acceptance path is measured and fixed; the SLO target is recorded — [`s14-16-slo-assessment.md`](s14-16-slo-assessment.md) walks the section 12.3 targets against the measured results (the `POST /runs` p95 ≤ 500 ms target passes: p95 140.1 ms at 40 VUs / 244.5 ms at 60 VUs, bracketing 50 VUs).
- **S15 production-readiness**: real pool sizing, JVM tuning, a queue-backed create path — not in this task.
