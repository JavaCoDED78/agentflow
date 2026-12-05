package com.example.agentflow.config.props;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * OAuth 2.0 resource server (JWT) settings (S04-03). Bound from {@code agentflow.security.*}. The
 * issuer is the trusted Keycloak realm that issues and signs the access tokens; the audience is the
 * {@code aud} the API expects (the {@code agentflow-api} OIDC client). Both are required: a missing
 * value fails boot explicitly. They are supplied per profile (see {@code application-*.yml}) and
 * come from the environment in the local and Kubernetes profiles.
 */
@Validated
public record SecurityProps(
    /**
     * The trusted issuer (Keycloak realm URL) that signs the tokens. No default: must be supplied.
     */
    @NotBlank(message = "agentflow.security.issuer-uri is required and must not be blank")
        String issuerUri,

    /** The expected audience ({@code aud}) claim of the tokens. No default: must be supplied. */
    @NotBlank(message = "agentflow.security.audience is required and must not be blank")
        String audience,

    /**
     * How long the resolved JWK set is served from the in-memory cache before it is re-fetched from
     * the issuer (S14-19). Bounded by the validator's {@code @Min(1)} constraint so a misconfigured
     * zero/negative value fails boot explicitly rather than producing a no-cache decoder. Default:
     * 300 seconds (5 minutes). Within the TTL the decoder never touches the issuer, so a Keycloak
     * outage never turns a valid token into a 5xx; expiry forces one synchronous refresh (a
     * kid-miss forces the same refresh immediately), and a failed refresh fails closed (401) rather
     * than serving a stale or revoked key.
     */
    @DefaultValue("300")
        @Min(value = 1, message = "agentflow.security.jwks-cache-ttl-seconds must be >= 1")
        int jwksCacheTtlSeconds) {

  /**
   * @return the trusted issuer (Keycloak realm URL)
   */
  public String getIssuerUri() {
    return issuerUri();
  }

  /**
   * @return the expected audience ({@code aud}) claim
   */
  public String getAudience() {
    return audience();
  }

  /**
   * @return the JWK set cache TTL in seconds (default 300)
   */
  public int getJwksCacheTtlSeconds() {
    return jwksCacheTtlSeconds();
  }

  /**
   * @return a ready-to-bind instance with defaults applied; the required issuer and audience stay
   *     {@code null} (a profile or the test config must supply them)
   */
  public static SecurityProps defaults() {
    return new SecurityProps(null, null, 300);
  }

  /**
   * @return a copy of this instance with issuerUri replaced by the given value
   */
  public SecurityProps withIssuerUri(String issuerUri) {
    return new SecurityProps(issuerUri, audience, jwksCacheTtlSeconds);
  }

  /**
   * @return a copy of this instance with audience replaced by the given value
   */
  public SecurityProps withAudience(String audience) {
    return new SecurityProps(issuerUri, audience, jwksCacheTtlSeconds);
  }

  /**
   * @return a copy of this instance with jwksCacheTtlSeconds replaced by the given value
   */
  public SecurityProps withJwksCacheTtlSeconds(int jwksCacheTtlSeconds) {
    return new SecurityProps(issuerUri, audience, jwksCacheTtlSeconds);
  }
}
