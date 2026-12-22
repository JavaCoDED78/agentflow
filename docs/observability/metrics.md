# Metrics catalogue

- **Standards:** [`standards.md`](standards.md) — metric naming (`agentflow.<module>.<object>.<measure>[.unit]`),
  unit-suffixed names, bounded state labels, no identifiers in labels (invariant 9), no tenant/run/user ids
  anywhere (invariant 9). Every metric here registers on `io.micrometer.core.instrument.MeterRegistry`
  (the shared Prometheus registry in the app), never a hand-rolled global.
- **Scope:** the `workflowexecution` family (`S13-11`), the `messaging` family (`S13-12`), the
  `ai` / `usage` / `knowledgebase` / `toolexecution` / `ingestion` families (`S13-13`), the `redis`
  family (`S12-19`, `S13-22`), the `storage` family (`S07-06I`), the Boot-native HTTP/JVM/DB-pool
  meters (`S13-14` — the dashboard's data source), the PostgreSQL server metrics (`S13-23` —
  the exporter's own bounded set, the local-stack sibling of the CloudNativePG built-in metrics
  endpoint) and the Kafka broker/cluster exporter family (`S13-24` — the exporters' own bounded
  series: consumer lag, controller/KRaft quorum health, replication, latency, throughput).

## Machine-checked catalogue (`S13-19`)

The metric set in this document is the **machine-checked form**: [`TelemetryCatalogue`](../../apps/agentflow-app/src/main/java/com/example/agentflow/observability/TelemetryCatalogue.java) (`observability`, pure data — no Spring, no I/O) is the authoritative catalogue of every `agentflow.*` meter the app registers, and `TelemetryPrivacyTest` (`observability`, DB-free, run by `./gradlew :apps:agentflow-app:check`) fails the build when the two drift:

- a new `Counter`/`Timer`/`Gauge` appears in `src/main/java` with no catalogue entry (a new meter without a catalogue entry is rejected);
- a catalogue entry is not produced anywhere in the source tree (a stale catalogue is rejected);
- a builder carries a label key that is not in that metric's allowed set (an unlisted label is rejected — the no-label metrics stay label-free);
- a span attribute, span name or log key outside the closed vocabularies appears anywhere in the source tree (a forbidden signal is rejected).

The catalogue also fixes the **closed label value sets** — every label key has a code-defined set of lowercase values (never free text, never an identifier): `state` on `run.total` (`queued` / `running` / `waiting_for_approval` / `retry_wait` / `succeeded` / `failed` / `cancel_requested` / `cancelled`), `outcome` on the outbox counters (`delivered` / `transient_failure` / `ambiguous` / `permanent_failure`, and `retry` / `dead_letter` on the consumer), `outcome` on the tool timer (`succeeded` / `throttled` / `timed_out` / `faulted`), and `reason` on both provider error counters (`rate_limit` / `server_error` / `timeout` / `connection` / `client_error` / `unknown` / `concurrency_limited`). Add a new metric — or a label, attribute, span name or log key — to `TelemetryCatalogue` in the same change, or the S13-19 check fails. Boot-native meters (`http.server.requests`, `jvm.*`, `hikaricp.*`) are intentionally outside the catalogue: Boot-managed, bounded tags, documented in this document without an explicit entry.

---

## Workflow-execution metrics (`S13-11`)

- **Owner:** `workflowexecution` (`com.example.agentflow.workflowexecution`) — the runs, steps,
  retries, expired leases and cancellations a worker drives.

| Metric | Type | Unit / dimension | Labels | Meaning |
|---|---|---|---|---|
| `agentflow.workflowexecution.run.total` | Counter | count | `state` (target state: lowercased `WorkflowRunState`, bounded set) | Successful run transitions, one increment per transition, labelled with the **target** state. A terminal transition increments exactly once; the state label is the only label and never carries an id. |
| `agentflow.workflowexecution.run.duration.seconds` | Timer | seconds | none | A terminal run transition (`SUCCEEDED`/`FAILED`/`CANCELLED`/`TIMEOUT`) records one sample per run: `run.created_at` → the terminal transition (`Clock.instant()`, clamped at 0). A readable `RunView` is required; when absent the sample is skipped (no exception, no partial metric). |
| `agentflow.workflowexecution.step.duration.seconds` | Timer | seconds | none | One sample per handler invocation, measured from just before the handler (after the HUMAN_APPROVAL short-circuit and the pre-step limit check) through the step's conclusion — success, fault, or failure. No label (high-cardinality ids never appear). |
| `agentflow.workflowexecution.step.retry.total` | Counter | count | none | One increment per step actually moved to `RETRY_WAIT`. A step that exhausts the per-run retry budget and ends `FAILED` does **not** increment (no retry happened). |
| `agentflow.workflowexecution.step.cancelled.total` | Counter | count | none | One increment per successful step transition to `CANCELLED` (invariant 4 — no other path sets a step to CANCELLED). |
| `agentflow.workflowexecution.lease.expired.total` | Counter | count | none | One increment per expired-lease candidate scanned by the recovery scheduler (`findExpiredLeaseRuns`). Runs reclaimed AND runs that lost the claim increment this — it measures the **scan load**, not only re-claims. |
| `agentflow.workflow.recoveries` | Counter (existing, S07-09) | count | none | Successful recovery re-claims. Kept verbatim (predates the catalogue) — same semantics, do not rename; `agentflow.workflowexecution.lease.expired.total` is the S13-11 addition. |
| `agentflow.workflow.approvals.expired` | Counter (existing) | count | none | Approval expirations (existing). |

### Conventions

- **Never** add `tenantId`, `runId`, `userId`, `documentId`, `agentId` or any other identifier as
  a label — the `<module>` in the name carries the signal's home (`workflowexecution`), not the run.
- Unit suffixes: durations `*.seconds` (Timer), counts `*.total` (Counter), rates `*.rate` (counter
  + rate calculation at the dashboard, never a raw label).
- A counter increments exactly when a successful transition/claim occurs; a failed transition
  (`400` gate rejection, `409` lost race, step rejected by `enforcePreStepLimits`) increments
  nothing.
- Metering never fails a business operation: the run-duration and counter recorders are wrapped
  so a metering error is a debug-level log, never a transition failure.
- Two views of the same fact exist on purpose: `run.total{state}` (from the transition service,
  the authoritative state-machine path) and the worker's `step.duration.seconds` / `step.retry.total`
  (measured around the handler). A dashboard must not sum them as "steps" — they are distinct.

