package com.example.agentflow.workflowexecution.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.notNull;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.agentflow.common.error.GlobalExceptionHandler;
import com.example.agentflow.common.rate_limit.VerifiedTenantScope;
import com.example.agentflow.identity.application.TenantContext;
import com.example.agentflow.identity.application.TenantContextResolver;
import com.example.agentflow.workflowexecution.application.AttemptRecord;
import com.example.agentflow.workflowexecution.application.CreateRunRequest;
import com.example.agentflow.workflowexecution.application.RunDto;
import com.example.agentflow.workflowexecution.application.RunResultDto;
import com.example.agentflow.workflowexecution.application.RunService;
import com.example.agentflow.workflowexecution.application.StepPageDto;
import com.example.agentflow.workflowexecution.application.StepRecord;
import com.example.agentflow.workflowexecution.domain.WorkflowRunState;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.validation.beanvalidation.LocalValidatorFactoryBean;
import org.springframework.web.server.ResponseStatusException;

/**
 * Verifies the create-run endpoint against {@link WorkflowRunController} in isolation with {@link
 * MockMvc}. The endpoint returns {@code 202 Accepted} (invariant 11) with the run, answers
 * idempotently under the {@code Idempotency-Key}, renders a {@code 409 conflict} when the service
 * reports a payload mismatch, and a {@code 400} when the body is not the expected JSON. The service
 * is Mockito-mocked so the path never touches a database.
 */
@ExtendWith(MockitoExtension.class)
class WorkflowRunControllerTest {

  private static final UUID TENANT = UUID.fromString("11111111-2222-4333-8444-555555555555");
  private static final UUID WORKFLOW = UUID.randomUUID();

  @Captor private ArgumentCaptor<CreateRunRequest> requestCaptor;
  @Captor private ArgumentCaptor<String> fingerprintCaptor;

  private MockMvc mockMvc;
  private RunService runService;
  private WorkflowRunController controller;
  private TenantContextResolver tenantContextResolver;

  @BeforeEach
  void setUp() {
    runService = Mockito.mock(RunService.class);
    // The controller must resolve the tenant per request from the verified security context
    // (ADR-026), never from a configured or default value. The stubbed resolver is the single
    // tenant authority: every service call must carry its (non-skeleton) tenant id and actor.
    tenantContextResolver = Mockito.mock(TenantContextResolver.class);
    // The stub is lenient: validation-first and non-tenant paths never reach the resolver.
    lenient()
        .when(tenantContextResolver.resolveFromAuthentication(any()))
        .thenReturn(new TenantContext(TENANT, "test-actor"));
    controller = new WorkflowRunController(runService, tenantContextResolver);
    mockMvc =
        MockMvcBuilders.standaloneSetup(controller)
            .setControllerAdvice(new GlobalExceptionHandler())
            .setValidator(new LocalValidatorFactoryBean())
            .build();
  }

  @Test
  void create_without_key_returns_202_accepted_with_a_queued_run() throws Exception {
    RunDto run = queuedRun();
    when(runService.createRun(any(), any(), any(), isNull(), isNull())).thenReturn(run);

    MockHttpServletRequestBuilder request =
        post("/api/v1/runs").contentType(MediaType.APPLICATION_JSON).content(body());

    mockMvc
        .perform(request)
        .andExpect(status().isAccepted())
        .andExpect(jsonPath("$.id").value(run.id().toString()))
        .andExpect(jsonPath("$.status").value("QUEUED"));

    // An unkeyed create carries no idempotency key, no fingerprint and no trace parent to the
    // service (all three are null on the 5-arg call the controller now makes).
    verify(runService)
        .createRun(eq(TENANT), eq("test-actor"), requestCaptor.capture(), isNull(), isNull());
    assertThat(requestCaptor.getValue().idempotencyKey()).isNull();
    assertThat(requestCaptor.getValue().workflowId()).isEqualTo(WORKFLOW);
  }

  @Test
  void create_with_idempotency_key_header_passes_the_key_and_a_fingerprint() throws Exception {
    UUID key = UUID.randomUUID();
    RunDto run = queuedRun();
    when(runService.createRun(any(), any(), any(), notNull(), isNull())).thenReturn(run);

    mockMvc
        .perform(
            post("/api/v1/runs")
                .contentType(MediaType.APPLICATION_JSON)
                .header("Idempotency-Key", key.toString())
                .content(body()))
        .andExpect(status().isAccepted());

    // The header key is deduplicated under, and a payload fingerprint is computed alongside it; no
    // trace parent is sent, so it arrives null.
    verify(runService)
        .createRun(any(), any(), requestCaptor.capture(), fingerprintCaptor.capture(), isNull());
    assertThat(requestCaptor.getValue().idempotencyKey()).isEqualTo(key);
    assertThat(requestCaptor.getValue().workflowId()).isEqualTo(WORKFLOW);
    assertThat(fingerprintCaptor.getValue()).isNotBlank();
  }

