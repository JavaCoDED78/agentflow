package com.example.agentflow.workflowexecution.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.agentflow.common.error.GlobalExceptionHandler;
import com.example.agentflow.identity.application.TenantContext;
import com.example.agentflow.identity.application.TenantContextResolver;
import com.example.agentflow.workflowexecution.application.ApprovalDecisionDto;
import com.example.agentflow.workflowexecution.application.ApprovalPageDto;
import com.example.agentflow.workflowexecution.application.ApprovalService;
import com.example.agentflow.workflowexecution.application.ApprovalSummaryDto;
import com.example.agentflow.workflowexecution.domain.ApprovalStatus;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.validation.beanvalidation.LocalValidatorFactoryBean;
import org.springframework.web.server.ResponseStatusException;

/**
 * Verifies the approval-decision endpoint against {@link ApprovalController} in isolation with
 * MockMvc. The service is Mockito-mocked so the path never touches a database; the tests pin the
 * contract — {@code 200} with the decision for both {@code "approve"} and {@code "reject"}, the
 * {@code Idempotency-Key}/fingerprint threading, and the {@code 400} edge cases (an unknown
 * decision, malformed JSON, a malformed key). The class also pins the approvals-list contract: the
 * safe-field envelope without internal columns, pagination pass-through and clamping, the {@code
 * 400} pagination edge cases, and the masked cross-tenant {@code 404}.
 */
@ExtendWith(MockitoExtension.class)
class ApprovalControllerTest {

  private static final UUID TENANT = UUID.fromString("11111111-2222-4333-8444-555555555555");
  private static final UUID RUN = UUID.randomUUID();
  private static final UUID APPROVAL = UUID.randomUUID();

  @Captor private ArgumentCaptor<UUID> keyCaptor;
  @Captor private ArgumentCaptor<String> fingerprintCaptor;
  @Captor private ArgumentCaptor<String> commentCaptor;

  private MockMvc mockMvc;
  private ApprovalService approvalService;
  private TenantContextResolver tenantContextResolver;

  @BeforeEach
  void setUp() {
    approvalService = mock(ApprovalService.class);
    // The controller must resolve the tenant per request from the verified security context
    // (ADR-026), never from a configured or default value. The stubbed resolver is the single
    // tenant authority: every service call must carry its (non-skeleton) tenant id and actor.
    tenantContextResolver = mock(TenantContextResolver.class);
    // The stub is lenient: validation-first and non-tenant paths never reach the resolver.
    lenient()
        .when(tenantContextResolver.resolveFromAuthentication(any()))
        .thenReturn(new TenantContext(TENANT, "test-actor"));
    ApprovalController controller = new ApprovalController(approvalService, tenantContextResolver);
    mockMvc =
        MockMvcBuilders.standaloneSetup(controller)
            .setControllerAdvice(new GlobalExceptionHandler())
            .setValidator(new LocalValidatorFactoryBean())
            .build();
  }

  @Test
  void approve_returns_200_with_the_persisted_decision() throws Exception {
    when(approvalService.approve(
            eq(TENANT), eq("test-actor"), eq(RUN), eq(APPROVAL), isNull(), isNull(), isNull()))
        .thenReturn(decided());

    mockMvc
        .perform(
            post("/api/v1/runs/{runId}/approvals/{approvalId}", RUN, APPROVAL)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"decision\":\"approve\"}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.approvalId").value(APPROVAL.toString()))
        .andExpect(jsonPath("$.runId").value(RUN.toString()))
        .andExpect(jsonPath("$.stepKey").value("send-report"))
        .andExpect(jsonPath("$.status").value("APPROVED"))
        .andExpect(jsonPath("$.decisionActor").value("test-actor"))
        .andExpect(jsonPath("$.decisionComment").value("ok"));

