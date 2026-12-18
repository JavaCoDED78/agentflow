package com.example.agentflow.workflowexecution.web;

import com.example.agentflow.common.Fingerprint;
import com.example.agentflow.common.ProblemDetails;
import com.example.agentflow.identity.application.TenantContext;
import com.example.agentflow.identity.application.TenantContextResolver;
import com.example.agentflow.workflowexecution.application.ApprovalDecisionDto;
import com.example.agentflow.workflowexecution.application.ApprovalDecisionRequest;
import com.example.agentflow.workflowexecution.application.ApprovalPageDto;
import com.example.agentflow.workflowexecution.application.ApprovalService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.context.SecurityContextHolder;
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
 * The human-approval decision endpoint — {@code POST /api/v1/runs/{runId}/approvals/{approvalId}}
 * (S11-04 approve, S11-05 reject, glossary §9).
 *
 * <p>Decides the gated side effect of one {@code HUMAN_APPROVAL} step through {@link
 * ApprovalService#approve} / {@link ApprovalService#reject}: the decision, its audit row, the
 * run/step completion and the outbox continuation/refusal commit atomically ({@code ADR-018},
 * {@code ADR-004}), and a repeat — with or without the client's {@code Idempotency-Key} — replays
 * the recorded decision instead of writing a second one. The endpoint is gated on the {@code
 * run:approve} authority by the access matrix (S04-08), so a caller without that capability is
 * denied before it ever reaches this controller; the tenant/resource checks inside the service make
 * another tenant's approval indistinguishable from a missing one (invariant 1, the S11-04
 * acceptance).
 *
 * <p>The {@code tenantId} and {@code actor} are resolved from the verified security context per
 * request (the {@link TenantContextResolver} — invariant 1, never derived from input).
 */
@RestController
@RequestMapping("/api/v1/runs")
public class ApprovalController {

  private final ApprovalService approvalService;
  private final ObjectMapper objectMapper;
  private final TenantContextResolver tenantContextResolver;