  @Test
  void a_traceparent_header_is_threaded_verbatim_into_the_service() throws Exception {
    // A W3C Trace-Context trace-parent: <version>-<traceId>-<spanId>-<flags>. The controller
    // forwards it untouched to the service so the trace survives into the outbox event headers.
    String trace = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";
    RunDto run = queuedRun();
    when(runService.createRun(any(), any(), any(), any(), eq(trace))).thenReturn(run);

    mockMvc
        .perform(
            post("/api/v1/runs")
                .contentType(MediaType.APPLICATION_JSON)
                .header("traceparent", trace)
                .content(body()))
        .andExpect(status().isAccepted());

    ArgumentCaptor<String> traceCaptor = ArgumentCaptor.forClass(String.class);
    verify(runService)
        .createRun(
            eq(TENANT), eq("test-actor"), requestCaptor.capture(), any(), traceCaptor.capture());
    assertThat(traceCaptor.getValue()).isEqualTo(trace);
    assertThat(requestCaptor.getValue().idempotencyKey()).isNull();
  }

  @Test
  void a_conflict_from_the_service_is_rendered_as_conflict() throws Exception {
    when(runService.createRun(any(), any(), any(), any(), any()))
        .thenThrow(new ResponseStatusException(HttpStatus.CONFLICT));

    mockMvc
        .perform(
            post("/api/v1/runs")
                .contentType(MediaType.APPLICATION_JSON)
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .content(body()))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.error_class").value("conflict"));

    // The service is invoked exactly once with the keyed request and raises the conflict; the
    // controller renders it as a 409 without retrying (a conflict is terminal, non-retryable).
    verify(runService).createRun(any(), any(), any(), any(), any());
  }

