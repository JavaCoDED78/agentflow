package com.example.agentflow.knowledgebase.application;

import com.example.agentflow.config.AgentFlowProperties;
import com.example.agentflow.config.props.WorkerProps;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * The orphan-object sweep ({@code S10-02F}): on a fixed cadence it reconciles the
 * document-originals prefix — discovers orphan objects (no live reference in PostgreSQL, or a
 * tombstoned row whose object was never actually removed), deletes them once the grace period has
 * passed, and reports every decision.
 *
 * <p>Two deliberate properties make the pass safe to run repeatedly and on a shared instance:
 *
 * <ul>
 *   <li><b>Bounded.</b> Each pass examines at most {@code
 *       agentflow.worker.orphan-sweep-max-objects-per-pass} objects and scans at most {@code
 *       agentflow.worker.orphan-sweep-max-tenants-per-pass} tenants — a scan of the whole bucket in
 *       one tick is never attempted.
 *   <li><b>Idempotent.</b> Deletion goes through the idempotent port delete, and the pass re-checks
 *       the row state at decision time — a re-run after a crash completes nothing twice.
 * </ul>
 *
 * <p>The pass is <b>dry-run by default</b> ({@code agentflow.worker.orphan-sweep-dry-run}, default
 * {@code true}): a fresh deployment reports and deletes nothing until the operator explicitly
 * enables the live path. The sweep never runs with no database ({@code @ConditionalOnProperty}) and
 * is disabled by default ({@code orphan-sweep-enabled=false}), matching the other per-role
 * maintenance sweeps. A failing pass is logged and swallowed so one transient error does not break
 * the schedule; the next cadence re-scans the bounded window (at-least-once, ADR-003).
 *
 * @see DocumentOrphanReconciliationService the reconciliation pass the scheduler drives
 */
@Component
@ConditionalOnProperty(prefix = "agentflow.database", name = "enabled", havingValue = "true")
@ConditionalOnProperty(
    prefix = "agentflow.worker",
    name = "orphan-sweep-enabled",
    havingValue = "true")
public class DocumentOrphanSweepScheduler {

  /** The deletion-completed metric name (invariant 9: no tenant / document label). */
  static final String DELETED_METRIC = "agentflow.knowledgebase.orphan-sweep.deleted";

  private static final Logger log = LoggerFactory.getLogger(DocumentOrphanSweepScheduler.class);

  private final DocumentOrphanReconciliationService service;
  private final AgentFlowProperties properties;
  private final Clock clock;
  private final Counter deleted;

  /**
   * @param service the orphan-sweep application use case
   * @param properties the typed configuration carrying the pass window and the dry-run flag
   * @param meterRegistry the shared meter registry ({@code null} is valid — the counter is skipped
   *     silently, the {@code DocumentCleanupScheduler} shape)
   * @param clock the injectable clock ({@code null} falls back to UTC)
   */
  public DocumentOrphanSweepScheduler(
      DocumentOrphanReconciliationService service,
      AgentFlowProperties properties,
      MeterRegistry meterRegistry,
      @org.springframework.beans.factory.annotation.Autowired(required = false) Clock clock) {
    this.service = service;
    this.properties = properties;
    this.clock = clock == null ? Clock.systemUTC() : clock;
    if (meterRegistry == null) {
      this.deleted = null;
    } else {
      this.deleted =
          Counter.builder(DELETED_METRIC)
              .description(
                  "Document-originals orphan objects deleted by the orphan-sweep (S10-02F); one "
                      + "increment per object the sweep deleted")
              .register(meterRegistry);
    }
  }

  /**
   * One sweep pass ({@code S10-02F}), exposed for the unit and integration tests so the pass can be
   * asserted directly.
   *
   * @return the bounded report; never {@code null}
   * @throws IllegalStateException when no database connection is configured (S01-02)
   */
  public OrphanReconciliationReport sweepPass() {
    OrphanReconciliationOptions options = optionsFrom(properties);
    OrphanReconciliationReport report = service.reconcileAll(options);
    if (deleted != null) {
      for (int i = 0; i < report.objectsDeleted(); i++) {
        deleted.increment();
      }
    }
    return report;
  }

  /**
   * The {@code @Scheduled} trigger: sweep once, per the configured cadence. A failing pass is
   * logged and swallowed so one transient error does not break the schedule; the next cadence
   * re-scans the bounded window (idempotent — at-least-once, ADR-003).
   */
  @Scheduled(fixedRateString = "${agentflow.worker.orphan-sweep-fixed-rate-ms:60000}")
  public void sweepOrphans() {
    try {
      OrphanReconciliationReport report = sweepPass();
      if (report.objectsExamined() > 0) {
        log.info(
            "orphan-sweep pass: examined {} object(s), deleted {}, would-delete {} (dry-run), "
                + "preserved {}, reported {}, stale FAILED {}, dangling {}",
            report.objectsExamined(),
            report.objectsDeleted(),
            report.objectsWouldDelete(),
            report.objectsPreserved(),
            report.objectsReported(),
            report.staleFailedRecords(),
            report.danglingRows());
      }
    } catch (RuntimeException e) {
      log.warn("orphan-sweep pass failed; it will be retried on the next cadence", e);
    }
  }

  private OrphanReconciliationOptions optionsFrom(AgentFlowProperties properties) {
    if (properties == null || properties.getWorker() == null) {
      return defaultOptions();
    }
    WorkerProps worker = properties.getWorker();
    return new OrphanReconciliationOptions(
        Duration.ofMillis(worker.getOrphanSweepGracePeriodMs()),
        worker.isOrphanSweepDryRun(),
        worker.getOrphanSweepMaxObjectsPerPass(),
        worker.getOrphanSweepListPageSize(),
        worker.getOrphanSweepMaxTenantsPerPass(),
        worker.getOrphanSweepMaxRowsPerTenant());
  }

  private static OrphanReconciliationOptions defaultOptions() {
    return new OrphanReconciliationOptions(Duration.ofHours(1), true, 32, 50, 4, 16);
  }
}