## Messaging metrics (`S13-12`)

- **Owner:** `messaging` (`com.example.agentflow.messaging`) — the outbox publisher, the inbox consumer
  and the DLQ path; the ingester (`ingestion.worker.DocumentIndexingWorker`) contributes the
  consumer-lag gauge.
- **Standards / task:** `S13-12` (P0) — the metrics that drive the outbox/inbox/DLQ dashboards
  (S13-14…S13-16), alerts (S13-17) and runbooks (S13-18).

| Metric | Type | Unit / dimension | Labels | Meaning |
|---|---|---|---|---|
| `agentflow.messaging.outbox.pending.events` | Gauge | count | none | Rows due for publish in the outbox (PENDING due / FAILED due / CLAIMED stale), read at scrape time from the same due set (`now - stale_interval`) the publisher claims (S06-07). One number per deployment — the due set is not sharded by id. |
| `agentflow.messaging.outbox.oldest.age.seconds` | Gauge | seconds | none | Age of the oldest due outbox row, in seconds (0 when none; clamped at 0): `now - created_at` of the oldest row in the due set, read at scrape time from the live database. |
| `agentflow.messaging.outbox.publish.attempts.total` | Counter | count | `outcome` (bounded: `delivered` / `transient_failure` / `ambiguous` / `permanent_failure`) | One increment per claimed outbox row. `failed` is deliberately not a label value — an exhausted `FAILED` row has no chance to publish, it is a permanent failure. |
| `agentflow.messaging.outbox.publish.retries.total` | Counter | count | none | One increment per outbox row scheduled for a bounded-backoff retry (`PENDING` → `CLAIMED` via `rescheduleForRetry`). |
| `agentflow.messaging.outbox.publisher.passes.total` | Counter | count | none | One increment per completed poll pass of the production publisher driver (`OutboxPublisherLifecycle`, S06-07) — whether the pass published rows or found nothing due. Label-free (invariant 9). |
| `agentflow.messaging.outbox.publisher.pass.failures.total` | Counter | count | none | One increment per poll pass that threw — the driver logs and swallows the failure so the loop survives (the orphan-sweep precedent); a sustained rise means every pass is failing, not a single blip. |
| `agentflow.messaging.consumer.lag.count` | Gauge | count (records) | none | Total retained-but-unprocessed record count across the assigned partitions of the ingester, in records: `max(0, end - position)` per assigned partition, where `end` is the broker's reported end offset and `position` the consumer position. Re-read after every poll pass; the gauge reports the last known value (0 when no partitions are assigned or the broker read fails). |
| `agentflow.messaging.consumer.processing.failures.total` | Counter | count | `outcome` (bounded: `retry` / `dead_letter`) | One increment per consumer-side processing failure before the DLQ record (`permanent_failure` outcomes are counted once, tagged `dead_letter`, not re-tagged per retry). |

### Conventions

- Bounded labels only: `outcome` is a closed vocabulary (`delivered` / `transient_failure` /
  `ambiguous` / `permanent_failure` for the outbox; `retry` / `dead_letter` for the consumer).
  Never add `eventId`, `aggregateId`, `tenantId`, `runId`, topic names or payload excerpts — the
  `<module>` in the name carries the signal's home (`messaging`).
- The outbox/consumer metering never fails a business operation: the gauge reads and the counter
  increments are wrapped so a metering error is a debug-level log, never a publish/poll failure.
  A null registry (the test/standby path) skips metering silently — the publisher and consumer
  work identically and unchanged when no registry is wired.
- The outbox gauges are registered once at publisher construction; the publisher poll path is
  unchanged — `recordAttempt` / `recordRetry` run inside the existing success/failure paths.
- The consumer-lag gauge is a `Gauge.builder` that reports the last known lag; it is never refreshed from the broker at scrape time and never blocks the poll.

## AI/RAG metrics (`S13-13`)

- **Owner:** `ai` / `usage` / `knowledgebase` / `toolexecution` / `ingestion` (`com.example.agentflow`)
  — the provider wrappers (chat + embedding), the usage recorder, the bounded tool executor, the
  hybrid retrieval and the document-indexing pipeline. The rules: **provider latency, errors, tokens,
  estimated cost, tool duration, retrieval latency, chunks returned and ingestion failures** — every
  label bounded, no secret, no prompt/document text, no identifier.

| Metric | Type | Unit / dimension | Labels | Meaning |
|---|---|---|---|---|
| `agentflow.ai.provider.chat.latency.seconds` | Timer | seconds | none | Whole provider chat call (the retry loop, not each attempt) — one sample per call, on success and on fault. |
| `agentflow.ai.provider.chat.errors.total` | Counter | count | `reason` (bounded: `rate_limit` / `server_error` / `timeout` / `connection` / `client_error` / `unknown`, plus `concurrency_limited` for the throttle fault) | One increment per failed attempt; a permanent failure is recorded once (no retry), a retryable one per attempt. |
| `agentflow.ai.provider.chat.tokens.input.total` | Counter | tokens | none | Input tokens reported by the provider on a successful response (never an invented value). |
| `agentflow.ai.provider.chat.tokens.output.total` | Counter | tokens | none | Output tokens reported by the provider on a successful response. |
| `agentflow.ai.provider.embedding.latency.seconds` | Timer | seconds | none | Whole provider embedding call (the retry loop) — one sample per call. |
| `agentflow.ai.provider.embedding.errors.total` | Counter | count | `reason` (bounded, same vocabulary) | One increment per failed attempt. |
| `agentflow.ai.provider.embedding.tokens.total` | Counter | tokens | none | Tokens reported by the provider on a successful response. |
| `agentflow.usage.estimated.cost.usd` | Counter | USD | none | The estimated cost a successful usage record carries, one increment per record (never an invented value; a zero/absent cost records nothing). |
| `agentflow.toolexecution.tool.duration.seconds` | Timer | seconds | `outcome` (bounded: `succeeded` / `throttled` / `timed_out` / `faulted`) | One sample per concluded tool call, from just before the call through its conclusion (success or fault). |
| `agentflow.knowledgebase.retrieval.chunks.returned.total` | Counter | chunks | none | Fused chunks returned by one hybrid-retrieval call, incremented once when the retrieval concludes (never an invented value). |
| `agentflow.ingestion.index.failures.total` | Counter | passes | none | One increment per failed indexing pass — a transient provider fault, a permanent (extraction) failure or a dimension-mismatch failure. |
| `agentflow.knowledgebase.document-cleanup.completed` | Counter | deletions | none | One increment per successfully terminal deletion driven by the `DocumentCleanupScheduler` sweep (the document reaches `DELETED` after a retryable object-delete failure). A retryable failure records nothing — the document stays in `DELETE_REQUESTED` for the next tick. |
| `agentflow.knowledgebase.orphan-sweep.deleted` | Counter | objects | none | One increment per document-originals object the `DocumentOrphanSweepScheduler` sweep deletes after the grace period (a safe orphan: no row, or a `DELETED` row whose object was never actually removed). A preserved (grace / retained / in-flight retry) or unparseable object increments nothing; a dry-run pass increments nothing. |

