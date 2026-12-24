package com.example.agentflow.identity;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.agentflow.identity.application.authorization.AccessMatrix;
import com.example.agentflow.identity.application.authorization.AccessMatrix.EndpointRule;
import com.example.agentflow.identity.domain.Permission;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for the S04-08 endpoint access matrix ({@link AccessMatrix}). It proves the least
 * privilege (each endpoint maps to a single minimum permission), the catalogue contract (every
 * required permission is a catalogue id), and the separation of user and operator operations.
 */
class AccessMatrixTest {

  @Test
  void every_endpoint_requires_exactly_one_catalogue_permission() {
    AccessMatrix matrix = new AccessMatrix();

    for (EndpointRule rule : matrix.rules()) {
      // Each required permission must be a member of the closed catalogue (deny-by-default sanity).
      assertThat(Permission.fromId(rule.requiredPermission().id()))
          .isPresent()
          .hasValueSatisfying(p -> assertThat(p.id()).isEqualTo(rule.requiredPermission().id()));
    }
  }

  @Test
  void create_workflow_requires_write_while_list_and_get_require_read() {
    AccessMatrix matrix = new AccessMatrix();

    EndpointRule create = find(matrix, "POST", "/api/v1/workflows");
    EndpointRule list = find(matrix, "GET", "/api/v1/workflows");
    EndpointRule getById = find(matrix, "GET", "/api/v1/workflows/*");

    assertThat(create.requiredPermission()).isEqualTo(Permission.WORKFLOW_WRITE);
    assertThat(list.requiredPermission()).isEqualTo(Permission.WORKFLOW_READ);
    assertThat(getById.requiredPermission()).isEqualTo(Permission.WORKFLOW_READ);
  }

  @Test
  void creating_a_workflow_version_requires_workflow_write() {
    // S05-12 (surfaced by the S16-02 WS4 happy path): pinning a new draft version is a workflow
    // write — the same least-privilege capability as creating a definition draft, never the
    // broader activation capability. No new permission is introduced for it.
    AccessMatrix matrix = new AccessMatrix();

    EndpointRule create = find(matrix, "POST", "/api/v1/workflows/{workflowId}/versions");

    assertThat(create.requiredPermission()).isEqualTo(Permission.WORKFLOW_WRITE);
  }

  @Test
  void approving_a_human_approval_step_requires_run_approve() {
    // S11-04: the least privilege for the decision endpoint is exactly the approval capability —
    // never a broader run permission.
    AccessMatrix matrix = new AccessMatrix();

    EndpointRule approve = find(matrix, "POST", "/api/v1/runs/*/approvals/*");

    assertThat(approve.requiredPermission()).isEqualTo(Permission.RUN_APPROVE);
  }

  @Test
  void creating_a_knowledge_base_requires_document_write() {
    // S16-02: knowledge-base creation is gated by the only KB-adjacent write permission in the
    // catalogue — document:write. No new permission is introduced for it (the realm, catalogue
    // and demo docs stay untouched).
    AccessMatrix matrix = new AccessMatrix();

    EndpointRule create = find(matrix, "POST", "/api/v1/knowledge-bases");

    assertThat(create.requiredPermission()).isEqualTo(Permission.DOCUMENT_WRITE);
  }

  @Test
  void reading_a_document_status_requires_document_read() {
    // S16-02 WS1b: the ingestion-status read (GET /api/v1/documents/{documentId}) is gated by the
    // only KB-adjacent read permission in the catalogue — document:read. No new permission is
    // introduced for it (the realm, catalogue and demo docs stay untouched).
    AccessMatrix matrix = new AccessMatrix();

    EndpointRule read = find(matrix, "GET", "/api/v1/documents/*");

    assertThat(read.requiredPermission()).isEqualTo(Permission.DOCUMENT_READ);
  }

