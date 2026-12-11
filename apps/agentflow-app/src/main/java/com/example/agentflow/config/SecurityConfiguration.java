package com.example.agentflow.config;

import com.example.agentflow.common.ErrorClass;
import com.example.agentflow.common.ProblemDetails;
import com.example.agentflow.identity.application.ClaimsToAuthoritiesMapper;
import com.example.agentflow.identity.application.authorization.AccessMatrix;
import com.nimbusds.jose.KeySourceException;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.source.CachingJWKSetSource;
import com.nimbusds.jose.jwk.source.JWKSetBasedJWKSource;
import com.nimbusds.jose.jwk.source.JWKSetCacheRefreshEvaluator;
import com.nimbusds.jose.jwk.source.JWKSetSource;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jose.util.JSONObjectUtils;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.oauth2.jwt.JwtAudienceValidator;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtIssuerValidator;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.AccessDeniedHandler;
import tools.jackson.databind.ObjectMapper;

/**
 * HTTP security for the AgentFlow API (S04-03).
 *
 * <p>Secures the {@code /api/v1} surface with an OAuth 2.0 Resource Server that validates the JWT
 * access token: signature (via the standard {@link NimbusJwtDecoder}, built from the configured
 * issuer), token issuer, audience and expiry. A missing, expired, tampered or mis-issued token is
 * rejected with {@code 401 Unauthorized} before the request reaches any controller, which closes
 * the API by default until a Keycloak issuer is configured.
 *
 * <p>The diagnostics endpoints under {@code /actuator/health} and {@code /actuator/info} are left
 * reachable without a token so the liveness/readiness probes work; every other request is
 * authenticated.
 *
 * <p>A permission denial inside the chain — a verified token that does not hold the single
 * permission a rule requires — is rendered as the same RFC 9457 Problem Details envelope the global
 * error handler ({@code common.error.GlobalExceptionHandler}) uses, never an empty body (S16-02
 * follow-up, the WS4 live finding). The {@code 401} path is unchanged.
 *
 * <p>Two {@link SecurityFilterChain}s are registered and split by the Spring profile:
 *
 * <ul>
 *   <li>the <strong>secured</strong> chain, active on every non-test profile (default, local,
 *       kubernetes) and on the {@code secured-test} profile used by the security-layer test;
 *   <li>a <strong>permissive</strong> chain (S04-10) that lives in the <em>test</em> source set and
 *       is active only on the {@code test} profile, so the many existing tests that exercise
 *       controllers without authenticating keep working. Moving it out of {@code src/main} means
 *       the permissive chain never ships in the production jar — a misconfigured profile can no
 *       longer open the API (see S04-10).
 * </ul>
 */
@Configuration
class SecurityConfiguration {

  private static final Logger log = LoggerFactory.getLogger(SecurityConfiguration.class);

  /**
   * How long a thread waits for another thread's in-flight JWK-set refresh before giving up and
   * failing closed. The fetch itself is bounded by the client's 5 s connect timeout; the refresh
   * timeout covers the lock-wait.
   */
  private static final long REFRESH_TIMEOUT_MS = 5_000;

  /**
   * The one, action-agnostic denial detail: it names neither the resource, the tenant nor the
   * permission, so a {@code 403} reveals nothing beyond "the caller lacks the permission" (the
   * {@code 401/403/404} masking policy, S04-09).
   */
  private static final String ACCESS_DENIED_DETAIL =
      "The caller does not hold the permission required for this action";

  private final AgentFlowProperties properties;

  private final ClaimsToAuthoritiesMapper claimsToAuthoritiesMapper;

  private final AccessMatrix accessMatrix;

  SecurityConfiguration(
      AgentFlowProperties properties,
      ClaimsToAuthoritiesMapper claimsToAuthoritiesMapper,
      AccessMatrix accessMatrix) {
    this.properties = properties;
    this.claimsToAuthoritiesMapper = claimsToAuthoritiesMapper;
    this.accessMatrix = accessMatrix;
  }

