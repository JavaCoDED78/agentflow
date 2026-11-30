package com.example.agentflow.common.rate_limit;

import com.example.agentflow.common.RateLimitGroup;
import com.example.agentflow.common.RateLimitKey;
import com.example.agentflow.common.RateLimitPolicy;
import com.example.agentflow.common.RateLimiter;
import com.example.agentflow.common.error.RateLimitExceededException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.UUID;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * Applies rate limiting to throttled API endpoints, wired after authentication.
 *
 * <p>This interceptor runs inside the Spring MVC chain, which fires after the servlet {@code
 * FilterChain} has authenticated the request. The tenant is resolved per request from the verified
 * security context through the {@link TenantSource} port (the {@code identity} module owns the
 * resolver; {@code common} deliberately does not import it, so the budget is never scoped to a
 * configured or default tenant). The actor comes from the verified {@code Jwt} subject when
 * present, otherwise the {@code "anonymous"} marker &mdash; never the token itself.
 *
 * <p>Only the endpoints matched by {@link EndpointGroupResolver} are throttled; health, liveness,
 * readiness, {@code GET}, documentation, and unknown paths are excluded. When the group is
 * throttled and a verified tenant is present but no budget remains, the interceptor rejects with
 * {@link RateLimitExceededException} (handled to a {@code 429} by {@code GlobalExceptionHandler}).
 *
 * <p><b>Anonymous requests are not throttled.</b> The permitAll test profile is the only profile
 * that reaches the interceptor without a verified JWT; authentication is the single enforcement
 * point of the security filter chain, so a request the chain does not authenticate must never be
 * scoped to a tenant here — the interceptor passes it straight through rather than fabricate one. A
 * request carrying a verified JWT is always throttled under its resolved tenant.
 */
@Component
public final class RateLimitInterceptor implements HandlerInterceptor {

  private final RateLimiter rateLimiter;
  private final RateLimitPolicy policy;
  private final EndpointGroupResolver resolver;
  private final TenantSource tenantSource;

  public RateLimitInterceptor(
      RateLimiter rateLimiter,
      RateLimitPolicy policy,
      EndpointGroupResolver resolver,
      TenantSource tenantSource) {
    this.rateLimiter = rateLimiter;
    this.policy = policy;
    this.resolver = resolver;
    this.tenantSource = tenantSource;
  }

  @Override
  public boolean preHandle(
      HttpServletRequest request, HttpServletResponse response, Object handler) {
    RateLimitGroup group = resolver.groupFor(request).orElse(null);
    if (group == null) {
      // Health, liveness, readiness, GET, documentation, unknown paths: not throttled.
      return true;
    }
    if (!policy.isThrottled(group)) {
      return true;
    }
    Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
    UUID tenant = tenantSource.tenantId(authentication);
    if (tenant == null) {
      // No verifiable tenant on this request (permissive test-profile path): not throttled,
      // never fabricated. See the class Javadoc.
      return true;
    }
    // S14-15: hand the resolved tenant to the controller through the request attribute so the
    // controller does not re-run the identical tenant gate for this same request. The controller
    // still falls back to the resolver when the attribute is absent (a non-throttled path).
    VerifiedTenantScope.stash(request, tenant);
    RateLimitKey key = new RateLimitKey(tenant, principal(authentication), group);
    Integer remaining = rateLimiter.remaining(key).orElse(null);
    // S04-16: the caller owns the reject decision and the Retry-After window. A budget of N serves
    // exactly N requests per window: a returned value of 0 is the Nth (allowed) request, and a
    // negative value means the budget was exceeded, so this request is rejected.
    if (remaining != null && remaining < 0) {
      throw new RateLimitExceededException(group, 60);
    }
    return true;
  }

  /**
   * Returns the trusted actor for throttling: the verified {@code Jwt} subject when present,
   * otherwise the {@code "anonymous"} marker. Never returns the token itself.
   */
  private static String principal(Authentication authentication) {
    if (authentication != null && authentication.getPrincipal() instanceof Jwt jwt) {
      String subject = jwt.getSubject();
      if (subject != null && !subject.isBlank()) {
        return subject;
      }
    }
    return "anonymous";
  }
}
