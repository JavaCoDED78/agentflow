package com.example.agentflow.identity.application.authorization;

import com.example.agentflow.identity.domain.Permission;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

/**
 * The endpoint access matrix (S04-08, {@code docs/security/permissions.md}).
 *
 * <p>The single source of truth for <b>which permission each authenticated {@code /api/v1} endpoint
 * requires</b>. It sits next to the {@link Permission} catalogue in the {@code identity} module so
 * the catalogue and the matrix stay in one place; {@code
 * com.example.agentflow.config.SecurityConfiguration} consumes this matrix to build the secured
 * {@code SecurityFilterChain} (it never hardcodes the endpoint-to-permission mapping).
 *
 * <p>Three invariants back the S04-08 acceptance (least privilege, default-deny, separated
 * admin/operator operations):
 *
 * <ul>
 *   <li><b>Least privilege.</b> Every rule grants exactly one permission — the minimum capability
 *       the endpoint needs ({@code workflow:read} for a read, {@code workflow:write} for a write).
 *       No endpoint asks for more than it uses, so a token is never granted broad access it does
 *       not need.
 *   <li><b>Default-deny.</b> The matrix only lists what is allowed. {@code SecurityConfiguration}
 *       closes the rest with {@code anyRequest().authenticated()}, so an endpoint not in the matrix
 *       (and any future one) grants nothing until an explicit rule is added here.
 *   <li><b>Separated admin/operator operations.</b> User operations ({@code workflow:*}, {@code
 *       document:*}, {@code run:*}) are the rules below; <em>operator</em> operations that require
 *       the {@code ops:dlq} permission (dead-letter queue inspection and redrive) form a separate
 *       group, kept apart in the matrix and documented as such. A new operator/admin endpoint is a
 *       new rule here, never an ad-hoc exception in the security chain.
 * </ul>
 *
 * <p>The matrix is a plain, framework-agnostic data structure ({@code method} + {@code pathPattern}
 * + {@link Permission}) so it is easy to unit-test and to render as the documented access table;
 * the translation to Spring Security request matchers lives in {@code SecurityConfiguration}. It is
 * registered as a singleton {@link Component} so {@code SecurityConfiguration} can inject it; the
 * matrix is stateless, so a single instance is shared.
 */
@Component
public final class AccessMatrix {

  /**
   * A single endpoint rule: an HTTP {@code method}, an Ant-style {@code pathPattern} under {@code
   * /api/v1} (e.g. {@code /workflows/*}), and the single {@link Permission} that {@code
   * hasAuthority} checks against.
   *
   * @param method the HTTP method (e.g. {@code GET}, {@code POST})
   * @param pathPattern the Spring Ant path pattern under {@code /api/v1} (e.g. {@code
   *     /workflows/*})
   * @param requiredPermission the minimum capability the endpoint needs
   */
  public record EndpointRule(String method, String pathPattern, Permission requiredPermission) {}

  private static final String API_V1 = "/api/v1";

  private final List<EndpointRule> rules;