  @Test
  void reading_a_run_requires_run_execute() {
    // S16-02 follow-up (access-matrix drift): the run-read family (WS3: GET /runs/{runId},
    // /steps, /result) is the "read run status/steps/result" half of the catalogue's
    // run:execute permission — no new permission is introduced. Cross-tenant reads stay
    // masked 404 at the application layer (invariant 1); the matrix gates the capability only.
    AccessMatrix matrix = new AccessMatrix();

    assertThat(find(matrix, "GET", "/api/v1/runs/*").requiredPermission())
        .isEqualTo(Permission.RUN_EXECUTE);
    assertThat(find(matrix, "GET", "/api/v1/runs/*/steps").requiredPermission())
        .isEqualTo(Permission.RUN_EXECUTE);
    assertThat(find(matrix, "GET", "/api/v1/runs/*/result").requiredPermission())
        .isEqualTo(Permission.RUN_EXECUTE);
  }

  @Test
  void listing_a_runs_approvals_requires_run_execute() {
    // S16-03 follow-up (approval discovery): listing a run's approvals (GET
    // /api/v1/runs/{runId}/approvals) is the read half of the run:execute catalogue —
    // the fourth run-scoped read. No new permission is introduced. Cross-tenant reads
    // stay masked 404 at the application layer (invariant 1); the matrix gates the
    // capability only.
    AccessMatrix matrix = new AccessMatrix();

    assertThat(find(matrix, "GET", "/api/v1/runs/*/approvals").requiredPermission())
        .isEqualTo(Permission.RUN_EXECUTE);
  }

  @Test
  void uploading_a_document_requires_document_write() {
    // S16-02 follow-up (access-matrix drift): the upload endpoint is the catalogue's
    // document:write permission verbatim ("upload documents") — the same KB-adjacent write
    // capability as knowledge-base creation; no new permission is introduced.
    AccessMatrix matrix = new AccessMatrix();

    assertThat(find(matrix, "POST", "/api/v1/knowledge-bases/*/documents").requiredPermission())
        .isEqualTo(Permission.DOCUMENT_WRITE);
  }

  @Test
  void dlq_redrive_requires_ops_dlq() {
    // S16-02 follow-up (access-matrix drift): the operator redrive (S12-12) is the
    // "reprocess" half of the catalogue's ops:dlq permission ("inspect and reprocess
    // dead-letter queue messages") — the same operator capability as the DLQ inspection
    // reads; no new permission is introduced.
    AccessMatrix matrix = new AccessMatrix();

    assertThat(find(matrix, "POST", "/api/v1/ops/dlq/*/redrive").requiredPermission())
        .isEqualTo(Permission.OPS_DLQ);
  }

  @Test
  void referenced_permissions_are_subset_of_catalogue() {
    AccessMatrix matrix = new AccessMatrix();

    Set<String> referenced =
        matrix.referencedPermissions().stream().map(Permission::id).collect(Collectors.toSet());

    assertThat(referenced).isNotEmpty();
    assertThat(referenced).isSubsetOf(Permission.ids());
  }

  @Test
  void user_operations_do_not_reference_operator_permissions() {
    // S11-04 / S12-11: user operations (workflow, document, run) are separated from operator
    // operations (ops:dlq) in the matrix — every non-operator rule requires a user permission, and
    // every operator rule is exactly ops:dlq.
    AccessMatrix matrix = new AccessMatrix();

    for (EndpointRule rule : matrix.rules()) {
      if (rule.requiredPermission() == Permission.OPS_DLQ) {
        // operator (operator-only) rules are the DLQ inspection endpoints, verified separately;
        // every user rule below still requires a user permission.
        continue;
      }
      assertThat(rule.requiredPermission())
          .as("every user operation must require a user permission (never an operator one)")
          .isIn(
              Permission.WORKFLOW_READ,
              Permission.WORKFLOW_WRITE,
              Permission.WORKFLOW_ACTIVATE,
              Permission.DOCUMENT_READ,
              Permission.DOCUMENT_WRITE,
              Permission.RUN_EXECUTE,
              Permission.RUN_APPROVE);
    }
  }

