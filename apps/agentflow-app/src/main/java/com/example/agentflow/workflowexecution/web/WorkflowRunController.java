package com.example.agentflow.workflowexecution.web;

import com.example.agentflow.common.Fingerprint;
import com.example.agentflow.common.ProblemDetails;
import com.example.agentflow.common.rate_limit.VerifiedTenantScope;
import com.example.agentflow.identity.application.TenantContext;
import com.example.agentflow.identity.application.TenantContextResolver;
import com.example.agentflow.workflowexecution.application.AttemptRecord;
import com.example.agentflow.workflowexecution.application.CreateRunRequest;
import com.example.agentflow.workflowexecution.application.RunDto;
import com.example.agentflow.workflowexecution.application.RunResultDto;
import com.example.agentflow.workflowexecution.application.RunService;
import com.example.agentflow.workflowexecution.application.StepPageDto;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

/**
 * Create-run endpoint (`POST /api/v1/runs`, S06-05 / S06-06).
 *
 * <p>Returns {@code 202 Accepted} with the created {@link RunDto} &mdash; a workflow is
 * <em>starting</em>, not yet complete, so it is not a {@code 201 Created} (invariant 11). The run
 * is pinned to the tenant's active version, created and its outbox event appended by {@link
 * RunService#createRun} in one transaction, and answered idempotently under the client {@code
 * Idempotency-Key}.
 *
 * <p><b>Idempotency-Key (S06-06).</b> The key is resolved from the {@code Idempotency-Key} request
 * header when present (the HTTP idempotency-key convention), otherwise from the request body's
 * {@code idempotencyKey} (the {@link CreateRunRequest} contract). A repeat with the <em>same</em>
 * payload under that key returns the original run; a repeat with a <em>different</em> payload under
 * the same key is a {@code 409 conflict} (see {@link RunService#createRun}); neither is a silent
 * overwrite. The request fingerprint is the lowercase-hex SHA-256 of the request payload, stored
 * opaque alongside the run and never used as an authorization source (invariant 8).
 *
 * <p>The {@code tenantId} is resolved from the verified security context on every request
 * (invariant 1) — per request it comes from the <b>one</b> {@code TenantContextResolver}, except on
 * the throttled create path where the tenant the rate-limit interceptor already gated for the same
 * request is reused (S14-15, via the request attribute). The tenant is never read from the request
 * body, headers or configuration.
 */
@RestController
@RequestMapping("/api/v1/runs")
public class WorkflowRunController {

  private final RunService runService;
  private final ObjectMapper objectMapper;
  private final TenantContextResolver tenantContextResolver;

  public WorkflowRunController(RunService runService, TenantContextResolver tenantContextResolver) {
    this.runService = runService;
    this.objectMapper = new ObjectMapper();
    this.tenantContextResolver = tenantContextResolver;
  }

  /**
   * Resolves the verified tenant of the current request (invariant 1). Called per request inside
   * every handler — the tenant is resolved on every invocation, never cached, never defaulted.
   */
  private TenantContext tenant() {
    return tenantContextResolver.resolveFromAuthentication(
        SecurityContextHolder.getContext().getAuthentication());
  }

  /**
   * Resolves the verified tenant for the throttled {@code POST /api/v1/runs} path. The tenant the
   * {@code RateLimitInterceptor} already gated for this same request is reused via the request
   * attribute (S14-15): the endpoint and the interceptor run in the same request, so the controller
   * never needs a second, identical tenant-status read. A request the interceptor did not throttle
   * (no verified tenant, or a non-throttled path) leaves the attribute absent and falls back to the
   * resolver, exactly as this controller has always done — the tenant authority stays the one
   * {@link TenantContextResolver}.
   */
  private TenantContext tenant(HttpServletRequest request) {
    UUID stashed = VerifiedTenantScope.of(request);
    if (stashed != null) {
      return new TenantContext(stashed, actor());
    }
    return tenant();
  }