  public ApprovalController(
      ApprovalService approvalService, TenantContextResolver tenantContextResolver) {
    this.approvalService = approvalService;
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
   * Decide a human-approval request (approve or reject), idempotently.
   *
   * <p>Returns {@code 200 OK} with the persisted {@link ApprovalDecisionDto} — on the first
   * decision and on every state- or key-based replay alike, so a client retrying a lost response
   * succeeds cleanly (invariant 6). Or:
   *
   * <ul>
   *   <li>{@code 400 bad_request} when the body is not the decision JSON the contract expects, the
   *       {@code decision} is neither {@code "approve"} nor {@code "reject"}, or the {@code
   *       Idempotency-Key} header is not a UUID;
   *   <li>{@code 404 not_found} when no approval matches {@code (tenant_id, run_id, approvalId)} —
   *       another tenant's approval is indistinguishable from a missing one (invariant 1);
   *   <li>{@code 409 conflict} when the approval is already decided otherwise, expired, its step
   *       moved on, its stored payload fingerprint no longer binds to the run's pinned payload
   *       (S11-06 — the gated parameters changed since the request), or a reused {@code
   *       Idempotency-Key} carries a different payload;
   *   <li>{@code 503 unavailable} when no database is configured.
   * </ul>
   *
   * @param runId the run the approval gates (path)
   * @param approvalId the approval record to decide (path)
   * @param idempotencyKey an optional client idempotency key: a repeat with the same payload under
   *     this key replays the recorded decision; a different payload under the same key is a {@code
   *     409} (S11-04, {@code V3_3_23})
   * @param rawBody the raw decision JSON ({@code {"decision":"approve"|"reject","comment":"…"}})
   * @return {@code 200 OK} with the decision snapshot (original or replayed)
   */
  @Operation(
      operationId = "decideApproval",
      summary =
          "Decide a human-approval request: approve resumes the run, reject fails it (idempotent)",
      description =
          "Records the human decision on a PENDING approval and its audit row in one transaction "
              + "(S11-04/S11-05, ADR-018). approve resumes the run (WAITING_FOR_APPROVAL -> "
              + "RUNNING, workflow.run.resumed.v1 through the outbox) — after re-validating that "
              + "the stored payload fingerprint still binds to the run's pinned graph (S11-06), so "
              + "an approved argument set can never execute a different one; reject refuses the "
              + "side effect (run and gated step -> FAILED, workflow.run.rejected.v1) — the gated "
              + "side effect never executes. Idempotent: a repeat — with or without the "
              + "Idempotency-Key — replays the recorded decision instead of writing a second one; "
              + "a reused key with a different payload is a 409. Requires the run:approve "
              + "authority (S04-08); tenant-scoped so another tenant's approval is a 404, never a "
              + "leak.")
  @ApiResponse(responseCode = "200", description = "the decision snapshot (original or replayed)")
  @ApiResponse(
      responseCode = "400",
      description =
          "the body is not the decision JSON, the decision is neither 'approve' nor 'reject', or the key is not a UUID",
      content =
          @Content(
              mediaType = "application/problem+json",
              schema = @Schema(implementation = ProblemDetails.class)))
  @ApiResponse(
      responseCode = "404",
      description = "no approval matches (tenant_id, run_id, approvalId)",
      content =
          @Content(
              mediaType = "application/problem+json",
              schema = @Schema(implementation = ProblemDetails.class)))
  @ApiResponse(
      responseCode = "409",
      description =
          "already decided otherwise, expired, the step moved on, the stored payload fingerprint"
              + " no longer binds to the run's pinned payload (S11-06), or a reused key carries a"
              + " different payload",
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
  @PostMapping("/{runId}/approvals/{approvalId}")
  ResponseEntity<ApprovalDecisionDto> decide(
      @PathVariable UUID runId,
      @PathVariable UUID approvalId,
      @Parameter(
              description =
                  "A client-chosen idempotency key. A repeat with the same payload under this "
                      + "key replays the recorded decision (S11-04); a different payload under "
                      + "the same key is a 409 conflict. Omit for an unkeyed decision — the "
                      + "state-based replay still answers a repeat.")
          @RequestHeader(value = "Idempotency-Key", required = false)
          String idempotencyKey,
      @io.swagger.v3.oas.annotations.parameters.RequestBody(
              description =
                  "The decision body — {\"decision\":\"approve\",\"comment\":…}. Consumed as the raw "
                      + "bytes so the idempotency fingerprint is canonical (wire-format independent).",
              content =
                  @Content(
                      mediaType = "application/json",
                      schema = @Schema(implementation = ApprovalDecisionRequest.class)))
          @RequestBody
          String rawBody) {
    TenantContext tenant = tenant();
    ApprovalDecisionRequest parsed = parse(rawBody);
    UUID key = parseKey(idempotencyKey);
    String fingerprint =
        key == null
            ? null
            : Fingerprint.sha256Hex(canonical(new DecisionPayload(approvalId, parsed)));
    // The closed decision vocabulary (S11-04 approve, S11-05 reject): anything else is a 400 at
    // the edge, never a service-level surprise.
    if ("approve".equals(parsed.decision())) {
      return ResponseEntity.ok(
          approvalService.approve(
              tenant.tenantId(),
              tenant.actor(),
              runId,
              approvalId,
              parsed.comment(),
              key,
              fingerprint));
    }
    if ("reject".equals(parsed.decision())) {
      return ResponseEntity.ok(
          approvalService.reject(
              tenant.tenantId(),
              tenant.actor(),
              runId,
              approvalId,
              parsed.comment(),
              key,
              fingerprint));
    }
    throw new ResponseStatusException(
        HttpStatus.BAD_REQUEST, "decision must be \"approve\" or \"reject\"");
  }

  /**
   * List one page of a run's approval requests &mdash; {@code GET /api/v1/runs/{runId}/approvals}
   * (S16-03 follow-up: approval discovery).
   *
   * <p>Returns {@code 200 OK} with the page of {@link ApprovalSummaryDto}: each approval's public
   * identity ({@code id} &mdash; the decision endpoint's path parameter), the gated {@code
   * stepKey}, its {@code status}, the redacted {@code action} summary, the {@code requester}, the
   * {@code expiry} deadline, the {@code createdAt} timestamp and, once decided, the decision
   * metadata ({@code decisionActor}, {@code decisionAt}, {@code decisionComment}). The internal
   * fields ({@code payload_fingerprint}, the {@code version} fence, the idempotency pair, {@code
   * created_by}, {@code tenant_id}) are not fields of the DTO at all, so they can never leak
   * (invariant 8); the list is the discovery view that lets an approver find the approval ids the
   * decision endpoint consumes. The run's ownership is checked through the tenant-scoped lookup
   * first (invariant 1): a run of another tenant is indistinguishable from a missing run and is a
   * {@code 404}, never a leak; the call is {@code 503 unavailable} when no database is configured.
   *
   * <p>Pagination follows the repo convention ({@code WorkflowRunController#getSteps}): {@code
   * page} defaults to {@code 0}, {@code size} to {@code 20} and is clamped to the maximum ({@code
   * 100}, invariant 11); a {@code page} of {@code 0} and a {@code size} of {@code 1..100} are the
   * valid range, anything else is a {@code 400}.
   *
   * <p>The {@code tenantId} is resolved from the verified security context, exactly as {@code
   * #decide} does (never from the request body or headers &mdash; invariant 1).
   *
   * @param runId the run whose approvals to list
   * @param page the zero-based page index (defaults to 0)
   * @param size the page size (defaults to 20, clamped to the maximum)
   * @return {@code 200 OK} with the approval page
   */
  @Operation(
      operationId = "listApprovals",
      summary =
          "List one page of a run's approval requests (the decision endpoint's discovery view)",
      description =
          "Returns the run's approval requests as a stable page (created_at ASC, id ASC): each "
              + "approval's public identity, gated step, status, redacted action summary, requester, "
              + "expiry and — once decided — the decision metadata. The internal columns the decision "
              + "path guards on (payload fingerprint, version fence, idempotency pair, creator, "
              + "tenant) are not part of the contract at all (invariant 8). Tenant-scoped: another "
              + "tenant's run is a 404, never a leak (invariant 1). Requires the run:execute "
              + "capability (the catalogue's 'read run status/steps/result' half — no new "
              + "permission).")
  @ApiResponse(responseCode = "200", description = "one page of the run's approval summaries")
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
  @GetMapping("/{runId}/approvals")
  ResponseEntity<ApprovalPageDto> listApprovals(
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
    return ResponseEntity.ok(approvalService.listApprovals(tenant.tenantId(), runId, page, size));
  }

  /**
   * The key to deduplicate under: the {@code Idempotency-Key} header, or {@code null} when absent
   * or blank. A malformed (non-UUID) key is a {@code 400} — the client should retry with a valid
   * key rather than be silently treated as unkeyed.
   */
  private static UUID parseKey(String idempotencyKey) {
    if (idempotencyKey == null || idempotencyKey.isBlank()) {
      return null;
    }
    try {
      return UUID.fromString(idempotencyKey.trim());
    } catch (IllegalArgumentException e) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Idempotency-Key must be a UUID");
    }
  }

  /**
   * Serialize the decision payload to a canonical JSON form so two requests carrying the same
   * logical payload fingerprint identically regardless of input whitespace or property order. The
   * approval id is included so a key reused across two different approvals can never replay as the
   * same payload.
   */
  private String canonical(DecisionPayload payload) {
    try {
      return objectMapper.writeValueAsString(payload);
    } catch (tools.jackson.core.JacksonException e) {
      // A record can never fail its own serialization; treat it as a programming error.
      throw new IllegalStateException("the decision payload could not be canonicalized", e);
    }
  }

  /**
   * Parse the raw request body into the {@link ApprovalDecisionRequest} contract, rejecting
   * anything that is not the expected JSON.
   *
   * @param rawBody the raw payload JSON
   * @return the parsed request
   * @throws ResponseStatusException {@code 400} when the body is not the expected JSON
   */
  private ApprovalDecisionRequest parse(String rawBody) {
    try {
      return objectMapper.readValue(
          rawBody.getBytes(StandardCharsets.UTF_8), ApprovalDecisionRequest.class);
    } catch (tools.jackson.core.JacksonException e) {
      throw new ResponseStatusException(
          HttpStatus.BAD_REQUEST, "the approval-decision body is not valid JSON");
    }
  }

  /**
   * The fingerprinted decision payload: the approval id (path) plus the body's decision and
   * comment. Bound into the fingerprint so an {@code Idempotency-Key} can never replay a decision
   * across two different approvals.
   */
  private record DecisionPayload(UUID approvalId, String decision, String comment) {
    private DecisionPayload(UUID approvalId, ApprovalDecisionRequest request) {
      this(approvalId, request.decision(), request.comment());
    }
  }
}