  /**
   * Builds the current access matrix. User operations are listed explicitly; the {@code ops:dlq}
   * operator rules (S12-11 inspection, S12-12 redrive) are added as new {@link EndpointRule}s, kept
   * after the user operations and documented as operator-only.
   */
  public AccessMatrix() {
    this.rules =
        List.of(
            new EndpointRule("POST", API_V1 + "/workflows", Permission.WORKFLOW_WRITE),
            new EndpointRule("GET", API_V1 + "/workflows", Permission.WORKFLOW_READ),
            new EndpointRule("GET", API_V1 + "/workflows/*", Permission.WORKFLOW_READ),
            // S05-12 (surfaced by the S16-02 WS4 happy path): creating a draft version is a
            // workflow write — the same least-privilege capability as creating a definition draft
            // (no new permission is introduced for it).
            new EndpointRule(
                "POST", API_V1 + "/workflows/{workflowId}/versions", Permission.WORKFLOW_WRITE),
            new EndpointRule(
                "POST",
                API_V1 + "/workflows/{workflowId}/versions/{versionId}/activate",
                Permission.WORKFLOW_ACTIVATE),
            new EndpointRule("POST", API_V1 + "/runs/*/approvals/*", Permission.RUN_APPROVE),
            // S16-02 follow-up (access-matrix drift): the run-read family (WS3) is the
            // "read run status/steps/result" half of the catalogue's run:execute permission —
            // no new permission is introduced. Cross-tenant reads stay masked 404 at the
            // application layer (invariant 1); the matrix gates the capability only.
            new EndpointRule("GET", API_V1 + "/runs/*", Permission.RUN_EXECUTE),
            new EndpointRule("GET", API_V1 + "/runs/*/steps", Permission.RUN_EXECUTE),
            new EndpointRule("GET", API_V1 + "/runs/*/result", Permission.RUN_EXECUTE),
            // S16-03 follow-up (approval discovery): listing a run's approvals is the read
            // half of the run:execute catalogue — the fourth run-scoped read (no new
            // permission is introduced — D1). Cross-tenant reads stay masked 404 at the
            // application layer (invariant 1); the matrix gates the capability only.
            new EndpointRule("GET", API_V1 + "/runs/*/approvals", Permission.RUN_EXECUTE),
            // S16-35: starting a run is the "create runs" half of the catalogue's
            // run:execute permission — the same capability as the run-read family
            // (no new permission is introduced). Cross-tenant masking stays at the
            // application layer (invariant 1); the matrix gates the capability only.
            new EndpointRule("POST", API_V1 + "/runs", Permission.RUN_EXECUTE),
            // S16-35: reading a run's attempts is the read half of the catalogue's
            // run:execute permission — the same run-scoped read capability as
            // status/steps/result (no new permission is introduced). Cross-tenant
            // reads stay masked 404 at the application layer (invariant 1); the
            // matrix gates the capability only.
            new EndpointRule("GET", API_V1 + "/runs/*/attempts", Permission.RUN_EXECUTE),
            // S16-35: cancelling a run is the "cancel" half of the catalogue's
            // run:execute permission — the same run capability as starting and
            // reading a run (no new permission is introduced). Cross-tenant masking
            // stays at the application layer (invariant 1); the matrix gates the
            // capability only.
            new EndpointRule("POST", API_V1 + "/runs/*/cancel", Permission.RUN_EXECUTE),
            // S16-35: validating a workflow definition is a read-only preview —
            // GraphValidationService writes nothing — so it is the catalogue's
            // workflow:read permission, the same read capability as listing and
            // reading definitions (no new permission is introduced).
            new EndpointRule("POST", API_V1 + "/workflows/*/validate", Permission.WORKFLOW_READ),
            // S16-02: knowledge-base creation is a document write — the only KB-adjacent write
            // permission in the catalogue (no new permission is introduced for it).
            new EndpointRule("POST", API_V1 + "/knowledge-bases", Permission.DOCUMENT_WRITE),
            // S16-02 follow-up (access-matrix drift): the document upload is the catalogue's
            // document:write permission verbatim ("upload documents") — the same KB-adjacent
            // write capability as knowledge-base creation (no new permission is introduced).
            new EndpointRule(
                "POST", API_V1 + "/knowledge-bases/*/documents", Permission.DOCUMENT_WRITE),
            // S16-02 WS1b: reading a document's ingestion status (GET /api/v1/documents/
            // {documentId}) is a document read — the only KB-adjacent read permission in the
            // catalogue (no new permission is introduced for it).
            new EndpointRule("GET", API_V1 + "/documents/*", Permission.DOCUMENT_READ),
            // S12-11: the operator DLQ inspection endpoints (read-only, paginated + audited
            // detail),
            // gated by the ops:dlq permission.
            new EndpointRule("GET", API_V1 + "/ops/dlq", Permission.OPS_DLQ),
            new EndpointRule("GET", API_V1 + "/ops/dlq/*", Permission.OPS_DLQ),
            // S16-02 follow-up (access-matrix drift): the operator redrive (S12-12) is the
            // "reprocess" half of the catalogue's ops:dlq permission ("inspect and reprocess
            // dead-letter queue messages") — the same operator capability as the DLQ inspection
            // reads (no new permission is introduced).
            new EndpointRule("POST", API_V1 + "/ops/dlq/*/redrive", Permission.OPS_DLQ));
  }

  /**
   * @return the rules in declaration order (user operations first, then operator operations)
   */
  public List<EndpointRule> rules() {
    return List.copyOf(rules);
  }

  /**
   * @return the set of distinct permissions referenced by the matrix; every one is a catalogue id,
   *     so a caller holding none of them is denied on every endpoint (default-deny)
   */
  public Set<Permission> referencedPermissions() {
    return rules.stream()
        .map(EndpointRule::requiredPermission)
        .collect(Collectors.toCollection(LinkedHashSet::new));
  }
}
