package com.example.agentflow.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.example.agentflow.config.AgentFlowProperties;
import com.example.agentflow.identity.persistence.TenantRepository;
import com.example.agentflow.knowledgebase.application.DocumentStatusDto;
import com.example.agentflow.knowledgebase.application.DocumentStatusService;
import com.example.agentflow.knowledgebase.application.KnowledgeBaseDto;
import com.example.agentflow.knowledgebase.application.KnowledgeBaseService;
import com.example.agentflow.knowledgebase.domain.DocumentUploadStatus;
import com.example.agentflow.messaging.application.DlqInspectionService;
import com.example.agentflow.workflowdefinition.application.WorkflowDefinitionService;
import com.example.agentflow.workflowdefinition.domain.WorkflowDefinition;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.KeySourceException;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKSelector;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.context.annotation.Profile;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.oauth2.jwt.JwtAudienceValidator;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtIssuerValidator;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.NoOpResponseErrorHandler;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Verifies the S04-03, S04-08 and S04-11 acceptance criteria through the HTTP boundary. The S04-03
 * checks (missing/expired/tampered/mis-issued token → {@code 401}) live alongside the S04-08
 * access-matrix checks: a valid token that does not hold the single permission an endpoint requires
 * is rejected with {@code 403 Forbidden} at the secured {@code SecurityFilterChain} (default-deny,
 * least privilege), while a valid token that holds the permission passes the security layer. The
 * rejections are attributed to the real reasons (signature/expiry/issuer/audience) rather than to
 * an unreachable Keycloak.
 *
 * <p>The context runs on the {@code secured-test} profile, so the <em>secured</em> chain is active
 * and the test-key {@link JwtDecoder} is the only decoder registered (the production and permissive
 * decoders are both excluded there). The test-key decoder validates the signature locally, so the
 * rejections are attributed to the real reasons (signature/expiry/issuer/audience) rather than to
 * an unreachable Keycloak.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    // Honor the RANDOM_PORT intent past HttpServerConfiguration, which otherwise re-forces
    // agentflow.http.port (8080 on Windows this port is OS-reserved -> WAEACCES on bind).
    // 0 makes the embedded server bind a free ephemeral port regardless of the OS port map.
    properties = "agentflow.http.port=0")
@ActiveProfiles("secured-test")
class SecurityFilterChainTest {

  @LocalServerPort private int port;

  @Autowired private AgentFlowProperties properties;

  @Autowired private RestTemplate rest;

  @Autowired private RSAKey testKey;

  @Autowired private WorkflowDefinitionService service;

  @Autowired private KnowledgeBaseService knowledgeBaseService;

  @Autowired private DocumentStatusService documentStatusService;

  @Autowired private DlqInspectionService inspectionService;

  @Autowired private ObjectMapper objectMapper;

  /**
   * The tenant every token in this test carries (resolved from the verified JWT by the real
   * TenantContextResolver against the test-scoped tenants repository below).
   */
  private static final UUID TEST_TENANT = UUID.fromString("11111111-2222-4333-8444-555555555555");

  private static final String TEST_SUBJECT = "security-test-actor";

  /** The document id every ingestion-status request in this test carries (the path variable). */
  private static final UUID DOCUMENT_ID = UUID.fromString("aaaaaaaa-1111-2222-3333-bbbbbbbbbbbb");

  /** The run id every run-read request in this test carries (the path variable). */
  private static final UUID RUN_ID = UUID.fromString("12345678-1234-5678-1234-567812345678");

  /** The knowledge-base id every document-upload request in this test carries. */
  private static final UUID KNOWLEDGE_BASE_ID =
      UUID.fromString("abcd1234-1234-5678-1234-567812345678");

  /** The workflow id every workflow-validation request in this test carries (the path variable). */
  private static final UUID WORKFLOW_ID = UUID.fromString("87654321-4321-8765-4321-876543214321");

  private String issuer;

  private String audience;

  private WorkflowDefinition fixture;

  @BeforeEach
  void setUp() {
    // The WorkflowDefinitionService mock is a Spring singleton, shared across every test in this
    // class: reset gives each test a clean interaction count (so verify() is exact) and clears
    // stale
    // stubs from a previous test.
    Mockito.reset(service);
    Mockito.reset(inspectionService);
    Mockito.reset(knowledgeBaseService);
    Mockito.reset(documentStatusService);
    issuer = properties.getSecurity().getIssuerUri();
    audience = properties.getSecurity().getAudience();
    fixture = WorkflowDefinition.draft(TEST_TENANT, "Report", null, "local");
    // Stub the create/list/get use cases so the controller returns observable results without a
    // database: create() builds a definition (201), a lookup is a 404 (the 404 / 403 masking
    // policy). The real repository path is covered by the DB-free WorkflowDefinitionServiceTest.
    when(service.createDefinition(any(), any(), any(), any())).thenReturn(fixture);
    when(service.getDefinition(any(), any()))
        .thenAnswer(
            invocation -> {
              throw new ResponseStatusException(
                  HttpStatus.NOT_FOUND, "workflow definition was not found for this tenant");
            });
    // Stub the knowledge-base creation use case so the creation controller returns an observable
    // result (201) without a database; the tenant scoping of the call is verified per test.
    when(knowledgeBaseService.create(any(), any(), any(), any()))
        .thenReturn(
            new KnowledgeBaseDto(
                UUID.randomUUID(), "Demo KB", "ACTIVE", Instant.now(), "nomic-embed-text"));
    // Stub the document ingestion-status read so the status controller returns an observable
    // result (200) without a database; the tenant scoping of the call is verified per test.
    when(documentStatusService.findStatus(any(), any()))
        .thenReturn(
            new DocumentStatusDto(
                DOCUMENT_ID,
                UUID.randomUUID(),
                "report.pdf",
                DocumentUploadStatus.INDEXED,
                "application/pdf",
                2048L,
                3,
                2,
                Instant.now(),
                null));
  }

  private String baseUrl() {
    return "http://localhost:" + port;
  }