  @Test
  void the_operator_dlq_endpoints_require_ops_dlq() {
    // S12-11 / S12-12: the DLQ inspection reads (GET) and the operator redrive (POST) are gated
    // by the operator permission; every operator rule is exactly ops:dlq, on the DLQ surface only.
    AccessMatrix matrix = new AccessMatrix();

    for (EndpointRule rule : matrix.rules()) {
      if (rule.requiredPermission() != Permission.OPS_DLQ) {
        continue;
      }
      if ("GET".equals(rule.method())) {
        assertThat(rule.pathPattern()).isIn("/api/v1/ops/dlq", "/api/v1/ops/dlq/*");
      } else {
        // S16-02 follow-up: the redrive is the only non-GET operator rule.
        assertThat(rule.method()).isEqualTo("POST");
        assertThat(rule.pathPattern()).isEqualTo("/api/v1/ops/dlq/*/redrive");
      }
    }
  }

  @Test
  void creating_a_run_requires_run_execute() {
    // S16-35: starting a run (POST /api/v1/runs) is the "create runs" half of the
    // catalogue's run:execute permission — no new permission is introduced.
    // Cross-tenant masking stays at the application layer (invariant 1); the
    // matrix gates the capability only.
    AccessMatrix matrix = new AccessMatrix();

    assertThat(find(matrix, "POST", "/api/v1/runs").requiredPermission())
        .isEqualTo(Permission.RUN_EXECUTE);
  }

  @Test
  void reading_a_runs_attempts_requires_run_execute() {
    // S16-35: reading a run's attempts (GET /api/v1/runs/{runId}/attempts) is
    // the read half of the catalogue's run:execute permission — the same
    // run-scoped read capability as status/steps/result. No new permission is
    // introduced. Cross-tenant reads stay masked 404 at the application layer
    // (invariant 1); the matrix gates the capability only.
    AccessMatrix matrix = new AccessMatrix();

    assertThat(find(matrix, "GET", "/api/v1/runs/*/attempts").requiredPermission())
        .isEqualTo(Permission.RUN_EXECUTE);
  }

  @Test
  void cancelling_a_run_requires_run_execute() {
    // S16-35: cancelling a run (POST /api/v1/runs/{runId}/cancel) is the
    // "cancel" half of the catalogue's run:execute permission — the same run
    // capability as starting and reading a run. No new permission is
    // introduced. Cross-tenant masking stays at the application layer
    // (invariant 1); the matrix gates the capability only.
    AccessMatrix matrix = new AccessMatrix();

    assertThat(find(matrix, "POST", "/api/v1/runs/*/cancel").requiredPermission())
        .isEqualTo(Permission.RUN_EXECUTE);
  }

  @Test
  void validating_a_workflow_definition_requires_workflow_read() {
    // S16-35: validating a workflow definition (POST
    // /api/v1/workflows/{workflowId}/validate) is a read-only preview —
    // GraphValidationService writes nothing — so it is the catalogue's
    // workflow:read permission, the same read capability as listing and
    // reading definitions. No new permission is introduced.
    AccessMatrix matrix = new AccessMatrix();

    assertThat(find(matrix, "POST", "/api/v1/workflows/*/validate").requiredPermission())
        .isEqualTo(Permission.WORKFLOW_READ);
  }

  @Test
  void the_matrix_covers_twenty_endpoints() {
    // S16-35: the four uncovered endpoints bring the matrix to twenty rules.
    AccessMatrix matrix = new AccessMatrix();

    assertThat(matrix.rules()).hasSize(20);
  }

  private static EndpointRule find(AccessMatrix matrix, String method, String path) {
    return matrix.rules().stream()
        .filter(rule -> rule.method().equals(method) && rule.pathPattern().equals(path))
        .findFirst()
        .orElseThrow(() -> new AssertionError("no matrix rule for " + method + " " + path));
  }
}
