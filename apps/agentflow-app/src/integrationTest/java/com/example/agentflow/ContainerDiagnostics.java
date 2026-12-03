package com.example.agentflow;

import org.testcontainers.containers.GenericContainer;

/**
 * Shared diagnostics for the Testcontainers-backed integration suites (S03-21).
 *
 * <p>When a test fails, the developer should be able to see <em>why</em> without re-running the
 * suite blind: this helper captures the tail of the PostgreSQL container's log — the lines that
 * explain a refused connection, a migration failure or a constraint violation — and lets the caller
 * fold it into the failure message. It never throws: a diagnostic probe that itself fails must not
 * mask the real failure, so every path degrades to a short, honest note.
 *
 * <p>The helper intentionally captures <em>only</em> the log tail, never full logs: the space a
 * failing assertion consumes is the space a useful message needs, not a megabyte of startup noise.
 * The tail is bounded (default 4 000 characters) and the container is never restarted, killed or
 * otherwise mutated by the probe.
 */
public final class ContainerDiagnostics {

  private ContainerDiagnostics() {}

  /**
   * The last {@code maxChars} characters of the container's log output.
   *
   * @param container the container whose logs to capture
   * @param maxChars the maximum number of characters to return
   * @return the log tail, or a short note when the logs are unavailable (e.g. the container never
   *     started)
   */
  public static String logTail(GenericContainer<?> container, int maxChars) {
    if (container == null) {
      return "(no container reference available)";
    }
    try {
      String logs = container.getLogs();
      if (logs == null || logs.isBlank()) {
        return "(container logs unavailable or empty)";
      }
      if (logs.length() <= maxChars) {
        return logs;
      }
      return "…[log truncated — showing the last "
          + maxChars
          + " of "
          + logs.length()
          + " characters]\n"
          + logs.substring(logs.length() - maxChars);
    } catch (Exception e) {
      return "(container logs unavailable: " + e.getMessage() + ")";
    }
  }

  /**
   * Wraps the actual test failure with the container log tail, so a failing probe carries the
   * evidence instead of a bare exception.
   *
   * @param probe the name of the probe, for the message (e.g. {@code "JSONB round-trip"})
   * @param cause the original failure (always preserved as the cause — never swallowed)
   * @param container the container to capture
   * @return an {@link IllegalStateException} carrying the tail and the original cause
   */
  public static IllegalStateException withDiagnostics(
      String probe, Throwable cause, GenericContainer<?> container) {
    return new IllegalStateException(
        "Probe failed: "
            + probe
            + "\n\nContainer log tail (last 4000 chars):\n"
            + logTail(container, 4000),
        cause);
  }
}