  /**
   * The verified actor of the current request's security context: the {@code sub} of the verified
   * {@link Jwt}. Never the token itself.
   */
  private static String actor() {
    Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
    if (authentication != null && authentication.getPrincipal() instanceof Jwt jwt) {
      return jwt.getSubject();
    }
    return null;
  }

  /**
   * Start a run, idempotently under the {@code Idempotency-Key}.
   *
   * <p>Returns {@code 202 Accepted} with the created (or replayed) {@link RunDto}, or:
   *
   * <ul>
   *   <li>{@code 400 bad_request} when the body is not the {@code workflowId}-carrying JSON the
   *       {@link CreateRunRequest} contract expects or when the {@code Idempotency-Key} header is
   *       present but not a UUID (the tenant id comes from configuration, never here);
   *   <li>{@code 404 not_found} when the workflow has no active version owned by the tenant;
   *   <li>{@code 409 conflict} when a reused {@code Idempotency-Key} carries a different request
   *       payload;
   *   <li>{@code 429 rate_limited} when the {@code (tenant, principal)} exceeds the per-group API
   *       rate limit (S04-16);
   *   <li>{@code 503 unavailable} when no database is configured.
   * </ul>
   *
   * @param idempotencyKey the client idempotency key, or absent for an unkeyed create
   * @param rawBody the raw create-run payload JSON (fingerprinted as-is, so a retried request with
   *     the same bytes is recognized as the same payload)
   * @return {@code 202 Accepted} with the run ({@code QUEUED}, {@code attempt 1}, pinned to the
   *     active version); on a keyed replay the original run is returned
   */
  @Operation(
      summary = "Start a workflow run (idempotent under Idempotency-Key)",
      description =
          "Starts a run pinned to the tenant's active version and returns it in status "
              + "QUEUED (202 Accepted — the workflow is starting, not complete, invariant 11). "
              + "Idempotent under Idempotency-Key (S06-06): a repeat with the same payload "
              + "returns the original run; a repeat with a different payload under the same "
              + "key is a 409 conflict; neither is a silent overwrite.")
  @ApiResponse(
      responseCode = "202",
      description =
          "the run started, or the original run replayed when the key matches the payload")
  @ApiResponse(
      responseCode = "400",
      description =
          "the body is not the workflowId-carrying JSON the contract expects, or the "
              + "Idempotency-Key header is not a UUID",
      content =
          @Content(
              mediaType = "application/problem+json",
              schema = @Schema(implementation = ProblemDetails.class)))
  @ApiResponse(
      responseCode = "409",
      description = "a reused Idempotency-Key carries a different request payload",
      content =
          @Content(
              mediaType = "application/problem+json",
              schema = @Schema(implementation = ProblemDetails.class)))
  @ApiResponse(
      responseCode = "429",
      description = "the (tenant, principal) exceeded the per-group API rate limit",
      content =
          @Content(
              mediaType = "application/problem+json",
              schema = @Schema(implementation = ProblemDetails.class)))
  @ApiResponse(
      responseCode = "503",
      description = "no database connection is configured",
      content =
          @Content(
              mediaType = "application/problem+json",
              schema = @Schema(implementation = ProblemDetails.class)))
  @PostMapping
  ResponseEntity<RunDto> create(
      @Parameter(
              description =
                  "A client-chosen idempotency key. A repeat with the same payload under this "
                      + "key returns the original run (S06-06); a different payload under the "
                      + "same key is a 409 conflict. Omit for an unkeyed create. It must be a "
                      + "UUID; a non-UUID value is a 400 bad_request.")
          @RequestHeader(value = "Idempotency-Key", required = false)
          String idempotencyKey,
      @Parameter(
              description =
                  "An optional W3C Trace-Context trace-parent header (e.g. "
                      + "\"00-<traceId>-<spanId>-<flags>\"). It is threaded verbatim into the run "
                      + "request event's correlation headers so the trace survives across Kafka "
                      + "(S06-12); it is a trace label only and never an authorization input "
                      + "(invariant 1). Omit for an untraced create.")
          @RequestHeader(value = "traceparent", required = false)
          String traceparent,
      @io.swagger.v3.oas.annotations.parameters.RequestBody(
              description =
                  "The create-run body — the workflowId-carrying JSON the CreateRunRequest "
                      + "contract expects (workflowId, plus an optional idempotencyKey). Consumed "
                      + "as the raw bytes so the idempotency fingerprint is canonical "
                      + "(wire-format independent).",
              content =
                  @Content(
                      mediaType = "application/json",
                      schema = @Schema(implementation = CreateRunRequest.class)))
          @RequestBody
          String rawBody,
      HttpServletRequest request) {
    CreateRunRequest parsed = parse(rawBody);
    UUID effectiveKey = resolveKey(idempotencyKey, parsed);
    // Feed the resolved key back into the request so the service deduplicates on it (the body's own
    // key is already folded in when the header is absent); the fingerprint is over that request.
    CreateRunRequest requestBody = new CreateRunRequest(parsed.workflowId(), effectiveKey);
    String fingerprint =
        effectiveKey == null ? null : Fingerprint.sha256Hex(canonical(requestBody));
    TenantContext tenant = tenant(request);
    RunDto run =
        runService.createRun(
            tenant.tenantId(), tenant.actor(), requestBody, fingerprint, traceparent);
    return ResponseEntity.status(HttpStatus.ACCEPTED).body(run);
  }