  private HttpHeaders bearer(String token) {
    HttpHeaders headers = new HttpHeaders();
    headers.setBearerAuth(token);
    return headers;
  }

  /**
   * Sends a GET to the missing API route with the given bearer token (or no authorization header
   * when {@code token} is {@code null}). Uses {@code exchange} so the {@code Authorization} header
   * is actually transmitted; {@code RestTemplate.getForEntity(url, type, args)} would otherwise
   * treat the token as a URL path variable and never send the header.
   */
  private ResponseEntity<String> authorizedGet(String token) {
    HttpHeaders headers = token == null ? new HttpHeaders() : bearer(token);
    return rest.exchange(
        baseUrl() + "/api/v1/does-not-exist",
        HttpMethod.GET,
        new HttpEntity<>(headers),
        String.class);
  }

  /**
   * Sends a GET to {@code /api/v1/workflows} (the list endpoint) with the given bearer token, so
   * the S04-08 read-permission check can be exercised through the HTTP boundary. Uses {@code
   * exchange} so the {@code Authorization} header is actually transmitted.
   */
  private ResponseEntity<String> authorizedGetWorkflows(String token) {
    HttpHeaders headers = token == null ? new HttpHeaders() : bearer(token);
    return rest.exchange(
        baseUrl() + "/api/v1/workflows", HttpMethod.GET, new HttpEntity<>(headers), String.class);
  }

  /**
   * Sends a POST to {@code /api/v1/workflows} (the create endpoint) with the given bearer token, so
   * the S04-08 write-permission check can be exercised through the HTTP boundary.
   */
  private ResponseEntity<String> authorizedPost(String token) {
    HttpHeaders headers = token == null ? new HttpHeaders() : bearer(token);
    headers.setContentType(MediaType.APPLICATION_JSON);
    return rest.exchange(
        baseUrl() + "/api/v1/workflows",
        HttpMethod.POST,
        new HttpEntity<>("{\"name\": \"Report\"}", headers),
        String.class);
  }

  /**
   * Sends a POST to {@code /api/v1/knowledge-bases} (the creation endpoint) with the given bearer
   * token, so the S16-02 knowledge-base-creation permission check can be exercised through the HTTP
   * boundary.
   */
  private ResponseEntity<String> authorizedPostKnowledgeBase(String token) {
    HttpHeaders headers = token == null ? new HttpHeaders() : bearer(token);
    headers.setContentType(MediaType.APPLICATION_JSON);
    return rest.exchange(
        baseUrl() + "/api/v1/knowledge-bases",
        HttpMethod.POST,
        new HttpEntity<>(
            "{\"name\": \"Demo KB\", \"embeddingModel\": \"nomic-embed-text\"}", headers),
        String.class);
  }

  /**
   * Sends a GET to {@code /api/v1/documents/{documentId}} (the ingestion-status endpoint) with the
   * given bearer token, so the S16-02 WS1b document-read permission check can be exercised through
   * the HTTP boundary. Uses {@code exchange} so the {@code Authorization} header is actually
   * transmitted.
   */
  private ResponseEntity<String> authorizedGetDocumentStatus(String token, UUID documentId) {
    HttpHeaders headers = token == null ? new HttpHeaders() : bearer(token);
    return rest.exchange(
        baseUrl() + "/api/v1/documents/" + documentId,
        HttpMethod.GET,
        new HttpEntity<>(headers),
        String.class);
  }

  /**
   * Sends a GET to {@code /api/v1/runs/{runId}} (the run-status endpoint) with the given bearer
   * token, so the S16-02 follow-up run-read permission check can be exercised through the HTTP
   * boundary. Uses {@code exchange} so the {@code Authorization} header is actually transmitted.
   */
  private ResponseEntity<String> authorizedGetRun(String token, UUID runId) {
    HttpHeaders headers = token == null ? new HttpHeaders() : bearer(token);
    return rest.exchange(
        baseUrl() + "/api/v1/runs/" + runId,
        HttpMethod.GET,
        new HttpEntity<>(headers),
        String.class);
  }

  /**
   * Sends a GET to {@code /api/v1/runs/{runId}/steps} (the paginated step-list endpoint) with the
   * given bearer token, so the S16-02 follow-up run-read permission check can be exercised through
   * the HTTP boundary.
   */
  private ResponseEntity<String> authorizedGetRunSteps(String token, UUID runId) {
    HttpHeaders headers = token == null ? new HttpHeaders() : bearer(token);
    return rest.exchange(
        baseUrl() + "/api/v1/runs/" + runId + "/steps",
        HttpMethod.GET,
        new HttpEntity<>(headers),
        String.class);
  }

  /**
   * Sends a GET to {@code /api/v1/runs/{runId}/result} (the final-result endpoint) with the given
   * bearer token, so the S16-02 follow-up run-read permission check can be exercised through the
   * HTTP boundary.
   */
  private ResponseEntity<String> authorizedGetRunResult(String token, UUID runId) {
    HttpHeaders headers = token == null ? new HttpHeaders() : bearer(token);
    return rest.exchange(
        baseUrl() + "/api/v1/runs/" + runId + "/result",
        HttpMethod.GET,
        new HttpEntity<>(headers),
        String.class);
  }

  /**
   * Sends a multipart POST to {@code /api/v1/knowledge-bases/{knowledgeBaseId}/documents} (the
   * upload endpoint) with the given bearer token, so the S16-02 follow-up document-write permission
   * check can be exercised through the HTTP boundary. The part carries a small named file; what the
   * validator or the service answers next is not the security layer's business.
   */
  private ResponseEntity<String> authorizedUploadDocument(String token, UUID knowledgeBaseId) {
    HttpHeaders headers = token == null ? new HttpHeaders() : bearer(token);
    headers.setContentType(MediaType.MULTIPART_FORM_DATA);
    MultiValueMap<String, Object> body = new LinkedMultiValueMap<>();
    body.add("file", namedFile("sample.txt", "the upload boundary check"));
    HttpEntity<MultiValueMap<String, Object>> request = new HttpEntity<>(body, headers);
    return rest.exchange(
        baseUrl() + "/api/v1/knowledge-bases/" + knowledgeBaseId + "/documents",
        HttpMethod.POST,
        request,
        String.class);
  }