    // An unkeyed approve carries no key, no fingerprint and no comment to the service.
    verify(approvalService)
        .approve(
            eq(TENANT),
            eq("test-actor"),
            eq(RUN),
            eq(APPROVAL),
            commentCaptor.capture(),
            isNull(),
            isNull());
    assertThat(commentCaptor.getValue()).isNull();
  }

  @Test
  void approve_with_idempotency_key_passes_the_key_and_a_fingerprint() throws Exception {
    UUID key = UUID.randomUUID();
    when(approvalService.approve(
            any(), any(), any(), any(), any(), eq(key), fingerprintCaptor.capture()))
        .thenReturn(decided());

    mockMvc
        .perform(
            post("/api/v1/runs/{runId}/approvals/{approvalId}", RUN, APPROVAL)
                .contentType(MediaType.APPLICATION_JSON)
                .header("Idempotency-Key", key.toString())
                .content("{\"decision\":\"approve\",\"comment\":\"ship it\"}"))
        .andExpect(status().isOk());

    verify(approvalService)
        .approve(
            eq(TENANT),
            eq("test-actor"),
            eq(RUN),
            eq(APPROVAL),
            eq("ship it"),
            keyCaptor.capture(),
            fingerprintCaptor.capture());
    assertThat(keyCaptor.getValue()).isEqualTo(key);
    // The fingerprint binds the approval id and the payload, so a key reused across two approvals
    // can never replay as the same request.
    assertThat(fingerprintCaptor.getValue()).isNotBlank();
  }

  @Test
  void the_same_logical_payload_fingerprints_identically_regardless_of_wire_format()
      throws Exception {
    UUID key = UUID.randomUUID();
    when(approvalService.approve(
            any(), any(), any(), any(), any(), eq(key), fingerprintCaptor.capture()))
        .thenReturn(decided());

    mockMvc
        .perform(
            post("/api/v1/runs/{runId}/approvals/{approvalId}", RUN, APPROVAL)
                .contentType(MediaType.APPLICATION_JSON)
                .header("Idempotency-Key", key.toString())
                .content("{\"decision\":\"approve\",\"comment\":\"ship it\"}"))
        .andExpect(status().isOk());
    // the same logical payload in a different property order / spacing must fingerprint identically
    mockMvc
        .perform(
            post("/api/v1/runs/{runId}/approvals/{approvalId}", RUN, APPROVAL)
                .contentType(MediaType.APPLICATION_JSON)
                .header("Idempotency-Key", key.toString())
                .content("{ \"comment\" : \"ship it\" , \"decision\" : \"approve\" }"))
        .andExpect(status().isOk());

    assertThat(fingerprintCaptor.getAllValues()).hasSize(2);
    assertThat(fingerprintCaptor.getAllValues().get(1))
        .isEqualTo(fingerprintCaptor.getAllValues().get(0));
  }

  @Test
  void reject_routes_to_the_reject_half_and_returns_200_with_the_decision() throws Exception {
    when(approvalService.reject(
            eq(TENANT), eq("test-actor"), eq(RUN), eq(APPROVAL), isNull(), isNull(), isNull()))
        .thenReturn(rejected());

    mockMvc
        .perform(
            post("/api/v1/runs/{runId}/approvals/{approvalId}", RUN, APPROVAL)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"decision\":\"reject\"}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.approvalId").value(APPROVAL.toString()))
        .andExpect(jsonPath("$.status").value("REJECTED"));

    verify(approvalService)
        .reject(eq(TENANT), eq("test-actor"), eq(RUN), eq(APPROVAL), isNull(), isNull(), isNull());
    verify(approvalService, never()).approve(any(), any(), any(), any(), any(), any(), any());
  }

  @Test
  void an_unknown_decision_is_a_400() throws Exception {
    mockMvc
        .perform(
            post("/api/v1/runs/{runId}/approvals/{approvalId}", RUN, APPROVAL)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"decision\":\"maybe\"}"))
        .andExpect(status().isBadRequest());

    verify(approvalService, never()).approve(any(), any(), any(), any(), any(), any(), any());
    verify(approvalService, never()).reject(any(), any(), any(), any(), any(), any(), any());
  }

  @Test
  void a_malformed_body_is_a_400() throws Exception {
    mockMvc
        .perform(
            post("/api/v1/runs/{runId}/approvals/{approvalId}", RUN, APPROVAL)
                .contentType(MediaType.APPLICATION_JSON)
                .content("not json"))
        .andExpect(status().isBadRequest());
  }

  @Test
  void a_malformed_idempotency_key_is_a_400() throws Exception {
    mockMvc
        .perform(
            post("/api/v1/runs/{runId}/approvals/{approvalId}", RUN, APPROVAL)
                .contentType(MediaType.APPLICATION_JSON)
                .header("Idempotency-Key", "not-a-uuid")
                .content("{\"decision\":\"approve\"}"))
        .andExpect(status().isBadRequest());
  }

  /**
   * A cross-tenant approval is reported exactly like a missing one: {@code 404} with {@code
   * error_class: not_found}, and the body carries nothing that identifies the resource — not the
   * approval id, not the run, not the decision (the 403/404 masking policy, invariant 1). The
   * tenant-scoped lookup misses, so the caller cannot tell a foreign approval from a non-existent
   * one by the status or the problem body.
   */
  @Test
  void approve_cross_tenant_approval_is_not_found_identical_to_missing() throws Exception {
    when(approvalService.approve(
            eq(TENANT), eq("test-actor"), eq(RUN), eq(APPROVAL), any(), any(), any()))
        .thenThrow(
            new ResponseStatusException(
                HttpStatus.NOT_FOUND, "approval " + APPROVAL + " was not found for this tenant"));

    mockMvc
        .perform(
            post("/api/v1/runs/{runId}/approvals/{approvalId}", RUN, APPROVAL)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"decision\":\"approve\"}"))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.error_class").value("not_found"))
        .andExpect(jsonPath("$.approvalId").doesNotExist())
        .andExpect(jsonPath("$.runId").doesNotExist())
        .andExpect(jsonPath("$.stepKey").doesNotExist())
        .andExpect(jsonPath("$.decisionActor").doesNotExist())
        .andExpect(jsonPath("$.decisionComment").doesNotExist());

    // the service received the configured tenant: the endpoint never passes anything from the
    // request
    verify(approvalService)
        .approve(eq(TENANT), eq("test-actor"), eq(RUN), eq(APPROVAL), any(), any(), any());
  }

  /**
   * The same masking applies to the reject path: a cross-tenant approval cannot be rejected either.
   * The service raises a {@code 404} (the tenant-scoped lookup misses), so the caller gets the
   * identical not-found problem as for a missing approval, without the decision being visible.
   */
  @Test
  void reject_cross_tenant_approval_is_not_found_identical_to_missing() throws Exception {
    when(approvalService.reject(
            eq(TENANT), eq("test-actor"), eq(RUN), eq(APPROVAL), any(), any(), any()))
        .thenThrow(
            new ResponseStatusException(
                HttpStatus.NOT_FOUND, "approval " + APPROVAL + " was not found for this tenant"));

    mockMvc
        .perform(
            post("/api/v1/runs/{runId}/approvals/{approvalId}", RUN, APPROVAL)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"decision\":\"reject\"}"))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.error_class").value("not_found"))
        .andExpect(jsonPath("$.approvalId").doesNotExist())
        .andExpect(jsonPath("$.runId").doesNotExist())
        .andExpect(jsonPath("$.stepKey").doesNotExist())
        .andExpect(jsonPath("$.decisionActor").doesNotExist())
        .andExpect(jsonPath("$.decisionComment").doesNotExist());

    verify(approvalService)
        .reject(eq(TENANT), eq("test-actor"), eq(RUN), eq(APPROVAL), any(), any(), any());
  }

  // --- listApprovals (S16-03 follow-up: approval discovery) ------------------------------------

  @Test
  void list_approvals_returns_the_page_with_the_safe_summary_fields() throws Exception {
    ApprovalSummaryDto pending =
        new ApprovalSummaryDto(
            APPROVAL,
            "send-report",
            ApprovalStatus.PENDING,
            "Send the quarterly report",
            "test-requester",
            OffsetDateTime.parse("2026-12-13T12:00:00Z"),
            OffsetDateTime.parse("2026-12-12T11:00:00Z"),
            null,
            null,
            null);
    ApprovalSummaryDto decidedItem =
        new ApprovalSummaryDto(
            UUID.randomUUID(),
            "notify-audit",
            ApprovalStatus.APPROVED,
            "Notify the audit channel",
            "test-requester",
            OffsetDateTime.parse("2026-12-13T12:00:00Z"),
            OffsetDateTime.parse("2026-12-12T10:00:00Z"),
            "test-actor",
            OffsetDateTime.parse("2026-12-12T10:30:00Z"),
            "ok");
    when(approvalService.listApprovals(eq(TENANT), eq(RUN), eq(0), eq(20)))
        .thenReturn(new ApprovalPageDto(List.of(pending, decidedItem), 0, 20, 2, 1, false));

    mockMvc
        .perform(get("/api/v1/runs/{runId}/approvals", RUN))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].id").value(APPROVAL.toString()))
        .andExpect(jsonPath("$.items[0].stepKey").value("send-report"))
        .andExpect(jsonPath("$.items[0].status").value("PENDING"))
        .andExpect(jsonPath("$.items[0].action").value("Send the quarterly report"))
        .andExpect(jsonPath("$.items[0].requester").value("test-requester"))
        .andExpect(jsonPath("$.items[0].expiry").exists())
        .andExpect(jsonPath("$.items[0].createdAt").exists())
        .andExpect(jsonPath("$.items[1].status").value("APPROVED"))
        .andExpect(jsonPath("$.items[1].decisionActor").value("test-actor"))
        .andExpect(jsonPath("$.items[1].decisionComment").value("ok"))
        .andExpect(jsonPath("$.page").value(0))
        .andExpect(jsonPath("$.size").value(20))
        .andExpect(jsonPath("$.totalElements").value(2))
        .andExpect(jsonPath("$.totalPages").value(1))
        .andExpect(jsonPath("$.hasNext").value(false))
        // Review Focus 4 (shape assertion): the wire format carries none of the internal
        // columns — the decision path's guards (payload fingerprint, idempotency pair,
        // optimistic-lock version, creator identity, tenant) never surface (invariant 8).
        .andExpect(content().string(not(containsString("payloadFingerprint"))))
        .andExpect(content().string(not(containsString("payload_fingerprint"))))
        .andExpect(content().string(not(containsString("idempotencyKey"))))
        .andExpect(content().string(not(containsString("idempotency_key"))))
        .andExpect(content().string(not(containsString("version"))))
        .andExpect(content().string(not(containsString("createdBy"))))
        .andExpect(content().string(not(containsString("created_by"))))
        .andExpect(content().string(not(containsString("tenantId"))));

    // The verified tenant (never a request-supplied one) and the default page window reach
    // the service.
    verify(approvalService).listApprovals(eq(TENANT), eq(RUN), eq(0), eq(20));
  }

  @Test
  void list_approvals_passes_the_pagination_parameters_to_the_service() throws Exception {
    when(approvalService.listApprovals(any(), eq(RUN), eq(2), eq(5)))
        .thenReturn(new ApprovalPageDto(List.of(), 2, 5, 0, 0, false));

    mockMvc
        .perform(get("/api/v1/runs/{runId}/approvals", RUN).param("page", "2").param("size", "5"))
        .andExpect(status().isOk());

    verify(approvalService).listApprovals(eq(TENANT), eq(RUN), eq(2), eq(5));
  }

  @Test
  void list_approvals_negative_page_is_a_bad_request() throws Exception {
    when(approvalService.listApprovals(any(), eq(RUN), eq(-1), eq(20)))
        .thenThrow(
            new ResponseStatusException(
                HttpStatus.BAD_REQUEST,
                "page must be zero-based and non-negative, size at least 1"));

    // A malformed pagination request is a 400 validation problem, never a silent empty page.
    mockMvc
        .perform(get("/api/v1/runs/{runId}/approvals", RUN).param("page", "-1"))
        .andExpect(status().isBadRequest());

    verify(approvalService).listApprovals(eq(TENANT), eq(RUN), eq(-1), eq(20));
  }

  @Test
  void list_approvals_zero_size_is_a_bad_request() throws Exception {
    when(approvalService.listApprovals(any(), eq(RUN), eq(0), eq(0)))
        .thenThrow(
            new ResponseStatusException(
                HttpStatus.BAD_REQUEST,
                "page must be zero-based and non-negative, size at least 1"));

    mockMvc
        .perform(get("/api/v1/runs/{runId}/approvals", RUN).param("size", "0"))
        .andExpect(status().isBadRequest());

    verify(approvalService).listApprovals(eq(TENANT), eq(RUN), eq(0), eq(0));
  }

  /**
   * The same masking as the decision path: a run of another tenant is indistinguishable from a
   * missing one — {@code 404} with {@code error_class: not_found}, and the body carries nothing
   * that identifies the resource (invariant 1, the 403/404 masking policy).
   */
  @Test
  void list_approvals_cross_tenant_run_is_not_found_identical_to_missing() throws Exception {
    when(approvalService.listApprovals(eq(TENANT), eq(RUN), eq(0), eq(20)))
        .thenThrow(
            new ResponseStatusException(
                HttpStatus.NOT_FOUND, "run " + RUN + " was not found for this tenant"));

    mockMvc
        .perform(get("/api/v1/runs/{runId}/approvals", RUN))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.error_class").value("not_found"))
        .andExpect(jsonPath("$.items").doesNotExist());

    // The service received the resolved tenant: the endpoint never passes anything from the
    // request.
    verify(approvalService).listApprovals(eq(TENANT), eq(RUN), eq(0), eq(20));
  }

  private static ApprovalDecisionDto decided() {
    return new ApprovalDecisionDto(
        APPROVAL,
        RUN,
        "send-report",
        ApprovalStatus.APPROVED,
        "test-actor",
        OffsetDateTime.parse("2026-11-14T12:00:00Z"),
        "ok");
  }

  private static ApprovalDecisionDto rejected() {
    return new ApprovalDecisionDto(
        APPROVAL,
        RUN,
        "send-report",
        ApprovalStatus.REJECTED,
        "test-actor",
        OffsetDateTime.parse("2026-11-14T12:00:00Z"),
        null);
  }

  /**
   * The resolver is the single tenant authority: when it refuses the request (no verifiable
   * context), the endpoint must fail with a {@code 401} rather than fall back to a configured or
   * default tenant. A fallback here would let a request mutate another tenant's data.
   */
  @Test
  void resolver_refusal_yields_unauthorized_not_a_fallback_tenant() throws Exception {
    when(tenantContextResolver.resolveFromAuthentication(any()))
        .thenThrow(new ResponseStatusException(HttpStatus.UNAUTHORIZED));

    mockMvc
        .perform(
            post("/api/v1/runs/{runId}/approvals/{approvalId}", RUN, APPROVAL)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"decision\":\"approve\"}"))
        .andExpect(status().isUnauthorized());

    verify(approvalService, never()).approve(any(), any(), any(), any(), any(), any(), any());
  }
}
