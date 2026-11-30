package com.example.agentflow.common.rate_limit;

import jakarta.servlet.http.HttpServletRequest;
import java.util.UUID;

/**
 * The request attribute that carries the tenant the {@link RateLimitInterceptor} resolved from the
 * verified security context for a throttled request (S14-15).
 *
 * <p>The interceptor already passes the request through the one tenant-resolution gate (the {@code
 * identity} module's resolver, via {@link TenantSource}) before the controller runs. The controller
 * then needs the same tenant and must not re-run the identical gate for the same request — the
 * {@link com.example.agentflow.identity.application.TenantContextResolver} would otherwise answer
 * with a second, duplicate tenant-status read on every create-run call.
 *
 * <p>The attribute is set <em>only</em> on a request that the interceptor actually throttled and
 * whose tenant gate passed; every other path (non-throttled, or a request without a verified tenant
 * — the permitAll test profile) leaves it absent, and the reader must then fall back to the
 * resolver, exactly as it did before. The value is a {@code UUID} — never a token, principal or any
 * other untrusted input — and lives only for the duration of the request, so it can never leak from
 * request to request on a shared thread.
 */
public final class VerifiedTenantScope {

  /** The servlet request attribute carrying the resolved tenant id. */
  public static final String ATTRIBUTE = "verified.tenantId";

  private VerifiedTenantScope() {}

  /**
   * Stores the verified tenant for the current request. No-op for a null {@code tenantId} — a
   * request without a verifiable tenant must never be marked as throttled-for-tenant.
   *
   * @param request the current request
   * @param tenantId the resolved tenant, or {@code null} to leave the attribute absent
   */
  public static void stash(HttpServletRequest request, UUID tenantId) {
    if (request == null || tenantId == null) {
      return;
    }
    request.setAttribute(ATTRIBUTE, tenantId);
  }

  /**
   * Reads the resolved tenant for the current request, or {@code null} when it is absent or holds
   * an unexpected value (never fabricates a tenant).
   *
   * @param request the current request, or {@code null}
   * @return the resolved tenant id, or {@code null}
   */
  public static UUID of(HttpServletRequest request) {
    if (request == null) {
      return null;
    }
    Object value = request.getAttribute(ATTRIBUTE);
    return value instanceof UUID uuid ? uuid : null;
  }
}
