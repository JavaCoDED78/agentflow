package com.example.agentflow;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.health.actuate.endpoint.CompositeHealthDescriptor;
import org.springframework.boot.health.actuate.endpoint.HealthEndpoint;
import org.springframework.boot.health.contributor.Status;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;

/**
 * Acceptance for S14-19: an unreachable Keycloak must not affect the readiness probes. The secured
 * security chain is active (this is the {@code local} profile, the first non-test profile) with a
 * dead issuer ({@code http://127.0.0.1:1/…} — connection refused immediately), so the boot is the
 * exact condition of a Keycloak outage. The app must still reach a healthy readiness state: the
 * probes are anonymous, the health groups reference no Keycloak contributor, and the lazy JWK-set
 * source is only fetched on the first real decode — never at startup.
 *
 * <p>The {@code redis} contributor is pointed at the same refused port, so the health document
 * shows a real, non-Keycloak-related DOWN (the operator-visible cache-group observation) while
 * readiness stays UP — the contrast proves the Keycloak-down path is not the only health story.
 */
@SpringBootTest
@ActiveProfiles("local")
@TestPropertySource(
    properties = {
      "spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration",
      "agentflow.database.enabled=false",
      "agentflow.security.issuer-uri=http://127.0.0.1:1/realms/agentflow",
      "agentflow.redis.host=127.0.0.1",
      "agentflow.redis.port=1",
      "agentflow.kafka.producer.enabled=false"
    })
class KeycloakDownReadinessIsolationTest {

  @Autowired private HealthEndpoint healthEndpoint;

  @Test
  @DisplayName(
      "a down Keycloak leaves the readiness group UP — the issuer is not a health dependency")
  void keycloak_down_does_not_fail_readiness() {
    assertThat(healthEndpoint.healthForPath("readiness").getStatus()).isEqualTo(Status.UP);
  }

  @Test
  @DisplayName("no keycloak contributor exists — readiness never gates on the issuer")
  void no_keycloak_contributor_is_present() {
    var health = healthEndpoint.health();
    assertThat(health)
        .as("the aggregate is a composite with an observable contributor map")
        .isInstanceOf(CompositeHealthDescriptor.class);
    var components = ((CompositeHealthDescriptor) health).getComponents();
    assertThat(components.keySet())
        .as("no component carries a Keycloak/identity identity")
        .allSatisfy(name -> assertThat(name.toLowerCase()).doesNotContain("keycloak"));
    assertThat(components.keySet())
        .as("the non-Keycloak redis contributor is still observable")
        .contains("redis");
    assertThat(components.get("redis").getStatus()).isEqualTo(Status.DOWN);
  }
}
