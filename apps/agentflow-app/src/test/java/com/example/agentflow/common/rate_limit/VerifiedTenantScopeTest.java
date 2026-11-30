package com.example.agentflow.common.rate_limit;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

/**
 * Unit tests for {@link VerifiedTenantScope} — the servlet request attribute the rate-limit
 * interceptor sets to hand a verified tenant to the controller (S14-15). Absent, right-typed and
 * wrong-typed reads are all covered: the holder never fabricates a tenant.
 */
class VerifiedTenantScopeTest {

  @Test
  @DisplayName("stash then of round-trips the tenant id")
  void stash_then_of_round_trips() {
    UUID tenant = UUID.randomUUID();
    MockHttpServletRequest request = new MockHttpServletRequest();

    VerifiedTenantScope.stash(request, tenant);

    assertThat(VerifiedTenantScope.of(request)).isEqualTo(tenant);
  }

  @Test
  @DisplayName("an absent attribute reads as null (the controller falls back to the resolver)")
  void absent_attribute_reads_as_null() {
    assertThat(VerifiedTenantScope.of(new MockHttpServletRequest())).isNull();
    assertThat(VerifiedTenantScope.of(null)).isNull();
  }

  @Test
  @DisplayName("a stashed null is a no-op: the attribute stays absent")
  void stashed_null_is_a_no_op() {
    MockHttpServletRequest request = new MockHttpServletRequest();

    VerifiedTenantScope.stash(request, null);

    assertThat(VerifiedTenantScope.of(request)).isNull();
    assertThat(request.getAttribute(VerifiedTenantScope.ATTRIBUTE)).isNull();
  }

  @Test
  @DisplayName("an attribute of the wrong type reads as null, never fabricates a tenant")
  void wrong_typed_attribute_reads_as_null() {
    MockHttpServletRequest request = new MockHttpServletRequest();
    request.setAttribute(VerifiedTenantScope.ATTRIBUTE, "not-a-uuid");

    assertThat(VerifiedTenantScope.of(request)).isNull();
  }
}
