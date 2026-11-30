package com.example.agentflow.common.rate_limit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.example.agentflow.common.RateLimitGroup;
import com.example.agentflow.common.RateLimitPolicy;
import com.example.agentflow.common.RateLimiter;
import com.example.agentflow.common.error.RateLimitExceededException;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.EnumMap;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.core.context.SecurityContextHolder;

class RateLimitInterceptorTest {

  private static final Instant BASE = Instant.ofEpochMilli(1_700_000_000_000L);
  private static final ZoneId UTC = ZoneId.of("UTC");
  private static final UUID TENANT = UUID.fromString("11111111-1111-1111-1111-111111111111");

  private RateLimiter limiter;
  private EndpointGroupResolver resolver;

  @BeforeEach
  void clearSecurityContext() {
    SecurityContextHolder.clearContext();
  }

  private RateLimitPolicy policy(int budget, RateLimitGroup... groups) {
    var budgets = new EnumMap<RateLimitGroup, Integer>(RateLimitGroup.class);
    for (RateLimitGroup group : groups) {
      budgets.put(group, budget);
    }
    return new RateLimitPolicy(true, budgets);
  }

  private RateLimitInterceptor interceptor(int budget) {
    limiter =
        new InMemoryRateLimiter(
            policy(budget, RateLimitGroup.CREATE_RUN), Clock.fixed(BASE, UTC), 10_000);
    resolver = new EndpointGroupResolver();
    return new RateLimitInterceptor(
        limiter, policy(budget, RateLimitGroup.CREATE_RUN), resolver, authentication -> TENANT);
  }

  private static HttpServletRequest postRunRequest() {
    HttpServletRequest request = mock(HttpServletRequest.class);
    when(request.getMethod()).thenReturn("POST");
    // HandlerMapping attribute is unset in this unit test, so the resolver falls back to the URI.
    when(request.getRequestURI()).thenReturn("/api/v1/runs");
    return request;
  }

  @Test
  void stashes_the_resolved_tenant_for_the_controller() {
    // S14-15: the resolved tenant is handed to the controller via the request attribute, so the
    // controller does not re-run the identical tenant gate for this same request.
    RateLimitInterceptor interceptor = interceptor(3);
    MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/runs");

    assertThat(interceptor.preHandle(request, null, null)).isTrue();

    assertThat(VerifiedTenantScope.of(request)).isEqualTo(TENANT);
  }

  @Test
  void does_not_stash_when_the_request_carries_no_verifiable_tenant() {
    // No verified tenant (the permitAll test-profile path): the request is not throttled and the
    // attribute is never set — the controller must fall back to the resolver, never to a default.
    RateLimitPolicy policy = policy(3, RateLimitGroup.CREATE_RUN);
    RateLimitInterceptor interceptor =
        new RateLimitInterceptor(
            new InMemoryRateLimiter(policy, Clock.fixed(BASE, UTC), 10_000),
            policy,
            new EndpointGroupResolver(),
            authentication -> null);
    MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/runs");

    assertThat(interceptor.preHandle(request, null, null)).isTrue();

    assertThat(VerifiedTenantScope.of(request)).isNull();
    assertThat(request.getAttribute(VerifiedTenantScope.ATTRIBUTE)).isNull();
  }

  @Test
  void rejects_the_request_after_the_budget_is_exceeded() {
    RateLimitInterceptor interceptor = interceptor(3);

    assertThat(interceptor.preHandle(postRunRequest(), null, null)).isTrue();
    assertThat(interceptor.preHandle(postRunRequest(), null, null)).isTrue();
    assertThat(interceptor.preHandle(postRunRequest(), null, null)).isTrue();
    assertThatThrownBy(() -> interceptor.preHandle(postRunRequest(), null, null))
        .isInstanceOf(RateLimitExceededException.class)
        .satisfies(
            ex ->
                assertThat(((RateLimitExceededException) ex).group())
                    .isEqualTo(RateLimitGroup.CREATE_RUN));
  }

  @Test
  void allows_every_request_when_the_group_has_no_budget() {
    // CREATE_RUN is absent from the policy -> unthrottled -> every request passes.
    RateLimitPolicy policy = new RateLimitPolicy(true, Map.of());
    limiter = new InMemoryRateLimiter(policy, Clock.fixed(BASE, UTC), 10_000);
    resolver = new EndpointGroupResolver();
    RateLimitInterceptor interceptor =
        new RateLimitInterceptor(limiter, policy, resolver, authentication -> TENANT);

    for (int i = 0; i < 10; i++) {
      assertThat(interceptor.preHandle(postRunRequest(), null, null)).isTrue();
    }
  }

  @Test
  void does_not_throttle_non_post_methods_to_the_run_endpoint() {
    RateLimitInterceptor interceptor = interceptor(1);
    HttpServletRequest request = mock(HttpServletRequest.class);
    when(request.getMethod()).thenReturn("GET");
    when(request.getRequestURI()).thenReturn("/api/v1/runs");

    assertThat(interceptor.preHandle(request, null, null)).isTrue();
  }

