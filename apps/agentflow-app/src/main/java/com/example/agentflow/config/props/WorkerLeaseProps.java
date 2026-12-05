package com.example.agentflow.config.props;

import jakarta.validation.constraints.Min;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * Lease lifetime and cadence (ADR-011). The three intervals keep the relationships that make
 * reclamation correct and fast: a live worker heartbeats (S07-04) at least three times within one
 * {@code duration-seconds} TTL, and the recovery scheduler (S07-09) scans at least every {@code
 * recovery-interval-seconds}, so a dead owner is noticed within {@code duration +
 * recovery-interval}. These defaults match the test config that bounds the S07-15 resume time.
 */
@Validated
public record WorkerLeaseProps(
    /**
     * Lease lifetime, in seconds, without a heartbeat. Computed as {@code lease_until = now +
     * duration-seconds} on claim. Default 30: well above a normal step, below the crash-detection
     * horizon.
     */
    @DefaultValue("30")
        @Min(value = 1, message = "agentflow.worker.lease.duration-seconds must be at least 1")
        int durationSeconds,

    /**
     * Heartbeat cadence, in seconds. A live worker extends the lease this often, so a single lost
     * heartbeat (or GC pause) never expires a healthy lease; rule {@code interval <= duration / 3}.
     * Default 10.
     */
    @DefaultValue("10")
        @Min(
            value = 1,
            message = "agentflow.worker.lease.heartbeat-interval-seconds must be at least 1")
        int heartbeatIntervalSeconds,

    /**
     * How often the recovery scheduler (S07-09) scans for expired leases, in seconds. Bounded so
     * {@code duration + recovery-interval <= 60} in the test config (the S07-15 criterion). Default
     * 5.
     */
    @DefaultValue("5")
        @Min(
            value = 1,
            message = "agentflow.worker.lease.recovery-interval-seconds must be at least 1")
        int recoveryIntervalSeconds) {

  /**
   * @return the lease lifetime in seconds (default {@code 30})
   */
  public int getDurationSeconds() {
    return durationSeconds();
  }

  /**
   * @return the heartbeat cadence in seconds (default {@code 10})
   */
  public int getHeartbeatIntervalSeconds() {
    return heartbeatIntervalSeconds();
  }

  /**
   * @return the recovery scan interval in seconds (default {@code 5})
   */
  public int getRecoveryIntervalSeconds() {
    return recoveryIntervalSeconds();
  }

  /**
   * @return a ready-to-bind instance with every default applied
   */
  public static WorkerLeaseProps defaults() {
    return new WorkerLeaseProps(30, 10, 5);
  }

  /**
   * @return a copy of this instance with durationSeconds replaced by the given value
   */
  public WorkerLeaseProps withDurationSeconds(int durationSeconds) {
    return new WorkerLeaseProps(durationSeconds, heartbeatIntervalSeconds, recoveryIntervalSeconds);
  }

  /**
   * @return a copy of this instance with heartbeatIntervalSeconds replaced by the given value
   */
  public WorkerLeaseProps withHeartbeatIntervalSeconds(int heartbeatIntervalSeconds) {
    return new WorkerLeaseProps(durationSeconds, heartbeatIntervalSeconds, recoveryIntervalSeconds);
  }

  /**
   * @return a copy of this instance with recoveryIntervalSeconds replaced by the given value
   */
  public WorkerLeaseProps withRecoveryIntervalSeconds(int recoveryIntervalSeconds) {
    return new WorkerLeaseProps(durationSeconds, heartbeatIntervalSeconds, recoveryIntervalSeconds);
  }
}
