package com.example.agentflow.config.props;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.util.List;
import java.util.UUID;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * Workflow-worker settings (S07-03…S07-09). Bound from {@code agentflow.worker.*}. The lease tuning
 * lives here, not in code (apps/agentflow-app AGENTS.md): the atomic claim uses {@link
 * WorkerLeaseProps#getDurationSeconds()} to compute {@code lease_until}, and {@link
 * #getInstanceId()} identifies this worker instance on {@code lease_owner}.
 */
@Validated
public record WorkerProps(
    /** The worker lease tuning group. */
    @Valid @DefaultValue WorkerLeaseProps lease,

    /** The worker retry tuning group (S07-10). */
    @Valid @DefaultValue WorkerRetryProps retry,

    /**
     * This worker instance id, bound from {@code agentflow.worker.instance-id}, recorded on {@code
     * workflow_runs.lease_owner} so exactly one live worker is recognised as the run owner.
     * Nullable on purpose: when unset a UUID is generated at construction and logged, so the
     * identity is always present for the recovery scan even in a profile that does not name one.
     */
    String instanceId,

    /**
     * Whether the worker will call protected APIs or external services through the
     * machine-to-machine {@code agentflow-service} client (S04-02, S07-18). {@code false} by
     * default: the worker performs no outbound call today (the deterministic handler is side-effect
     * free), so it issues no token and holds none — the service identity it runs under is the
     * stable {@code agentflow-worker} subject, never a user token. When {@code true}, the worker
     * validates the M2M client secret at construction (read from the {@code
     * AGENTFLOW_SERVICE_CLIENT_SECRET} environment variable, never from configuration or source)
     * and refuses to start on a missing or blank secret. Bound from {@code
     * agentflow.worker.service-client-enabled}.
     */
    @DefaultValue("false") boolean serviceClientEnabled,

    /**
     * Whether the stale-run recovery scheduler (S07-09) runs in this process. {@code false} by
     * default so the skeleton (and the API role) does not reclaim runs; the {@code workflow-worker}
     * role enables it, so the lease recovery lives only where a live worker can drive a re-claimed
     * run to progress. Enabled explicitly, not "everywhere by default" (apps/agentflow-app
     * AGENTS.md). Bound from {@code agentflow.worker.recovery-enabled}.
     */
    @DefaultValue("false") boolean recoveryEnabled,

    /**
     * Maximum number of expired-lease runs the recovery scheduler re-claims in one pass (S07-09).
     * Bounded so one recovery scan takes ownership of a limited batch rather than table-scanning
     * and re-claiming every stale run at once. The worker processes runs serially, so this also
     * bounds how many runs a single recovery pass takes ownership of. Default 8; a value below 1
     * fails startup. Bound from {@code agentflow.worker.max-concurrent-runs}.
     */
    @DefaultValue("8")
        @Min(value = 1, message = "agentflow.worker.max-concurrent-runs must be at least 1")
        int maxConcurrentRuns,

    /**
     * Recovery-scheduler poll cadence, in milliseconds (S07-09). Drives the {@code @Scheduled} scan
     * so it runs at {@code recovery-interval-seconds} (the lease default is 5 s, hence 5000 ms). At
     * least 1 s; a value below 1 fails startup. Bound from {@code
     * agentflow.worker.recovery-fixed-rate-ms}.
     */
    @DefaultValue("5000")
        @Min(value = 1, message = "agentflow.worker.recovery-fixed-rate-ms must be at least 1")
        long recoveryFixedRateMs,

    /**
     * Whether the approval-expiry sweep (S11-05) runs in this process. {@code false} by default so
     * the skeleton (and the API role) does not expire approvals; the {@code workflow-worker} role
     * enables it, so the sweep that fails a run past its approval deadline lives only where a live
     * worker can drive the failed run's aftermath. Enabled explicitly, not "everywhere by default"
     * (apps/agentflow-app AGENTS.md). Bound from {@code agentflow.worker.approval-expiry-enabled}.
     */
    @DefaultValue("false") boolean approvalExpiryEnabled,

    /**
     * Approval-expiry sweep poll cadence, in milliseconds (S11-05). Drives the {@code @Scheduled}
     * scan for {@code PENDING} approvals whose {@code expiry} has passed. At least 1; a value below
     * 1 fails startup. Bound from {@code agentflow.worker.approval-expiry-fixed-rate-ms}.
     */
    @DefaultValue("5000")
        @Min(
            value = 1,
            message = "agentflow.worker.approval-expiry-fixed-rate-ms must be at least 1")
        long approvalExpiryFixedRateMs,

    /**
     * Maximum number of overdue approvals the expiry sweep fails in one pass (S11-05). Bounded so
     * one sweep takes ownership of a limited batch rather than table-scanning every approval at
     * once. Default 16; a value below 1 fails startup. Bound from {@code
     * agentflow.worker.approval-expiry-batch-size}.
     */
    @DefaultValue("16")
        @Min(value = 1, message = "agentflow.worker.approval-expiry-batch-size must be at least 1")
        int approvalExpiryBatchSize,

    /**
     * Whether the document-cleanup sweep (S10-02E) runs in this process. {@code false} by default
     * so the skeleton (and the API role) does not reclaim deleted documents; the {@code
     * ingestion-worker} role enables it, so the automatic reclamation of a document whose object
     * delete failed transiently lives only where a live worker can complete it. Enabled explicitly,
     * not "everywhere by default" (apps/agentflow-app AGENTS.md). Bound from {@code
     * agentflow.worker.cleanup-sweep-enabled}.
     */
    @DefaultValue("false") boolean cleanupSweepEnabled,

    /**
     * Document-cleanup sweep poll cadence, in milliseconds (S10-02E). Drives the {@code @Scheduled}
     * scan of {@code DELETE_REQUESTED} documents whose object delete failed transiently. At least
     * 1; a value below 1 fails startup. Bound from {@code
     * agentflow.worker.cleanup-sweep-fixed-rate-ms}.
     */
    @DefaultValue("5000")
        @Min(value = 1, message = "agentflow.worker.cleanup-sweep-fixed-rate-ms must be at least 1")
        long cleanupSweepFixedRateMs,

    /**
     * Maximum number of pending {@code DELETE_REQUESTED} documents the cleanup sweep re-drives in
     * one pass (S10-02E). Bounded so one sweep takes ownership of a limited batch rather than
     * table-scanning every pending deletion at once. Default 16; a value below 1 fails startup.
     * Bound from {@code agentflow.worker.cleanup-sweep-batch-size}.
     */
    @DefaultValue("16")
        @Min(value = 1, message = "agentflow.worker.cleanup-sweep-batch-size must be at least 1")
        int cleanupSweepBatchSize,

    /**
     * Whether the orphan-sweep ({@code S10-02F}) runs in this process. {@code false} by default so
     * the skeleton (and the API role) does not reconcile document-originals objects; the {@code
     * ingestion-worker} role enables it, so the bounded reconciliation of orphan uploads lives only
     * where a live worker can complete it. Enabled explicitly, not "everywhere by default"
     * (apps/agentflow-app AGENTS.md). Bound from {@code agentflow.worker.orphan-sweep-enabled}.
     */
    @DefaultValue("false") boolean orphanSweepEnabled,

    /**
     * Orphan-sweep poll cadence, in milliseconds ({@code S10-02F}). Drives the {@code @Scheduled}
     * reconciliation scan of the document-originals prefix. At least 1; a value below 1 fails
     * startup. Bound from {@code agentflow.worker.orphan-sweep-fixed-rate-ms}.
     */
    @DefaultValue("60000")
        @Min(value = 1, message = "agentflow.worker.orphan-sweep-fixed-rate-ms must be at least 1")
        long orphanSweepFixedRateMs,

    /**
     * Grace period, in milliseconds ({@code S10-02F}): an object younger than this is never deleted
     * by the orphan-sweep, so an in-flight upload (object written, row not yet committed) is always
     * preserved. At least 1; a value below 1 fails startup. Default 1 hour. Bound from {@code
     * agentflow.worker.orphan-sweep-grace-period-ms}.
     */
    @DefaultValue("3600000")
        @Min(
            value = 1,
            message = "agentflow.worker.orphan-sweep-grace-period-ms must be at least 1")
        long orphanSweepGracePeriodMs,

    /**
     * Whether the orphan-sweep deletes objects ({@code false} = live) or only reports them ({@code
     * true} = dry-run, the safe default). In the dry-run pass no object is deleted and no audit row
     * is written — the operator flips this to {@code false} deliberately, after reviewing a bounded
     * pass. Bound from {@code agentflow.worker.orphan-sweep-dry-run}.
     */
    @DefaultValue("true") boolean orphanSweepDryRun,

    /**
     * Maximum number of objects the orphan-sweep examines in one pass ({@code S10-02F}). Bounded so
     * a single pass owns a limited window rather than scanning the whole bucket at once. Default
     * 32; a value below 1 fails startup. Bound from {@code
     * agentflow.worker.orphan-sweep-max-objects-per-pass}.
     */
    @DefaultValue("32")
        @Min(
            value = 1,
            message = "agentflow.worker.orphan-sweep-max-objects-per-pass must be at least 1")
        int orphanSweepMaxObjectsPerPass,

    /**
     * List page size for the orphan-sweep object-side scan ({@code S10-02F}) — the storage
     * contract's bound is 1–100, so this knob is bounded the same way. Default 50. Bound from
     * {@code agentflow.worker.orphan-sweep-list-page-size}.
     */
    @DefaultValue("50")
        @Min(value = 1, message = "agentflow.worker.orphan-sweep-list-page-size must be at least 1")
        @Max(
            value = 100,
            message = "agentflow.worker.orphan-sweep-list-page-size must be at most 100")
        int orphanSweepListPageSize,

    /**
     * Maximum number of documents-bearing tenants the orphan-sweep row-side scan covers in one pass
     * ({@code S10-02F}). Bounded so one pass owns a limited tenant window. Default 4; a value below
     * 1 fails startup. Bound from {@code agentflow.worker.orphan-sweep-max-tenants-per-pass}.
     */
    @DefaultValue("4")
        @Min(
            value = 1,
            message = "agentflow.worker.orphan-sweep-max-tenants-per-pass must be at least 1")
        int orphanSweepMaxTenantsPerPass,

    /**
     * Maximum number of rows the orphan-sweep row-side scan reads per tenant in one pass ({@code
     * S10-02F}) — the bound for the stale-{@code FAILED} read and the most-recent-rows read.
     * Default 16; a value below 1 fails startup. Bound from {@code
     * agentflow.worker.orphan-sweep-max-rows-per-tenant}.
     */
    @DefaultValue("16")
        @Min(
            value = 1,
            message = "agentflow.worker.orphan-sweep-max-rows-per-tenant must be at least 1")
        int orphanSweepMaxRowsPerTenant,

    /**
     * Whether the worker poll loop (S07-13, the graceful-shutdown lifecycle) drives the {@link
     * com.example.agentflow.workflowexecution.application.WorkflowWorker} in this process. {@code
     * false} by default: the {@code api} role and the DB-less skeleton never start a loop without a
     * live worker; the {@code workflow-worker} role enables it explicitly. Enabled explicitly, not
     * "everywhere by default" (apps/agentflow-app AGENTS.md). Bound from {@code
     * agentflow.worker.loop-enabled}.
     */
    @DefaultValue("false") boolean loopEnabled,

    /**
     * Whether the ingestion indexing worker (S10-13 — the Kafka consumer of {@code
     * agentflow.document.ingestion-requested.v1} driving extract → chunk → embed → index) runs in
     * this process. {@code false} by default: the {@code api} role and the DB-less skeleton never
     * start a Kafka consumer; the {@code ingestion-worker} role enables it explicitly, not
     * "everywhere by default" (apps/agentflow-app AGENTS.md). Bound from {@code
     * agentflow.worker.ingestion-loop-enabled}.
     */
    @DefaultValue("false") boolean ingestionLoopEnabled,

    /**
     * The Kafka consumer long-poll timeout of the ingestion indexing worker, in milliseconds
     * (S10-13): how long one {@code poll} waits for records before the loop re-checks the shutdown
     * flag. Bounds the graceful-stop latency (a wakeup interrupts the wait anyway). At least 100
     * ms; a value below 100 fails startup. Bound from {@code
     * agentflow.worker.ingestion-poll-timeout-ms}.
     */
    @DefaultValue("1000")
        @Min(
            value = 100,
            message = "agentflow.worker.ingestion-poll-timeout-ms must be at least 100")
        long ingestionPollTimeoutMs,

    /**
     * The bounded immediate retry of the ingestion indexing business change (S10-13, the {@code
     * InboxDedupService} attempt budget): how many times a transiently failing indexing pass is
     * re-run inside the inbox transaction before the event is held (RETRY / DLQ, S06-11). At least
     * 1; a value below 1 fails startup. Bound from {@code agentflow.worker.ingestion-max-attempts}.
     */
    @DefaultValue("3")
        @Min(value = 1, message = "agentflow.worker.ingestion-max-attempts must be at least 1")
        int ingestionMaxAttempts,

    /**
     * The tenants the worker poll loop serves. The loop calls {@code WorkflowWorker#pollOnce} for
     * each of these on every cadence; an empty list serves nothing until a tenant source is wired.
     * This is the local-skeleton placeholder for the eventual per-tenant Kafka-consumer driver: the
     * production driver discovers tenants from the trusted identity layer, never from a body/query
     * header (invariant 1), so this list is an operator-set start-up set, never a trust anchor.
     * Defaults to empty. Bound from {@code agentflow.worker.tenants}.
     */
    List<UUID> tenants,

    /**
     * Maximum time in seconds the worker lifecycle waits for the in-flight step to finish before it
     * abandons the drain on shutdown (S07-13). The bounded drain gives a step a fair chance to
     * complete cleanly; when the timeout elapses the loop thread is left to run (its run-level
     * lease then expires and the stale-run recovery scheduler re-claims the run, so termination
     * never leaves a {@code RUNNING} run without recovery). At least 1 s; a value below 1 fails
     * startup. Bound from {@code agentflow.worker.shutdown.timeout-seconds}.
     */
    @DefaultValue("30")
        @Min(value = 1, message = "agentflow.worker.shutdown.timeout-seconds must be at least 1")
        long shutdownTimeoutSeconds,

    /**
     * The worker poll loop cadence, in milliseconds (S07-13). The {@link
     * com.example.agentflow.workflowexecution.application.WorkerLifecycle} sleeps this long between
     * {@code WorkflowWorker#pollOnce} passes over the configured tenants. At least 100 ms; a value
     * below 100 fails startup (a sub-second poll loop is not a loop, it is a spin). Bound from
     * {@code agentflow.worker.poll-interval-ms}.
     */
    @DefaultValue("5000")
        @Min(value = 100, message = "agentflow.worker.poll-interval-ms must be at least 100")
        long pollIntervalMs) {

  /** Compact constructor null-normalizer for the {@code tenants} list. */
  public WorkerProps {
    tenants = tenants == null ? List.of() : tenants;
  }

  // ---- JavaBean delegates (preserve the original getter API) ---------------------------

  /**
   * @return the lease tuning group
   */
  public WorkerLeaseProps getLease() {
    return lease();
  }

  /**
   * @return the retry-tuning group (S07-10)
   */
  public WorkerRetryProps getRetry() {
    return retry();
  }

  /**
   * @return this worker instance id, or {@code null} when the profile left it unset (a UUID is
   *     generated by {@link com.example.agentflow.workflowexecution.application.RunLeaseService} so
   *     {@code lease_owner} is never blank)
   */
  public String getInstanceId() {
    return instanceId();
  }

  /**
   * @return whether the worker will call protected APIs or external services through the
   *     machine-to-machine client (default {@code false})
   */
  public boolean isServiceClientEnabled() {
    return serviceClientEnabled();
  }

  /**
   * @return whether the stale-run recovery scheduler (S07-09) runs in this process (default {@code
   *     false}, enabled by the {@code workflow-worker} role)
   */
  public boolean isRecoveryEnabled() {
    return recoveryEnabled();
  }

  /**
   * @return the maximum number of expired-lease runs the recovery scheduler re-claims per pass
   *     (default {@code 8})
   */
  public int getMaxConcurrentRuns() {
    return maxConcurrentRuns();
  }

  /**
   * @return the recovery-scheduler poll cadence in milliseconds (default {@code 5000})
   */
  public long getRecoveryFixedRateMs() {
    return recoveryFixedRateMs();
  }

  /**
   * @return whether the approval-expiry sweep (S11-05) runs in this process (default {@code false},
   *     enabled by the {@code workflow-worker} role)
   */
  public boolean isApprovalExpiryEnabled() {
    return approvalExpiryEnabled();
  }

  /**
   * @return the approval-expiry sweep poll cadence in milliseconds (default {@code 5000})
   */
  public long getApprovalExpiryFixedRateMs() {
    return approvalExpiryFixedRateMs();
  }

  /**
   * @return the maximum number of overdue approvals the expiry sweep fails per pass (default {@code
   *     16})
   */
  public int getApprovalExpiryBatchSize() {
    return approvalExpiryBatchSize();
  }

  /**
   * @return whether the document-cleanup sweep (S10-02E) runs in this process (default {@code
   *     false}, enabled by the {@code ingestion-worker} role)
   */
  public boolean isCleanupSweepEnabled() {
    return cleanupSweepEnabled();
  }

  /**
   * @return the document-cleanup sweep poll cadence in milliseconds (default {@code 5000})
   */
  public long getCleanupSweepFixedRateMs() {
    return cleanupSweepFixedRateMs();
  }

  /**
   * @return the maximum number of pending deletions the cleanup sweep re-drives per pass (default
   *     {@code 16})
   */
  public int getCleanupSweepBatchSize() {
    return cleanupSweepBatchSize();
  }

  /**
   * @return whether the orphan-sweep (S10-02F) runs in this process (default {@code false}, enabled
   *     by the {@code ingestion-worker} role)
   */
  public boolean isOrphanSweepEnabled() {
    return orphanSweepEnabled();
  }

  /**
   * @return the orphan-sweep poll cadence in milliseconds (default {@code 60000})
   */
  public long getOrphanSweepFixedRateMs() {
    return orphanSweepFixedRateMs();
  }

  /**
   * @return the orphan-sweep grace period in milliseconds (default {@code 3600000}, one hour)
   */
  public long getOrphanSweepGracePeriodMs() {
    return orphanSweepGracePeriodMs();
  }

  /**
   * @return whether the orphan-sweep is in dry-run (report-only) mode (default {@code true})
   */
  public boolean isOrphanSweepDryRun() {
    return orphanSweepDryRun();
  }

  /**
   * @return the maximum number of objects the orphan-sweep examines per pass (default {@code 32})
   */
  public int getOrphanSweepMaxObjectsPerPass() {
    return orphanSweepMaxObjectsPerPass();
  }

  /**
   * @return the orphan-sweep list page size (default {@code 50}, bounds 1–100)
   */
  public int getOrphanSweepListPageSize() {
    return orphanSweepListPageSize();
  }

  /**
   * @return the maximum number of tenants the orphan-sweep row-side scan covers per pass (default
   *     {@code 4})
   */
  public int getOrphanSweepMaxTenantsPerPass() {
    return orphanSweepMaxTenantsPerPass();
  }

  /**
   * @return the maximum number of rows the orphan-sweep row-side scan reads per tenant per pass
   *     (default {@code 16})
   */
  public int getOrphanSweepMaxRowsPerTenant() {
    return orphanSweepMaxRowsPerTenant();
  }

  /**
   * @return whether the worker poll loop runs in this process (see {@link #loopEnabled()})
   */
  public boolean isLoopEnabled() {
    return loopEnabled();
  }

  /**
   * @return whether the ingestion indexing worker runs in this process (default {@code false})
   */
  public boolean isIngestionLoopEnabled() {
    return ingestionLoopEnabled();
  }

  /**
   * @return the Kafka consumer long-poll timeout of the ingestion indexing worker, in milliseconds
   *     (default {@code 1000})
   */
  public long getIngestionPollTimeoutMs() {
    return ingestionPollTimeoutMs();
  }

  /**
   * @return the bounded immediate retry of the ingestion indexing business change (default {@code
   *     3})
   */
  public int getIngestionMaxAttempts() {
    return ingestionMaxAttempts();
  }

  /**
   * @return the tenants the worker poll loop serves (empty by default)
   */
  public List<UUID> getTenants() {
    return tenants();
  }

  /**
   * @return the bounded-drain ceiling on shutdown, in seconds (default {@code 30})
   */
  public long getShutdownTimeoutSeconds() {
    return shutdownTimeoutSeconds();
  }

  /**
   * @return the worker poll loop cadence in milliseconds (default {@code 5000})
   */
  public long getPollIntervalMs() {
    return pollIntervalMs();
  }

  /**
   * @return a ready-to-bind instance with every default applied; the required {@code instanceId}
   *     stays {@code null} (a profile or the test config must supply it)
   */
  public static WorkerProps defaults() {
    return new WorkerProps(
        WorkerLeaseProps.defaults(),
        WorkerRetryProps.defaults(),
        null,
        false,
        false,
        8,
        5_000L,
        false,
        5_000L,
        16,
        false,
        5_000L,
        16,
        false,
        60_000L,
        3_600_000L,
        true,
        32,
        50,
        4,
        16,
        false,
        false,
        1_000L,
        3,
        List.of(),
        30L,
        5_000L);
  }

  /**
   * @return a copy of this instance with lease replaced by the given value
   */
  public WorkerProps withLease(WorkerLeaseProps lease) {
    return new WorkerProps(
        lease,
        retry,
        instanceId,
        serviceClientEnabled,
        recoveryEnabled,
        maxConcurrentRuns,
        recoveryFixedRateMs,
        approvalExpiryEnabled,
        approvalExpiryFixedRateMs,
        approvalExpiryBatchSize,
        cleanupSweepEnabled,
        cleanupSweepFixedRateMs,
        cleanupSweepBatchSize,
        orphanSweepEnabled,
        orphanSweepFixedRateMs,
        orphanSweepGracePeriodMs,
        orphanSweepDryRun,
        orphanSweepMaxObjectsPerPass,
        orphanSweepListPageSize,
        orphanSweepMaxTenantsPerPass,
        orphanSweepMaxRowsPerTenant,
        loopEnabled,
        ingestionLoopEnabled,
        ingestionPollTimeoutMs,
        ingestionMaxAttempts,
        tenants,
        shutdownTimeoutSeconds,
        pollIntervalMs);
  }

  /**
   * @return a copy of this instance with retry replaced by the given value
   */
  public WorkerProps withRetry(WorkerRetryProps retry) {
    return new WorkerProps(
        lease,
        retry,
        instanceId,
        serviceClientEnabled,
        recoveryEnabled,
        maxConcurrentRuns,
        recoveryFixedRateMs,
        approvalExpiryEnabled,
        approvalExpiryFixedRateMs,
        approvalExpiryBatchSize,
        cleanupSweepEnabled,
        cleanupSweepFixedRateMs,
        cleanupSweepBatchSize,
        orphanSweepEnabled,
        orphanSweepFixedRateMs,
        orphanSweepGracePeriodMs,
        orphanSweepDryRun,
        orphanSweepMaxObjectsPerPass,
        orphanSweepListPageSize,
        orphanSweepMaxTenantsPerPass,
        orphanSweepMaxRowsPerTenant,
        loopEnabled,
        ingestionLoopEnabled,
        ingestionPollTimeoutMs,
        ingestionMaxAttempts,
        tenants,
        shutdownTimeoutSeconds,
        pollIntervalMs);
  }

  /**
   * @return a copy of this instance with instanceId replaced by the given value
   */
  public WorkerProps withInstanceId(String instanceId) {
    return new WorkerProps(
        lease,
        retry,
        instanceId,
        serviceClientEnabled,
        recoveryEnabled,
        maxConcurrentRuns,
        recoveryFixedRateMs,
        approvalExpiryEnabled,
        approvalExpiryFixedRateMs,
        approvalExpiryBatchSize,
        cleanupSweepEnabled,
        cleanupSweepFixedRateMs,
        cleanupSweepBatchSize,
        orphanSweepEnabled,
        orphanSweepFixedRateMs,
        orphanSweepGracePeriodMs,
        orphanSweepDryRun,
        orphanSweepMaxObjectsPerPass,
        orphanSweepListPageSize,
        orphanSweepMaxTenantsPerPass,
        orphanSweepMaxRowsPerTenant,
        loopEnabled,
        ingestionLoopEnabled,
        ingestionPollTimeoutMs,
        ingestionMaxAttempts,
        tenants,
        shutdownTimeoutSeconds,
        pollIntervalMs);
  }

  /**
   * @return a copy of this instance with serviceClientEnabled replaced by the given value
   */
  public WorkerProps withServiceClientEnabled(boolean serviceClientEnabled) {
    return new WorkerProps(
        lease,
        retry,
        instanceId,
        serviceClientEnabled,
        recoveryEnabled,
        maxConcurrentRuns,
        recoveryFixedRateMs,
        approvalExpiryEnabled,
        approvalExpiryFixedRateMs,
        approvalExpiryBatchSize,
        cleanupSweepEnabled,
        cleanupSweepFixedRateMs,
        cleanupSweepBatchSize,
        orphanSweepEnabled,
        orphanSweepFixedRateMs,
        orphanSweepGracePeriodMs,
        orphanSweepDryRun,
        orphanSweepMaxObjectsPerPass,
        orphanSweepListPageSize,
        orphanSweepMaxTenantsPerPass,
        orphanSweepMaxRowsPerTenant,
        loopEnabled,
        ingestionLoopEnabled,
        ingestionPollTimeoutMs,
        ingestionMaxAttempts,
        tenants,
        shutdownTimeoutSeconds,
        pollIntervalMs);
  }

  /**
   * @return a copy of this instance with recoveryEnabled replaced by the given value
   */
  public WorkerProps withRecoveryEnabled(boolean recoveryEnabled) {
    return new WorkerProps(
        lease,
        retry,
        instanceId,
        serviceClientEnabled,
        recoveryEnabled,
        maxConcurrentRuns,
        recoveryFixedRateMs,
        approvalExpiryEnabled,
        approvalExpiryFixedRateMs,
        approvalExpiryBatchSize,
        cleanupSweepEnabled,
        cleanupSweepFixedRateMs,
        cleanupSweepBatchSize,
        orphanSweepEnabled,
        orphanSweepFixedRateMs,
        orphanSweepGracePeriodMs,
        orphanSweepDryRun,
        orphanSweepMaxObjectsPerPass,
        orphanSweepListPageSize,
        orphanSweepMaxTenantsPerPass,
        orphanSweepMaxRowsPerTenant,
        loopEnabled,
        ingestionLoopEnabled,
        ingestionPollTimeoutMs,
        ingestionMaxAttempts,
        tenants,
        shutdownTimeoutSeconds,
        pollIntervalMs);
  }

  /**
   * @return a copy of this instance with maxConcurrentRuns replaced by the given value
   */
  public WorkerProps withMaxConcurrentRuns(int maxConcurrentRuns) {
    return new WorkerProps(
        lease,
        retry,
        instanceId,
        serviceClientEnabled,
        recoveryEnabled,
        maxConcurrentRuns,
        recoveryFixedRateMs,
        approvalExpiryEnabled,
        approvalExpiryFixedRateMs,
        approvalExpiryBatchSize,
        cleanupSweepEnabled,
        cleanupSweepFixedRateMs,
        cleanupSweepBatchSize,
        orphanSweepEnabled,
        orphanSweepFixedRateMs,
        orphanSweepGracePeriodMs,
        orphanSweepDryRun,
        orphanSweepMaxObjectsPerPass,
        orphanSweepListPageSize,
        orphanSweepMaxTenantsPerPass,
        orphanSweepMaxRowsPerTenant,
        loopEnabled,
        ingestionLoopEnabled,
        ingestionPollTimeoutMs,
        ingestionMaxAttempts,
        tenants,
        shutdownTimeoutSeconds,
        pollIntervalMs);
  }

  /**
   * @return a copy of this instance with recoveryFixedRateMs replaced by the given value
   */
  public WorkerProps withRecoveryFixedRateMs(long recoveryFixedRateMs) {
    return new WorkerProps(
        lease,
        retry,
        instanceId,
        serviceClientEnabled,
        recoveryEnabled,
        maxConcurrentRuns,
        recoveryFixedRateMs,
        approvalExpiryEnabled,
        approvalExpiryFixedRateMs,
        approvalExpiryBatchSize,
        cleanupSweepEnabled,
        cleanupSweepFixedRateMs,
        cleanupSweepBatchSize,
        orphanSweepEnabled,
        orphanSweepFixedRateMs,
        orphanSweepGracePeriodMs,
        orphanSweepDryRun,
        orphanSweepMaxObjectsPerPass,
        orphanSweepListPageSize,
        orphanSweepMaxTenantsPerPass,
        orphanSweepMaxRowsPerTenant,
        loopEnabled,
        ingestionLoopEnabled,
        ingestionPollTimeoutMs,
        ingestionMaxAttempts,
        tenants,
        shutdownTimeoutSeconds,
        pollIntervalMs);
  }

  /**
   * @return a copy of this instance with approvalExpiryEnabled replaced by the given value
   */
  public WorkerProps withApprovalExpiryEnabled(boolean approvalExpiryEnabled) {
    return new WorkerProps(
        lease,
        retry,
        instanceId,
        serviceClientEnabled,
        recoveryEnabled,
        maxConcurrentRuns,
        recoveryFixedRateMs,
        approvalExpiryEnabled,
        approvalExpiryFixedRateMs,
        approvalExpiryBatchSize,
        cleanupSweepEnabled,
        cleanupSweepFixedRateMs,
        cleanupSweepBatchSize,
        orphanSweepEnabled,
        orphanSweepFixedRateMs,
        orphanSweepGracePeriodMs,
        orphanSweepDryRun,
        orphanSweepMaxObjectsPerPass,
        orphanSweepListPageSize,
        orphanSweepMaxTenantsPerPass,
        orphanSweepMaxRowsPerTenant,
        loopEnabled,
        ingestionLoopEnabled,
        ingestionPollTimeoutMs,
        ingestionMaxAttempts,
        tenants,
        shutdownTimeoutSeconds,
        pollIntervalMs);
  }

  /**
   * @return a copy of this instance with approvalExpiryFixedRateMs replaced by the given value
   */
  public WorkerProps withApprovalExpiryFixedRateMs(long approvalExpiryFixedRateMs) {
    return new WorkerProps(
        lease,
        retry,
        instanceId,
        serviceClientEnabled,
        recoveryEnabled,
        maxConcurrentRuns,
        recoveryFixedRateMs,
        approvalExpiryEnabled,
        approvalExpiryFixedRateMs,
        approvalExpiryBatchSize,
        cleanupSweepEnabled,
        cleanupSweepFixedRateMs,
        cleanupSweepBatchSize,
        orphanSweepEnabled,
        orphanSweepFixedRateMs,
        orphanSweepGracePeriodMs,
        orphanSweepDryRun,
        orphanSweepMaxObjectsPerPass,
        orphanSweepListPageSize,
        orphanSweepMaxTenantsPerPass,
        orphanSweepMaxRowsPerTenant,
        loopEnabled,
        ingestionLoopEnabled,
        ingestionPollTimeoutMs,
        ingestionMaxAttempts,
        tenants,
        shutdownTimeoutSeconds,
        pollIntervalMs);
  }

  /**
   * @return a copy of this instance with approvalExpiryBatchSize replaced by the given value
   */
  public WorkerProps withApprovalExpiryBatchSize(int approvalExpiryBatchSize) {
    return new WorkerProps(
        lease,
        retry,
        instanceId,
        serviceClientEnabled,
        recoveryEnabled,
        maxConcurrentRuns,
        recoveryFixedRateMs,
        approvalExpiryEnabled,
        approvalExpiryFixedRateMs,
        approvalExpiryBatchSize,
        cleanupSweepEnabled,
        cleanupSweepFixedRateMs,
        cleanupSweepBatchSize,
        orphanSweepEnabled,
        orphanSweepFixedRateMs,
        orphanSweepGracePeriodMs,
        orphanSweepDryRun,
        orphanSweepMaxObjectsPerPass,
        orphanSweepListPageSize,
        orphanSweepMaxTenantsPerPass,
        orphanSweepMaxRowsPerTenant,
        loopEnabled,
        ingestionLoopEnabled,
        ingestionPollTimeoutMs,
        ingestionMaxAttempts,
        tenants,
        shutdownTimeoutSeconds,
        pollIntervalMs);
  }

  /**
   * @return a copy of this instance with cleanupSweepEnabled replaced by the given value
   */
  public WorkerProps withCleanupSweepEnabled(boolean cleanupSweepEnabled) {
    return new WorkerProps(
        lease,
        retry,
        instanceId,
        serviceClientEnabled,
        recoveryEnabled,
        maxConcurrentRuns,
        recoveryFixedRateMs,
        approvalExpiryEnabled,
        approvalExpiryFixedRateMs,
        approvalExpiryBatchSize,
        cleanupSweepEnabled,
        cleanupSweepFixedRateMs,
        cleanupSweepBatchSize,
        orphanSweepEnabled,
        orphanSweepFixedRateMs,
        orphanSweepGracePeriodMs,
        orphanSweepDryRun,
        orphanSweepMaxObjectsPerPass,
        orphanSweepListPageSize,
        orphanSweepMaxTenantsPerPass,
        orphanSweepMaxRowsPerTenant,
        loopEnabled,
        ingestionLoopEnabled,
        ingestionPollTimeoutMs,
        ingestionMaxAttempts,
        tenants,
        shutdownTimeoutSeconds,
        pollIntervalMs);
  }

  /**
   * @return a copy of this instance with cleanupSweepFixedRateMs replaced by the given value
   */
  public WorkerProps withCleanupSweepFixedRateMs(long cleanupSweepFixedRateMs) {
    return new WorkerProps(
        lease,
        retry,
        instanceId,
        serviceClientEnabled,
        recoveryEnabled,
        maxConcurrentRuns,
        recoveryFixedRateMs,
        approvalExpiryEnabled,
        approvalExpiryFixedRateMs,
        approvalExpiryBatchSize,
        cleanupSweepEnabled,
        cleanupSweepFixedRateMs,
        cleanupSweepBatchSize,
        orphanSweepEnabled,
        orphanSweepFixedRateMs,
        orphanSweepGracePeriodMs,
        orphanSweepDryRun,
        orphanSweepMaxObjectsPerPass,
        orphanSweepListPageSize,
        orphanSweepMaxTenantsPerPass,
        orphanSweepMaxRowsPerTenant,
        loopEnabled,
        ingestionLoopEnabled,
        ingestionPollTimeoutMs,
        ingestionMaxAttempts,
        tenants,
        shutdownTimeoutSeconds,
        pollIntervalMs);
  }

  /**
   * @return a copy of this instance with cleanupSweepBatchSize replaced by the given value
   */
  public WorkerProps withCleanupSweepBatchSize(int cleanupSweepBatchSize) {
    return new WorkerProps(
        lease,
        retry,
        instanceId,
        serviceClientEnabled,
        recoveryEnabled,
        maxConcurrentRuns,
        recoveryFixedRateMs,
        approvalExpiryEnabled,
        approvalExpiryFixedRateMs,
        approvalExpiryBatchSize,
        cleanupSweepEnabled,
        cleanupSweepFixedRateMs,
        cleanupSweepBatchSize,
        orphanSweepEnabled,
        orphanSweepFixedRateMs,
        orphanSweepGracePeriodMs,
        orphanSweepDryRun,
        orphanSweepMaxObjectsPerPass,
        orphanSweepListPageSize,
        orphanSweepMaxTenantsPerPass,
        orphanSweepMaxRowsPerTenant,
        loopEnabled,
        ingestionLoopEnabled,
        ingestionPollTimeoutMs,
        ingestionMaxAttempts,
        tenants,
        shutdownTimeoutSeconds,
        pollIntervalMs);
  }

  /**
   * @return a copy of this instance with orphanSweepEnabled replaced by the given value
   */
  public WorkerProps withOrphanSweepEnabled(boolean orphanSweepEnabled) {
    return new WorkerProps(
        lease,
        retry,
        instanceId,
        serviceClientEnabled,
        recoveryEnabled,
        maxConcurrentRuns,
        recoveryFixedRateMs,
        approvalExpiryEnabled,
        approvalExpiryFixedRateMs,
        approvalExpiryBatchSize,
        cleanupSweepEnabled,
        cleanupSweepFixedRateMs,
        cleanupSweepBatchSize,
        orphanSweepEnabled,
        orphanSweepFixedRateMs,
        orphanSweepGracePeriodMs,
        orphanSweepDryRun,
        orphanSweepMaxObjectsPerPass,
        orphanSweepListPageSize,
        orphanSweepMaxTenantsPerPass,
        orphanSweepMaxRowsPerTenant,
        loopEnabled,
        ingestionLoopEnabled,
        ingestionPollTimeoutMs,
        ingestionMaxAttempts,
        tenants,
        shutdownTimeoutSeconds,
        pollIntervalMs);
  }

  /**
   * @return a copy of this instance with orphanSweepFixedRateMs replaced by the given value
   */
  public WorkerProps withOrphanSweepFixedRateMs(long orphanSweepFixedRateMs) {
    return new WorkerProps(
        lease,
        retry,
        instanceId,
        serviceClientEnabled,
        recoveryEnabled,
        maxConcurrentRuns,
        recoveryFixedRateMs,
        approvalExpiryEnabled,
        approvalExpiryFixedRateMs,
        approvalExpiryBatchSize,
        cleanupSweepEnabled,
        cleanupSweepFixedRateMs,
        cleanupSweepBatchSize,
        orphanSweepEnabled,
        orphanSweepFixedRateMs,
        orphanSweepGracePeriodMs,
        orphanSweepDryRun,
        orphanSweepMaxObjectsPerPass,
        orphanSweepListPageSize,
        orphanSweepMaxTenantsPerPass,
        orphanSweepMaxRowsPerTenant,
        loopEnabled,
        ingestionLoopEnabled,
        ingestionPollTimeoutMs,
        ingestionMaxAttempts,
        tenants,
        shutdownTimeoutSeconds,
        pollIntervalMs);
  }

  /**
   * @return a copy of this instance with orphanSweepGracePeriodMs replaced by the given value
   */
  public WorkerProps withOrphanSweepGracePeriodMs(long orphanSweepGracePeriodMs) {
    return new WorkerProps(
        lease,
        retry,
        instanceId,
        serviceClientEnabled,
        recoveryEnabled,
        maxConcurrentRuns,
        recoveryFixedRateMs,
        approvalExpiryEnabled,
        approvalExpiryFixedRateMs,
        approvalExpiryBatchSize,
        cleanupSweepEnabled,
        cleanupSweepFixedRateMs,
        cleanupSweepBatchSize,
        orphanSweepEnabled,
        orphanSweepFixedRateMs,
        orphanSweepGracePeriodMs,
        orphanSweepDryRun,
        orphanSweepMaxObjectsPerPass,
        orphanSweepListPageSize,
        orphanSweepMaxTenantsPerPass,
        orphanSweepMaxRowsPerTenant,
        loopEnabled,
        ingestionLoopEnabled,
        ingestionPollTimeoutMs,
        ingestionMaxAttempts,
        tenants,
        shutdownTimeoutSeconds,
        pollIntervalMs);
  }

  /**
   * @return a copy of this instance with orphanSweepDryRun replaced by the given value
   */
  public WorkerProps withOrphanSweepDryRun(boolean orphanSweepDryRun) {
    return new WorkerProps(
        lease,
        retry,
        instanceId,
        serviceClientEnabled,
        recoveryEnabled,
        maxConcurrentRuns,
        recoveryFixedRateMs,
        approvalExpiryEnabled,
        approvalExpiryFixedRateMs,
        approvalExpiryBatchSize,
        cleanupSweepEnabled,
        cleanupSweepFixedRateMs,
        cleanupSweepBatchSize,
        orphanSweepEnabled,
        orphanSweepFixedRateMs,
        orphanSweepGracePeriodMs,
        orphanSweepDryRun,
        orphanSweepMaxObjectsPerPass,
        orphanSweepListPageSize,
        orphanSweepMaxTenantsPerPass,
        orphanSweepMaxRowsPerTenant,
        loopEnabled,
        ingestionLoopEnabled,
        ingestionPollTimeoutMs,
        ingestionMaxAttempts,
        tenants,
        shutdownTimeoutSeconds,
        pollIntervalMs);
  }

  /**
   * @return a copy of this instance with orphanSweepMaxObjectsPerPass replaced by the given value
   */
  public WorkerProps withOrphanSweepMaxObjectsPerPass(int orphanSweepMaxObjectsPerPass) {
    return new WorkerProps(
        lease,
        retry,
        instanceId,
        serviceClientEnabled,
        recoveryEnabled,
        maxConcurrentRuns,
        recoveryFixedRateMs,
        approvalExpiryEnabled,
        approvalExpiryFixedRateMs,
        approvalExpiryBatchSize,
        cleanupSweepEnabled,
        cleanupSweepFixedRateMs,
        cleanupSweepBatchSize,
        orphanSweepEnabled,
        orphanSweepFixedRateMs,
        orphanSweepGracePeriodMs,
        orphanSweepDryRun,
        orphanSweepMaxObjectsPerPass,
        orphanSweepListPageSize,
        orphanSweepMaxTenantsPerPass,
        orphanSweepMaxRowsPerTenant,
        loopEnabled,
        ingestionLoopEnabled,
        ingestionPollTimeoutMs,
        ingestionMaxAttempts,
        tenants,
        shutdownTimeoutSeconds,
        pollIntervalMs);
  }

  /**
   * @return a copy of this instance with orphanSweepListPageSize replaced by the given value
   */
  public WorkerProps withOrphanSweepListPageSize(int orphanSweepListPageSize) {
    return new WorkerProps(
        lease,
        retry,
        instanceId,
        serviceClientEnabled,
        recoveryEnabled,
        maxConcurrentRuns,
        recoveryFixedRateMs,
        approvalExpiryEnabled,
        approvalExpiryFixedRateMs,
        approvalExpiryBatchSize,
        cleanupSweepEnabled,
        cleanupSweepFixedRateMs,
        cleanupSweepBatchSize,
        orphanSweepEnabled,
        orphanSweepFixedRateMs,
        orphanSweepGracePeriodMs,
        orphanSweepDryRun,
        orphanSweepMaxObjectsPerPass,
        orphanSweepListPageSize,
        orphanSweepMaxTenantsPerPass,
        orphanSweepMaxRowsPerTenant,
        loopEnabled,
        ingestionLoopEnabled,
        ingestionPollTimeoutMs,
        ingestionMaxAttempts,
        tenants,
        shutdownTimeoutSeconds,
        pollIntervalMs);
  }

  /**
   * @return a copy of this instance with orphanSweepMaxTenantsPerPass replaced by the given value
   */
  public WorkerProps withOrphanSweepMaxTenantsPerPass(int orphanSweepMaxTenantsPerPass) {
    return new WorkerProps(
        lease,
        retry,
        instanceId,
        serviceClientEnabled,
        recoveryEnabled,
        maxConcurrentRuns,
        recoveryFixedRateMs,
        approvalExpiryEnabled,
        approvalExpiryFixedRateMs,
        approvalExpiryBatchSize,
        cleanupSweepEnabled,
        cleanupSweepFixedRateMs,
        cleanupSweepBatchSize,
        orphanSweepEnabled,
        orphanSweepFixedRateMs,
        orphanSweepGracePeriodMs,
        orphanSweepDryRun,
        orphanSweepMaxObjectsPerPass,
        orphanSweepListPageSize,
        orphanSweepMaxTenantsPerPass,
        orphanSweepMaxRowsPerTenant,
        loopEnabled,
        ingestionLoopEnabled,
        ingestionPollTimeoutMs,
        ingestionMaxAttempts,
        tenants,
        shutdownTimeoutSeconds,
        pollIntervalMs);
  }

  /**
   * @return a copy of this instance with orphanSweepMaxRowsPerTenant replaced by the given value
   */
  public WorkerProps withOrphanSweepMaxRowsPerTenant(int orphanSweepMaxRowsPerTenant) {
    return new WorkerProps(
        lease,
        retry,
        instanceId,
        serviceClientEnabled,
        recoveryEnabled,
        maxConcurrentRuns,
        recoveryFixedRateMs,
        approvalExpiryEnabled,
        approvalExpiryFixedRateMs,
        approvalExpiryBatchSize,
        cleanupSweepEnabled,
        cleanupSweepFixedRateMs,
        cleanupSweepBatchSize,
        orphanSweepEnabled,
        orphanSweepFixedRateMs,
        orphanSweepGracePeriodMs,
        orphanSweepDryRun,
        orphanSweepMaxObjectsPerPass,
        orphanSweepListPageSize,
        orphanSweepMaxTenantsPerPass,
        orphanSweepMaxRowsPerTenant,
        loopEnabled,
        ingestionLoopEnabled,
        ingestionPollTimeoutMs,
        ingestionMaxAttempts,
        tenants,
        shutdownTimeoutSeconds,
        pollIntervalMs);
  }

  /**
   * @return a copy of this instance with loopEnabled replaced by the given value
   */
  public WorkerProps withLoopEnabled(boolean loopEnabled) {
    return new WorkerProps(
        lease,
        retry,
        instanceId,
        serviceClientEnabled,
        recoveryEnabled,
        maxConcurrentRuns,
        recoveryFixedRateMs,
        approvalExpiryEnabled,
        approvalExpiryFixedRateMs,
        approvalExpiryBatchSize,
        cleanupSweepEnabled,
        cleanupSweepFixedRateMs,
        cleanupSweepBatchSize,
        orphanSweepEnabled,
        orphanSweepFixedRateMs,
        orphanSweepGracePeriodMs,
        orphanSweepDryRun,
        orphanSweepMaxObjectsPerPass,
        orphanSweepListPageSize,
        orphanSweepMaxTenantsPerPass,
        orphanSweepMaxRowsPerTenant,
        loopEnabled,
        ingestionLoopEnabled,
        ingestionPollTimeoutMs,
        ingestionMaxAttempts,
        tenants,
        shutdownTimeoutSeconds,
        pollIntervalMs);
  }

  /**
   * @return a copy of this instance with ingestionLoopEnabled replaced by the given value
   */
  public WorkerProps withIngestionLoopEnabled(boolean ingestionLoopEnabled) {
    return new WorkerProps(
        lease,
        retry,
        instanceId,
        serviceClientEnabled,
        recoveryEnabled,
        maxConcurrentRuns,
        recoveryFixedRateMs,
        approvalExpiryEnabled,
        approvalExpiryFixedRateMs,
        approvalExpiryBatchSize,
        cleanupSweepEnabled,
        cleanupSweepFixedRateMs,
        cleanupSweepBatchSize,
        orphanSweepEnabled,
        orphanSweepFixedRateMs,
        orphanSweepGracePeriodMs,
        orphanSweepDryRun,
        orphanSweepMaxObjectsPerPass,
        orphanSweepListPageSize,
        orphanSweepMaxTenantsPerPass,
        orphanSweepMaxRowsPerTenant,
        loopEnabled,
        ingestionLoopEnabled,
        ingestionPollTimeoutMs,
        ingestionMaxAttempts,
        tenants,
        shutdownTimeoutSeconds,
        pollIntervalMs);
  }

  /**
   * @return a copy of this instance with ingestionPollTimeoutMs replaced by the given value
   */
  public WorkerProps withIngestionPollTimeoutMs(long ingestionPollTimeoutMs) {
    return new WorkerProps(
        lease,
        retry,
        instanceId,
        serviceClientEnabled,
        recoveryEnabled,
        maxConcurrentRuns,
        recoveryFixedRateMs,
        approvalExpiryEnabled,
        approvalExpiryFixedRateMs,
        approvalExpiryBatchSize,
        cleanupSweepEnabled,
        cleanupSweepFixedRateMs,
        cleanupSweepBatchSize,
        orphanSweepEnabled,
        orphanSweepFixedRateMs,
        orphanSweepGracePeriodMs,
        orphanSweepDryRun,
        orphanSweepMaxObjectsPerPass,
        orphanSweepListPageSize,
        orphanSweepMaxTenantsPerPass,
        orphanSweepMaxRowsPerTenant,
        loopEnabled,
        ingestionLoopEnabled,
        ingestionPollTimeoutMs,
        ingestionMaxAttempts,
        tenants,
        shutdownTimeoutSeconds,
        pollIntervalMs);
  }

  /**
   * @return a copy of this instance with ingestionMaxAttempts replaced by the given value
   */
  public WorkerProps withIngestionMaxAttempts(int ingestionMaxAttempts) {
    return new WorkerProps(
        lease,
        retry,
        instanceId,
        serviceClientEnabled,
        recoveryEnabled,
        maxConcurrentRuns,
        recoveryFixedRateMs,
        approvalExpiryEnabled,
        approvalExpiryFixedRateMs,
        approvalExpiryBatchSize,
        cleanupSweepEnabled,
        cleanupSweepFixedRateMs,
        cleanupSweepBatchSize,
        orphanSweepEnabled,
        orphanSweepFixedRateMs,
        orphanSweepGracePeriodMs,
        orphanSweepDryRun,
        orphanSweepMaxObjectsPerPass,
        orphanSweepListPageSize,
        orphanSweepMaxTenantsPerPass,
        orphanSweepMaxRowsPerTenant,
        loopEnabled,
        ingestionLoopEnabled,
        ingestionPollTimeoutMs,
        ingestionMaxAttempts,
        tenants,
        shutdownTimeoutSeconds,
        pollIntervalMs);
  }

  /**
   * @return a copy of this instance with tenants replaced by the given value
   */
  public WorkerProps withTenants(List<UUID> tenants) {
    return new WorkerProps(
        lease,
        retry,
        instanceId,
        serviceClientEnabled,
        recoveryEnabled,
        maxConcurrentRuns,
        recoveryFixedRateMs,
        approvalExpiryEnabled,
        approvalExpiryFixedRateMs,
        approvalExpiryBatchSize,
        cleanupSweepEnabled,
        cleanupSweepFixedRateMs,
        cleanupSweepBatchSize,
        orphanSweepEnabled,
        orphanSweepFixedRateMs,
        orphanSweepGracePeriodMs,
        orphanSweepDryRun,
        orphanSweepMaxObjectsPerPass,
        orphanSweepListPageSize,
        orphanSweepMaxTenantsPerPass,
        orphanSweepMaxRowsPerTenant,
        loopEnabled,
        ingestionLoopEnabled,
        ingestionPollTimeoutMs,
        ingestionMaxAttempts,
        tenants,
        shutdownTimeoutSeconds,
        pollIntervalMs);
  }

  /**
   * @return a copy of this instance with shutdownTimeoutSeconds replaced by the given value
   */
  public WorkerProps withShutdownTimeoutSeconds(long shutdownTimeoutSeconds) {
    return new WorkerProps(
        lease,
        retry,
        instanceId,
        serviceClientEnabled,
        recoveryEnabled,
        maxConcurrentRuns,
        recoveryFixedRateMs,
        approvalExpiryEnabled,
        approvalExpiryFixedRateMs,
        approvalExpiryBatchSize,
        cleanupSweepEnabled,
        cleanupSweepFixedRateMs,
        cleanupSweepBatchSize,
        orphanSweepEnabled,
        orphanSweepFixedRateMs,
        orphanSweepGracePeriodMs,
        orphanSweepDryRun,
        orphanSweepMaxObjectsPerPass,
        orphanSweepListPageSize,
        orphanSweepMaxTenantsPerPass,
        orphanSweepMaxRowsPerTenant,
        loopEnabled,
        ingestionLoopEnabled,
        ingestionPollTimeoutMs,
        ingestionMaxAttempts,
        tenants,
        shutdownTimeoutSeconds,
        pollIntervalMs);
  }

  /**
   * @return a copy of this instance with pollIntervalMs replaced by the given value
   */
  public WorkerProps withPollIntervalMs(long pollIntervalMs) {
    return new WorkerProps(
        lease,
        retry,
        instanceId,
        serviceClientEnabled,
        recoveryEnabled,
        maxConcurrentRuns,
        recoveryFixedRateMs,
        approvalExpiryEnabled,
        approvalExpiryFixedRateMs,
        approvalExpiryBatchSize,
        cleanupSweepEnabled,
        cleanupSweepFixedRateMs,
        cleanupSweepBatchSize,
        orphanSweepEnabled,
        orphanSweepFixedRateMs,
        orphanSweepGracePeriodMs,
        orphanSweepDryRun,
        orphanSweepMaxObjectsPerPass,
        orphanSweepListPageSize,
        orphanSweepMaxTenantsPerPass,
        orphanSweepMaxRowsPerTenant,
        loopEnabled,
        ingestionLoopEnabled,
        ingestionPollTimeoutMs,
        ingestionMaxAttempts,
        tenants,
        shutdownTimeoutSeconds,
        pollIntervalMs);
  }
}
