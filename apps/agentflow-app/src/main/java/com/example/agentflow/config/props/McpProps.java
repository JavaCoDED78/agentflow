package com.example.agentflow.config.props;

import jakarta.validation.Valid;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * The MCP client allowlist policy (S11-09, ADR-019). Bound from {@code agentflow.mcp.*}.
 *
 * <p>This group is <b>authorization policy</b>, not transport: it names exactly which MCP servers —
 * and which tools on each server — the platform may call, plus the per-server call timeout and
 * response-size bound. The transport URLs live in the Spring AI connection map ({@code
 * spring.ai.mcp.client.streamable-http.connections.<name>.url}); both must name a server for it to
 * be reachable. A server named here but not connected, or connected but not named here, is refused
 * (the adapter fails closed), and a server entry with an empty tool list fails startup. The map
 * defaults to empty: an unconfigured app has no MCP surface at all (S01-02 — the skeleton boots
 * unchanged).
 */
@Validated
public record McpProps(
    /**
     * The allowlisted servers, keyed by the Spring AI connection name. Each entry names the only
     * tools on that server the platform may call, with the per-server timeout and response bound.
     * Empty by default.
     */
    @Valid @DefaultValue Map<String, McpServerProps> servers) {

  /** Compact constructor null-normalizer for the {@code servers} map. */
  public McpProps {
    servers = servers == null ? new LinkedHashMap<>() : servers;
  }

  /**
   * @return the allowlisted servers (never {@code null}; empty by default)
   */
  public Map<String, McpServerProps> getServers() {
    return servers();
  }

  /**
   * @return a ready-to-bind instance with every default applied
   */
  public static McpProps defaults() {
    return new McpProps(new LinkedHashMap<>());
  }

  /**
   * @return a copy of this instance with servers replaced by the given value
   */
  public McpProps withServers(Map<String, McpServerProps> servers) {
    return new McpProps(servers);
  }
}
