package com.example.agentflow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.RestTemplate;

/**
 * Pins the S15-08 probe contract over a real HTTP server (RANDOM_PORT): with Redis enabled but
 * unreachable (a dead port, never a live service), the orchestrator probes must stay green — they
 * are backed by the process-level availability state (Spring Boot's availability-probes
 * auto-configuration), deliberately not by any external provider — while the bare aggregate reports
 * the outage for operators. A transient provider outage must never restart an otherwise healthy
 * pod.
 */
@SpringBootTest(
    webEnvironment = WebEnvironment.RANDOM_PORT,
    properties = {
      "agentflow.redis.enabled=true",
      "agentflow.redis.host=127.0.0.1",
      "agentflow.redis.port=63999"
    })
@ActiveProfiles("test")
public class ProbeSemanticsTest {

  @LocalServerPort private int port;

  private final RestTemplate rest = new RestTemplate();

  private String baseUrl() {
    return "http://localhost:" + port + "/actuator";
  }

  @Test
  public void liveness_probe_stays_up_with_a_dead_redis() throws Exception {
    assertThat(rest.getForEntity(baseUrl() + "/health/liveness", String.class).getStatusCode())
        .isEqualTo(HttpStatus.OK);
  }

  @Test
  public void readiness_probe_stays_up_with_a_dead_redis() throws Exception {
    assertThat(rest.getForEntity(baseUrl() + "/health/readiness", String.class).getStatusCode())
        .isEqualTo(HttpStatus.OK);
  }

  @Test
  public void aggregate_health_reports_the_outage() {
    // The bare aggregate includes the Redis contributor — the operator's "something is down"
    // signal, distinct from the probes. RestTemplate throws on the 503 rather than returning it.
    assertThatThrownBy(() -> rest.getForEntity(baseUrl() + "/health", String.class))
        .isInstanceOf(HttpServerErrorException.ServiceUnavailable.class);
  }
}