  /**
   * Read a run's status — {@code GET /api/v1/runs/{runId}}.
   *
   * <p>Returns {@code 200 OK} with the run's persisted status snapshot as a {@link RunDto} &mdash;
   * id, the pinned version, the current {@code status}, the execution {@code attempt} and the
   * {@code created_at} time. The run is loaded through the tenant-scoped {@link RunService#getRun}
   * lookup (invariant 1): a run id of another tenant is indistinguishable from a missing run, so it
   * is a {@code 404}, never a leak; the call is {@code 503 unavailable} when no database is
   * configured.
   *
   * <p>The {@code tenantId} is resolved from the verified security context, exactly as {@code
   * #create} does (never from the request body or headers — invariant 1).
   *
   * @param runId the run to read
   * @return {@code 200 OK} with the run status snapshot, or:
   *     <ul>
   *       <li>{@code 404 not_found} when no run matches {@code (tenant_id, runId)};
   *       <li>{@code 503 unavailable} when no database is configured.
   *     </ul>
   */
  @Operation(
      operationId = "getRun",
      summary = "Read a run's status",
      description =
          "Returns the run's persisted status snapshot (RunDto): id, the pinned version, the "
              + "current status, the attempt and the created_at time. Tenant-scoped (invariant 1): "
              + "a run of another tenant is indistinguishable from a missing run and is a 404, "
              + "never a leak.")
  @ApiResponse(responseCode = "200", description = "the run status snapshot (RunDto)")
  @ApiResponse(
      responseCode = "400",
      description = "the path value is not a UUID",
      content =
          @Content(
              mediaType = "application/problem+json",
              schema = @Schema(implementation = ProblemDetails.class)))
  @ApiResponse(
      responseCode = "404",
      description = "no run matches the (tenant_id, runId) the API was asked to read",
      content =
          @Content(
              mediaType = "application/problem+json",
              schema = @Schema(implementation = ProblemDetails.class)))
  @ApiResponse(
      responseCode = "503",
      description = "no database connection is configured",
      content =
          @Content(
              mediaType = "application/problem+json",
              schema = @Schema(implementation = ProblemDetails.class)))
  @GetMapping("/{runId}")
  ResponseEntity<RunDto> getRun(@PathVariable UUID runId) {
    TenantContext tenant = tenant();
    return ResponseEntity.ok(runService.getRun(tenant.tenantId(), runId));
  }