  @Test
  void does_not_throttle_endpoints_that_map_to_no_group() {
    RateLimitInterceptor interceptor = interceptor(1);
    // Health / actuator path matches no declared binding, so it is never throttled.
    HttpServletRequest request = mock(HttpServletRequest.class);
    when(request.getMethod()).thenReturn("GET");
    when(request.getRequestURI()).thenReturn("/actuator/health");

    assertThat(interceptor.preHandle(request, null, null)).isTrue();
  }

  @Test
  void enforces_separate_budgets_per_tenant() {
    // The tenant is resolved per request (the TenantSource contract, ADR-026): flip the resolved
    // tenant between requests and the budgets stay independent.
    java.util.concurrent.atomic.AtomicReference<UUID> resolvedTenant =
        new java.util.concurrent.atomic.AtomicReference<>(TENANT);
    limiter =
        new InMemoryRateLimiter(
            policy(1, RateLimitGroup.CREATE_RUN), Clock.fixed(BASE, UTC), 10_000);
    resolver = new EndpointGroupResolver();
    RateLimitInterceptor interceptor =
        new RateLimitInterceptor(
            limiter,
            policy(1, RateLimitGroup.CREATE_RUN),
            resolver,
            authentication -> resolvedTenant.get());

    // First tenant consumes its single slot.
    assertThat(interceptor.preHandle(postRunRequest(), null, null)).isTrue();
    // A different tenant still has its own budget for the same endpoint.
    resolvedTenant.set(UUID.randomUUID());
    assertThat(interceptor.preHandle(postRunRequest(), null, null)).isTrue();
  }

  @Test
  void does_not_throttle_a_request_with_no_verified_tenant() {
    // The permitAll test profile (and any request whose security context carries no verifiable
    // tenant) is never throttled: authentication is the single enforcement point, so the
    // interceptor passes the request through rather than fabricate a tenant.
    limiter =
        new InMemoryRateLimiter(
            policy(1, RateLimitGroup.CREATE_RUN), Clock.fixed(BASE, UTC), 10_000);
    resolver = new EndpointGroupResolver();
    RateLimitInterceptor interceptor =
        new RateLimitInterceptor(
            limiter, policy(1, RateLimitGroup.CREATE_RUN), resolver, authentication -> null);

    for (int i = 0; i < 5; i++) {
      assertThat(interceptor.preHandle(postRunRequest(), null, null)).isTrue();
    }
  }

  private static HttpServletRequest opsRequest(String path) {
    HttpServletRequest request = mock(HttpServletRequest.class);
    String method = path.endsWith("/redrive") ? "POST" : "GET";
    when(request.getMethod()).thenReturn(method);
    // HandlerMapping attribute is unset in this unit test, so the resolver falls back to the URI.
    when(request.getRequestURI()).thenReturn(path);
    return request;
  }

  @Test
  void throttles_the_ops_redrive_route_when_the_ops_budget_is_exceeded() {
    resolver = new EndpointGroupResolver();
    limiter =
        new InMemoryRateLimiter(policy(1, RateLimitGroup.OPS), Clock.fixed(BASE, UTC), 10_000);
    RateLimitInterceptor interceptor =
        new RateLimitInterceptor(
            limiter, policy(1, RateLimitGroup.OPS), resolver, authentication -> TENANT);

    // The ops list route resolves to the OPS group and its single slot is consumed, so the next
    // redrive (a POST to the same group) is throttled.
    assertThat(interceptor.preHandle(opsRequest("/api/v1/ops/dlq"), null, null)).isTrue();
    assertThatThrownBy(
            () ->
                interceptor.preHandle(
                    opsRequest("/api/v1/ops/dlq/" + sampleUuid() + "/redrive"), null, null))
        .isInstanceOf(RateLimitExceededException.class)
        .satisfies(
            ex ->
                assertThat(((RateLimitExceededException) ex).group())
                    .isEqualTo(RateLimitGroup.OPS));
  }

  @Test
  void leaves_the_ops_route_when_the_policy_has_no_ops_budget() {
    // A policy with no OPS entry (the old behaviour) leaves the ops surface unthrottled; the
    // production RateLimitConfiguration always puts OPS, so this only documents the data-driven
    // resolver, not a policy the app ships.
    resolver = new EndpointGroupResolver();
    limiter =
        new InMemoryRateLimiter(
            new RateLimitPolicy(true, Map.of()), Clock.fixed(BASE, UTC), 10_000);
    RateLimitInterceptor interceptor =
        new RateLimitInterceptor(
            limiter, new RateLimitPolicy(true, Map.of()), resolver, authentication -> TENANT);

    for (int i = 0; i < 10; i++) {
      assertThat(interceptor.preHandle(opsRequest("/api/v1/ops/dlq"), null, null)).isTrue();
    }
  }

  private static String sampleUuid() {
    return "00000000-0000-0000-0000-000000000000";
  }
}
