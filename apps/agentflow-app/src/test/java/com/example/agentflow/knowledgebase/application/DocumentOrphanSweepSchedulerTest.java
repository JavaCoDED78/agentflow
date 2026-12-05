package com.example.agentflow.knowledgebase.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.example.agentflow.config.AgentFlowProperties;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Orphan-sweep (S10-02F): one pass reads the bounded settings from {@link AgentFlowProperties},
 * drives the reconciliation through {@link DocumentOrphanReconciliationService} and registers the
 * bounded {@code agentflow.knowledgebase.orphan-sweep.deleted} counter — no tenant / document label
 * (invariant 9). The scheduler owns no state and writes nothing: a failing pass is logged and
 * swallowed so one transient error does not break the cadence.
 */
class DocumentOrphanSweepSchedulerTest {

  private final DocumentOrphanReconciliationService service =
      mock(DocumentOrphanReconciliationService.class);
  private AgentFlowProperties properties = AgentFlowProperties.defaults("agentflow-app");
  private final MeterRegistry meterRegistry = new SimpleMeterRegistry();

  private final DocumentOrphanSweepScheduler scheduler =
      new DocumentOrphanSweepScheduler(service, properties, meterRegistry, null);

  private OrphanReconciliationReport report(int deleted) {
    return new OrphanReconciliationReport(1, deleted, 0, 0, 0, 0, 0, 0, List.of(), List.of());
  }

  @Test
  void one_pass_builds_the_configured_options_and_counts_the_deleted_objects() {
    properties =
        properties.withWorker(
            properties
                .getWorker()
                .withOrphanSweepGracePeriodMs(3_600_000)
                .withOrphanSweepMaxObjectsPerPass(9)
                .withOrphanSweepListPageSize(7)
                .withOrphanSweepMaxTenantsPerPass(2)
                .withOrphanSweepMaxRowsPerTenant(3)
                .withOrphanSweepDryRun(false));
    DocumentOrphanSweepScheduler configuredScheduler =
        new DocumentOrphanSweepScheduler(service, properties, meterRegistry, null);
    when(service.reconcileAll(any())).thenReturn(report(3));

    OrphanReconciliationReport report = configuredScheduler.sweepPass();

    assertThat(report.objectsDeleted()).isEqualTo(3);
    verify(service)
        .reconcileAll(
            new OrphanReconciliationOptions(Duration.ofMillis(3_600_000), false, 9, 7, 2, 3));
    assertThat(meterRegistry.find(DocumentOrphanSweepScheduler.DELETED_METRIC).counter())
        .isNotNull();
    assertThat(meterRegistry.find(DocumentOrphanSweepScheduler.DELETED_METRIC).counter().count())
        .isEqualTo(3.0);
    // invariant 9: the counter carries no tenant / document label
    assertThat(
            meterRegistry
                .find(DocumentOrphanSweepScheduler.DELETED_METRIC)
                .counter()
                .getId()
                .getTags())
        .isEmpty();
  }

  @Test
  void a_dry_run_pass_increments_the_counter_zero_times() {
    properties = properties.withWorker(properties.getWorker().withOrphanSweepDryRun(true));
    DocumentOrphanSweepScheduler dryRunScheduler =
        new DocumentOrphanSweepScheduler(service, properties, meterRegistry, null);
    when(service.reconcileAll(any()))
        .thenReturn(new OrphanReconciliationReport(1, 0, 0, 1, 0, 0, 0, 0, List.of(), List.of()));

    OrphanReconciliationReport report = dryRunScheduler.sweepPass();

    assertThat(report.objectsWouldDelete()).isEqualTo(1);
    assertThat(meterRegistry.find(DocumentOrphanSweepScheduler.DELETED_METRIC).counter().count())
        .isEqualTo(0.0);
  }

  @Test
  void a_failing_pass_is_swallowed_and_the_cadence_survives() {
    when(service.reconcileAll(any())).thenThrow(new IllegalStateException("db down"));

    scheduler.sweepOrphans();

    verify(service).reconcileAll(any());
  }

  @Test
  void default_properties_flow_into_the_service_as_safe_defaults() {
    when(service.reconcileAll(any())).thenReturn(report(0));

    scheduler.sweepPass();

    verify(service)
        .reconcileAll(new OrphanReconciliationOptions(Duration.ofHours(1), true, 32, 50, 4, 16));
  }
}