  /**
   * Read a run's attempt history &mdash; {@code GET /api/v1/runs/{runId}/attempts} (S07-14).
   *
   * <p>Returns {@code 200 OK} with the list of {@link AttemptRecord}s: every attempt every step of
   * the run made, grouped by step and attempt. Each record carries the attempt number, the worker
   * that ran it, the outcome, the start/finish instants and the derived {@code durationSeconds},
   * plus the <em>safe</em> error category (the {@code ErrorClass} token and a redacted reason)
   * &mdash; never the secret payload (invariant 8), so a failed retry is investigable without
   * viewing it. The run is loaded through the tenant-scoped {@link RunService#getAttemptHistory}
   * lookup (invariant 1): a run of another tenant is indistinguishable from a missing run and is a
   * {@code 404}, never a leak; the call is {@code 503 unavailable} when no database is configured.
   *
   * <p>The {@code tenantId} is resolved from the verified security context, exactly as {@code
   * #create} and {@code #getRun} do (never from the request body or headers — invariant 1).
   *
   * @param runId the run whose attempt history to read
   * @return {@code 200 OK} with the attempt records (empty when the run has no recorded attempt),
   *     or:
   *     <ul>
   *       <li>{@code 404 not_found} when no run matches {@code (tenant_id, runId)};
   *       <li>{@code 503 unavailable} when no database is configured.
   *     </ul>
   */
  @Operation(
      operationId = "getAttemptHistory",
      summary = "Read a run's attempt history",
      description =
          "Returns the run's per-attempt execution history (AttemptRecord): attempt number, "
              + "worker instance, outcome, start/finish instants, durationSeconds and the safe "
              + "error category (ErrorClass token + redacted reason), never the secret payload. "
              + "Tenant-scoped (invariant 1): a run of another tenant is indistinguishable from "
              + "a missing run and is a 404, never a leak.")
  @ApiResponse(responseCode = "200", description = "the attempt history (AttemptRecord[])")
  @ApiResponse(
      responseCode = "400",
      description = "the path value is not a UUID",
      content =
          @Content(
              mediaType = "application/problem+json",
              schema = @Schema(implementation = ProblemDetails.class)))
  @ApiResponse(
      responseCode = "404",
      description = "no run matches the (tenant_id, runId) the API was asked to read",
      content =
          @Content(
              mediaType = "application/problem+json",
              schema = @Schema(implementation = ProblemDetails.class)))
  @ApiResponse(
      responseCode = "503",
      description = "no database connection is configured",
      content =
          @Content(
              mediaType = "application/problem+json",
              schema = @Schema(implementation = ProblemDetails.class)))
  @GetMapping("/{runId}/attempts")
  ResponseEntity<List<AttemptRecord>> getAttemptHistory(@PathVariable UUID runId) {
    TenantContext tenant = tenant();
    return ResponseEntity.ok(runService.getAttemptHistory(tenant.tenantId(), runId));
  }

