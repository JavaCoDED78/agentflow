package com.example.agentflow.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKMatcher;
import com.nimbusds.jose.jwk.JWKSelector;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.proc.SecurityContext;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPublicKey;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for the cached issuer JWK source (S14-19).
 *
 * <p>{@link SecurityConfiguration#cachedIssuerJwkSource(String, long)} builds the decoder's {@link
 * JWKSource}: OIDC discovery and the JWK-set fetch happen lazily on first use, and the resolved set
 * is served from an in-memory cache for up to the configured TTL. A kid-miss or TTL expiry forces
 * exactly one synchronous re-fetch. On a failed fetch the source throws (the decoder turns that
 * into a {@code 401}) — fail closed, never a stale-or-revoked key, never a 5xx. These tests drive
 * the source against a local {@link HttpServer} via the private method, with the clock in real time
 * and small TTLs so the cases stay deterministic.
 */
class CachingIssuerJwkSourceTest {

  private static final String OLD_KID = "kid-a";
  private static final String ROTATED_KID = "kid-b";
  private static final String UNKNOWN_KID = "kid-never-seen";

  private RSAKey oldKey;

  private RSAKey rotatedKey;

  private HttpServer server;

  /** JWK-set body served by the local server for the current test. */
  private final AtomicReference<String> jwksBody = new AtomicReference<>();

  /** Number of {@code GET /certs} requests the server saw (the JWK-set fetches). */
  private final AtomicInteger jwksFetchCount = new AtomicInteger();

  @BeforeEach
  void setUp() throws Exception {
    oldKey = rsaKey(OLD_KID);
    rotatedKey = rsaKey(ROTATED_KID);
    jwksBody.set(new JWKSet(List.of(oldKey)).toString());
    jwksFetchCount.set(0);
  }

  @AfterEach
  void tearDown() throws Exception {
    if (server != null) {
      server.stop(0);
      server = null;
    }
  }

  /** Within the TTL the decoder serves the cached set without re-fetching. */
  @Test
  void serves_from_cache_within_ttl_without_refetching() throws Exception {
    server = startServer();
    JWKSource<SecurityContext> source = buildSource(baseUri(), 300);
    assertThat(select(source, OLD_KID)).extracting(JWK::getKeyID).containsExactly(OLD_KID);
    assertThat(select(source, OLD_KID)).extracting(JWK::getKeyID).containsExactly(OLD_KID);
    assertThat(jwksFetchCount.get()).isEqualTo(1);
  }

  /** A kid-miss forces a re-fetch (rotation picked up) instead of serving a stale set. */
  @Test
  void kid_miss_forces_refresh_and_picks_up_rotated_key() throws Exception {
    server = startServer();
    JWKSource<SecurityContext> source = buildSource(baseUri(), 300);
    assertThat(select(source, OLD_KID)).extracting(JWK::getKeyID).containsExactly(OLD_KID);
    // Rotate: the issuer now serves only the new key.
    jwksBody.set(new JWKSet(List.of(rotatedKey)).toString());
    assertThat(select(source, ROTATED_KID)).extracting(JWK::getKeyID).containsExactly(ROTATED_KID);
    assertThat(jwksFetchCount.get()).isEqualTo(2);
  }

  /** A token minted with the old key still verifies within the TTL, even after rotation. */
  @Test
  void old_kid_still_accepted_within_ttl_after_rotation_started() throws Exception {
    server = startServer();
    JWKSource<SecurityContext> source = buildSource(baseUri(), 300);
    assertThat(select(source, OLD_KID)).extracting(JWK::getKeyID).containsExactly(OLD_KID);
    jwksBody.set(new JWKSet(List.of(rotatedKey)).toString());
    assertThat(select(source, OLD_KID)).extracting(JWK::getKeyID).containsExactly(OLD_KID);
    assertThat(jwksFetchCount.get()).isEqualTo(1);
  }

  /** TTL expiry forces a re-fetch; the retired old key no longer matches the fresh set. */
  @Test
  void expiry_forces_refresh_and_retires_the_old_key() throws Exception {
    server = startServer();
    JWKSource<SecurityContext> source = buildSource(baseUri(), 1);
    assertThat(select(source, OLD_KID)).extracting(JWK::getKeyID).containsExactly(OLD_KID);
    jwksBody.set(new JWKSet(List.of(rotatedKey)).toString());
    Thread.sleep(1_200);
    // The stale cache is never served silently: a re-fetch runs and the retired kid matches
    // nothing.
    // (The library may re-fetch a second time on the kid-miss path, so the count is >= 2.)
    assertThat(select(source, OLD_KID)).isEmpty();
    assertThat(jwksFetchCount.get()).isGreaterThanOrEqualTo(2);
    assertThat(select(source, ROTATED_KID)).extracting(JWK::getKeyID).containsExactly(ROTATED_KID);
  }

