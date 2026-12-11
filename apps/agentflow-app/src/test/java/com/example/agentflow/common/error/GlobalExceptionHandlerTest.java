package com.example.agentflow.common.error;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.RestTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Verifies the global error handler (S03-11) renders a stable {@link ProblemDetails} envelope for
 * each {@link com.example.agentflow.common.ErrorClass}: {@code validation}, {@code not_found},
 * {@code conflict} and {@code internal}.
 *
 * <p>Assertions run against a real HTTP server ({@code RANDOM_PORT}), so they exercise the actual
 * exposed web layer and the Jackson 3.x serialization of the RFC 9457 envelope, not a mock. The
 * throwaway {@link StubErrorController} depends only on Spring types (no domain type), so {@code
 * common} still compiles on itself — the architecture gate stays green.
 *
 * <p>Each case checks the raw JSON, so this also proves the {@code error_class}, {@code
 * correlation_id} and {@code instance} keys are emitted in the taxonomy's snake_case (the Jackson
 * 3.x {@code @JsonProperty} annotations), and that {@code internal} never leaks the raw exception
 * message.
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class GlobalExceptionHandlerTest {

  @LocalServerPort private int port;

  @Autowired private ObjectMapper objectMapper;

  private final RestTemplate rest = new RestTemplate();

  private String baseUrl() {
    return "http://localhost:" + port;
  }

  @Test
  void validation_failure_maps_to_400_and_lists_the_field() throws Exception {
    String body = post("/api/v1/test/valid", "{\"name\":\"\"}");
    JsonNode json = objectMapper.readTree(body);

    assertThat(json.get("status").asInt()).isEqualTo(400);
    assertThat(json.get("error_class").asString()).isEqualTo("validation");
    assertThat(json.get("retryable").asBoolean()).isFalse();
    assertThat(json.get("type").asString()).isEqualTo("about:blank");
    assertThat(json.get("instance").asString()).isEqualTo("/api/v1/test/valid");
    assertThat(json.get("detail").asString()).contains("name");
    // The correlation id is the request's trace id once tracing is wired (S13-03) — a 32-hex
    // OTel trace id — or a fresh 36-char UUID when no trace context exists.
    assertThat(json.get("correlation_id").asString()).matches("([0-9a-f]{32}|[0-9a-f-]{36})");
  }

  @Test
  void malformed_json_body_maps_to_400_validation() throws Exception {
    String body = post("/api/v1/test/valid", "{ this is not json");
    JsonNode json = objectMapper.readTree(body);

    assertThat(json.get("status").asInt()).isEqualTo(400);
    assertThat(json.get("error_class").asString()).isEqualTo("validation");
    assertThat(json.get("retryable").asBoolean()).isFalse();
  }

  @Test
  void not_found_maps_to_404_and_is_permanent() throws Exception {
    String body = get("/api/v1/test/missing");
    JsonNode json = objectMapper.readTree(body);

    assertThat(json.get("status").asInt()).isEqualTo(404);
    assertThat(json.get("error_class").asString()).isEqualTo("not_found");
    assertThat(json.get("retryable").asBoolean()).isFalse();
  }

  @Test
  void conflict_maps_to_409_conflict() throws Exception {
    String body = get("/api/v1/test/conflict");
    JsonNode json = objectMapper.readTree(body);

    assertThat(json.get("status").asInt()).isEqualTo(409);
    assertThat(json.get("error_class").asString()).isEqualTo("conflict");
    assertThat(json.get("retryable").asBoolean()).isFalse();
    assertThat(json.get("detail").asString()).isEqualTo("resource already exists");
    assertThat(json.get("instance").asString()).isEqualTo("/api/v1/test/conflict");
  }

  @Test
  void unexpected_error_maps_to_500_without_leaking_the_message() throws Exception {
    String body = get("/api/v1/test/internal");
    JsonNode json = objectMapper.readTree(body);

    assertThat(json.get("status").asInt()).isEqualTo(500);
    assertThat(json.get("error_class").asString()).isEqualTo("internal");
    assertThat(json.get("detail").asString()).isEqualTo("The request is invalid");
    // The correlation id is the request's trace id once tracing is wired (S13-03) — a 32-hex
    // OTel trace id — or a fresh 36-char UUID when no trace context exists.
    assertThat(json.get("correlation_id").asString()).matches("([0-9a-f]{32}|[0-9a-f-]{36})");
    assertThat(body).doesNotContain("postgres");
    assertThat(body).doesNotContain("connection failed");
  }

  @Test
  void method_mismatch_maps_to_405_method_not_allowed_with_allow_header() throws Exception {
    // S16-02 follow-up (the WS4 live finding): a method mismatch on a known route used to fall
    // into the catch-all and render 500. It is a permanent 405 — the canonical
    // method_not_allowed class — rendered as the Problem Details envelope with an Allow header
    // listing the methods the matched route supports (RFC 9110 §15.5.6).
    ResponseEntity<String> response = getEntity("/api/v1/test/valid"); // GET on a POST-only route

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.METHOD_NOT_ALLOWED);
    assertThat(response.getHeaders().getContentType())
        .isEqualTo(MediaType.valueOf("application/problem+json"));
    assertThat(response.getHeaders().getAllow()).containsExactly(HttpMethod.POST);
    JsonNode json = objectMapper.readTree(response.getBody());
    assertThat(json.get("status").asInt()).isEqualTo(405);
    assertThat(json.get("error_class").asString()).isEqualTo("method_not_allowed");
    assertThat(json.get("retryable").asBoolean()).isFalse();
    assertThat(json.get("type").asString()).isEqualTo("about:blank");
    assertThat(json.get("instance").asString()).isEqualTo("/api/v1/test/valid");
  }

  /** POSTs {@code payload} to {@code path} as {@code application/json} and returns the raw body. */
  private String post(String path, String payload) {
    String url = baseUrl() + path;
    HttpHeaders headers = new HttpHeaders();
    headers.setContentType(MediaType.APPLICATION_JSON);
    HttpEntity<String> entity = new HttpEntity<>(payload, headers);
    try {
      return rest.postForObject(url, entity, String.class);
    } catch (HttpClientErrorException | HttpServerErrorException ex) {
      return ex.getResponseBodyAsString();
    }
  }

  /** GETs {@code path} and returns the raw response body for any status. */
  private String get(String path) {
    String url = baseUrl() + path;
    try {
      return rest.getForEntity(url, String.class).getBody();
    } catch (HttpClientErrorException | HttpServerErrorException ex) {
      return ex.getResponseBodyAsString();
    }
  }

  /**
   * GETs {@code path} and returns the full response (status, headers and body) for any status.
   * RestTemplate's default error handler throws on 4xx/5xx; the exception carries the response —
   * headers included — so a 405's {@code Allow} header is observable.
   */
  private ResponseEntity<String> getEntity(String path) {
    try {
      return rest.getForEntity(baseUrl() + path, String.class);
    } catch (HttpClientErrorException ex) {
      return ResponseEntity.status(ex.getStatusCode())
          .headers(ex.getResponseHeaders())
          .body(ex.getResponseBodyAsString());
    }
  }
}