  /**
   * Read one page of a run's steps &mdash; {@code GET /api/v1/runs/{runId}/steps} (S16-02 WS3, plan
   * &sect;9.2).
   *
   * <p>Returns {@code 200 OK} with the page of {@link
   * com.example.agentflow.workflowexecution.application.StepRecord}s: each step's public identity
   * ({@code stepKey} &mdash; the graph node it runs), its {@code status}, {@code attempt}, the safe
   * error category, the redacted inline output with its schema version and the row timestamps. The
   * internal fields ({@code output_ref}, {@code input_hash}, the {@code lease_epoch} fence, {@code
   * created_by}) are not fields of the DTO at all, so they can never leak (invariant 8); an
   * externalized output travels as the {@code outputExternalized} marker only. The run is loaded
   * through the tenant-scoped {@link RunService#getSteps} lookup (invariant 1): a run of another
   * tenant is indistinguishable from a missing run and is a {@code 404}, never a leak; the call is
   * {@code 503 unavailable} when no database is configured.
   *
   * <p>Pagination follows the repo convention ({@code WorkflowDefinitionController}): {@code page}
   * defaults to {@code 0}, {@code size} to {@code 20} and is clamped to the maximum ({@code 100},
   * invariant 11); a {@code page} of {@code 0} and a {@code size} of {@code 1..100} are the valid
   * range, anything else is a {@code 400}.
   *
   * <p>The {@code tenantId} is resolved from the verified security context, exactly as {@code
   * #create} and {@code #getRun} do (never from the request body or headers &mdash; invariant 1).
   *
   * @param runId the run whose steps to list
   * @param page zero-based page index; defaults to {@code 0}
   * @param size requested page size; defaults to {@code 20} and is clamped up to the maximum
   * @return {@code 200 OK} with the page of step records plus pagination metadata, or:
   *     <ul>
   *       <li>{@code 400 bad_request} when the pagination parameters are malformed;
   *       <li>{@code 404 not_found} when no run matches {@code (tenant_id, runId)};
   *       <li>{@code 503 unavailable} when no database is configured.
   *     </ul>
   */
  @Operation(
      operationId = "getRunSteps",
      summary = "List a run's steps (paginated)",
      description =
          "Returns one page of the run's steps (StepPageDto): stepKey (the graph node the step "
              + "runs), status, attempt, the safe error category (ErrorClass token + redacted "
              + "reason), the redacted inline output with its schema version and the row "
              + "timestamps. Internal fields (output_ref, input_hash, lease_epoch, created_by) "
              + "are never exposed; an externalized output travels as the outputExternalized "
              + "marker only. Ordered by created_at then step_key; page/size follow the repo "
              + "pagination convention (size clamped to the maximum, 100). Tenant-scoped "
              + "(invariant 1): a run of another tenant is indistinguishable from a missing run "
              + "and is a 404, never a leak.")
  @ApiResponse(responseCode = "200", description = "the page of step records (StepPageDto)")
  @ApiResponse(
      responseCode = "400",
      description = "malformed pagination: page < 0 or size < 1",
      content =
          @Content(
              mediaType = "application/problem+json",
              schema = @Schema(implementation = ProblemDetails.class)))
  @ApiResponse(
      responseCode = "404",
      description = "no run matches the (tenant_id, runId) the API was asked to read",
      content =
          @Content(
              mediaType = "application/problem+json",
              schema = @Schema(implementation = ProblemDetails.class)))
  @ApiResponse(
      responseCode = "503",
      description = "no database connection is configured",
      content =
          @Content(
              mediaType = "application/problem+json",
              schema = @Schema(implementation = ProblemDetails.class)))
  @GetMapping("/{runId}/steps")
  ResponseEntity<StepPageDto> getSteps(
      @PathVariable UUID runId,
      @Parameter(description = "zero-based page index; defaults to 0. A page below 0 is a 400.")
          @RequestParam(defaultValue = "0")
          int page,
      @Parameter(
              description =
                  "page size; defaults to 20. A size below 1 is a 400; a size above the maximum"
                      + " (100) is clamped down to 100.")
          @RequestParam(defaultValue = "20")
          int size) {
    TenantContext tenant = tenant();
    return ResponseEntity.ok(runService.getSteps(tenant.tenantId(), runId, page, size));
  }

