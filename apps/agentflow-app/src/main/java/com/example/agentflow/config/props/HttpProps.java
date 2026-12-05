package com.example.agentflow.config.props;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/** HTTP server bind settings for this role. */
@Validated
public record HttpProps(
    /**
     * Bind port. {@code 0} selects an ephemeral port (used by the test profile); production values
     * are in {@code application-*.yml}. Validated against the IPv4 range.
     */
    @DefaultValue("8080")
        @Min(value = 0, message = "agentflow.http.port must be between 0 and 65535 (0 = ephemeral)")
        @Max(
            value = 65535,
            message = "agentflow.http.port must be between 0 and 65535 (0 = ephemeral)")
        Integer port,

    /**
     * Bind interface. {@code 0.0.0.0} (all interfaces) is the container default so the service is
     * reachable through the Kubernetes Service; never hardcode {@code localhost} here or in code.
     */
    @DefaultValue("0.0.0.0")
        @NotBlank(message = "agentflow.http.host is required and must not be blank")
        String host) {

  /**
   * @return the bind port (default {@code 8080})
   */
  public Integer getPort() {
    return port();
  }

  /**
   * @return the bind interface (default {@code 0.0.0.0})
   */
  public String getHost() {
    return host();
  }

  /**
   * @return a ready-to-bind instance with every default applied
   */
  public static HttpProps defaults() {
    return new HttpProps(8080, "0.0.0.0");
  }

  /**
   * @return a copy of this instance with port replaced by the given value
   */
  public HttpProps withPort(Integer port) {
    return new HttpProps(port, host);
  }

  /**
   * @return a copy of this instance with host replaced by the given value
   */
  public HttpProps withHost(String host) {
    return new HttpProps(port, host);
  }
}