Pre-existing retrieval meters (`S10-16`, instrumented with the hybrid search before the catalogue existed — documented here because the AI/RAG dashboard (S13-16) renders them):

| Metric | Type | Unit / dimension | Labels | Meaning |
|---|---|---|---|---|
| `agentflow.knowledgebase.retrieval.hybrid` | Counter | calls | none | Hybrid searches performed — one increment per `search()` call (the two-halves hybrid is one call). |
| `agentflow.knowledgebase.retrieval.half-results` | Counter | results | none | Raw results produced by the two hybrid retrieval halves (dense + FTS), summed — one increment per raw result per half. |
| `agentflow.knowledgebase.retrieval.duration` | Timer | seconds | none | Hybrid retrieval latency — one sample per `search()` call. |

### Conventions

- Bounded labels only: `reason` is the closed `ProviderFailureReason` vocabulary (plus
  `concurrency_limited` for the throttle fault); `outcome` is the closed `ToolInvocationOutcome`
  vocabulary (`succeeded` / `throttled` / `timed_out` / `faulted`). Never add `tenantId`, `runId`,
  `userId`, `documentId`, `chunkId`, `model` or any other identifier — the `<module>` in the name
  carries the signal's home.
- Provider tokens are recorded only when the provider reports them (a null or zero usage records
  nothing); never an invented value.
- The estimated cost counter records only the `estimatedCost` a record carries; a record without a
  cost registers nothing.
- The retry loop wraps the per-attempt meters: latency and span see the whole call, errors see each
  attempt.
- Metering never fails a business operation: every recorder is wrapped so a metering error is a
  debug-level log, never a call failure. A null registry skips metering silently.
- **Provider-call span (S13-13):** when a `Tracer` is wired, the resilient chat/embedding wrappers
  open a closed `ResilientChatModel#chat` / `ResilientEmbeddingModel#embed` span with a single
  `agentflow.ai.model` attribute (the target model id). No prompt, no content, no tenant, no
  identifier. The span is closed in `finally`; a failed call marks the span an error.

## Redis metrics (`S12-19`, `S13-22`)

- **Owner:** `common` (`com.example.agentflow.common.rate_limit`) — the Redis-backed rate-limit adapter. The whole command surface is metered with only bounded labels — never a tenant / principal / key (invariant 9 and the S13-19 machine-checked catalogue).

| Metric | Type | Unit / dimension | Labels | Meaning |
|---|---|---|---|---|
| `agentflow.redis.command.latency.seconds` | Timer | seconds | `operation` (closed: `rate_limit`) · `result` (closed: `succeeded` / `failed`) | One sample per Redis command, wrapped from just before the command through its conclusion — success or fault. Buckets are opt-in (`percentiles-histogram`) so the dashboard can render p95 latency. |
| `agentflow.redis.command.errors.total` | Counter | count | `operation` (closed: `rate_limit`) | One increment per failed Redis command (connection failure, command timeout, execution error). |
| `agentflow.redis.rate_limit.decision.total` | Counter | count | `group` (closed: lowercase enum name — `create_run` / `upload` / `search_debug` / `ops`) · `result` (closed: `allowed` / `limited` / `fallback`) | One increment per throttled-group decision: `allowed` when the counter returns non-negative remaining budget, `limited` when it goes negative (the interceptor rejects), `fallback` when the command fails and the decision was delegated to the in-memory fallback. |
| `agentflow.redis.rate_limit.fallback_open` | Counter | count | none | One increment per Redis failure after which the adapter falls back to the in-memory decision. Bounded label-free signal — never a tenant / principal / id (invariant 9). |

The `group` label deliberately carries the lowercase **enum name**, not the config key
(`search/debug` is not a legal label value — the S13-19 check requires a bounded shape,
`^[a-z][a-z0-9]*$` for keys and ≤ 32 closed values for each label); the config key is still the
human-facing group name, and the enum name maps 1:1 to it in `RateLimitGroup`. This is a deliberate
deviation from the plan's `route_group` label name: the plan text predates the S13-19 shape rule, and
the machine-checked catalogue wins over the prose. Bounded labels only: no `tenantId`, `userId`,
`runId`, principal hash or key — the `<module>`/`<object>` in the name carries the signal's home.

## Storage metrics (`S07-06I`)

- **Owner:** `storage` (`com.example.agentflow.storage.adapter.GarageS3Adapter`) — the bounded
  `put`/`get`/`head`/`list`/`delete` operations. The whole command surface is metered with only
  bounded labels — never a tenant / key / filename / identifier (invariant 9 and the S13-19
  machine-checked catalogue).

| Metric | Type | Unit / dimension | Labels | Meaning |
|---|---|---|---|---|
| `agentflow.storage.operation.total` | Counter | count | `operation` (closed: `put` / `get` / `head` / `list` / `delete`) · `result` (closed: `succeeded` / `failed`) | One increment per contract operation, wrapped from just before the operation through its conclusion — every path: success, typed miss, provider fault, validation rejection. |
| `agentflow.storage.operation.errors.total` | Counter | count | `operation` (closed: `put` / `get` / `head` / `list` / `delete`) | One increment per failed operation (a provider fault, a validation rejection — a missing object is **not** a failure). |
| `agentflow.storage.operation.latency.seconds` | Timer | seconds | `operation` (closed: `put` / `get` / `head` / `list` / `delete`) · `result` (closed: `succeeded` / `failed`) | One latency sample per contract operation. Buckets are opt-in (`percentiles-histogram` in `application.yml`) so the storage dashboard can render p95/p99 operation latency. |