  /**
   * Read a run's final result &mdash; {@code GET /api/v1/runs/{runId}/result} (S16-02 WS3, plan
   * &sect;9.3).
   *
   * <p>Returns {@code 200 OK} with the {@link RunResultDto}: the redacted checkpoint output of the
   * run's {@code FINALIZE} step &mdash; the graph's last link and the run's final answer &mdash;
   * with the step that produced it and the output-schema version. The engine does not parse the
   * output at the HTTP boundary (invariant 7: step outputs are untrusted content; the JSON contract
   * belongs to the handler that produced it). An externalized result travels as the {@code
   * outputExternalized} marker only &mdash; the internal storage reference is never exposed. The
   * result exists only once the run has {@code SUCCEEDED}: a run in another state is a {@code 409}
   * (the repo's wrong-state vocabulary), a succeeded run without a {@code FINALIZE} output a {@code
   * 404}. The run is loaded through the tenant-scoped {@link RunService#getResult} lookup
   * (invariant 1): a run of another tenant is indistinguishable from a missing run and is a {@code
   * 404}, never a leak; the call is {@code 503 unavailable} when no database is configured.
   *
   * <p>The {@code tenantId} is resolved from the verified security context, exactly as {@code
   * #create} and {@code #getRun} do (never from the request body or headers &mdash; invariant 1).
   *
   * @param runId the run whose result to read
   * @return {@code 200 OK} with the run's final result, or:
   *     <ul>
   *       <li>{@code 404 not_found} when no run matches {@code (tenant_id, runId)}, or the
   *           succeeded run produced no result;
   *       <li>{@code 409 conflict} when the run has not reached {@code SUCCEEDED} yet;
   *       <li>{@code 503 unavailable} when no database is configured.
   *     </ul>
   */
  @Operation(
      operationId = "getRunResult",
      summary = "Read a run's final result",
      description =
          "Returns the run's final result (RunResultDto): the redacted checkpoint output of the "
              + "run's FINALIZE step (the run's final answer), with the step that produced it and "
              + "the output-schema version. The engine does not parse the output at the HTTP "
              + "boundary - the JSON contract belongs to the handler that produced it (invariant "
              + "7). An externalized result is an outputExternalized marker only; the internal "
              + "storage reference is never exposed. Available only once the run has SUCCEEDED: "
              + "a run in another state is a 409, a succeeded run without a result is a 404. "
              + "Tenant-scoped (invariant 1): a run of another tenant is indistinguishable from "
              + "a missing run and is a 404, never a leak.")
  @ApiResponse(responseCode = "200", description = "the run's final result (RunResultDto)")
  @ApiResponse(
      responseCode = "400",
      description = "the path value is not a UUID",
      content =
          @Content(
              mediaType = "application/problem+json",
              schema = @Schema(implementation = ProblemDetails.class)))
  @ApiResponse(
      responseCode = "404",
      description =
          "no run matches the (tenant_id, runId), or the succeeded run produced no result",
      content =
          @Content(
              mediaType = "application/problem+json",
              schema = @Schema(implementation = ProblemDetails.class)))
  @ApiResponse(
      responseCode = "409",
      description = "the run has not reached SUCCEEDED yet; no result exists to read",
      content =
          @Content(
              mediaType = "application/problem+json",
              schema = @Schema(implementation = ProblemDetails.class)))
  @ApiResponse(
      responseCode = "503",
      description = "no database connection is configured",
      content =
          @Content(
              mediaType = "application/problem+json",
              schema = @Schema(implementation = ProblemDetails.class)))
  @GetMapping("/{runId}/result")
  ResponseEntity<RunResultDto> getResult(@PathVariable UUID runId) {
    TenantContext tenant = tenant();
    return ResponseEntity.ok(runService.getResult(tenant.tenantId(), runId));
  }

