package com.example.agentflow.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.web.client.NoOpResponseErrorHandler;
import org.springframework.web.client.RestTemplate;

/**
 * Verifies the S04-10 acceptance criterion — the production profile never starts with a mock
 * (permissive) authentication principal.
 *
 * <p>The permissive {@link SecurityFilterChain} lives only in the <em>test</em> source set ({@link
 * TestOnlySecurityConfiguration}, {@code @Profile("test")}), so it can never ship in the production
 * jar. This test boots the full application context on the <strong>default profile</strong> (no
 * {@code @ActiveProfiles} — the production-like profile, like every non-test deployment) and pins
 * both halves of the criterion over real HTTP:
 *
 * <ol>
 *   <li>the context registers exactly one chain, the secured token-validating {@code
 *       securityFilterChain} ({@code @Profile("!test")}) — never the permissive {@code
 *       permissiveSecurityFilterChain}; and
 *   <li>an anonymous request to a business endpoint is rejected with {@code 401} (default-deny),
 *       never silently permitted — the healthy probes stay open, as the secured chain intends.
 * </ol>
 *
 * <p>The permissive chain is not a conditional in the default profile: it is absent from the
 * production artifact entirely (test source set), so a misconfigured deployment conditioned on the
 * {@code test} profile is structurally excluded, and a production boot can only ever register the
 * secured chain.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = "agentflow.http.port=0")
class ProductionProfileSecurityTest {

  @LocalServerPort private int port;

  @Autowired private ApplicationContext context;

  private String baseUrl() {
    return "http://localhost:" + port;
  }

  private final RestTemplate rest = restTemplate();

  private static RestTemplate restTemplate() {
    RestTemplate template = new RestTemplate();
    // Do not throw on a 401/404: the assertions read the status code (the same NoOp handler the
    // secured-chain test uses) so a rejection surfaces as a response, not an exception.
    template.setErrorHandler(new NoOpResponseErrorHandler());
    return template;
  }

  @Test
  void production_profile_registers_exactly_one_secured_chain() {
    // The only SecurityFilterChain bean on the production profile must be the secured one. The
    // permissive test chain never registers here (it lives in the test source set and is gated
    // on the test profile), so the assertion pins the S04-10 acceptance criterion directly.
    String[] chainNames = context.getBeanNamesForType(SecurityFilterChain.class);

    assertThat(chainNames).containsExactly("securityFilterChain");
    assertThat(Arrays.asList(chainNames))
        .noneMatch(name -> name.toLowerCase().contains("permissive"));
  }

  @Test
  void production_profile_rejects_anonymous_request_to_a_business_endpoint() {
    // Default-deny through the secured chain: an unauthenticated business request answers 401
    // before
    // reaching any controller — never a permitAll bypass (the S04-10 criterion).
    ResponseEntity<String> response =
        rest.getForEntity(baseUrl() + "/api/v1/workflows", String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
  }

  @Test
  void production_profile_keeps_health_probes_reachable_without_a_token() {
    // The diagnostics endpoints stay permitAll on the secured chain (liveness/readiness probes);
    // this pins that the probe surface is not accidentally closed by the S04-10 change.
    ResponseEntity<String> response =
        rest.getForEntity(baseUrl() + "/actuator/health", String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
  }
}
