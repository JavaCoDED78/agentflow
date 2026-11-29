package com.example.agentflow.knowledgebase.application;

import com.example.agentflow.config.AgentFlowProperties;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * The document-cleanup sweep ({@code S10-02E}): on a fixed cadence it re-drives the pending {@code
 * DELETE_REQUESTED} deletions, so a Garage outage at delete time never leaves a document stuck in
 * the in-flight state — after the outage is gone, the cleanup completes automatically, never by a
 * user or an operator re-invoking the delete command (the {@code S10-02E} acceptance criterion).
 *
 * <p>Each pass ({@link #sweepPass()}) reads a bounded page of the pending rows through the service
 * and re-drives each one — the tenant comes from the stored row, never from the caller, and the
 * same idempotent deletion path the user-facing command uses is the one that runs. A failing item
 * never stops the batch: the row stays {@code DELETE_REQUESTED} and is re-scanned on the next tick.
 *
 * <p>The bean is enabled explicitly by the {@code ingestion-worker} role ({@code
 * agentflow.worker.cleanup-sweep-enabled=true}); it is disabled by default (the API role and the
 * skeleton do not delete documents), matching the other per-role maintenance sweeps. With no
 * database it does not run at all ({@code @ConditionalOnBean(DataSource.class)}); with no storage
 * port wired the service fails loudly at call time — a deployment fault, never a silent skip.
 *
 * <p>A failing pass is logged and swallowed so one transient error does not break the schedule: the
 * next cadence retries. The sweep is idempotent, so a re-run after a crash completes nothing twice
 * (at-least-once, ADR-003).
 *
 * @see DocumentDeleteService the idempotent deletion the sweep drives
 */
@Component
@ConditionalOnBean(DataSource.class)
@ConditionalOnProperty(
    prefix = "agentflow.worker",
    name = "cleanup-sweep-enabled",
    havingValue = "true")
public class DocumentCleanupScheduler {

  /** The cleanup-completed metric name (invariant 9: no tenant / document label). */
  static final String COMPLETED_METRIC = "agentflow.knowledgebase.document-cleanup.completed";

  private static final Logger log = LoggerFactory.getLogger(DocumentCleanupScheduler.class);

  private final DocumentDeleteService deleteService;
  private final AgentFlowProperties properties;
  private final Counter completed;

  /**
   * @param deleteService the document-deletion application use case (never {@code null} — the wired
   *     bean always exists; with no {@code DataSource} the service itself fails loudly at call
   *     time)
   * @param properties the typed configuration carrying the sweep cadence and the per-pass bound
   * @param meterRegistry the shared meter registry ({@code null} is valid — the counter is skipped
   *     silently, the {@code RetrievalService} shape)
   */
  public DocumentCleanupScheduler(
      DocumentDeleteService deleteService,
      AgentFlowProperties properties,
      MeterRegistry meterRegistry) {
    this.deleteService = deleteService;
    this.properties = properties;
    this.completed =
        Counter.builder(COMPLETED_METRIC)
            .description(
                "Document deletions completed by the automatic cleanup sweep (S10-02E); one "
                    + "increment per deletion the sweep won")
            .register(meterRegistry);
  }

  /**
   * One cleanup pass ({@code S10-02E}), exposed for the unit and integration tests so the pass can
   * be asserted directly.
   *
   * @return the number of pending deletions completed this pass (zero when nothing was pending,
   *     every item lost a race or failed transiently)
   * @throws IllegalStateException when no database connection is configured (S01-02)
   */
  public int sweepPass() {
    int limit = properties == null ? 16 : properties.getWorker().getCleanupSweepBatchSize();
    int completedCount = deleteService.sweepPendingCleanup(limit);
    for (int i = 0; i < completedCount; i++) {
      completed.increment();
    }
    return completedCount;
  }

  /**
   * The {@code @Scheduled} trigger: sweep once, per the configured cadence. A failing pass is
   * logged and swallowed so one transient error does not break the schedule; the next cadence
   * re-scans the pending rows (idempotent — at-least-once, ADR-003).
   */
  @Scheduled(fixedRateString = "${agentflow.worker.cleanup-sweep-fixed-rate-ms}")
  public void sweepPendingDeletions() {
    try {
      int completedCount = sweepPass();
      if (completedCount > 0) {
        log.info("cleanup-sweep pass completed {} document deletion(s)", completedCount);
      }
    } catch (RuntimeException e) {
      log.warn("cleanup-sweep pass failed; it will be retried on the next cadence", e);
    }
  }
}
