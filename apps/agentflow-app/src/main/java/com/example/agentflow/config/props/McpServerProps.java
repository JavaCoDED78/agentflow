package com.example.agentflow.config.props;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import java.util.List;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/** One allowlisted MCP server (S11-09). */
@Validated
public record McpServerProps(
    /**
     * The exact tool names on this server the platform may call. The list is the allowlist: a tool
     * the server advertises but the operator did not name here is never invoked, and an entry
     * without any tool fails startup (an allowlist that allows nothing is a misconfiguration, not a
     * policy).
     */
    @NotEmpty(message = "agentflow.mcp.servers.<name>.tools must name at least one tool")
        List<@NotBlank String> tools,

    /**
     * Per-call timeout for this server, in seconds. Bounds how long one MCP call may occupy a
     * worker thread before the outcome is treated as ambiguous and the thread is released ({@code
     * ToolCallTimeout}, S08-10 semantics). Default 10; at least 1.
     */
    @DefaultValue("10")
        @Min(value = 1, message = "agentflow.mcp.servers.<name>.timeout-seconds must be at least 1")
        long timeoutSeconds,

    /**
     * Maximum size, in bytes, of one MCP tool result the platform accepts. A larger answer is
     * refused before it reaches the workflow state — an MCP server is untrusted input, so its
     * response is bounded exactly like an upload or a provider completion. Default 64 KiB; at least
     * 1.
     */
    @DefaultValue("65536")
        @Min(
            value = 1,
            message = "agentflow.mcp.servers.<name>.max-response-bytes must be at least 1")
        int maxResponseBytes) {

  /**
   * @return the allowlisted tool names (never {@code null})
   */
  public List<String> getTools() {
    return tools() == null ? List.of() : tools();
  }

  /**
   * @return the per-call timeout in seconds (default {@code 10})
   */
  public long getTimeoutSeconds() {
    return timeoutSeconds();
  }

  /**
   * @return the maximum accepted result size in bytes (default {@code 65536}, 64 KiB)
   */
  public int getMaxResponseBytes() {
    return maxResponseBytes();
  }

  /**
   * @return a ready-to-bind instance with every default applied; the required {@code tools} list
   *     stays {@code null} (a profile must supply it)
   */
  public static McpServerProps defaults() {
    return new McpServerProps(null, 10, 65_536);
  }

  /**
   * @return a copy of this instance with tools replaced by the given value
   */
  public McpServerProps withTools(List<String> tools) {
    return new McpServerProps(tools, timeoutSeconds, maxResponseBytes);
  }

  /**
   * @return a copy of this instance with timeoutSeconds replaced by the given value
   */
  public McpServerProps withTimeoutSeconds(long timeoutSeconds) {
    return new McpServerProps(tools, timeoutSeconds, maxResponseBytes);
  }

  /**
   * @return a copy of this instance with maxResponseBytes replaced by the given value
   */
  public McpServerProps withMaxResponseBytes(int maxResponseBytes) {
    return new McpServerProps(tools, timeoutSeconds, maxResponseBytes);
  }
}