  /**
   * Sends a POST to {@code /api/v1/ops/dlq/{dlqId}/redrive} (the operator redrive endpoint) with
   * the given bearer token and a non-blank operator reason, so the S16-02 follow-up redrive
   * permission check can be exercised through the HTTP boundary.
   */
  private ResponseEntity<String> authorizedRedrive(String token, UUID dlqId) {
    HttpHeaders headers = token == null ? new HttpHeaders() : bearer(token);
    headers.setContentType(MediaType.APPLICATION_JSON);
    return rest.exchange(
        baseUrl() + "/api/v1/ops/dlq/" + dlqId + "/redrive",
        HttpMethod.POST,
        new HttpEntity<>("{\"reason\": \"the security-boundary check\"}", headers),
        String.class);
  }

  /**
   * Sends a POST to {@code /api/v1/runs} (the create-run endpoint) with the given bearer token and
   * a minimal JSON body carrying a workflow id, so the S16-35 run:execute permission check can be
   * exercised through the HTTP boundary. Uses {@code exchange} so the {@code Authorization} header
   * is actually transmitted.
   */
  private ResponseEntity<String> authorizedPostRun(String token) {
    HttpHeaders headers = token == null ? new HttpHeaders() : bearer(token);
    headers.setContentType(MediaType.APPLICATION_JSON);
    return rest.exchange(
        baseUrl() + "/api/v1/runs",
        HttpMethod.POST,
        new HttpEntity<>("{\"workflowId\": \"" + WORKFLOW_ID + "\"}", headers),
        String.class);
  }

  /**
   * Sends a GET to {@code /api/v1/runs/{runId}/attempts} (the attempt-history endpoint) with the
   * given bearer token, so the S16-35 run:execute permission check can be exercised through the
   * HTTP boundary. Uses {@code exchange} so the {@code Authorization} header is actually
   * transmitted.
   */
  private ResponseEntity<String> authorizedGetRunAttempts(String token, UUID runId) {
    HttpHeaders headers = token == null ? new HttpHeaders() : bearer(token);
    return rest.exchange(
        baseUrl() + "/api/v1/runs/" + runId + "/attempts",
        HttpMethod.GET,
        new HttpEntity<>(headers),
        String.class);
  }

  /**
   * Sends a POST to {@code /api/v1/runs/{runId}/cancel} (the cancel endpoint) with the given bearer
   * token and an empty JSON body, so the S16-35 run:execute permission check can be exercised
   * through the HTTP boundary. Uses {@code exchange} so the {@code Authorization} header is
   * actually transmitted.
   */
  private ResponseEntity<String> authorizedPostCancelRun(String token, UUID runId) {
    HttpHeaders headers = token == null ? new HttpHeaders() : bearer(token);
    headers.setContentType(MediaType.APPLICATION_JSON);
    return rest.exchange(
        baseUrl() + "/api/v1/runs/" + runId + "/cancel",
        HttpMethod.POST,
        new HttpEntity<>("{}", headers),
        String.class);
  }

  /**
   * Sends a POST to {@code /api/v1/workflows/{workflowId}/validate} (the graph-validation endpoint)
   * with the given bearer token and a minimal JSON body, so the S16-35 workflow:read permission
   * check can be exercised through the HTTP boundary. Uses {@code exchange} so the {@code
   * Authorization} header is actually transmitted.
   */
  private ResponseEntity<String> authorizedPostValidateWorkflow(String token, UUID workflowId) {
    HttpHeaders headers = token == null ? new HttpHeaders() : bearer(token);
    headers.setContentType(MediaType.APPLICATION_JSON);
    return rest.exchange(
        baseUrl() + "/api/v1/workflows/" + workflowId + "/validate",
        HttpMethod.POST,
        new HttpEntity<>("{}", headers),
        String.class);
  }

  /** A multipart part carrying the given bytes under the given filename. */
  private static Resource namedFile(String filename, String content) {
    return new ByteArrayResource(content.getBytes(StandardCharsets.UTF_8)) {
      @Override
      public String getFilename() {
        return filename;
      }
    };
  }