A *miss* is a successful outcome, not a failure: a `head` on a missing key (`Optional.empty()`) and a
`delete` of an absent key (`ALREADY_ABSENT`) increment the `succeeded` counter and record a latency
sample — never the errors counter. Metering never fails a business operation: a registry error is a
debug-level swallow, and a `null` registry (the no-observability / standby path — the two-argument
constructor) skips the metering silently.

## HTTP/JVM/DB-pool metrics (`S13-14`)

- **Owner:** `config` (`com.example.agentflow.config`) — the Boot-native meters the API/JVM/DB
  dashboard renders. These are NOT `agentflow.*` custom metrics: they are the standard Boot/Actuator /
  HikariCP meters, wired by Boot's auto-configuration plus the one explicit wiring class.

| Metric | Type | Unit / dimension | Labels | Meaning |
|---|---|---|---|---|
| `http.server.requests` (Prometheus: `http_server_requests_seconds`) | Timer | seconds | bounded tags (status, method, path, application) | Every HTTP request; `management.metrics.distribution.percentiles-histogram: http.server.requests: true` emits the bucket series so the dashboard can render `histogram_quantile(0.95, …)`. |
| `jvm.memory.used` / `jvm.memory.max` (Prometheus: `jvm_memory_used_bytes` / `jvm_memory_max_bytes`) | Gauge | bytes | `area` (bounded: heap/nonheap) | JVM heap used/max — the heap panels. |
| `jvm.gc.pause` (Prometheus: `jvm_gc_pause_seconds`) | Timer | seconds | bounded tags | GC pause time; the dashboard samples the count rate. |
| `process.cpu.usage` (Prometheus: `process_cpu_usage`) | Gauge | fraction (0..1) | none | Process CPU usage (the dashboard renders it as a percent). |
| `jvm.threads.live` / `jvm.threads.peak` (Prometheus: `jvm_threads_live_threads` / `jvm_threads_peak_threads`) | Gauge | threads | none | Live/peak thread counts (the dashboard renders both). |
| `hikaricp.connections` (Prometheus: `hikaricp_connections`) | Gauge | count | `pool` | Connections held by the pool (the dashboard renders active/idle/max/min/pending/timeouts). |
| `hikaricp.connections.acquire` / `.usage` / `.creation` (Prometheus: `hikaricp_connections_acquire_seconds` / `_usage_seconds` / `_creation_seconds`) | Timer | seconds | `pool` | Acquisition/usage/creation timers — wired explicitly (see below). |

### Why explicit wiring

Boot 4.x registers the generic `jdbc.connections.*` gauges from the pool metadata provider but
deliberately does **not** wire the HikariCP connection-level meters — they live in HikariCP's own
`MicrometerMetricsTracker`, which is opt-in. [`HikariDataSourceMetricsConfiguration`](../../apps/agentflow-app/src/main/java/com/example/agentflow/config/HikariDataSourceMetricsConfiguration.java)
hands the app's `MeterRegistry` to the one `HikariDataSource` Boot builds:
`dataSource.setMetricsTrackerFactory(new MicrometerMetricsTrackerFactory(registry))`. The class is
`@ConditionalOnBean(HikariDataSource.class)` (the DB-less skeleton boots unchanged) and registers no
custom tag beyond the pool name — bounded, static, never an identifier.

### Conventions

- No identifier is recorded: the `application` tag (the app name) is the only service-level tag, and
  the pool tag is the single static pool name. Tenant/run/user/document ids never appear.
- The histogram boundaries for `http.server.requests` are the Boot defaults; S13-19 owns any tighter
  tuning.
- The DB pool panels show real data once the app borrows a connection (any authenticated API request);
  a zero-traffic boot keeps the idle/max series only. That is honest, not a defect.

## PostgreSQL server metrics (`S13-23`)

- **Owner:** infra (the `postgres-exporter` service in the local `observability` compose profile — the repo-owned local-stack sibling of the CloudNativePG built-in metrics endpoint on `:9187` in Kubernetes). These are NOT `agentflow.*` custom metrics — they are the standard `postgres_exporter` series, documented without a catalogue entry (same posture as Boot-native meters).

Collectors enabled (bounded, per-server / per-database gauges and counters): `postmaster`, `stat_activity`, `stat_database`, `stat_database_tables`, `stat_bgwriter`, `stat_checkpointer`, `stat_archiver`, `stat_locks`, `stat_replication`, `stat_reload_time`, `tls`.

Disabled to keep the set bounded and avoid per-table / per-role / per-database-id cardinality — each disabled collector is enumerated in the compose file and here, not hidden:

| Disabled collector | Why |
|---|---|
| `stat_user_tables` | One series per user table — unbounded, identifier-adjacent. |
| `statio_user_tables` | Same cardinality problem (I/O per user table). |
| `roles` | One series per role — not useful for a local stack and repeats the server-wide postmaster signal. |
| `stat_progress_vacuum` / `stat_activity_autovacuum` | Per-table progress — not a bounded set; table-level vacuum progress is an S15 surface. |
| `stat_statements` | Per-statement cardinality — never acceptable as a bounded surface. |
| `buffercache_summary` | Low-signal aggregate; kept off to keep the scrape response small. |
| `database_wraparound` | Per-database — not rendered here. |
| `long_running_transactions` | Per-transaction detail — bounded set only. |
| `process_idle` | Process-level idle detail — the app dashboard already renders JVM/process CPU. |
| `stat_wal_receiver` / `xlog_location` | HA-side series — irrelevant for the local (single-node) stack. |

The primary metrics consumed by the dashboard (`agentflow-postgresql.json`, S13-23):

