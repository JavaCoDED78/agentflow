package com.example.agentflow.knowledgebase.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.example.agentflow.config.AgentFlowProperties;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

/**
 * Document-cleanup sweep (S10-02E): one pass reads a bounded page of the pending {@code
 * DELETE_REQUESTED} rows through {@link DocumentDeleteService#sweepPendingCleanup(int)} and
 * registers the bounded {@code agentflow.knowledgebase.document-cleanup.completed} counter — no
 * tenant / document label (invariant 9). The scheduler owns no state and writes nothing: a failing
 * pass never breaks the cadence (the scheduled method swallows the fenced failure and the next tick
 * re-scans).
 */
class DocumentCleanupSchedulerTest {

  private final DocumentDeleteService deleteService = mock(DocumentDeleteService.class);
  private AgentFlowProperties properties = AgentFlowProperties.defaults("agentflow-app");
  private final MeterRegistry meterRegistry = new SimpleMeterRegistry();

  private final DocumentCleanupScheduler scheduler =
      new DocumentCleanupScheduler(deleteService, properties, meterRegistry);

  @Test
  void one_pass_invokes_the_bounded_sweep_and_counts_the_completed_deletions() {
    when(deleteService.sweepPendingCleanup(eq(16))).thenReturn(2);

    int completed = scheduler.sweepPass();

    assertThat(completed).isEqualTo(2);
    verify(deleteService).sweepPendingCleanup(16);
    // invariant 9: the counter carries no tenant / document label
    assertThat(meterRegistry.find(DocumentCleanupScheduler.COMPLETED_METRIC).counter()).isNotNull();
    assertThat(meterRegistry.find(DocumentCleanupScheduler.COMPLETED_METRIC).counter().count())
        .isEqualTo(2.0);
  }

  @Test
  void a_bounded_pass_reads_the_configured_bound() {
    properties = properties.withWorker(properties.getWorker().withCleanupSweepBatchSize(5));
    DocumentCleanupScheduler boundedScheduler =
        new DocumentCleanupScheduler(deleteService, properties, meterRegistry);
    when(deleteService.sweepPendingCleanup(eq(5))).thenReturn(0);

    int completed = boundedScheduler.sweepPass();

    assertThat(completed).isZero();
    verify(deleteService).sweepPendingCleanup(5);
  }

  @Test
  void a_failing_pass_is_swallowed_and_the_cadence_survives() {
    when(deleteService.sweepPendingCleanup(anyInt()))
        .thenThrow(new IllegalStateException("db down"));

    // the scheduled entry point must not propagate — one transient error never stops the schedule
    scheduler.sweepPendingDeletions();

    verify(deleteService).sweepPendingCleanup(anyInt());
  }

  @Test
  void a_sweep_that_completed_nothing_increments_the_counter_zero_times() {
    when(deleteService.sweepPendingCleanup(anyInt())).thenReturn(0);

    int completed = scheduler.sweepPass();

    assertThat(completed).isZero();
    assertThat(meterRegistry.find(DocumentCleanupScheduler.COMPLETED_METRIC).counter().count())
        .isEqualTo(0.0);
  }
}