  @Test
  void a_malformed_body_is_a_bad_request() throws Exception {
    mockMvc
        .perform(post("/api/v1/runs").contentType(MediaType.APPLICATION_JSON).content("{not json"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error_class").value("validation"));
  }

  @Test
  void a_malformed_idempotency_key_header_is_a_bad_request() throws Exception {
    // A non-UUID header key is a client validation error rendered as Problem Details — never a
    // silent unkeyed create and never a 500 from the raw UUID parse (the approval sibling's
    // precedent, applied to the create-run endpoint).
    mockMvc
        .perform(
            post("/api/v1/runs")
                .contentType(MediaType.APPLICATION_JSON)
                .header("Idempotency-Key", "not-a-uuid")
                .content(body()))
        .andExpect(status().isBadRequest())
        .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
        .andExpect(jsonPath("$.error_class").value("validation"))
        .andExpect(jsonPath("$.retryable").value(false));

    // The malformed key is rejected before any service interaction.
    verify(runService, never()).createRun(any(), any(), any(), any(), any());
  }

  @Test
  void a_blank_idempotency_key_header_is_treated_as_absent() throws Exception {
    // A whitespace-only header must NOT reach the UUID parse and must NOT 400: it is treated as
    // absent, exactly like a create with no key at all.
    RunDto run = queuedRun();
    when(runService.createRun(any(), any(), any(), isNull(), isNull())).thenReturn(run);

    mockMvc
        .perform(
            post("/api/v1/runs")
                .contentType(MediaType.APPLICATION_JSON)
                .header("Idempotency-Key", "   ")
                .content(body()))
        .andExpect(status().isAccepted());

    // Unkeyed create: no idempotency key and no fingerprint reach the service.
    verify(runService)
        .createRun(eq(TENANT), eq("test-actor"), requestCaptor.capture(), isNull(), isNull());
    assertThat(requestCaptor.getValue().idempotencyKey()).isNull();
    assertThat(requestCaptor.getValue().workflowId()).isEqualTo(WORKFLOW);
  }

  @Test
  void cancel_run_returns_202_accepted_with_the_cancelled_snapshot() throws Exception {
    UUID runId = UUID.randomUUID();
    RunDto cancelled =
        new RunDto(
            runId, WORKFLOW, WorkflowRunState.CANCEL_REQUESTED.name(), 1, OffsetDateTime.now());
    when(runService.requestCancellation(any(), eq(runId), any())).thenReturn(cancelled);

    mockMvc
        .perform(post("/api/v1/runs/" + runId + "/cancel"))
        .andExpect(status().isAccepted())
        .andExpect(jsonPath("$.id").value(runId.toString()))
        .andExpect(jsonPath("$.status").value("CANCEL_REQUESTED"));

    // the tenant (from the verified security context) and the configured actor reach the service
    verify(runService).requestCancellation(eq(TENANT), eq(runId), eq("test-actor"));
  }

  @Test
  void get_attempt_history_returns_the_records_for_the_run() throws Exception {
    UUID runId = UUID.randomUUID();
    AttemptRecord attempt =
        new AttemptRecord(
            1, "send_email", "worker-1", "SUCCEEDED", OffsetDateTime.now(), null, 0L, null, null);
    when(runService.getAttemptHistory(any(), eq(runId))).thenReturn(List.of(attempt));

    // The run is loaded tenant-scoped first (invariant 1); the safe error category surfaces, never
    // the secret payload. A clean attempt (errorClass null) is absent from the JSON.
    mockMvc
        .perform(get("/api/v1/runs/" + runId + "/attempts"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[0].attempt").value(1))
        .andExpect(jsonPath("$[0].stepKey").value("send_email"))
        .andExpect(jsonPath("$[0].workerInstance").value("worker-1"))
        .andExpect(jsonPath("$[0].errorClass").doesNotExist());

    verify(runService).getAttemptHistory(eq(TENANT), eq(runId));
  }

  @Test
  void get_attempt_history_on_an_unknown_run_is_a_404() throws Exception {
    UUID runId = UUID.randomUUID();
    when(runService.getAttemptHistory(any(), any()))
        .thenThrow(new ResponseStatusException(HttpStatus.NOT_FOUND));

    // A run of another tenant (or one that does not exist) is indistinguishable from a missing run
    // and is a 404, never a leak (invariant 1).
    mockMvc
        .perform(get("/api/v1/runs/" + runId + "/attempts"))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.error_class").value("not_found"));

    verify(runService).getAttemptHistory(any(), any());
  }

  /**
   * A run that belongs to another tenant is reported exactly like a missing one: {@code 404} with
   * {@code error_class: not_found}, and the body carries nothing that identifies the resource — not
   * its id, its status or its workflow (the 403/404 masking policy, invariant 1). The tenant-scoped
   * lookup returns empty for the wrong tenant, so the caller cannot tell a foreign resource from a
   * non-existent one by the status or the problem body.
   */
  @Test
  void get_run_cross_tenant_is_not_found_identical_to_missing() throws Exception {
    UUID runId = UUID.randomUUID();
    when(runService.getRun(eq(TENANT), eq(runId)))
        .thenThrow(
            new ResponseStatusException(
                HttpStatus.NOT_FOUND, "no run with id " + runId + " for this tenant"));

    mockMvc
        .perform(get("/api/v1/runs/" + runId))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.error_class").value("not_found"))
        // no run fields leak through the error body
        .andExpect(jsonPath("$.id").doesNotExist())
        .andExpect(jsonPath("$.workflowId").doesNotExist())
        .andExpect(jsonPath("$.attempt").doesNotExist());

    // the service received the configured tenant, never a tenant from the request
    verify(runService).getRun(eq(TENANT), eq(runId));
  }

  /**
   * A cross-tenant run cannot be cancelled either: the service raises a {@code 404} (the tenant-
   * scoped lookup misses), so the caller gets the identical not-found problem as for a missing run,
   * without the run's data. The cancel path passes the configured tenant and the {@code actor} to
   * the service — never anything from the request.
   */
  @Test
  void cancel_cross_tenant_run_is_not_found_identical_to_missing() throws Exception {
    UUID runId = UUID.randomUUID();
    when(runService.requestCancellation(eq(TENANT), eq(runId), eq("test-actor")))
        .thenThrow(
            new ResponseStatusException(
                HttpStatus.NOT_FOUND, "no run with id " + runId + " for this tenant"));

    mockMvc
        .perform(post("/api/v1/runs/" + runId + "/cancel"))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.error_class").value("not_found"))
        .andExpect(jsonPath("$.id").doesNotExist())
        .andExpect(jsonPath("$.workflowId").doesNotExist())
        .andExpect(jsonPath("$.attempt").doesNotExist());

    verify(runService).requestCancellation(eq(TENANT), eq(runId), eq("test-actor"));
  }

  @Test
  void create_reuses_the_tenant_the_interceptor_stashed_and_skips_the_resolver() throws Exception {
    // Simulate the rate-limit interceptor having gated this same request (S14-15): the verified
    // tenant is carried in the request attribute, so the controller must NOT re-run the identical
    // tenant gate. The resolver is never called; the run is created under the stashed tenant.
    UUID stashed = UUID.randomUUID();
    RunDto run = queuedRun();
    when(runService.createRun(any(), any(), any(), isNull(), isNull())).thenReturn(run);

    mockMvc
        .perform(
            post("/api/v1/runs")
                .requestAttr(VerifiedTenantScope.ATTRIBUTE, stashed)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body()))
        .andExpect(status().isAccepted());

    verify(tenantContextResolver, never()).resolveFromAuthentication(any());
    verify(runService).createRun(eq(stashed), any(), requestCaptor.capture(), isNull(), isNull());
  }

  @Test
  void create_on_the_stashed_path_derives_the_actor_from_the_jwt() throws Exception {
    // The stashed path trusts the interceptor's tenant, but still derives the actor from the
    // verified JWT alone (never the request body): same contract as the resolver, cheaper path.
    UUID stashed = UUID.randomUUID();
    Jwt jwt =
        Jwt.withTokenValue("test-token")
            .header("alg", "RS256")
            .subject("stash-actor")
            .issuedAt(Instant.now())
            .expiresAt(Instant.now().plusSeconds(300))
            .build();
    SecurityContextHolder.getContext()
        .setAuthentication(new UsernamePasswordAuthenticationToken(jwt, null, List.of()));
    try {
      RunDto run = queuedRun();
      when(runService.createRun(any(), any(), any(), isNull(), isNull())).thenReturn(run);

      mockMvc
          .perform(
              post("/api/v1/runs")
                  .requestAttr(VerifiedTenantScope.ATTRIBUTE, stashed)
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(body()))
          .andExpect(status().isAccepted());

      verify(tenantContextResolver, never()).resolveFromAuthentication(any());
      verify(runService)
          .createRun(eq(stashed), eq("stash-actor"), requestCaptor.capture(), isNull(), isNull());
    } finally {
      SecurityContextHolder.clearContext();
    }
  }

  // --- getSteps / getResult (S16-02 WS3, plan §9.2/§9.3) --------------------------------------

  @Test
  void get_steps_returns_the_page_with_the_safe_step_fields() throws Exception {
    UUID runId = UUID.randomUUID();
    StepPageDto page =
        new StepPageDto(
            List.of(
                new StepRecord(
                    "retrieve-1",
                    "SUCCEEDED",
                    1,
                    null,
                    null,
                    "{\"query\":\"q\"}",
                    false,
                    "1",
                    OffsetDateTime.now(),
                    null),
                new StepRecord(
                    "tool-1",
                    "SUCCEEDED",
                    1,
                    null,
                    null,
                    "{\"tool\":\"calculator\",\"result\":4200}",
                    false,
                    "1",
                    OffsetDateTime.now(),
                    null),
                new StepRecord(
                    "finalize-1",
                    "SUCCEEDED",
                    1,
                    "tool_error",
                    "redacted reason",
                    null,
                    true,
                    "1",
                    OffsetDateTime.now(),
                    null)),
            0,
            20,
            3,
            1,
            false,
            false);
    when(runService.getSteps(any(), eq(runId), eq(0), eq(20))).thenReturn(page);

    mockMvc
        .perform(get("/api/v1/runs/" + runId + "/steps"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].stepKey").value("retrieve-1"))
        .andExpect(jsonPath("$.items[0].status").value("SUCCEEDED"))
        .andExpect(jsonPath("$.items[0].attempt").value(1))
        .andExpect(jsonPath("$.items[0].outputInline").value("{\"query\":\"q\"}"))
        .andExpect(jsonPath("$.items[0].outputExternalized").value(false))
        .andExpect(jsonPath("$.items[0].outputSchemaVersion").value("1"))
        .andExpect(jsonPath("$.items[2].errorCode").value("tool_error"))
        .andExpect(jsonPath("$.items[2].errorSummary").value("redacted reason"))
        .andExpect(jsonPath("$.items[2].outputExternalized").value(true))
        .andExpect(jsonPath("$.page").value(0))
        .andExpect(jsonPath("$.size").value(20))
        .andExpect(jsonPath("$.totalElements").value(3))
        .andExpect(jsonPath("$.totalPages").value(1))
        .andExpect(jsonPath("$.hasNext").value(false))
        .andExpect(jsonPath("$.hasPrevious").value(false))
        // The internal fields never surface: StepRecord declares no such fields at all, so they
        // cannot leak into the JSON (no-internal-keys-at-the-HTTP-boundary convention).
        .andExpect(content().string(not(containsString("outputRef"))))
        .andExpect(content().string(not(containsString("inputHash"))))
        .andExpect(content().string(not(containsString("leaseEpoch"))))
        .andExpect(content().string(not(containsString("createdBy"))));

    // The verified tenant (never a request-supplied one) and the default page window reach the
    // service.
    verify(runService).getSteps(eq(TENANT), eq(runId), eq(0), eq(20));
  }

  @Test
  void get_steps_passes_the_pagination_parameters_to_the_service() throws Exception {
    UUID runId = UUID.randomUUID();
    when(runService.getSteps(any(), eq(runId), eq(2), eq(5)))
        .thenReturn(new StepPageDto(List.of(), 2, 5, 0, 0, false, false));

    mockMvc
        .perform(get("/api/v1/runs/" + runId + "/steps").param("page", "2").param("size", "5"))
        .andExpect(status().isOk());

    verify(runService).getSteps(eq(TENANT), eq(runId), eq(2), eq(5));
  }

  @Test
  void get_steps_malformed_pagination_is_a_bad_request() throws Exception {
    UUID runId = UUID.randomUUID();
    when(runService.getSteps(any(), eq(runId), eq(-1), eq(20)))
        .thenThrow(
            new ResponseStatusException(
                HttpStatus.BAD_REQUEST, "pagination must use page >= 0 and size >= 1"));

    // A malformed pagination request is a 400 validation problem, never a silent empty page.
    mockMvc
        .perform(get("/api/v1/runs/" + runId + "/steps").param("page", "-1"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error_class").value("validation"));

    verify(runService).getSteps(eq(TENANT), eq(runId), eq(-1), eq(20));
  }

  @Test
  void get_steps_cross_tenant_is_not_found_identical_to_missing() throws Exception {
    UUID foreign = UUID.randomUUID();
    UUID missing = UUID.randomUUID();
    when(runService.getSteps(eq(TENANT), eq(foreign), eq(0), eq(20)))
        .thenThrow(
            new ResponseStatusException(
                HttpStatus.NOT_FOUND, "no run with id " + foreign + " for this tenant"));
    when(runService.getSteps(eq(TENANT), eq(missing), eq(0), eq(20)))
        .thenThrow(
            new ResponseStatusException(
                HttpStatus.NOT_FOUND, "no run with id " + missing + " for this tenant"));

    String foreignBody =
        mockMvc
            .perform(get("/api/v1/runs/" + foreign + "/steps"))
            .andExpect(status().isNotFound())
            .andExpect(jsonPath("$.error_class").value("not_found"))
            .andExpect(jsonPath("$.items").doesNotExist())
            .andReturn()
            .getResponse()
            .getContentAsString();
    String missingBody =
        mockMvc
            .perform(get("/api/v1/runs/" + missing + "/steps"))
            .andExpect(status().isNotFound())
            .andExpect(jsonPath("$.error_class").value("not_found"))
            .andExpect(jsonPath("$.items").doesNotExist())
            .andReturn()
            .getResponse()
            .getContentAsString();

    // Identical apart from the echoed requested id and the per-request correlation id: the same
    // status, the same error class and the same problem shape — a foreign run is
    // indistinguishable from a missing one (invariant 1, the 403/404 masking policy).
    assertThat(maskedProblemBody(foreignBody, foreign))
        .isEqualTo(maskedProblemBody(missingBody, missing));
  }

  @Test
  void get_steps_with_a_malformed_run_id_is_a_bad_request() throws Exception {
    // A non-UUID path value is a client validation error, not a 404 (the DocumentStatusController
    // precedent): the global handler classifies the conversion failure as validation.
    mockMvc
        .perform(get("/api/v1/runs/not-a-uuid/steps"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error_class").value("validation"));

    verify(runService, never()).getSteps(any(), any(), anyInt(), anyInt());
  }

  @Test
  void get_result_returns_the_result_for_a_succeeded_run() throws Exception {
    UUID runId = UUID.randomUUID();
    RunResultDto result =
        new RunResultDto(
            runId,
            "SUCCEEDED",
            "finalize-1",
            "{\"summary\":\"the answer\",\"citations\":[]}",
            false,
            "1");
    when(runService.getResult(any(), eq(runId))).thenReturn(result);

    mockMvc
        .perform(get("/api/v1/runs/" + runId + "/result"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.runId").value(runId.toString()))
        .andExpect(jsonPath("$.status").value("SUCCEEDED"))
        .andExpect(jsonPath("$.stepKey").value("finalize-1"))
        .andExpect(jsonPath("$.output").value("{\"summary\":\"the answer\",\"citations\":[]}"))
        .andExpect(jsonPath("$.outputExternalized").value(false))
        .andExpect(jsonPath("$.outputSchemaVersion").value("1"))
        // The internal storage reference never surfaces (no-internal-keys convention).
        .andExpect(content().string(not(containsString("outputRef"))))
        .andExpect(content().string(not(containsString("bucket"))));

    verify(runService).getResult(eq(TENANT), eq(runId));
  }

  @Test
  void get_result_of_a_run_that_has_not_succeeded_is_a_conflict() throws Exception {
    UUID runId = UUID.randomUUID();
    when(runService.getResult(any(), eq(runId)))
        .thenThrow(
            new ResponseStatusException(
                HttpStatus.CONFLICT,
                "the run is in state RUNNING; the result is available only once the run has"
                    + " SUCCEEDED"));

    // The wrong-state gate: a run that has not reached SUCCEEDED carries no result yet.
    mockMvc
        .perform(get("/api/v1/runs/" + runId + "/result"))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.error_class").value("conflict"));
  }

  @Test
  void get_result_cross_tenant_is_not_found_identical_to_missing() throws Exception {
    UUID foreign = UUID.randomUUID();
    UUID missing = UUID.randomUUID();
    when(runService.getResult(eq(TENANT), eq(foreign)))
        .thenThrow(
            new ResponseStatusException(
                HttpStatus.NOT_FOUND, "no run with id " + foreign + " for this tenant"));
    when(runService.getResult(eq(TENANT), eq(missing)))
        .thenThrow(
            new ResponseStatusException(
                HttpStatus.NOT_FOUND, "no run with id " + missing + " for this tenant"));

    String foreignBody =
        mockMvc
            .perform(get("/api/v1/runs/" + foreign + "/result"))
            .andExpect(status().isNotFound())
            .andExpect(jsonPath("$.error_class").value("not_found"))
            .andExpect(jsonPath("$.output").doesNotExist())
            .andReturn()
            .getResponse()
            .getContentAsString();
    String missingBody =
        mockMvc
            .perform(get("/api/v1/runs/" + missing + "/result"))
            .andExpect(status().isNotFound())
            .andExpect(jsonPath("$.error_class").value("not_found"))
            .andExpect(jsonPath("$.output").doesNotExist())
            .andReturn()
            .getResponse()
            .getContentAsString();

    // Identical apart from the echoed requested id and the per-request correlation id: the same
    // status, the same error class and the same problem shape (invariant 1).
    assertThat(maskedProblemBody(foreignBody, foreign))
        .isEqualTo(maskedProblemBody(missingBody, missing));
  }

  /**
   * Normalises a Problem Details body for the masking comparison: the echoed requested run id and
   * the per-request {@code correlation_id} (a fresh UUID per request by design, invariant 9) are
   * the only legitimate per-request differences; everything else must match byte for byte.
   */
  private static String maskedProblemBody(String body, UUID echoedRunId) {
    return body.replace(echoedRunId.toString(), "<id>")
        .replaceAll("\"correlation_id\":\"[0-9a-f-]+\"", "\"correlation_id\":\"<cid>\"");
  }

  private static RunDto queuedRun() {
    return new RunDto(
        UUID.randomUUID(), WORKFLOW, WorkflowRunState.QUEUED.name(), 1, OffsetDateTime.now());
  }

  private static String body() {
    return "{\"workflowId\":\"" + WORKFLOW + "\"}";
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
        .perform(post("/api/v1/runs").contentType(MediaType.APPLICATION_JSON).content(body()))
        .andExpect(status().isUnauthorized());

    verify(runService, never()).createRun(any(), any(), any(), any(), any());
  }
}
