package com.example.agentflow.messaging.worker;

import com.example.agentflow.config.AgentFlowProperties;
import com.example.agentflow.messaging.application.OutboxPublisherService;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

/**
 * The production poll-loop driver for the outbox publisher (S06-07 / S06-08): the bean that finally
 * calls {@link OutboxPublisherService#pollOnce()} in production. Before this driver existed the
 * publisher was unit/IT-tested only when invoked manually — nothing in the running application ever
 * drove it, so committed outbox rows stayed {@code PENDING} forever and no envelope ever reached
 * the broker. This class is the missing runtime driver; the polling, claiming, publishing, bounded
 * retry and ack-bound {@code SENT} marking all stay in the service, exactly as tested.
 *
 * <p><b>Pattern — SmartLifecycle, following the {@code WorkerLifecycle} / {@code
 * IngestionWorkerLifecycle} precedent</b> (daemon loop thread + typed-property cadence + graceful
 * stop flag + bounded join), not the {@code @Scheduled} precedent of the maintenance sweeps:
 *
 * <ul>
 *   <li>{@link OutboxPublisherService#pollOnce()} is a synchronous bounded-batch poll, the same
 *       shape the two worker lifecycles drive — the closest existing precedent wins;
 *   <li>the cadence comes from the typed {@code agentflow.outbox.publisher.poll-interval-ms}
 *       property, never from an {@code @Scheduled} {@code Environment} placeholder — the recovery
 *       scheduler's placeholder carries no default and fails to resolve when the enable flag
 *       arrives from the command line without the cadence key present (the WS4 live-boot gap);
 *   <li>the graceful-shutdown contract (stop claiming, bounded drain, bounded join) is the
 *       lifecycle precedent's contract; a {@code @Scheduled} method has no stop point at all.
 * </ul>
 *
 * <p><b>Gate — {@code agentflow.kafka.producer.enabled}</b> (the same key that wires {@code
 * KafkaMessageDeliverer}, already listed among the per-role scheduler gates in apps/agentflow-app
 * AGENTS.md; {@code false} by default, {@code true} in the local profile, explicit per role in the
 * Kubernetes values) <b>plus {@code agentflow.database.enabled}</b> (the loop claims and writes
 * outbox rows, like the other worker lifecycles). The two gates match exactly: the driver runs only
 * where a deliverer exists AND the outbox table is reachable — no role ever spins a loop that
 * serves nothing, and the DB-less skeleton (S01-02) never starts it.
 *
 * <p><b>Resilience.</b> A failing pass never kills the loop: the fault is logged and swallowed and
 * the next cadence retries (the {@code DocumentCleanupScheduler} / {@code
 * DocumentOrphanSweepScheduler} swallow-pass precedent; the rows are durable in PostgreSQL, so a
 * lost pass loses nothing).
 *
 * <p><b>Shutdown</b> (S07-13 contract): {@code stop()} clears the running flag (the loop claims no
 * new batch) and joins the loop thread up to {@code agentflow.worker.shutdown.timeout-seconds}, the
 * same ceiling the worker lifecycles use. An in-flight pass that outlives the ceiling is left to
 * finish on its own (the thread is a daemon): its un-acked rows stay {@code CLAIMED} and are
 * re-published after the stale-claim timeout ({@code claim-timeout-seconds}, S06-08) — a duplicate,
 * never a loss (at-least-once, ADR-003). PostgreSQL is the source of truth; stopping the loop can
 * never lose a committed row.
 *
 * <p><b>Metrics</b> (S13-12, invariant 9): two bounded counters with no labels — {@code
 * agentflow.messaging.outbox.publisher.passes.total} (one per completed pass) and {@code
 * agentflow.messaging.outbox.publisher.pass.failures.total} (one per swallowed pass failure). Both
 * are skipped when no {@link MeterRegistry} is wired (the {@code DocumentOrphanSweepScheduler}
 * precedent). Per-row delivery outcomes stay metered by the service itself.
 *
 * <p><b>SmartLifecycle, not plain Lifecycle:</b> Spring's lifecycle processor only auto-starts a
 * bean when it implements {@link SmartLifecycle} with {@code isAutoStartup() == true}. A plain
 * {@code Lifecycle} bean is never started by the framework — the {@code start()} method would only
 * ever be called from a test, leaving the production poll loop silently dead.
 */
@Component
@ConditionalOnProperty(prefix = "agentflow.kafka.producer", name = "enabled", havingValue = "true")
@ConditionalOnProperty(prefix = "agentflow.database", name = "enabled", havingValue = "true")
public class OutboxPublisherLifecycle implements SmartLifecycle {

  /** The completed-pass counter (S13-12): one increment per poll pass; no labels (invariant 9). */
  static final String PASSES_METRIC = "agentflow.messaging.outbox.publisher.passes.total";