  /**
   * The standard JWT decoder (Nimbus), built from the configured issuer (S04-03). The JWK set is
   * resolved lazily on first decode via {@link #cachedIssuerJwkSource(String, long)}: OIDC
   * discovery fetches the {@code jwk_set_uri} and the keys only when a token is actually verified,
   * not at startup, so the context still boots without a reachable Keycloak. The {@link JWKSource}
   * is built with the non-deprecated {@link NimbusJwtDecoder#withJwkSource} API rather than the
   * deprecated Nimbus {@code RemoteJWKSet}. On the {@code secured-test} profile the context
   * supplies a {@code secured-test}-scoped {@link JwtDecoder} instead (the test's in-memory key),
   * so the signature/expiry/issuer/audience checks run locally rather than against an unreachable
   * Keycloak.
   *
   * <p>The token validator additionally checks the issuer claim, the audience and the expiry; a
   * missing, expired, tampered or mis-issued token is rejected with {@code 401} before the request
   * reaches any controller. The builder's {@code validator()} is package-private, so the validator
   * is attached via {@link NimbusJwtDecoder#setJwtValidator}.
   *
   * @return the {@link JwtDecoder}
   */
  @Bean
  @Profile("!test && !secured-test")
  @ConditionalOnMissingBean(JwtDecoder.class)
  JwtDecoder jwtDecoder() {
    String issuer = properties.getSecurity().getIssuerUri();
    String audience = properties.getSecurity().getAudience();
    long jwksCacheTtlSeconds = properties.getSecurity().getJwksCacheTtlSeconds();
    NimbusJwtDecoder decoder =
        NimbusJwtDecoder.withJwkSource(cachedIssuerJwkSource(issuer, jwksCacheTtlSeconds)).build();
    decoder.setJwtValidator(
        JwtValidators.createDefaultWithValidators(
            new JwtIssuerValidator(issuer), new JwtAudienceValidator(audience)));
    return decoder;
  }

  /**
   * The JWT authentication converter (S04-04): the single place that maps a verified token's role
   * claims into Spring Security authorities via {@link ClaimsToAuthoritiesMapper}. The secured
   * chain registers it as the {@link JwtAuthenticationConverter}, so every entry point — HTTP
   * controllers, Kafka listeners, scheduled jobs — derives the principal's {@code
   * workflow:read}/{@code run:execute}/… authorities from the same catalogue; controllers never
   * parse the JWT themselves. The test-only permissive chain (S04-10) leaves the default converter
   * in place.
   *
   * @param mapper the claims-to-authorities converter
   * @return the {@link JwtAuthenticationConverter}
   */
  @Bean
  JwtAuthenticationConverter jwtAuthenticationConverter(ClaimsToAuthoritiesMapper mapper) {
    JwtAuthenticationConverter converter = new JwtAuthenticationConverter();
    // One place, deny-by-default, idempotent.
    converter.setJwtGrantedAuthoritiesConverter(mapper::map);
    return converter;
  }

  /**
   * A cached lazy {@link JWKSource} that resolves the issuer's OIDC discovery document and fetches
   * the {@code jwk_set_uri} only when the cache requires a refresh (never at startup), so the
   * context boots without a reachable Keycloak and a reachable one is not queried on every request
   * (S14-19). Built from Nimbus' non-deprecated pieces ({@link CachingJWKSetSource} + {@link
   * JWKSetBasedJWKSource}) instead of the deprecated Nimbus {@code RemoteJWKSet}: the inner source
   * performs the HTTP discovery and fetch, the cache serves the resolved set for up to {@code
   * ttlSeconds}, and a kid-miss or TTL expiry forces exactly one synchronous re-fetch (a kid-miss
   * is the rotation signal, never a stale-match retry that could accept a revoked key). On a failed
   * fetch the source throws, which the decoder turns into a {@code 401} — fail closed: never an
   * auth bypass, never a 5xx.
   *
   * <p>The {@link JWKSelector} selects the key a token was signed with; a token naming an unknown
   * {@code kid} (e.g. a key rotated into the issuer but not yet in the cache, or a forged token)
   * forces the forced re-fetch, so key rotation is picked up without an API restart.
   *
   * @param issuer the configured issuer base URI
   * @param ttlSeconds the JWK set cache TTL in seconds (the caller validates {@code >= 1})
   * @return a cached lazy-discovery {@link JWKSource}
   */
  private JWKSource<SecurityContext> cachedIssuerJwkSource(String issuer, long ttlSeconds) {
    // One client, reused across every refresh — the decoder bean outlives any single fetch.
    HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    JWKSetSource<SecurityContext> raw =
        new JWKSetSource<SecurityContext>() {
          @Override
          public JWKSet getJWKSet(
              JWKSetCacheRefreshEvaluator refreshEvaluator,
              long currentTime,
              SecurityContext context)
              throws KeySourceException {
            return jwkSetFromIssuer(issuer, client);
          }

          @Override
          public void close() throws IOException {
            // The decoder is a singleton; the client is released with the bean.
          }
        };
    return new JWKSetBasedJWKSource<>(
        new CachingJWKSetSource<>(
            raw, TimeUnit.SECONDS.toMillis(ttlSeconds), REFRESH_TIMEOUT_MS, null));
  }

