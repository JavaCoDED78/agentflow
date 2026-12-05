package com.example.agentflow.config.props;

import jakarta.validation.constraints.Min;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/** Connect/read/overall timeouts (seconds). */
@Validated
public record AiTimeoutProps(
    /** Connect timeout, in seconds, before a connection is established (default 10). */
    @DefaultValue("10")
        @Min(value = 1, message = "agentflow.ai.timeout.connect-seconds must be at least 1")
        long connectSeconds,

    /** Read timeout, in seconds, for the server to produce a response (default 120). */
    @DefaultValue("120")
        @Min(value = 1, message = "agentflow.ai.timeout.read-seconds must be at least 1")
        long readSeconds,

    /**
     * Overall timeout, in seconds, for the whole chat call measured from the wall clock; the
     * resilient wrapper aborts the call and fails it once it is exceeded (default 150).
     */
    @DefaultValue("150")
        @Min(value = 1, message = "agentflow.ai.timeout.overall-seconds must be at least 1")
        long overallSeconds) {

  /**
   * @return the connect timeout in seconds (default {@code 10})
   */
  public long getConnectSeconds() {
    return connectSeconds();
  }

  /**
   * @return the read timeout in seconds (default {@code 120})
   */
  public long getReadSeconds() {
    return readSeconds();
  }

  /**
   * @return the overall timeout in seconds (default {@code 150})
   */
  public long getOverallSeconds() {
    return overallSeconds();
  }

  /**
   * @return a ready-to-bind instance with every default applied
   */
  public static AiTimeoutProps defaults() {
    return new AiTimeoutProps(10, 120, 150);
  }

  /**
   * @return a copy of this instance with connectSeconds replaced by the given value
   */
  public AiTimeoutProps withConnectSeconds(long connectSeconds) {
    return new AiTimeoutProps(connectSeconds, readSeconds, overallSeconds);
  }

  /**
   * @return a copy of this instance with readSeconds replaced by the given value
   */
  public AiTimeoutProps withReadSeconds(long readSeconds) {
    return new AiTimeoutProps(connectSeconds, readSeconds, overallSeconds);
  }

  /**
   * @return a copy of this instance with overallSeconds replaced by the given value
   */
  public AiTimeoutProps withOverallSeconds(long overallSeconds) {
    return new AiTimeoutProps(connectSeconds, readSeconds, overallSeconds);
  }
}