  /**
   * Request cancellation of a run (S07-12): move it to {@code CANCEL_REQUESTED}, a cancellation the
   * worker cooperatively drains (stops not-yet-started steps, keeps completed ones, closes to
   * {@code CANCELLED} once drained).
   *
   * <p>The operation is idempotent and one-way (run-state-machine.md section 3): it is a no-op when
   * the run is already {@code CANCELLED} or already {@code CANCEL_REQUESTED}, never moving a run
   * out of a terminal state and never erasing a completed result. The {@code 202 Accepted} status
   * reflects that the cancellation is requested and being drained, not yet closed (invariant 11).
   * Tenant-scoped (invariant 1): a run of another tenant is a {@code 404}.
   *
   * @param runId the run to cancel
   * @return the run status snapshot now reflecting {@code CANCEL_REQUESTED}, or the unchanged
   *     snapshot when the run is already terminal or cancelling
   */
  @Operation(
      operationId = "cancelRun",
      summary = "Request cancellation of a run",
      description =
          "Moves the run to the cancellation-in-flight state CANCEL_REQUESTED; the worker "
              + "drains it cooperatively (S07-12). Idempotent and one-way: a no-op on an "
              + "already-terminal or already-cancelling run (never erases a completed "
              + "result). Tenant-scoped (invariant 1): a run of another tenant is a 404.")
  @ApiResponse(
      responseCode = "202",
      description = "cancellation requested; the run status snapshot")
  @ApiResponse(
      responseCode = "400",
      description = "the path value is not a UUID",
      content =
          @Content(
              mediaType = "application/problem+json",
              schema = @Schema(implementation = ProblemDetails.class)))
  @ApiResponse(
      responseCode = "404",
      description = "no run matches the (tenant_id, runId) the API was asked to cancel",
      content =
          @Content(
              mediaType = "application/problem+json",
              schema = @Schema(implementation = ProblemDetails.class)))
  @ApiResponse(
      responseCode = "503",
      description = "no database connection is configured",
      content =
          @Content(
              mediaType = "application/problem+json",
              schema = @Schema(implementation = ProblemDetails.class)))
  @PostMapping("/{runId}/cancel")
  ResponseEntity<RunDto> cancelRun(@PathVariable UUID runId) {
    TenantContext tenant = tenant();
    return ResponseEntity.status(HttpStatus.ACCEPTED)
        .body(runService.requestCancellation(tenant.tenantId(), runId, tenant.actor()));
  }

  /**
   * The key to deduplicate under: the {@code Idempotency-Key} header when present (the HTTP
   * idempotency-key convention), otherwise the body's {@code idempotencyKey}. A blank header is
   * treated as absent. A malformed (non-UUID) key is a 400 — the client should retry with a valid
   * key rather than be silently treated as unkeyed.
   *
   * @param idempotencyKeyHeader the {@code Idempotency-Key} request header, or {@code null} when
   *     the client sent none
   * @param parsed the parsed request body (its {@code idempotencyKey} is used when no header is
   *     sent)
   * @return the resolved key, or {@code null} for an unkeyed create
   */
  private static UUID resolveKey(String idempotencyKeyHeader, CreateRunRequest parsed) {
    if (idempotencyKeyHeader != null && !idempotencyKeyHeader.isBlank()) {
      try {
        return UUID.fromString(idempotencyKeyHeader.trim());
      } catch (IllegalArgumentException e) {
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Idempotency-Key must be a UUID");
      }
    }
    return parsed.idempotencyKey();
  }

  /**
   * Serialize the request to a canonical JSON form so two requests carrying the same logical
   * payload fingerprint identically regardless of input whitespace or property order.
   *
   * @param request the request to canonicalize
   * @return the deterministic JSON encoding of the request
   */
  private String canonical(CreateRunRequest request) {
    try {
      return objectMapper.writeValueAsString(request);
    } catch (tools.jackson.core.JacksonException e) {
      // A record can never fail its own serialization; treat it as a programming error.
      throw new IllegalStateException("the create-run request could not be canonicalized", e);
    }
  }

  /**
   * Parse the raw request body into the {@link CreateRunRequest} contract, rejecting anything that
   * is not the expected JSON (a non-{@code workflowId} body is a {@code 400}).
   *
   * @param rawBody the raw payload JSON
   * @return the parsed request
   * @throws org.springframework.web.server.ResponseStatusException {@code 400} when the body is not
   *     the expected JSON
   */
  private CreateRunRequest parse(String rawBody) {
    try {
      return objectMapper.readValue(
          rawBody.getBytes(StandardCharsets.UTF_8), CreateRunRequest.class);
    } catch (tools.jackson.core.JacksonException e) {
      throw new ResponseStatusException(
          HttpStatus.BAD_REQUEST, "the create-run request body is not valid JSON");
    }
  }
}