  /**
   * Resolves the issuer's OIDC discovery document over HTTP and then fetches the located JWK set
   * with a fresh client. The JWK set URL is read from the {@code jwk_set_uri} field (OIDC
   * discovery), falling back to {@code jwks_uri} (Keycloak / legacy OIDC) when the issuer does not
   * publish the newer field. Called lazily on first decode, never at startup.
   *
   * @param issuer the configured issuer base URI
   * @return the parsed {@link JWKSet}
   */
  private JWKSet jwkSetFromIssuer(String issuer) {
    return jwkSetFromIssuer(
        issuer, HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build());
  }

  /**
   * Resolves the issuer's OIDC discovery document over HTTP and then fetches the located JWK set
   * with the given client. Same contract as the {@code jwkSetFromIssuer(String)} overload.
   */
  private JWKSet jwkSetFromIssuer(String issuer, HttpClient client) {
    try {
      URI discoveryUri = URI.create(issuer + "/.well-known/openid-configuration");
      HttpResponse<String> discovery =
          client.send(
              HttpRequest.newBuilder(discoveryUri).GET().build(),
              HttpResponse.BodyHandlers.ofString());
      requireOk(discovery, "OIDC discovery for " + issuer);
      Map<String, Object> metadata = JSONObjectUtils.parse(discovery.body());
      // OIDC discovery publishes the JWK set under `jwk_set_uri`; Keycloak (and the legacy spec)
      // use
      // `jwks_uri` instead. Resolve whichever is present so an issuer is never rejected for a
      // field-name difference alone.
      URI jwkSetUri = JSONObjectUtils.getURI(metadata, "jwk_set_uri");
      if (jwkSetUri == null) {
        jwkSetUri = JSONObjectUtils.getURI(metadata, "jwks_uri");
      }
      if (jwkSetUri == null) {
        throw new IllegalStateException(
            "issuer " + issuer + " discovery exposes neither jwk_set_uri nor jwks_uri");
      }
      HttpResponse<String> jwkSet =
          client.send(
              HttpRequest.newBuilder(jwkSetUri).GET().build(),
              HttpResponse.BodyHandlers.ofString());
      requireOk(jwkSet, "JWK set fetch for " + jwkSetUri);
      return JWKSet.parse(jwkSet.body());
    } catch (Exception e) {
      throw new IllegalStateException(
          "Unable to resolve the issuer JWK set for " + issuer + ": " + e.getMessage(), e);
    }
  }

  private static void requireOk(HttpResponse<String> response, String what) {
    if (response.statusCode() / 100 != 2) {
      throw new IllegalStateException(what + ": HTTP " + response.statusCode());
    }
  }

