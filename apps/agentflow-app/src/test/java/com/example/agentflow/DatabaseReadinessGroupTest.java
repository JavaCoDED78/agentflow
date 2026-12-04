package com.example.agentflow;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.health.actuate.endpoint.HealthEndpoint;
import org.springframework.boot.health.contributor.Status;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;

/**
 * Acceptance for S15-30: the readiness group carries the database reachability indicator at
 * runtime. The local profile enables the database unconditionally (S03-18), so this test boots it
 * with the database pointed at a refused address ({@code 127.0.0.1:1} — the connection is
 * immediately refused, never a live service) and asserts that the readiness group fails — the API
 * is never Ready for DB-dependent operations while the database cannot be reached — while the
 * liveness group stays UP: a short database outage removes the pod from rotation without restarting
 * it (no liveness restart loop). The {@code database} contributor is registered by {@code
 * DatabaseConfiguration} and the readiness group gains the member at runtime via {@code
 * DatabaseReadinessGroupPostProcessor}, exactly as it runs in the kubernetes profile.
 */
@SpringBootTest
@ActiveProfiles("local")
@TestPropertySource(
    properties = {
      "agentflow.database.host=127.0.0.1",
      "agentflow.database.port=1",
      "agentflow.database.name=agentflow",
      "agentflow.database.username=test-user",
      "spring.datasource.password=canary-database-password-never-committed",
      "agentflow.kafka.producer.enabled=false",
      "agentflow.redis.host=127.0.0.1",
      "agentflow.redis.port=1"
    })
class DatabaseReadinessGroupTest {

  @Autowired private HealthEndpoint healthEndpoint;

  @Test
  @DisplayName("an unreachable database moves the readiness group DOWN")
  void unreachable_database_fails_readiness() {
    assertThat(healthEndpoint.healthForPath("readiness").getStatus()).isEqualTo(Status.DOWN);
  }

  @Test
  @DisplayName("the liveness group stays UP — a database outage never restarts the pod")
  void liveness_stays_up_with_an_unreachable_database() {
    assertThat(healthEndpoint.healthForPath("liveness").getStatus()).isEqualTo(Status.UP);
  }
}
