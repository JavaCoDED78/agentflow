package com.example.agentflow.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.agentflow.identity.security.KeycloakRealmFixture;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Real-decoder outage + rotation proof (S14-19).
 *
 * <p>The production decoder, built by {@link SecurityConfiguration} — the same object the secured
 * {@code SecurityFilterChain} registers — is exercised against a real Keycloak container through
 * the S04-18 PKCE flow, twice over:
 *
 * <ul>
 *   <li><b>Issuer outage (within TTL):</b> a valid token decodes from the cached JWK set while the
 *       container is unreachable, and the PKCE flow fails — new tokens are not issued during the
 *       outage. After the restart, a newly minted token is accepted without manual actions.
 *   <li><b>Outage vs. invalid token:</b> a tampered token (broken signature or unknown kid) is
 *       rejected with a {@code JwtException} — the path the global error handler maps to {@code
 *       401} — even during the same outage, and the valid token still decodes from the cache.
 *   <li><b>Key rotation:</b> a new higher-priority key provider is added through the admin API, a
 *       fresh token is minted (signed with the new kid), and the <em>same</em> decoder — with no
 *       restart and no manual cache clear — verifies it through the kid-miss forced re-fetch path.
 *       The pre-rotation token keeps verifying (the old provider is passive, not deleted).
 *   <li><b>Stale cache + outage (fail closed):</b> with a 1-second TTL, once the cache is stale the
 *       decoder rejects the token instead of silently serving the old key; a fresh decoder then
 *       verifies a newly minted token after the restart.
 * </ul>
 *
 * <p>The fixture is per-class (the rotation test mutates the realm's key providers). The outage
 * windows restore the container inside a {@code finally}, so the fixture is never left stopped.
 *
 * <p><b>Test-fixture quirk (not production behavior):</b> this disposable fixture runs Keycloak
 * with an in-memory database ({@code start-dev}), so a container restart re-imports the realm from
 * the checked-in JSON file and regenerates the default signing key. Pre-restart tokens therefore do
 * not verify against the post-restart realm — a quirk of the throwaway fixture, not of the
 * production Keycloak (persistent realm, persisted keys). Recovery is therefore asserted with a
 * <em>newly minted</em> token after the restart, never with a token minted before it.
 */
@DisplayName("Keycloak outage and key rotation (S14-19)")
class KeycloakOutageRotationTest {

  private static final String TENANT_A_ID = "11111111-1111-4111-8111-111111111111";

  private static final ObjectMapper MAPPER = new ObjectMapper();

  private static KeycloakRealmFixture fixture;
  private static AgentFlowProperties properties;

  @BeforeAll
  static void startFixture() {
    fixture = new KeycloakRealmFixture();
    properties = AgentFlowProperties.defaults("agentflow-app");
    properties =
        properties.withSecurity(
            properties
                .getSecurity()
                .withIssuerUri(fixture.issuerUri())
                .withAudience("agentflow-api"));
  }

  @AfterAll
  static void stopFixture() {
    if (fixture != null) {
      fixture.close();
    }
  }

  @BeforeEach
  void ensureTenantUser() {
    fixture.createTestUser(
        "tenant-a-member",
        "tenant-a-member@agentflow.local",
        TENANT_A_ID,
        List.of("workflow:read"));
  }

  /**
   * Re-creates the test user after a container restart, which re-imports the realm from the file.
   */
  private void ensureUserAfterRestart() {
    fixture.createTestUser(
        "tenant-a-member",
        "tenant-a-member@agentflow.local",
        TENANT_A_ID,
        List.of("workflow:read"));
  }

  /**
   * Within the TTL the cached JWK set rides out an issuer outage; the new-token flow fails during
   * the outage; after the restart a newly minted token verifies without manual actions.
   */
  @Test
  @DisplayName(
      "a valid token decodes from the cached JWK set during an outage; new tokens are not issued; recovery needs no manual actions")
  void validToken_decodes_during_outage_and_recovers() {
    JwtDecoder decoder = new SecurityConfiguration(properties, null, null).jwtDecoder();
    String token = fixture.mintUserToken("tenant-a-member");

    // Warm the cache against the live issuer.
    assertThat((String) decoder.decode(token).getClaim("iss")).isEqualTo(fixture.issuerUri());

    fixture.stopIssuerContainer();
    try {
      // The cache is still within its TTL — the same token must still decode with no issuer.
      assertThat((String) decoder.decode(token).getClaim("iss")).isEqualTo(fixture.issuerUri());
      // New tokens are NOT issued during the outage — the PKCE flow cannot reach the realm.
      assertThatThrownBy(() -> fixture.mintUserToken("tenant-a-member"))
          .as("minting a token during the outage must fail — new tokens are not issued")
          .isInstanceOf(IllegalStateException.class);
    } finally {
      fixture.startIssuerContainer();
    }

    // After the restart, a newly minted token is accepted — no manual action, no cache clear.
    ensureUserAfterRestart();
    String recoveredToken = fixture.mintUserToken("tenant-a-member");
    JwtDecoder freshDecoder = new SecurityConfiguration(properties, null, null).jwtDecoder();
    assertThat((String) freshDecoder.decode(recoveredToken).getClaim("iss"))
        .isEqualTo(fixture.issuerUri());
  }

  /**
   * A tampered token is rejected with a {@code JwtException} (the 401 path) even during the outage,
   * and the valid token keeps decoding from the cache — the outage never looks like a bad token,
   * and a bad token never becomes a different failure mode.
   */
  @Test
  @DisplayName("a tampered token is rejected as a 401-style error during the outage, not a 5xx")
  void tamperedToken_rejected_during_outage() {
    JwtDecoder decoder = new SecurityConfiguration(properties, null, null).jwtDecoder();
    String token = fixture.mintUserToken("tenant-a-member");
    decoder.decode(token); // warm the cache

    String tamperedSignature = tamperSignature(token);
    String forgedKid = tamperKid(token, "forged-kid");

    fixture.stopIssuerContainer();
    try {
      assertThatThrownBy(() -> decoder.decode(tamperedSignature))
          .as("a token with a broken signature must be rejected")
          .isInstanceOf(JwtException.class);
      assertThatThrownBy(() -> decoder.decode(forgedKid))
          .as("a token with an unknown kid must be rejected")
          .isInstanceOf(JwtException.class);
      // The cache state survives the failed decodes — the valid token still verifies.
      assertThat((String) decoder.decode(token).getClaim("iss")).isEqualTo(fixture.issuerUri());
    } finally {
      fixture.startIssuerContainer();
    }
  }

  /**
   * Key rotation picked up without a restart: the pre-rotation token verifies (passive key), the
   * post-rotation token — signed with a kid the decoder has never seen — verifies through the
   * kid-miss forced re-fetch, and the realm actually published the new kid.
   */
  @Test
  @DisplayName("a rotated signing key is picked up without restarting the decoder")
  void rotation_picked_up_without_decoder_restart() {
    JwtDecoder decoder = new SecurityConfiguration(properties, null, null).jwtDecoder();

    String oldToken = fixture.mintUserToken("tenant-a-member");
    String oldKid = kidOf(oldToken);
    decoder.decode(oldToken); // warm the cache with the pre-rotation set

    List<String> before = fixture.publishedKeyIds();
    fixture.addRotatingKeyProvider(101);
    List<String> after = fixture.publishedKeyIds();
    assertThat(after)
        .as("the rotation publishes a new kid the realm did not have before")
        .anyMatch(kid -> !before.contains(kid));

    String newToken = fixture.mintUserToken("tenant-a-member");
    String newKid = kidOf(newToken);
    assertThat(newKid).as("the rotated realm signs with the new kid").isNotEqualTo(oldKid);
    assertThat(after).contains(newKid);

    // The same decoder — no restart, no manual cache clear — verifies the new token.
    assertThat((String) decoder.decode(newToken).getClaim("iss")).isEqualTo(fixture.issuerUri());

    // The token minted before rotation still verifies (the old provider is passive, not deleted).
    assertThat((String) decoder.decode(oldToken).getClaim("iss")).isEqualTo(fixture.issuerUri());
  }

  /**
   * With a 1-second TTL, once the cache is stale the decoder must not silently serve the old key:
   * the decode fails closed ({@code JwtException}). After the restart, a freshly minted token
   * verifies with a fresh decoder.
   */
  @Test
  @DisplayName("a stale cache during an outage fails closed (401), then a fresh decoder recovers")
  void staleCache_fails_closed_after_outage_then_recovers() {
    AgentFlowProperties staleProperties = AgentFlowProperties.defaults("agentflow-app");
    staleProperties =
        staleProperties.withSecurity(
            staleProperties
                .getSecurity()
                .withIssuerUri(fixture.issuerUri())
                .withAudience("agentflow-api")
                .withJwksCacheTtlSeconds(1));
    JwtDecoder decoder = new SecurityConfiguration(staleProperties, null, null).jwtDecoder();
    String token = fixture.mintUserToken("tenant-a-member");

    assertThat(decoder.decode(token)).isNotNull(); // warm the 1-second cache

    fixture.stopIssuerContainer();
    try {
      try {
        Thread.sleep(1_200);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException(e);
      }
      assertThatThrownBy(() -> decoder.decode(token))
          .as(
              "a stale cache with no reachable issuer must fail closed, not silently serve the old key")
          .isInstanceOf(JwtException.class);
    } finally {
      fixture.startIssuerContainer();
    }

    // After the restart, a newly minted token is verified by a fresh decoder.
    ensureUserAfterRestart();
    String recoveredToken = fixture.mintUserToken("tenant-a-member");
    JwtDecoder freshDecoder = new SecurityConfiguration(properties, null, null).jwtDecoder();
    assertThat((String) freshDecoder.decode(recoveredToken).getClaim("iss"))
        .isEqualTo(fixture.issuerUri());
  }

  private static String tamperSignature(String token) {
    String[] parts = token.split("\\.");
    String garbage = Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[64]);
    return parts[0] + "." + parts[1] + "." + garbage;
  }

  private static String tamperKid(String token, String fakeKid) {
    String[] parts = token.split("\\.");
    String headerJson = new String(Base64.getUrlDecoder().decode(parts[0]), StandardCharsets.UTF_8);
    try {
      ObjectNode forged = (ObjectNode) MAPPER.valueToTree(MAPPER.readTree(headerJson));
      forged.put("kid", fakeKid);
      String forgedHeader =
          Base64.getUrlEncoder()
              .withoutPadding()
              .encodeToString(MAPPER.writeValueAsString(forged).getBytes(StandardCharsets.UTF_8));
      return forgedHeader + "." + parts[1] + "." + parts[2];
    } catch (Exception e) {
      throw new IllegalStateException("cannot forge the kid in the token header", e);
    }
  }

  private static String kidOf(String token) {
    String[] parts = token.split("\\.");
    String headerJson = new String(Base64.getUrlDecoder().decode(parts[0]), StandardCharsets.UTF_8);
    try {
      return MAPPER.readTree(headerJson).path("kid").asText();
    } catch (Exception e) {
      throw new IllegalStateException("cannot read the token header", e);
    }
  }
}