  /**
   * An unknown kid refreshes and still matches nothing — the fail-closed path forged/unknown
   * tokens.
   */
  @Test
  void unknown_kid_refreshes_and_still_matches_nothing() throws Exception {
    server = startServer();
    JWKSource<SecurityContext> source = buildSource(baseUri(), 300);
    assertThat(select(source, OLD_KID)).extracting(JWK::getKeyID).containsExactly(OLD_KID);
    jwksBody.set(new JWKSet(List.of(rotatedKey)).toString());
    assertThat(select(source, UNKNOWN_KID)).isEmpty();
    assertThat(jwksFetchCount.get()).isEqualTo(2);
  }

  /**
   * An unreachable issuer with no usable cache fails the source (the decoder turns it into a 401).
   */
  @Test
  void unreachable_issuer_fails_closed_with_no_cache() throws Exception {
    JWKSource<SecurityContext> source = buildSource("http://127.0.0.1:" + closedPort(), 300);
    assertThatThrownBy(() -> select(source, OLD_KID))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("Unable to resolve the issuer JWK set");
  }

  /** An unreachable issuer with a stale cache after expiry fails closed rather than serving it. */
  @Test
  void unreachable_issuer_fails_closed_with_stale_cache() throws Exception {
    server = startServer();
    JWKSource<SecurityContext> source = buildSource(baseUri(), 1);
    assertThat(select(source, OLD_KID)).extracting(JWK::getKeyID).containsExactly(OLD_KID);
    server.stop(0);
    server = null;
    Thread.sleep(1_200);
    assertThatThrownBy(() -> select(source, OLD_KID))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("Unable to resolve the issuer JWK set");
  }

  private List<JWK> select(JWKSource<SecurityContext> source, String kid) throws Exception {
    JWKSelector selector = new JWKSelector(new JWKMatcher.Builder().keyID(kid).build());
    return source.get(selector, null);
  }

  private JWKSource<SecurityContext> buildSource(String issuer, long ttlSeconds) throws Exception {
    Method method =
        SecurityConfiguration.class.getDeclaredMethod(
            "cachedIssuerJwkSource", String.class, long.class);
    method.setAccessible(true);
    return (JWKSource<SecurityContext>)
        method.invoke(new SecurityConfiguration(null, null, null), issuer, ttlSeconds);
  }

  private HttpServer startServer() throws IOException {
    HttpServer httpServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    httpServer.createContext(
        "/",
        exchange -> {
          String path = exchange.getRequestURI().getPath();
          if (path.endsWith("/.well-known/openid-configuration")) {
            respond(
                exchange,
                "{\n"
                    + "  \"issuer\": \""
                    + baseUri()
                    + "\",\n"
                    + "  \"jwks_uri\": \""
                    + baseUri()
                    + "/certs\"\n"
                    + "}");
          } else if (path.endsWith("/certs")) {
            jwksFetchCount.incrementAndGet();
            respond(exchange, jwksBody.get());
          } else {
            respond(exchange, "{}");
          }
        });
    httpServer.start();
    return httpServer;
  }

  private static void respond(HttpExchange exchange, String body) throws IOException {
    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
    exchange.getResponseHeaders().set("Content-Type", "application/json");
    exchange.sendResponseHeaders(200, bytes.length);
    try (OutputStream out = exchange.getResponseBody()) {
      out.write(bytes);
    }
  }

  private static RSAKey rsaKey(String kid) throws Exception {
    KeyPair keyPair = KeyPairGenerator.getInstance("RSA").generateKeyPair();
    RSAPublicKey publicKey = (RSAPublicKey) keyPair.getPublic();
    return new RSAKey.Builder(publicKey).keyID(kid).build();
  }

  private static int closedPort() throws IOException {
    try (ServerSocket socket = new ServerSocket(0)) {
      return socket.getLocalPort();
    }
  }

  private String baseUri() {
    return "http://127.0.0.1:" + server.getAddress().getPort();
  }
}
