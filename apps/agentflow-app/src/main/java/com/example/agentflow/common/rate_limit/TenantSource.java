package com.example.agentflow.common.rate_limit;

import java.util.UUID;
import org.springframework.security.core.Authentication;

/**
 * The tenant-resolution port consumed by {@link RateLimitInterceptor} — the only way the
 * interceptor learns the verified tenant of a request, without importing any feature module ({@code
 * identity} owns the resolver; the {@code common} module may not compile-depend on it, and a second
 * tenant source here would be a second tenant authority).
 *
 * <p>Implementations resolve the tenant from the {@link Authentication} of the request — the
 * verified security context — and <b>never</b> from the request body, query, headers, configuration
 * or a default. Returning {@code null} means the request carries no verifiable tenant (the
 * anonymous request reachable only on the permitAll test profile): the interceptor must then
 * <em>not</em> throttle it; authentication stays the security filter chain's single enforcement
 * point, and the interceptor must never fabricate a tenant.
 */
@FunctionalInterface
public interface TenantSource {

  /**
   * Resolves the verified tenant for this request, or {@code null} when the request carries no
   * verifiable tenant (no verified JWT, or no membership the resolver could confirm).
   *
   * @param authentication the current {@link Authentication} of the request
   * @return the verified tenant id, or {@code null} when there is none to throttle for
   */
  UUID tenantId(Authentication authentication);
}
