package com.example.agentflow.identity;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * The Keycloak realm provisioning contract for the {@code sub} claim (S16-02 WS6).
 *
 * <p>Keycloak 26 no longer adds {@code sub} to access tokens automatically: the claim is
 * contributed by the {@code Subject (sub)} protocol mapper ({@code oidc-sub-mapper}), which by
 * default lives in the {@code basic} client scope — a scope this realm's import does not carry (the
 * import declares only the custom {@code agentflow} scope, and the client's {@code
 * defaultClientScopes} names only that scope). Without an explicit mapper, tokens from the {@code
 * agentflow-web} client have no {@code sub}: the actor resolved from {@code jwt.getSubject()} is
 * then {@code null}, and every audited mutation fails — the {@code audit_events} insert violates
 * its {@code actor_subject NOT NULL} constraint. The S16-02 live E2E hit exactly this on {@code
 * POST /api/v1/workflows} (a 500 before the definition was even created); KB creation passed only
 * because it records no audit row.
 *
 * <p>This gate keeps the fix declarative and reproducible: both realm copies (Compose and Helm)
 * must stay byte-identical, and the {@code agentflow-web} client must carry the sub mapper for
 * access tokens.
 */
class RealmSubClaimContractTest {

  private static final String COMPOSE_REALM = "infra/compose/keycloak/realm-agentflow.json";
  private static final String HELM_REALM = "infra/helm/keycloak/realm/realm-agentflow.json";

  private final ObjectMapper mapper = new ObjectMapper();

  @Test
  void web_client_carries_the_subject_sub_mapper() throws Exception {
    JsonNode realm = mapper.readTree(Files.readAllBytes(realmFile(COMPOSE_REALM)));
    JsonNode web = clientById(realm, "agentflow-web");
    JsonNode mappers = web.path("protocolMappers");
    assertThat(mappers.isArray()).as("agentflow-web must declare its protocolMappers").isTrue();
    boolean subMapper = false;
    for (int i = 0; i < mappers.size(); i++) {
      JsonNode m = mappers.get(i);
      if ("oidc-sub-mapper".equals(m.path("protocolMapper").asString())) {
        subMapper = true;
        assertThat(m.path("config").path("access.token.claim").asString())
            .as("the sub mapper must add sub to access tokens")
            .isEqualTo("true");
      }
    }
    assertThat(subMapper)
        .as(
            "agentflow-web must carry an oidc-sub-mapper: Keycloak 26 adds sub only via this "
                + "mapper (the realm import has no basic scope), and a token without sub makes "
                + "every audited mutation fail on audit_events.actor_subject NOT NULL")
        .isTrue();
  }

  @Test
  void helm_realm_is_byte_identical_to_the_compose_realm() throws Exception {
    byte[] compose = Files.readAllBytes(realmFile(COMPOSE_REALM));
    byte[] helm = Files.readAllBytes(realmFile(HELM_REALM));
    assertThat(helm)
        .as("the Helm realm copy must match the Compose copy byte for byte")
        .isEqualTo(compose);
  }

  private static JsonNode clientById(JsonNode realm, String clientId) {
    JsonNode clients = realm.path("clients");
    for (int i = 0; i < clients.size(); i++) {
      JsonNode c = clients.get(i);
      if (clientId.equals(c.path("clientId").asString())) {
        return c;
      }
    }
    throw new AssertionError("the realm declares no client " + clientId);
  }

  /**
   * Resolves a repository file by walking up from the test working directory (Gradle runs unit
   * tests in the module directory, {@code apps/agentflow-app}); the fallback keeps the failure
   * message pointing at the expected path when the file is missing.
   */
  private static Path realmFile(String relativeFromRoot) {
    Path dir = Path.of("").toAbsolutePath();
    for (int i = 0; i < 8 && dir != null; i++) {
      Path candidate = dir.resolve(relativeFromRoot);
      if (Files.isRegularFile(candidate)) {
        return candidate;
      }
      dir = dir.getParent();
    }
    return Path.of("").toAbsolutePath().resolve(relativeFromRoot);
  }
}
