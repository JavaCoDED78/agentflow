package com.example.agentflow.config.props;

import jakarta.validation.constraints.Min;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/** The connection-pool knobs (S03-18). Defaults are the safe starting values. */
@Validated
public record DatabasePoolProps(
    /**
     * Maximum connections the pool may create. The default (10) is the Boot/Hikari default; the
     * deployment doc records how to size it against the instance budget. Bound from {@code
     * agentflow.database.pool.max-size}.
     */
    @DefaultValue("10")
        @Min(value = 1, message = "agentflow.database.pool.max-size must be at least 1")
        Integer maxSize,

    /**
     * Minimum connections the pool keeps open (idle). The default (2) is deliberate: the
     * Boot/Hikari default (max-size) would keep the whole pool warm at all times; 2 keeps a small
     * warm set while the rest idles out. Must not exceed {@code maxSize} (validated in {@code
     * DatabaseConfiguration}). Bound from {@code agentflow.database.pool.min-idle}.
     */
    @DefaultValue("2")
        @Min(value = 0, message = "agentflow.database.pool.min-idle must not be negative")
        Integer minIdle,

    /**
     * Maximum lifetime, in seconds, of a connection before the pool replaces it. The default (1800)
     * matches the Boot/Hikari 30-minute default. Must exceed the validation timeout. Bound from
     * {@code agentflow.database.pool.max-lifetime-seconds}.
     */
    @DefaultValue("1800")
        @Min(value = 1, message = "agentflow.database.pool.max-lifetime-seconds must be at least 1")
        long maxLifetimeSeconds,

    /**
     * Millisecond-to-second borrow timeout: the time a thread waits to acquire a connection from
     * the pool before failing. The default (30 s) matches the Boot/Hikari 30-000 default. Bound
     * from {@code agentflow.database.pool.connection-timeout-seconds}.
     */
    @DefaultValue("30")
        @Min(
            value = 1,
            message = "agentflow.database.pool.connection-timeout-seconds must be at least 1")
        long connectionTimeoutSeconds,

    /**
     * Validation timeout, in seconds, for the pool's connection-validation query. The default (5 s)
     * matches the Boot/Hikari 5-000 default. Must be smaller than the maximum lifetime. Bound from
     * {@code agentflow.database.pool.validation-timeout-seconds}.
     */
    @DefaultValue("5")
        @Min(
            value = 1,
            message = "agentflow.database.pool.validation-timeout-seconds must be at least 1")
        long validationTimeoutSeconds) {

  /**
   * @return the maximum pool size (default {@code 10})
   */
  public Integer getMaxSize() {
    return maxSize();
  }

  /**
   * @return the minimum idle connections (default {@code 2})
   */
  public Integer getMinIdle() {
    return minIdle();
  }

  /**
   * @return the maximum connection lifetime in seconds (default {@code 1800})
   */
  public long getMaxLifetimeSeconds() {
    return maxLifetimeSeconds();
  }

  /**
   * @return the borrow timeout in seconds (default {@code 30})
   */
  public long getConnectionTimeoutSeconds() {
    return connectionTimeoutSeconds();
  }

  /**
   * @return the validation timeout in seconds (default {@code 5})
   */
  public long getValidationTimeoutSeconds() {
    return validationTimeoutSeconds();
  }

  /**
   * @return a ready-to-bind instance with every default applied
   */
  public static DatabasePoolProps defaults() {
    return new DatabasePoolProps(10, 2, 1800, 30, 5);
  }

  /**
   * @return a copy of this instance with maxSize replaced by the given value
   */
  public DatabasePoolProps withMaxSize(Integer maxSize) {
    return new DatabasePoolProps(
        maxSize, minIdle, maxLifetimeSeconds, connectionTimeoutSeconds, validationTimeoutSeconds);
  }

  /**
   * @return a copy of this instance with minIdle replaced by the given value
   */
  public DatabasePoolProps withMinIdle(Integer minIdle) {
    return new DatabasePoolProps(
        maxSize, minIdle, maxLifetimeSeconds, connectionTimeoutSeconds, validationTimeoutSeconds);
  }

  /**
   * @return a copy of this instance with maxLifetimeSeconds replaced by the given value
   */
  public DatabasePoolProps withMaxLifetimeSeconds(long maxLifetimeSeconds) {
    return new DatabasePoolProps(
        maxSize, minIdle, maxLifetimeSeconds, connectionTimeoutSeconds, validationTimeoutSeconds);
  }

  /**
   * @return a copy of this instance with connectionTimeoutSeconds replaced by the given value
   */
  public DatabasePoolProps withConnectionTimeoutSeconds(long connectionTimeoutSeconds) {
    return new DatabasePoolProps(
        maxSize, minIdle, maxLifetimeSeconds, connectionTimeoutSeconds, validationTimeoutSeconds);
  }

  /**
   * @return a copy of this instance with validationTimeoutSeconds replaced by the given value
   */
  public DatabasePoolProps withValidationTimeoutSeconds(long validationTimeoutSeconds) {
    return new DatabasePoolProps(
        maxSize, minIdle, maxLifetimeSeconds, connectionTimeoutSeconds, validationTimeoutSeconds);
  }
}