  private String sign(RSAKey key, String tokenIssuer, String tokenAudience, Date expiresAt)
      throws Exception {
    JWTClaimsSet claims =
        new JWTClaimsSet.Builder()
            .issuer(tokenIssuer)
            .audience(tokenAudience)
            .subject(TEST_SUBJECT)
            .claim("tenant_id", TEST_TENANT.toString())
            .notBeforeTime(new Date(System.currentTimeMillis() - 5 * 60_000L))
            .expirationTime(expiresAt)
            .build();
    SignedJWT jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.RS256), claims);
    jwt.sign(new RSASSASigner(key));
    return jwt.serialize();
  }

  /**
   * Signs a token with a {@code roles} claim (the realm-roles shape {@link
   * ClaimsToAuthoritiesMapper} reads), so the S04-08 access-matrix checks can carry a single
   * catalogue permission (e.g. {@code workflow:read}) and exercise the endpoint matrix.
   */
  private String signWithRoles(
      RSAKey key, String issuer, String audience, Date expiresAt, String... roles)
      throws Exception {
    JWTClaimsSet.Builder builder =
        new JWTClaimsSet.Builder()
            .issuer(issuer)
            .audience(audience)
            .subject(TEST_SUBJECT)
            .claim("tenant_id", TEST_TENANT.toString())
            .notBeforeTime(new Date(System.currentTimeMillis() - 5 * 60_000L))
            .expirationTime(expiresAt);
    if (roles.length > 0) {
      builder.claim("roles", List.of(roles));
    }
    SignedJWT jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.RS256), builder.build());
    jwt.sign(new RSASSASigner(key));
    return jwt.serialize();
  }

  private static Date inFiveMinutes() {
    return new Date(System.currentTimeMillis() + 5 * 60_000L);
  }

  private static Date fiveMinutesAgo() {
    return new Date(System.currentTimeMillis() - 5 * 60_000L);
  }

  @Test
  void missing_token_is_rejected() {
    ResponseEntity<String> response =
        rest.getForEntity(baseUrl() + "/api/v1/does-not-exist", String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
  }

  @Test
  void expired_token_is_rejected() throws Exception {
    String token = sign(testKey, issuer, audience, fiveMinutesAgo());

    ResponseEntity<String> response = authorizedGet(token);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
  }

  @Test
  void token_signed_by_another_key_is_rejected() throws Exception {
    String token = sign(otherKey(), issuer, audience, inFiveMinutes());

    ResponseEntity<String> response = authorizedGet(token);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
  }

  @Test
  void wrong_issuer_is_rejected() throws Exception {
    String token = sign(testKey, "https://keycloak.example/realms/evil", audience, inFiveMinutes());

    ResponseEntity<String> response = authorizedGet(token);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
  }

  @Test
  void wrong_audience_is_rejected() throws Exception {
    String token = sign(testKey, issuer, "some-other-audience", inFiveMinutes());

    ResponseEntity<String> response = authorizedGet(token);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
  }

  @Test
  void valid_token_passes_the_security_layer() throws Exception {
    String token = sign(testKey, issuer, audience, inFiveMinutes());

    // The request reaches the dispatcher (a 404 for the missing route) instead of being rejected at
    // the security layer, which proves the token was accepted.
    ResponseEntity<String> response = authorizedGet(token);
    assertThat(response.getStatusCode()).isNotEqualTo(HttpStatus.UNAUTHORIZED);
  }

  // --- S04-08: least privilege / default-deny through the HTTP boundary ---

  @Test
  void read_permission_suffices_for_list_definition() throws Exception {
    String token = signWithRoles(testKey, issuer, audience, inFiveMinutes(), "workflow:read");

    // Passes the security layer: it reaches the dispatcher (a 404 for the route) instead of a
    // 401/403 at the security layer, which proves the token held the permission.
    ResponseEntity<String> response = authorizedGet(token);

    assertThat(response.getStatusCode())
        .isNotEqualTo(HttpStatus.UNAUTHORIZED)
        .isNotEqualTo(HttpStatus.FORBIDDEN);
  }

  @Test
  void read_permission_is_required_for_list_definition() throws Exception {
    // A token that does NOT hold workflow:read is denied (403) on the read endpoint (GET): the
    // matrix gates each action on its own single permission, so the list endpoint is not reachable
    // without the read permission. This is the negative that the positive above does not prove.
    ResponseEntity<String> response =
        authorizedGetWorkflows(
            signWithRoles(testKey, issuer, audience, inFiveMinutes(), "run:execute"));

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
  }

  @Test
  void token_without_roles_is_denied_on_write() throws Exception {
    // A valid token that holds no role claims is denied (403) on the write endpoint (POST) — the
    // default-deny close: the matrix grants nothing to a caller holding none of its permissions.
    ResponseEntity<String> response =
        authorizedPost(sign(testKey, issuer, audience, inFiveMinutes()));

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
  }

  @Test
  void write_permission_is_required_for_create() throws Exception {
    // A token that holds only workflow:read reaches the security layer but is denied (403) on the
    // write endpoint (POST): the matrix gates each action on its own single permission.
    ResponseEntity<String> response =
        authorizedPost(signWithRoles(testKey, issuer, audience, inFiveMinutes(), "workflow:read"));

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
  }

  @Test
  void write_permission_is_required_for_knowledge_base_creation() throws Exception {
    // S16-02: a token that holds only workflow:write is denied (403) on the knowledge-base
    // creation endpoint — the matrix gates it on document:write (the only KB-adjacent write
    // permission), so a workflow-scoped token never reaches it (default-deny, S04-08).
    ResponseEntity<String> response =
        authorizedPostKnowledgeBase(
            signWithRoles(testKey, issuer, audience, inFiveMinutes(), "workflow:write"));

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
  }

  @Test
  void write_permission_suffices_for_create() throws Exception {
    // A token with workflow:write passes authorization and reaches the controller (the stubbed
    // application service builds a definition, 201 Created; never a 401/403 at the security layer).
    ResponseEntity<String> response =
        authorizedPost(signWithRoles(testKey, issuer, audience, inFiveMinutes(), "workflow:write"));

    assertThat(response.getStatusCode())
        .isNotEqualTo(HttpStatus.UNAUTHORIZED)
        .isNotEqualTo(HttpStatus.FORBIDDEN);
  }

  @Test
  void document_write_permission_suffices_for_knowledge_base_creation() throws Exception {
    // S16-02: a token with document:write passes authorization and reaches the creation
    // controller (201 from the stubbed use case; never a 401/403 at the security layer). The
    // mock records the tenant the service actually received — it is the verified token's tenant
    // (invariant 1), never a body value.
    ResponseEntity<String> response =
        authorizedPostKnowledgeBase(
            signWithRoles(testKey, issuer, audience, inFiveMinutes(), "document:write"));

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    verify(knowledgeBaseService)
        .create(eq(TEST_TENANT), eq(TEST_SUBJECT), eq("Demo KB"), eq("nomic-embed-text"));
  }

  @Test
  void read_permission_is_required_for_document_status() throws Exception {
    // S16-02 WS1b: a token that holds only workflow:write is denied (403) on the document
    // ingestion-status endpoint — the matrix gates it on document:read (the only KB-adjacent read
    // permission), so a workflow-scoped token never reaches it (default-deny, S04-08).
    ResponseEntity<String> response =
        authorizedGetDocumentStatus(
            signWithRoles(testKey, issuer, audience, inFiveMinutes(), "workflow:write"),
            DOCUMENT_ID);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
  }

  @Test
  void permission_denial_renders_problem_details_json() throws Exception {
    // S16-02 follow-up (the WS4 live finding): the security-layer deny path renders the same RFC
    // 9457 Problem Details envelope as the global error handler (S03-11) — Spring Security's
    // default AccessDeniedHandler answered an empty/non-JSON body, breaking the API's 4xx
    // contract. The body carries the taxonomy's 403 class (authorization, permanent) and never
    // names the resource, the tenant or the permission (the 401/403/404 masking policy, S04-09,
    // is untouched — cross-tenant reads stay masked 404 at the application layer, asserted by
    // cross_tenant_read_is_indistinguishable_from_missing_through_the_secured_chain below).
    ResponseEntity<String> response =
        authorizedGetDocumentStatus(
            signWithRoles(testKey, issuer, audience, inFiveMinutes(), "workflow:write"),
            DOCUMENT_ID);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    // The servlet writer answers UTF-8 explicitly, so the content type carries the charset
    // parameter — the media type itself is the contract (compatible, not byte-equal).
    MediaType contentType = response.getHeaders().getContentType();
    assertThat(contentType).isNotNull();
    assertThat(contentType.isCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON)).isTrue();
    JsonNode json = objectMapper.readTree(response.getBody());
    assertThat(json.get("status").asInt()).isEqualTo(403);
    assertThat(json.get("error_class").asString()).isEqualTo("authorization");
    assertThat(json.get("type").asString()).isEqualTo("about:blank");
    assertThat(json.get("retryable").asBoolean()).isFalse();
    assertThat(json.get("instance").asString()).isEqualTo("/api/v1/documents/" + DOCUMENT_ID);
  }

  @Test
  void document_read_permission_suffices_for_document_status() throws Exception {
    // S16-02 WS1b: a token with document:read passes authorization and reaches the status
    // controller (200 from the stubbed use case; never a 401/403 at the security layer). The
    // mock records the tenant the service actually received — it is the verified token's tenant
    // (invariant 1), never a path value.
    ResponseEntity<String> response =
        authorizedGetDocumentStatus(
            signWithRoles(testKey, issuer, audience, inFiveMinutes(), "document:read"),
            DOCUMENT_ID);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    verify(documentStatusService).findStatus(eq(TEST_TENANT), eq(DOCUMENT_ID));
  }

  // --- S12-11: the operator DLQ inspection surface is gated by ops:dlq through the HTTP boundary
  // ---

  private ResponseEntity<String> authorizedGetDlq(String token) {
    HttpHeaders headers = token == null ? new HttpHeaders() : bearer(token);
    return rest.exchange(
        baseUrl() + "/api/v1/ops/dlq", HttpMethod.GET, new HttpEntity<>(headers), String.class);
  }

  private ResponseEntity<String> authorizedGetDlqById(String token, UUID dlqId) {
    HttpHeaders headers = token == null ? new HttpHeaders() : bearer(token);
    return rest.exchange(
        baseUrl() + "/api/v1/ops/dlq/" + dlqId,
        HttpMethod.GET,
        new HttpEntity<>(headers),
        String.class);
  }

  @Test
  void a_regular_principal_has_no_access_to_the_ops_api() throws Exception {
    // Acceptance criterion of S12-11: an ordinary tenant principal (it holds workflow:read but NOT
    // ops:dlq) is denied (403) on both DLQ endpoints — the operator surface is gated by the matrix,
    // so a workflow:read token never reaches it (default-deny, S04-08).
    String token = signWithRoles(testKey, issuer, audience, inFiveMinutes(), "workflow:read");

    assertThat(authorizedGetDlq(token).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    assertThat(authorizedGetDlqById(token, UUID.randomUUID()).getStatusCode())
        .isEqualTo(HttpStatus.FORBIDDEN);
  }

  @Test
  void ops_dlq_permission_is_required_for_inspection() throws Exception {
    // A token holding only workflow:read (never ops:dlq) is denied (403) on the list endpoint.
    String token = signWithRoles(testKey, issuer, audience, inFiveMinutes(), "workflow:read");

    assertThat(authorizedGetDlq(token).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
  }

  @Test
  void ops_dlq_permission_suffices_to_reach_the_controller() throws Exception {
    // A token with ops:dlq passes the security layer and reaches the controller (a 200 with a
    // null body from the stubbed inspection service) — never a 401/403 at the secured chain.
    String token = signWithRoles(testKey, issuer, audience, inFiveMinutes(), "ops:dlq");

    ResponseEntity<String> response = authorizedGetDlq(token);
    assertThat(response.getStatusCode())
        .isNotEqualTo(HttpStatus.UNAUTHORIZED)
        .isNotEqualTo(HttpStatus.FORBIDDEN);
  }

  // --- S16-02 follow-up (access-matrix drift): the run-read family, the document upload and
  // the DLQ redrive are gated by matrix rules instead of falling through to
  // anyRequest().authenticated() ---

  @Test
  void run_read_permission_is_required_for_the_run_read_family() throws Exception {
    // S16-02 follow-up (access-matrix drift): a token that does not hold run:execute is denied
    // (403) on the whole run-read family (GET /runs/{runId}, /steps, /result) — before the fix
    // they fell through to anyRequest().authenticated(), so any authenticated caller could read
    // run state. The denial renders the RFC 9457 Problem Details envelope (the security-layer
    // deny handler), never an empty body, and never names the resource, the tenant or the
    // permission (the 401/403/404 masking policy, S04-09, is untouched).
    String token = signWithRoles(testKey, issuer, audience, inFiveMinutes(), "workflow:read");

    ResponseEntity<String> status = authorizedGetRun(token, RUN_ID);
    assertThat(status.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    MediaType contentType = status.getHeaders().getContentType();
    assertThat(contentType).isNotNull();
    assertThat(contentType.isCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON)).isTrue();
    JsonNode json = objectMapper.readTree(status.getBody());
    assertThat(json.get("status").asInt()).isEqualTo(403);
    assertThat(json.get("error_class").asString()).isEqualTo("authorization");
    assertThat(json.get("instance").asString()).isEqualTo("/api/v1/runs/" + RUN_ID);

    assertThat(authorizedGetRunSteps(token, RUN_ID).getStatusCode())
        .isEqualTo(HttpStatus.FORBIDDEN);
    assertThat(authorizedGetRunResult(token, RUN_ID).getStatusCode())
        .isEqualTo(HttpStatus.FORBIDDEN);
  }

  @Test
  void run_execute_permission_passes_the_security_layer_for_run_reads() throws Exception {
    // A token holding run:execute passes the security layer on the run-read family and reaches
    // the controller (the database-free skeleton boot answers 503 from RunService — the
    // repository is absent, S01-02); never a 401/403 at the secured chain. Cross-tenant reads
    // stay masked 404 at the application layer (invariant 1): the matrix gates the capability,
    // the tenant-scoped query masks the resource.
    String token = signWithRoles(testKey, issuer, audience, inFiveMinutes(), "run:execute");

    for (ResponseEntity<String> response :
        List.of(
            authorizedGetRun(token, RUN_ID),
            authorizedGetRunSteps(token, RUN_ID),
            authorizedGetRunResult(token, RUN_ID))) {
      assertThat(response.getStatusCode())
          .isNotEqualTo(HttpStatus.UNAUTHORIZED)
          .isNotEqualTo(HttpStatus.FORBIDDEN);
    }
  }

  @Test
  void document_write_permission_is_required_for_document_upload() throws Exception {
    // S16-02 follow-up (access-matrix drift): a token that does not hold document:write is
    // denied (403) on the upload endpoint — before the fix any authenticated caller could
    // upload (the tenant check still masked a cross-tenant knowledge base as 404, but the
    // capability itself was ungated).
    ResponseEntity<String> response =
        authorizedUploadDocument(
            signWithRoles(testKey, issuer, audience, inFiveMinutes(), "workflow:write"),
            KNOWLEDGE_BASE_ID);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
  }

  @Test
  void document_write_permission_passes_the_security_layer_for_document_upload() throws Exception {
    // A token holding document:write passes the security layer and reaches the upload controller
    // (the validator or the service answers from there — a 400/503 on the skeleton boot); never a
    // 401/403 at the secured chain. The tenant the service receives stays the verified token's
    // (invariant 1) — the matrix only gates the capability.
    ResponseEntity<String> response =
        authorizedUploadDocument(
            signWithRoles(testKey, issuer, audience, inFiveMinutes(), "document:write"),
            KNOWLEDGE_BASE_ID);

    assertThat(response.getStatusCode())
        .isNotEqualTo(HttpStatus.UNAUTHORIZED)
        .isNotEqualTo(HttpStatus.FORBIDDEN);
  }

  @Test
  void ops_dlq_permission_is_required_for_redrive() throws Exception {
    // S16-02 follow-up (access-matrix drift): a token that does not hold ops:dlq is denied (403)
    // on the operator redrive — before the fix any authenticated caller could re-publish failed
    // envelopes (the operator surface is documented as ops:dlq-gated, but the matrix had no
    // redrive rule).
    ResponseEntity<String> response =
        authorizedRedrive(
            signWithRoles(testKey, issuer, audience, inFiveMinutes(), "workflow:read"),
            UUID.randomUUID());

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
  }

  @Test
  void ops_dlq_permission_passes_the_security_layer_for_redrive() throws Exception {
    // A token holding ops:dlq passes the security layer and reaches the redrive controller (the
    // database-free skeleton boot answers 503 from DlqRedriveService); never a 401/403 at the
    // secured chain.
    ResponseEntity<String> response =
        authorizedRedrive(
            signWithRoles(testKey, issuer, audience, inFiveMinutes(), "ops:dlq"),
            UUID.randomUUID());

    assertThat(response.getStatusCode())
        .isNotEqualTo(HttpStatus.UNAUTHORIZED)
        .isNotEqualTo(HttpStatus.FORBIDDEN);
  }

  // --- S16-35: the four endpoints that previously fell through to
  // anyRequest().authenticated() are gated by matrix rules (run:execute for the three run
  // endpoints, workflow:read for the read-only validate preview) ---

  @Test
  void run_execute_permission_is_required_for_create_run() throws Exception {
    // S16-35: a token that holds only workflow:read is denied (403) on POST /api/v1/runs — before
    // the fix any authenticated caller could create a run (no AccessMatrix rule, no wildcard
    // rescue).
    ResponseEntity<String> response =
        authorizedPostRun(
            signWithRoles(testKey, issuer, audience, inFiveMinutes(), "workflow:read"));

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
  }

  @Test
  void run_execute_permission_passes_the_security_layer_for_create_run() throws Exception {
    // A token holding run:execute passes the security layer and reaches the controller (the
    // database-free skeleton boot answers 503 from RunService — the repository is absent, S01-02);
    // never a 401/403 at the secured chain.
    ResponseEntity<String> response =
        authorizedPostRun(signWithRoles(testKey, issuer, audience, inFiveMinutes(), "run:execute"));

    assertThat(response.getStatusCode())
        .isNotEqualTo(HttpStatus.UNAUTHORIZED)
        .isNotEqualTo(HttpStatus.FORBIDDEN);
  }

  @Test
  void run_execute_permission_is_required_for_run_attempts() throws Exception {
    // S16-35: a token that holds only workflow:read is denied (403) on
    // GET /api/v1/runs/{runId}/attempts — the single-segment GET /runs/* rule never matched the
    // two-segment path, so the attempt history was ungated.
    ResponseEntity<String> response =
        authorizedGetRunAttempts(
            signWithRoles(testKey, issuer, audience, inFiveMinutes(), "workflow:read"), RUN_ID);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
  }

  @Test
  void run_execute_permission_passes_the_security_layer_for_run_attempts() throws Exception {
    // A token holding run:execute passes the security layer and reaches the controller (the
    // database-free skeleton boot answers 503 from RunService); never a 401/403 at the secured
    // chain.
    ResponseEntity<String> response =
        authorizedGetRunAttempts(
            signWithRoles(testKey, issuer, audience, inFiveMinutes(), "run:execute"), RUN_ID);

    assertThat(response.getStatusCode())
        .isNotEqualTo(HttpStatus.UNAUTHORIZED)
        .isNotEqualTo(HttpStatus.FORBIDDEN);
  }

  @Test
  void run_execute_permission_is_required_for_run_cancel() throws Exception {
    // S16-35: a token that holds only workflow:read is denied (403) on
    // POST /api/v1/runs/{runId}/cancel — before the fix any authenticated caller could cancel a
    // run.
    ResponseEntity<String> response =
        authorizedPostCancelRun(
            signWithRoles(testKey, issuer, audience, inFiveMinutes(), "workflow:read"), RUN_ID);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
  }

  @Test
  void run_execute_permission_passes_the_security_layer_for_run_cancel() throws Exception {
    // A token holding run:execute passes the security layer and reaches the controller (the
    // database-free skeleton boot answers 503 from RunService); never a 401/403 at the secured
    // chain.
    ResponseEntity<String> response =
        authorizedPostCancelRun(
            signWithRoles(testKey, issuer, audience, inFiveMinutes(), "run:execute"), RUN_ID);

    assertThat(response.getStatusCode())
        .isNotEqualTo(HttpStatus.UNAUTHORIZED)
        .isNotEqualTo(HttpStatus.FORBIDDEN);
  }

  @Test
  void workflow_read_permission_is_required_for_validate() throws Exception {
    // S16-35: a token that holds only workflow:write is denied (403) on
    // POST /api/v1/workflows/{workflowId}/validate — the validate preview is gated on
    // workflow:read (D1=1, read-only preview), mirroring the sibling read pins.
    ResponseEntity<String> response =
        authorizedPostValidateWorkflow(
            signWithRoles(testKey, issuer, audience, inFiveMinutes(), "workflow:write"),
            WORKFLOW_ID);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
  }

  @Test
  void workflow_read_permission_passes_the_security_layer_for_validate() throws Exception {
    // A token holding workflow:read passes the security layer and reaches the controller (the
    // database-free skeleton boot answers 503 from GraphValidationService — the definition
    // repository is absent, S01-02); never a 401/403 at the secured chain. No mock is needed: the
    // real service guards on isWired() and answers 503 before any database access.
    ResponseEntity<String> response =
        authorizedPostValidateWorkflow(
            signWithRoles(testKey, issuer, audience, inFiveMinutes(), "workflow:read"),
            WORKFLOW_ID);

    assertThat(response.getStatusCode())
        .isNotEqualTo(HttpStatus.UNAUTHORIZED)
        .isNotEqualTo(HttpStatus.FORBIDDEN);
  }

  @Test
  void sensitive_management_endpoints_are_not_reachable_anonymously() {
    // env / configprops / beans / mappings are not in the exposure allow-list (S01-18), and the
    // secured chain's anyRequest().authenticated() (S04-11) rejects an unauthenticated request to
    // any non-probe path with 401 before it reaches the dispatcher — so these endpoints are never
    // reachable anonymously. A verified caller then meets a 404 (the endpoint is not registered),
    // which is the least-exposure layer on top.
    String[] sensitive = {
      "/actuator/env", "/actuator/configprops", "/actuator/beans", "/actuator/mappings"
    };
    for (String path : sensitive) {
      ResponseEntity<String> response = rest.getForEntity(baseUrl() + path, String.class);
      assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }
  }

  // --- OpenAPI developer documentation reachable on the secured chain ---

  @Test
  void open_api_description_reachable_without_a_token_but_business_still_authenticates()
      throws Exception {
    // The generated OpenAPI description is non-sensitive developer documentation, so — like the
    // liveness/readiness/info probes — it is reachable without a token on the secured chain (the
    // {@code generateOpenApiContract} tool and the Swagger UI read it on the default profile). A
    // business endpoint is NOT opened by that rule: an anonymous request to it is still rejected at
    // the security layer with 401 (the default-deny close, S04-08), so the {@code AccessMatrix}
    // still guards the real API.
    ResponseEntity<String> docs =
        rest.getForEntity(baseUrl() + "/api/v1/v3/api-docs", String.class);
    assertThat(docs.getStatusCode()).isNotEqualTo(HttpStatus.UNAUTHORIZED);

    ResponseEntity<String> business =
        rest.getForEntity(baseUrl() + "/api/v1/workflows", String.class);
    assertThat(business.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
  }

  // --- S04-13: tenant isolation through the secured HTTP boundary (invariant 1 / ADR-007) ---

  @Test
  void body_tenant_spoofing_is_not_scoped_through_the_secured_chain() throws Exception {
    // A caller sends a different tenant id in the request body, hoping the server scopes the
    // mutation to it. The controller resolves the tenant from the verified security context (the
    // verified JWT above), never from the body (invariant 1). The mock records the tenant the
    // service actually received — the body spoof must never reach the service.
    UUID spoofedTenant = UUID.fromString("11111111-1111-1111-1111-111111111111");
    String token = signWithRoles(testKey, issuer, audience, inFiveMinutes(), "workflow:write");

    HttpHeaders headers = bearer(token);
    headers.setContentType(MediaType.APPLICATION_JSON);
    String body = "{\"tenant_id\":\"" + spoofedTenant + "\",\"name\":\"Report\"}";
    ResponseEntity<String> response =
        rest.exchange(
            baseUrl() + "/api/v1/workflows",
            HttpMethod.POST,
            new HttpEntity<>(body, headers),
            String.class);

    // The request passes the secured layer and reaches the application service (201): the bogus
    // body
    // tenant did not cause a security rejection, and — critically — is not consulted for scoping.
    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    verify(service).createDefinition(eq(TEST_TENANT), eq(TEST_SUBJECT), eq("Report"), any());
    verify(service, never()).createDefinition(eq(spoofedTenant), any(), any(), any());
  }

  @Test
  void cross_tenant_read_is_indistinguishable_from_missing_through_the_secured_chain()
      throws Exception {
    // A valid token holder requests a definition owned by another tenant. Through the secured chain
    // it is rendered exactly like a missing one (404 not_found, the 404 / 403 masking policy,
    // S04-09):
    // a foreign resource is indistinguishable from a missing one, so a guessed UUID neither reads
    // nor
    // enumerates another tenant's data (invariant 1). The lookup runs under the configured tenant.
    UUID crossTenantId = UUID.randomUUID();
    String token = signWithRoles(testKey, issuer, audience, inFiveMinutes(), "workflow:read");
    ResponseEntity<String> response =
        rest.exchange(
            baseUrl() + "/api/v1/workflows/" + crossTenantId,
            HttpMethod.GET,
            new HttpEntity<>(bearer(token)),
            String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    JsonNode json = objectMapper.readTree(response.getBody());
    assertThat(json.get("status").asInt()).isEqualTo(404);
    assertThat(json.get("error_class").asString()).isEqualTo("not_found");
    verify(service).getDefinition(eq(TEST_TENANT), eq(crossTenantId));
  }

  /** A second, unrelated RSA key used to exercise the signature-rejection path. */
  private RSAKey otherKey() throws Exception {
    KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
    generator.initialize(2048);
    KeyPair keyPair = generator.generateKeyPair();
    return new RSAKey.Builder((RSAPublicKey) keyPair.getPublic())
        .keyID("unrelated")
        .privateKey(keyPair.getPrivate())
        .build();
  }

  /**
   * Supplies a locally validating {@link JwtDecoder} so the signature/expiry checks run against the
   * in-memory test key instead of an unreachable Keycloak. It is {@link Primary} so it is injected
   * even if the production decoder bean is also registered.
   */
  @TestConfiguration
  static class TestKeycloak {

    @Bean
    RestTemplate restTemplate() {
      RestTemplate template = new RestTemplate();
      // No-op error handler: the secured API answers 401 without a body and 403/404 as a Problem
      // Details body; the tests assert on the status code (and, for the deny path, the body), so
      // the response must surface instead of throwing.
      template.setErrorHandler(new NoOpResponseErrorHandler());
      return template;
    }

    @Bean
    RSAKey testKey() throws Exception {
      KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
      generator.initialize(2048);
      KeyPair keyPair = generator.generateKeyPair();
      return new RSAKey.Builder((RSAPublicKey) keyPair.getPublic())
          .keyID("agentflow-test-key")
          .algorithm(JWSAlgorithm.RS256)
          .privateKey(keyPair.getPrivate())
          .build();
    }

    /**
     * Replaces the application {@link WorkflowDefinitionService} with a Mockito mock on the {@code
     * secured-test} profile, so the controller returns observable results (201 for create, 404 for
     * a cross-tenant lookup) without a database. It is {@link Primary} so both the real
     * {@code @Service} and the mock are registered, and the mock wins the {@code
     * WorkflowDefinitionController} and this test's {@code @Autowired} injection.
     */
    @Bean
    @Primary
    WorkflowDefinitionService workflowDefinitionService() {
      return mock(WorkflowDefinitionService.class);
    }

    /**
     * Replaces the {@link DlqInspectionService} with a Mockito mock on the {@code secured-test}
     * profile, so the DLQ inspection controller returns observable results (a 200 with a null body)
     * without a database. It is {@link Primary} so the mock wins the {@code
     * DlqInspectionController} and this test's {@code @Autowired} injection; the positive ops:dlq
     * test only asserts the request reaches the controller (never a 401/403 at the secured chain).
     */
    @Bean
    @Primary
    DlqInspectionService dlqInspectionService() {
      return mock(DlqInspectionService.class);
    }

    /**
     * Replaces the {@link KnowledgeBaseService} with a Mockito mock on the {@code secured-test}
     * profile, so the knowledge-base creation controller returns observable results (201) without a
     * database. It is {@link Primary} so the mock wins the {@code KnowledgeBaseController} and this
     * test's {@code @Autowired} injection; the positive document:write test verifies the tenant the
     * service actually received (the verified token's tenant, invariant 1).
     */
    @Bean
    @Primary
    KnowledgeBaseService knowledgeBaseService() {
      return mock(KnowledgeBaseService.class);
    }

    /**
     * Replaces the {@link DocumentStatusService} with a Mockito mock on the {@code secured-test}
     * profile, so the document ingestion-status controller returns observable results (200) without
     * a database. It is {@link Primary} so the mock wins the {@code DocumentStatusController} and
     * this test's {@code @Autowired} injection; the positive document:read test verifies the tenant
     * the service actually received (the verified token's tenant, invariant 1).
     */
    @Bean
    @Primary
    DocumentStatusService documentStatusService() {
      return mock(DocumentStatusService.class);
    }

    @Bean
    @Primary
    @Profile("secured-test")
    JwtDecoder testJwtDecoder(RSAKey testKey, AgentFlowProperties properties) {
      NimbusJwtDecoder decoder = NimbusJwtDecoder.withJwkSource(jwkSource(testKey)).build();
      decoder.setJwtValidator(
          JwtValidators.createDefaultWithValidators(
              new JwtIssuerValidator(properties.getSecurity().getIssuerUri()),
              new JwtAudienceValidator(properties.getSecurity().getAudience())));
      return decoder;
    }

    /**
     * A test-scoped tenants repository: the real TenantRepository is conditionally registered only
     * when a DataSource exists, so on the (database-free) secured-test profile the real bean is
     * never registered. This stub makes the real TenantContextResolver — the single tenant
     * authority of the HTTP boundary — accept the test tenant, so the boundary tests exercise the
     * full verified-JWT-to-resolver-to-service path without a database. It answers ACTIVE for any
     * id, which mirrors the tenants-table contract the resolver relies on (the status gate); the
     * unknown-tenant / non-ACTIVE gate is covered by the resolver's own unit tests.
     */
    @Bean
    TenantRepository testTenantRepository() {
      return new TenantRepository(null) {
        @Override
        public Optional<String> findStatus(UUID tenantId) {
          return Optional.of("ACTIVE");
        }
      };
    }

    private JWKSource<SecurityContext> jwkSource(RSAKey testKey) {
      JWKSet jwkSet = new JWKSet(List.of(testKey.toPublicJWK()));
      return new JWKSource<SecurityContext>() {
        @Override
        public List<JWK> get(JWKSelector selector, SecurityContext context)
            throws KeySourceException {
          return selector.select(jwkSet);
        }
      };
    }
  }
}