  /** The failed-pass counter (S13-12): one increment per swallowed pass failure; no labels. */
  static final String PASS_FAILURES_METRIC =
      "agentflow.messaging.outbox.publisher.pass.failures.total";

  private static final Logger log = LoggerFactory.getLogger(OutboxPublisherLifecycle.class);

  private final OutboxPublisherService publisher;
  private final AgentFlowProperties properties;
  private final Counter passes;
  private final Counter passFailures;

  private volatile Thread loopThread;
  private volatile boolean running;

  /**
   * @param publisher the polling outbox publisher this lifecycle drives; {@code null} when no
   *     publisher bean is configured (the loop has nothing to run). {@code @Autowired(required =
   *     false)} so the constructor fails loudly when it is absent rather than starting a loop that
   *     serves nothing (the {@code WorkerLifecycle} precedent).
   * @param properties the validated configuration (loop cadence, shutdown ceiling)
   * @param meterRegistry the shared meter registry ({@code null} is valid — both counters are
   *     skipped silently, the {@code DocumentOrphanSweepScheduler} shape)
   */
  public OutboxPublisherLifecycle(
      @Autowired(required = false) OutboxPublisherService publisher,
      AgentFlowProperties properties,
      @Autowired(required = false) MeterRegistry meterRegistry) {
    if (publisher == null) {
      throw new IllegalStateException(
          "outbox publisher lifecycle is unavailable: no OutboxPublisherService bean is"
              + " configured (S06-07) — the poll loop has nothing to drive");
    }
    this.publisher = publisher;
    this.properties = properties;
    if (meterRegistry == null) {
      this.passes = null;
      this.passFailures = null;
    } else {
      this.passes =
          Counter.builder(PASSES_METRIC)
              .description(
                  "Outbox publisher poll passes completed by the production driver (S06-07); one "
                      + "increment per pass")
              .register(meterRegistry);
      this.passFailures =
          Counter.builder(PASS_FAILURES_METRIC)
              .description(
                  "Outbox publisher poll passes that failed and were swallowed by the driver "
                      + "(S06-07); one increment per failed pass")
              .register(meterRegistry);
    }
  }

  /** Starts the poll loop thread. Idempotent: a running loop is left untouched. */
  @Override
  public synchronized void start() {
    if (running) {
      return;
    }
    running = true;
    loopThread = new Thread(this::runLoop, "agentflow-outbox-publisher-loop");
    loopThread.setDaemon(true);
    loopThread.start();
    log.info(
        "outbox publisher poll loop started (cadence {} ms)",
        properties.getOutbox().getPublisher().getPollIntervalMs());
  }

  /**
   * The poll-loop body: one {@code pollOnce} pass per cadence. A failing pass is logged and
   * swallowed so one transient fault (a busy database, a broker blip) never kills the loop — the
   * next cadence retries; the rows are durable, so a lost pass loses nothing.
   */
  private void runLoop() {
    long intervalMs = properties.getOutbox().getPublisher().getPollIntervalMs();
    while (running) {
      try {
        publisher.pollOnce();
        if (passes != null) {
          passes.increment();
        }
      } catch (RuntimeException pollFailure) {
        if (passFailures != null) {
          passFailures.increment();
        }
        log.warn("outbox publisher poll pass failed; continuing", pollFailure);
      }
      try {
        Thread.sleep(intervalMs);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        break;
      }
    }
    log.debug("outbox publisher poll loop exited");
  }

  /**
   * Stops the loop gracefully (S07-13 contract): claim no new batch (the running flag clears), give
   * the in-flight pass bounded time to finish, then return. The bounded wait is the reason this
   * blocks: it is the driver's commitment to let a pass complete, capped so shutdown never waits
   * forever. A pass that outlives the ceiling is left to finish on its own (daemon thread); its
   * un-acked rows stay {@code CLAIMED} and are re-published after the stale-claim timeout (S06-08)
   * — a duplicate, never a loss.
   */
  @Override
  public synchronized void stop() {
    if (!running) {
      return;
    }
    running = false;
    Thread thread = loopThread;
    if (thread != null) {
      long timeoutMs = properties.getWorker().getShutdownTimeoutSeconds() * 1000L;
      try {
        thread.join(timeoutMs);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      if (thread.isAlive()) {
        log.warn(
            "outbox publisher poll loop did not drain within {} ms; the in-flight pass is left to"
                + " finish on its own — its un-acked rows stay CLAIMED and are re-published after"
                + " the stale-claim timeout (S06-08), a duplicate never a loss",
            timeoutMs);
      } else {
        log.info("outbox publisher poll loop drained and stopped");
      }
    }
  }

  /**
   * @return {@code true} while the poll loop thread is running.
   */
  @Override
  public boolean isRunning() {
    return running;
  }
}