  /**
   * The secured chain: a bearer JWT is required for everything except the diagnostics endpoints,
   * and every authenticated {@code /api/v1} endpoint is additionally gated on the single
   * least-privilege permission its action needs (S04-08, the {@link AccessMatrix}). The diagnostics
   * endpoints ({@code /actuator/health}, {@code /actuator/info}) stay {@code permitAll} so the
   * liveness/ readiness probes work; {@code anyRequest().authenticated()} keeps the default-deny
   * close so a future endpoint grants nothing until it is added to the matrix. On {@code
   * secured-test} the {@link JwtDecoder} is the test's in-memory key.
   *
   * @param http the HTTP security customizer
   * @param decoder the standard JWT decoder
   * @param jwtAuthenticationConverter the claims-to-authorities converter (S04-04)
   * @param accessMatrix the endpoint access matrix (S04-08) mapping each {@code /api/v1} action to
   *     the permission it requires
   * @param objectMapper the JSON mapper the deny path serializes its Problem Details body with
   * @return the {@link SecurityFilterChain}
   * @throws Exception if the chain cannot be built
   */
  @Bean
  @Profile("!test")
  SecurityFilterChain securityFilterChain(
      HttpSecurity http,
      JwtDecoder decoder,
      JwtAuthenticationConverter jwtAuthenticationConverter,
      AccessMatrix accessMatrix,
      ObjectMapper objectMapper)
      throws Exception {
    // Default-deny with an explicit access matrix (S04-08). The diagnostics endpoints stay
    // reachable for the liveness/readiness probes; every authenticated endpoint is gated on its
    // single least-privilege permission from the {@link AccessMatrix}; and everything else is
    // authenticated, so no endpoint is reachable without an explicit rule here.
    http.csrf(AbstractHttpConfigurer::disable);
    // The deny path renders the same RFC 9457 Problem Details envelope as the global error
    // handler (S03-11): Spring Security's default AccessDeniedHandler answers a permission
    // denial with an empty body, breaking the API's 4xx contract (S16-02 follow-up, the WS4
    // live finding). The masking policy is untouched: the body never names the resource, the
    // tenant or the permission, and cross-tenant resource reads never reach this handler —
    // they are masked 404 at the application layer (the tenant-scoped query), S04-09.
    http.exceptionHandling(
        handling -> handling.accessDeniedHandler(problemDetailsAccessDeniedHandler(objectMapper)));
    http.authorizeHttpRequests(
        authz -> {
          // Public for the liveness/readiness/info probes and the OpenAPI description. The
          // generated description (refreshed via {@code ./gradlew generateOpenApiContract})
          // and the Swagger UI are non-sensitive developer documentation, so they stay
          // reachable without a token, mirroring the diagnostic probes.
          authz
              .requestMatchers(
                  "/actuator/health",
                  "/actuator/health/**",
                  "/actuator/info",
                  "/api/v1/v3/api-docs")
              .permitAll();
          // S04-08: least privilege — each /api/v1 action is gated on the single permission the
          // {@link AccessMatrix} maps it to (e.g. workflow:read for a GET, workflow:write for a
          // POST); a token must hold exactly the authority each rule requires.
          for (AccessMatrix.EndpointRule rule : accessMatrix.rules()) {
            authz
                .requestMatchers(HttpMethod.valueOf(rule.method()), rule.pathPattern())
                .hasAuthority(rule.requiredPermission().id());
          }
          // Default-deny close: any endpoint not listed above (including future ones) is
          // authenticated only, so nothing is reachable without an explicit rule here.
          authz.anyRequest().authenticated();
        });
    http.oauth2ResourceServer(
        oauth ->
            oauth.jwt(
                jwt ->
                    jwt.decoder(decoder).jwtAuthenticationConverter(jwtAuthenticationConverter)));
    return http.build();
  }

  /**
   * The security-layer {@link AccessDeniedHandler}: renders a permission denial as the same RFC
   * 9457 Problem Details envelope the global error handler (S03-11) uses — the taxonomy's {@code
   * 403} class ({@link ErrorClass#AUTHORIZATION}, {@code authorization}), never an empty body. The
   * detail is generic by design ({@link #ACCESS_DENIED_DETAIL}): it names neither the resource, the
   * tenant nor the permission, so a denial reveals nothing beyond "the caller lacks the permission"
   * (the {@code 401/403/404} masking policy, S04-09). Cross-tenant resource reads never reach this
   * handler — they are masked {@code 404} at the application layer (the tenant-scoped query), which
   * this change does not touch. The {@code 401} path is untouched: unauthenticated requests go to
   * the entry point, never to the access-denied handler.
   */
  private AccessDeniedHandler problemDetailsAccessDeniedHandler(ObjectMapper objectMapper) {
    return (request, response, denied) -> {
      if (response.isCommitted()) {
        return;
      }
      log.debug("Access denied for {} {}", request.getMethod(), request.getRequestURI());
      ErrorClass errorClass = ErrorClass.AUTHORIZATION;
      ProblemDetails body =
          new ProblemDetails(
              "about:blank",
              errorClass.httpStatus().getReasonPhrase(),
              errorClass.httpStatus().value(),
              errorClass.errorClass(),
              ACCESS_DENIED_DETAIL,
              request.getRequestURI(),
              correlationId(),
              errorClass.isRetryable());
      response.setStatus(errorClass.httpStatus().value());
      response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
      response.setCharacterEncoding(StandardCharsets.UTF_8.name());
      response.getWriter().write(objectMapper.writeValueAsString(body));
      response.flushBuffer();
    };
  }

  /**
   * The request's correlation id, mirroring the global error handler's resolution (S03-11): the
   * filter-seeded {@code correlationId}, then the {@code traceId} when tracing is wired, then a
   * fresh UUID. A denial is answered inside the security filter chain — which runs before the
   * correlation filter (a plain {@code Filter} bean registers at the lowest precedence) — so a
   * denial normally takes the fresh-UUID branch.
   */
  private static String correlationId() {
    String correlationId = MDC.get("correlationId");
    if (correlationId != null && !correlationId.isBlank()) {
      return correlationId;
    }
    String traceId = MDC.get("traceId");
    return (traceId != null && !traceId.isBlank()) ? traceId : UUID.randomUUID().toString();
  }
}