| Metric | Type | Labels | Meaning |
|---|---|---|---|
| `pg_up` | Gauge | none | 1 = the server is reachable (the exporter's own view). |
| `pg_postmaster_start_time_seconds` | Gauge | none | Epoch of the server start — drives server uptime (`time() - pg_postmaster_start_time_seconds`). |
| `pg_settings_max_connections` | Gauge | none | The server's global `max_connections` (shared with the app-pool headroom). |
| `pg_stat_activity_count` | Gauge | `state` (bounded), `datname` | Backend count by state (`active` / `idle` / `idle in transaction` / …), per database — shown filtered to `datname="agentflow"`. |
| `pg_stat_activity_max_tx_duration` | Gauge | `state`, `datname` | Longest-running active transaction duration, per database/state. |
| `pg_stat_database_xact_commit` / `_xact_rollback` / `_deadlocks` | Counter | `datid`, `datname` | Per-database commit/rollback/deadlock counters since the last reset. |
| `pg_database_size_bytes` | Gauge | `datname` | Bytes used by the database (filtered to `agentflow`). |
| `pg_wal_segments` / `pg_wal_size_bytes` | Gauge | none | WAL retention (segments and bytes) — the local-stack twin of the CNPG built-in `cluster_wal_files` / `cluster_wal_size` series. |
| `pg_stat_archiver_archived_count` / `_failed_count` | Counter | none | Archive activity since the last reset (0/0 with archiving disabled — honest local state). |
| `pg_stat_checkpointer_num_timed_total` / `_num_requested_total` | Counter | none | Checkpoint activity since the last reset. |
| `pg_replication_lag_seconds` | Gauge | none | Replication lag behind the primary (0 with no replicas — honest local state). |
| `pg_replication_is_replica` | Gauge | none | 1/0 — whether this node is a replica. |
| `pg_locks_count` | Gauge | `mode` (bounded: 9), `datname` | Total locks held, per bounded mode, per database — shown filtered to `datname="agentflow"`. |

### Conventions

- Bounded labels only: `state`, `mode`, `datname` (the bounded database name) — no tenant/run/user/document/table IDs, never in labels and never in telemetry.
- The `agentflow` filter is applied in the query, not after the fact; the system databases (`postgres`, `template0`, `template1`) are deliberately excluded.
- The **five S13-23 server-side alert rules** (`infra/observability/grafana/provisioning/alerting/agentflow-alerts.yaml`, all `runbook_url` → [`docs/runbooks/postgresql-monitoring.md`](../runbooks/postgresql-monitoring.md)): `agentflow-db-primary-unreachable` (`critical`, `pg_up < 1`, `for: 1m`, `noDataState: Alerting` — a dead series is as alertable as a dead server), `agentflow-db-connection-saturation` (`warning`, `sum(pg_stat_activity_count{datname="agentflow"}) / sum(pg_settings_max_connections) > 0.8`, `for: 5m`), `agentflow-db-database-size` (`warning`, `pg_database_size_bytes{datname="agentflow"} > 1 GiB`, `for: 10m`), `agentflow-db-backup-archive-failure` (`warning`, `increase(pg_stat_archiver_failed_count[5m]) > 0`, `for: 5m`), `agentflow-db-replication-lag` (`warning`, `pg_replication_lag_seconds > 60`, `for: 5m`). The app-side `db-saturation` rule (`agentflow-db-saturation`) stays on the HikariCP pool — the request-path signal; both surfaces coexist deliberately (server side vs request path). A disk/PVC capacity signal is **not** in the local stack by design — the exporter does not carry storage capacity series; the CNPG path (Kubernetes deployment sprint) owns that signal via the built-in metrics endpoint and the backup plugin (see [`docs/architecture/postgresql-kubernetes.md`](../architecture/postgresql-kubernetes.md) §8).
- The exporter is a **separate service**, not part of the app: it is not in the API's metrics catalogue (`TelemetryCatalogue`) and is not in the machine-checked S13-19 check. Same posture as the Boot-native meters.

## Kafka broker/cluster metrics (`S13-24`, `S15-46`)

- **Owner:** infra (the `kafka-exporter` and `kafka-jmx-exporter` services in the local `messaging`/`full` compose profile, and the Kubernetes path — the broker javaagent + the built-in Strimzi Kafka Exporter + the in-cluster scraper + the node-exporter DaemonSet and its alert rule (S15-55) — configuration as code under [`infra/kafka/monitoring/`](../../infra/kafka/monitoring/)). These are NOT `agentflow.*` custom metrics — they are the exporters' own bounded series, documented without a catalogue entry (same posture as the Boot-native meters and the PostgreSQL exporter).
- **The split rule (S13-24):** application-level messaging signals live in the `messaging` family above (`agentflow.messaging.*` — the outbox backlog *before* Kafka, the ingester's consumer-lag gauge, the processing failures); broker/cluster signals live here. The acceptance shape: **broker health, KRaft health, replication health and consumer lag are distinguishable from the outbox backlog and the app processing errors** — three different surfaces, never conflated.

### kafka-exporter — the client-side view (`danielqsj/kafka-exporter` v1.12.0)

Speaks the Kafka protocol like a client; the only practical source of consumer-group lag (the broker's JMX surface carries no lag data). Bounded to the `agentflow.*` topic/group namespace by the exporter's own filters (`--topic.filter=^agentflow\.`, `--group.filter=^agentflow\.`) — the `topic`/`partition`/`consumergroup` label space stays enumerable from Git.

| Metric | Type | Labels | Meaning |
|---|---|---|---|
| `kafka_consumergroup_lag` | Gauge | `consumergroup`, `topic`, `partition` | Records behind the committed offset — the deliverable lag signal. Verified end-to-end (2026-12-06): 7 against a throwaway group, matching `kafka-consumer-groups.sh --describe` and the Prometheus query API. |
| `kafka_consumergroup_lag_sum` | Gauge | `consumergroup`, `topic` | Per-topic total lag — the dashboard's single number per group/topic. |
| `kafka_consumergroup_current_offset` | Gauge | `consumergroup`, `topic`, `partition` | The group's committed offset. |
| `kafka_consumergroup_members` | Gauge | `consumergroup` | Active members (0 = an empty group with committed offsets — lag is still reported). |
| `kafka_topic_partition_current_offset` / `_oldest_offset` | Gauge | `topic`, `partition` | Log-end / log-begin offsets — the lag denominator. |
| `kafka_topic_partition_under_replicated_partition` / `_in_sync_replica` / `_leader` / `_replicas` | Gauge | `topic`, `partition` | Per-partition replication shape. |
| `kafka_brokers` / `kafka_broker_info` | Gauge | — / `address`, `id` | Live broker count and identity. |

### kafka-jmx-exporter — the broker-side view (bitnami/jmx-exporter 1.7.0, standalone jar)

Scrapes the broker's JMX endpoint (`:9997`, internal-only — enabled by `KAFKA_JMX_PORT`/`KAFKA_JMX_HOSTNAME` on the broker) with the closed rule set in [`infra/kafka/monitoring/jmx-exporter-kafka.yaml`](../../infra/kafka/monitoring/jmx-exporter-kafka.yaml) — every pattern verified against the live `apache/kafka:4.3.1` MBean surface. 44 bounded series; the only labels are `request` (the closed Produce/Fetch pair) and `quantile` (the closed percentile set).

| Metric | Type | Labels | Meaning |
|---|---|---|---|
| `kafka_controller_activecontrollercount` | Gauge | none | 1 = this broker owns the controller role — the controller-health signal. |
| `kafka_controller_activebrokercount` | Gauge | none | Brokers in the live set (1 on the local single-node cluster). |
| `kafka_controller_offlinepartitionscount` | Gauge | none | Partitions without an online leader. |
| `kafka_controller_uncleanleaderelectionspersec_total` | Counter | none | Cumulative unclean leader elections — any increase is a data-safety event. |
| `kafka_server_raft_*` (17 series) | Gauge | none | The broker's Raft layer: role/epoch (`current_leader`, `current_vote`, `current_epoch`), voter set (`number_of_voters`, `number_of_observers`, `uncommitted_voter_change`, `number_unknown_voter_connections`), log position (`high_watermark`, `log_end_offset`, `log_end_epoch`), latency (`commit_latency_avg/max`, `election_latency_avg/max`), traffic (`append_records_rate`, `fetch_records_rate`) and poller idle (`poll_idle_ratio_avg`). |
| `kafka_server_replicamanager_underreplicatedpartitions` | Gauge | none | Partitions whose ISR is below the replica count. |
| `kafka_server_replicamanager_isrshrinkspersec_total` / `_isrexpandspersec_total` | Counter | none | ISR churn events. |
| `kafka_server_replicamanager_leadercount` | Gauge | none | Partitions this broker leads. |
| `kafka_server_brokertopicmetrics_bytesinpersec_total` / `_bytesoutpersec_total` / `_messagesinpersec_total` | Counter | none | Broker-wide byte/message throughput — aggregate MBeans, label-free (per-topic volume is not a bounded JMX surface). |
| `kafka_network_requestmetrics_totaltimems` | Gauge | `request` (Produce/Fetch), `quantile` (0.50/0.75/0.95/0.98/0.99/0.999) | Produce/fetch request latency percentiles — 12 series. |
| `kafka_server_request_queue_size` / `_produce_queue_size` / `_fetch_queue_size` | Gauge | none | Request-path queue depth — the saturation signal next to the latency percentiles. |
| `kafka_network_socketserver_networkprocessoravgidlepercent` | Gauge | none | Network-processor idle capacity (0..1). |

### Kubernetes path (S15-46)

The same two signals, shipped for the kind/GitOps store — manifests under
[`infra/kafka/monitoring/`](../../infra/kafka/monitoring/), drill-verified on kind +
Strimzi 1.3.1 (2026-12-08):

- **Broker-side:** the Prometheus JMX Exporter **javaagent runs inside the broker
  container** (`spec.kafka.metricsConfig` — no sidecar), serving the rule set of
  [`jmx-exporter-configmap.yaml`](../../infra/kafka/monitoring/jmx-exporter-configmap.yaml)
  on the broker pod's `9404/tcp-prometheus`. The rule set is the Kubernetes twin of the
  Compose one above — identical rules + `lowercaseOutputName`, verified by the gate — so
  the same bounded series and the same closed label set apply.
- **Client-side:** the built-in Strimzi **Kafka Exporter** pod (`spec.kafkaExporter` —
  SPEC level; the 1.3.1 CRD strict-decodes it there), image pinned to the
  digest-pinned cluster image — the kafka image ships the danielqsj `kafka_exporter`
  binary at `/opt/kafka-exporter` (measured **v1.11.0** via `--version`, one minor
  behind the Compose v1.12.0; the bounded signals' series names/labels verified
  identical); the operator's own default is a floating tag, deliberately not used.
  `^agentflow\.` topic/group filters, dialing the bootstrap on `9091` with an
  operator-generated mTLS client certificate.
- **Scrape:** the in-cluster Prometheus scraper (`metrics-scraper.yaml`, `monitoring`
  namespace) — jobs `kafka-jmx-exporter` / `kafka-exporter` / `node-exporter` (since
  S15-55), `15s`, pod SD bounded to
  `strimzi.io/cluster=agentflow-kafka` + the component-type labels, bounded `cluster`/
  `broker` identity labels (the pod-set name), no `metric_relabel_configs` (series
  bounded at the source); `rule_files` loads the Git rule file since S15-55.
  Least-privilege RBAC: a namespaced Role (`pods` get/list/watch)
  in the target namespace + a cross-namespace RoleBinding; ClusterIP Service; the same
  Prometheus digest pin as the Compose store (cross-checked between the two files by the
  gate).
- **Node disk (S15-55):** the node-exporter DaemonSet
  ([`node-exporter.yaml`](../../infra/kafka/monitoring/node-exporter.yaml) —
  digest-pinned `prom/node-exporter` v1.10.0, host mounts `/` + `/proc` with
  `--path.rootfs=/host/root`, collector exclusions for the containerd/kubelet
  trees) serves `:9100` on the kind node; discovered via `dns_sd` over the
  headless Service (no RBAC, no NetworkPolicy admission — the exporter reads
  the node, not the brokers). It is the disk source for the in-cluster rule
  `AgentFlowKafkaNodeDiskPressure`
  ([`alert-rules.yaml`](../../infra/kafka/monitoring/alert-rules.yaml):
  >80% node-filesystem usage sustained for 5m, severity warning, labels
  `device`/`instance`/`severity` only, runbook link) — the node filesystem
  being the disk that holds the local-path broker PVCs. Measured 2026-12-09:
  all three jobs `up`, dns_sd re-resolution verified across a pod restart,
  zero `device_error`/sandbox-UUID series after the exclusions, and the
  disposable-loopback drill drove the rule pending → firing → resolved with
  rendered annotations (devlog S15-55).
- **Network:** the scraper reaches the two `9404` surfaces only (NetworkPolicy —
  [`infra/kafka/security/`](../../infra/kafka/security/)); the operator's `8443` metrics
  agent stays operator-only; no data port is ever open to a monitoring identity.
- **Drill evidence:** both jobs `up` (the broker pod's 9404 via `kafka-jmx-exporter`, the
  exporter pod's 9404 via `kafka-exporter`); `kafka_consumergroup_lag = 7` on partition 1 of
  the REAL `agentflow.workflow-worker` group (topic `agentflow.workflow.run-requested.v1`)
  — a real committed-offset group measured through the scrape pipeline, no synthetic
  resource; `kafka_controller_activecontrollercount = 1`; JMX rule-mapped series flowing.
  Gate: `scripts/check-kafka-monitoring.sh` (CI `kafka-monitoring-gate`).

### Conventions

- Bounded labels only: `request`, `quantile` (JMX side) and `consumergroup`/`topic`/`partition`/`address`/`id` (kafka-exporter, enumerable from Git via the `agentflow.*` filters). No tenant/run/user/document/topic-key/payload identifiers, ever (invariant 9).
- Deliberate exclusions, verified on 4.3.1 and documented in the rule-set header — not oversights: `RequestsPerSec` (unbounded `version` property), `KafkaRequestHandlerPool`/`Acceptor` idle ratios (4.x exposes only ambiguous Meter-style attributes, no plain Value gauge), per-topic aggregate MBeans (the `topic` label is out of the bounded set).
- Known honest gaps: `election-latency-*` are NaN until the first leader election (a fresh single-node cluster never elects); per-PVC disk utilization is not a broker JMX metric — it stays a host/node-level concern (S15-47 documented the gap; S15-54 closed the local Compose profile as N/A; **S15-55 wired the Kubernetes node-filesystem layer** — node-exporter + `AgentFlowKafkaNodeDiskPressure`, drill-verified, see above; a true per-PVC signal still has no source on this stack and the kubelet/cAdvisor wiring would need an ADR — registered follow-up; manual per-PVC diagnostics stay in `docs/runbooks/kafka-operations.md`).
- Dashboard and alert rules landed with **S15-47**: the `agentflow-kafka-cluster` dashboard + the six rules in `infra/observability/grafana/provisioning/alerting/kafka-alerts.yaml` (brokers down, monitoring exporter down, offline/under-replicated partitions, summed consumer lag, unclean elections); thresholds follow the measured baseline, never copied universal numbers (the lag rule keeps the S13-17 baseline unit on purpose — the S13-24 drill measured a 7-record transient backlog). The Workflow/Kafka dashboard (S13-15) keeps consuming the app-side `agentflow.messaging.*` family; the Kafka cluster dashboard mirrors the pre-Kafka backlog row (outbox pending/age, processing failures) so the three surfaces stay separable (S13-24).
- The exporters are **separate services**, not part of the app: not in `TelemetryCatalogue`, not in the machine-checked S13-19 check. Same posture as the PostgreSQL exporter. They live in the `messaging`/`full` profiles (the broker's profiles); with the `observability` profile alone the two Prometheus targets are honestly unreachable (DOWN) — the same posture as `agentflow-api` while the app is not running.

## Dashboard / alert hooks

The **Workflow/Kafka operational dashboard (S13-15)** consumes this family — `agentflow-workflow-kafka.json` — with the following first-consumer mapping:

- `workflowexecution.run.total{state}` — rate of run transitions; the `failed`/`timeout`/`cancelled` series are the headline health signal.
- `workflowexecution.run.duration.seconds` — p50/p99 by control-group (not by id); a run that is still in flight contributes nothing (its terminal transition is what samples it).
- `workflowexecution.step.duration.seconds` — the step-level tail latency.
- `workflowexecution.step.retry.total` / `workflowexecution.lease.expired.total` / `recoveries` — retry storms and recovery-scan load; an expiry that is not reclaimed is a real incident signal (the stale run is not re-claimed). The **`expired-leases`** alert (`agentflow-expired-leases`) fires on `rate(agentflow_workflowexecution_lease_expired_total[5m]) > 0` for 5m.
- `workflowexecution.step.cancelled.total` — cancellations from all paths (user cancel, run terminal, lease fence).
- `messaging.outbox.pending.events` — the headline outbox lag; a sustained non-zero value means the publisher is falling behind. The **`outbox-age`** alert (`agentflow-outbox-age`) fires on `agentflow_messaging_outbox_oldest_age_seconds > 300` for 5m.
- `messaging.outbox.oldest.age.seconds` — the age of the oldest due row; a long-tail value means the publisher is stuck.
- `messaging.outbox.publish.attempts.total{outcome}` — the per-attempt outcome mix; `permanent_failure` / `ambiguous` rates are the incident signals.
- `messaging.consumer.lag.count` — the ingester's backlog; pairs with `messaging.consumer.processing.failures.total{outcome}` for DLQ storms. The **`kafka-lag`** alert (`agentflow-kafka-lag`) fires on `agentflow_messaging_consumer_lag_count > 1000` for 10m.

The **AI/RAG/cost dashboard (S13-16)** consumes the AI/RAG family — `agentflow-ai-rag-cost.json` — with the following first-consumer mapping:

- `ai.provider.chat.latency.seconds` / `ai.provider.embedding.latency.seconds` — p95/p99 whole-call latency, one series each; a persistent p99 spike is a degraded provider.
- `ai.provider.chat.errors.total{reason}` / `ai.provider.embedding.errors.total{reason}` — the **provider-error** signal; one panel per leg, so a fake-provider scenario (rate_limit / timeout / connection / server_error / client_error / unknown / concurrency_limited) is visible without waiting for an alert. The **`provider-failures`** alert (`agentflow-provider-failures`) fires on the summed rate of both counters (`> 0`) for 5m.
- `ai.provider.chat.tokens.input.total` / `.tokens.output.total` / `.embedding.tokens.total` — token throughput, one series per source, reported by the provider only.
- `usage.estimated.cost.usd` — the hourly estimated-cost gauge (increase over 1h); the honest cost line for a budget.
- `toolexecution.tool.duration.seconds{outcome}` — the **application-side failure** surface (throttled / timed_out / faulted), shown separately from the provider panels.
- `knowledgebase.retrieval.duration` — hybrid-retrieval p95/p99.
- `knowledgebase.retrieval.hybrid` vs `knowledgebase.retrieval.chunks.returned.total` — the **empty-retrieval** signal: continuous hybrid calls with zero chunks returned means an empty collection, no close-enough candidate, or a drifted embedding model; no panel is invented to mark it.
- `ingestion.index.failures.total` — the application-side indexing-failure rate. The **`ingestion-failures`** alert (`agentflow-ingestion-failures`) fires on `rate(agentflow_ingestion_index_failures_total[5m]) > 0` for 5m.

The **PostgreSQL server dashboard (S13-23)** consumes the exporter family — `agentflow-postgresql.json` — with the following first-consumer mapping:

- `pg_up` / `pg_postmaster_start_time_seconds` — server reachable + uptime; a false `pg_up` is a server-death signal (and the `agentflow-db-primary-unreachable` rule treats a missing series as alertable, so a dead exporter is covered the same way).
- `pg_stat_activity_count` / `pg_settings_max_connections` / `pg_stat_activity_max_tx_duration` — connections by state, the utilization ratio (agentflow DB / server max) and the longest active transaction.
- `pg_stat_database_xact_*` and `pg_stat_database_deadlocks` — commit/rollback/deadlock pressure on the app database.
- `pg_database_size_bytes`, `pg_wal_segments`, `pg_stat_archiver_*`, `pg_stat_checkpointer_*`, `pg_replication_lag_seconds`, `pg_locks_count` — storage/WAL/HA shape, all bounded. The five S13-23 alert rules (listed in the conventions above) hook this family: `agentflow-db-primary-unreachable` (`pg_up`), `agentflow-db-connection-saturation` (`pg_stat_activity_count` / `pg_settings_max_connections`), `agentflow-db-database-size` (`pg_database_size_bytes`), `agentflow-db-backup-archive-failure` (`pg_stat_archiver_failed_count`) and `agentflow-db-replication-lag` (`pg_replication_lag_seconds`).

The **API/JVM/DB dashboard (S13-14, extended by S13-22)** consumes the Spring Boot Actuator family (`http_server_requests_seconds_count` / `_bucket`, `jvm_memory_used_bytes`, `jvm_gc_pause_seconds_count`, `process_cpu_usage`, `jvm_threads_*`, `hikaricp_connections_*`) plus the Redis family (`agentflow.redis.command.latency.seconds` p95, `agentflow.redis.command.errors.total`, `agentflow.redis.rate_limit.decision.total`, `agentflow.redis.rate_limit.fallback_open`) — `agentflow-api-jvm-db.json` (panels 13–16). Two alerts hook the same family: **`api-error-rate`** (`agentflow-api-error-rate`, `critical`) fires on `sum(rate(http_server_requests_seconds_count{status=~"5.."}[5m])) > 0.5` for 5m, and **`db-saturation`** (`agentflow-db-saturation`, `critical`) fires on `hikaricp_connections_active / hikaricp_connections_max > 0.8` for 5m; the **`redis-unavailable`** rule (`agentflow-redis-unavailable`, `warning`, S13-22) fires on `rate(agentflow_redis_command_errors_total[5m]) > 0` for 5m.

The **Kafka cluster dashboard (S15-47)** consumes the broker/cluster exporter family — `agentflow-kafka-cluster.json` — with the following first-consumer mapping:

- `kafka_brokers` (kafka-exporter) + `kafka_controller_activebrokercount` (JMX) — the live broker set; the **`brokers-down`** alert (`agentflow-kafka-brokers-down`, `critical`) fires on `max_over_time(kafka_brokers[1m]) < 1` for 1m (the S13-24-measured broker-down signal — never the exporter's `up`, which stays 1 while the broker is dead). The 1m max window is deliberate: with the broker stopped the exporter intermittently drops the series for a scrape cycle, and a bare comparison resets the pending state on every no-data evaluation (S15-47 drill, measured).
- `kafka_server_raft_number_of_voters` / `_current_leader` / `_current_epoch` / `commit_latency_*` / `election_latency_*` — the KRaft quorum state; election latency is NaN until the first leader election (documented gap, not a defect).
- `kafka_controller_offlinepartitionscount` / `kafka_server_replicamanager_underreplicatedpartitions` / `kafka_server_replicamanager_isr{shrinks,expands}persec_total` (rates) / `kafka_controller_uncleanleaderelectionspersec_total` — replication health; the **`offline-partitions`** (`critical`, 2m), **`under-replicated`** (`warning`, 5m) and **`unclean-elections`** (`critical`, 1m) alerts hook these (RF=1/min-ISR=1 local reads 0; the rules arm with HA profiles).
- `kafka_network_requestmetrics_totaltimems{request,quantile}` (Produce/Fetch p50/p95/p99) + `kafka_server_{request,produce,fetch}_queue_size` — request latency and saturation.
- `kafka_server_brokertopicmetrics_bytes{in,out}persec_total` / `messagesinpersec_total` (rates) + `kafka_network_socketserver_networkprocessoravgidlepercent` / `kafka_server_raft_poll_idle_ratio_avg` — throughput and headroom.
- `kafka_consumergroup_lag` (bounded `consumergroup`/`topic`/`partition` labels) — broker-side consumer lag; the **`consumer-lag`** alert (`agentflow-kafka-consumer-lag`, `warning`, 5m) fires on the summed lag > 1000 (the S13-17 baseline unit carried deliberately).
- `up{job=~"kafka-exporter|kafka-jmx-exporter"}` — the monitoring surface itself; the **`exporter-down`** alert (`agentflow-kafka-exporter-down`, `warning`, 5m) fires on `up < 1` — a dead exporter makes every `kafka_*` series go stale, the blind spot this rule covers.
- The app-side family (`agentflow_messaging_outbox_pending_events`, `agentflow_messaging_outbox_oldest_age_seconds`, `agentflow_messaging_consumer_processing_failures_total{outcome}`) is mirrored in a separate dashboard row — the pre-Kafka backlog stays visible next to the broker-side lag so the three surfaces are never conflated (S13-24). Disk/PVC has no broker-side series (honest gap — manual diagnostics in [`docs/runbooks/kafka-operations.md`](../runbooks/kafka-operations.md)).

The S13-17 alert set (`infra/observability/grafana/provisioning/alerting/agentflow-alerts.yaml`) is the first consumer of the alert surface: rules carry a `for` guard, a severity label and a `runbook_url` annotation into `docs/runbooks/` (the scrape-target-down rule from S13-06, the operational set listed above (S13-17: seven rules, S13-22: one), and the five S13-23 server-side PostgreSQL rules); the S15-47 set (`kafka-alerts.yaml`, same directory) adds the six Kafka cluster rules with `kafka-operations.md` as their runbook. Runbooks are standardized in S13-18; the SLO check is recorded (`S14-16`, [`docs/load-tests/s14-16-slo-assessment.md`](../load-tests/s14-16-slo-assessment.md)) and the formal SLO definitions are recorded in [`docs/load-tests/final-report.md`](../load-tests/final-report.md) §8.2 (`S16-14`). (The S13-14 API/JVM/DB, S13-15 Workflow/Kafka, S13-16 AI/RAG/cost, S13-23 PostgreSQL server and S15-47 Kafka cluster dashboards are already provisioned from Git.)
