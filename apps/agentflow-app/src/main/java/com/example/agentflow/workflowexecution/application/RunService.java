package com.example.agentflow.workflowexecution.application;

import com.example.agentflow.messaging.application.CorrelationHeaders;
import com.example.agentflow.messaging.application.MessagingTracing;
import com.example.agentflow.messaging.application.OutboxService;
import com.example.agentflow.messaging.domain.OutboxEvent;
import com.example.agentflow.workflowdefinition.application.WorkflowVersionDto;
import com.example.agentflow.workflowdefinition.application.WorkflowVersionService;
import com.example.agentflow.workflowdefinition.domain.WorkflowGraph;
import com.example.agentflow.workflowdefinition.domain.WorkflowNode;
import com.example.agentflow.workflowexecution.domain.BudgetCheckResult;
import com.example.agentflow.workflowexecution.domain.QuotaCheckResult;
import com.example.agentflow.workflowexecution.domain.WorkflowRunState;
import com.example.agentflow.workflowexecution.persistence.CheckpointSnapshot;
import com.example.agentflow.workflowexecution.persistence.IdempotentRunView;
import com.example.agentflow.workflowexecution.persistence.RunView;
import com.example.agentflow.workflowexecution.persistence.StepReadRow;
import com.example.agentflow.workflowexecution.persistence.WorkflowRunRepository;
import com.example.agentflow.workflowexecution.persistence.WorkflowStepAttemptHistoryRepository;
import com.example.agentflow.workflowexecution.persistence.WorkflowStepRunRepository;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * Create a workflow run (S06-05) with an idempotent create-run contract (S06-06).
 *
 * <p>The single entry point to create a run. Each call:
 *
 * <ol>
 *   <li>requires a database ({@code 503} if none, S01-02);
 *   <li>pins the run to the tenant's single <b>active</b> workflow version through {@link
 *       WorkflowVersionService#getActiveVersion} ({@code 404} if none — a run is never created
 *       against a draft or a foreign version, invariant 13);
 *   <li>inserts the run in status {@code QUEUED} with {@code attempt = 1} through {@link
 *       WorkflowRunRepository#create}; and
 *   <li>appends the {@code workflow.run.requested.v1} event to the transactional outbox through
 *       {@link OutboxService#enqueue(OutboxEvent)}.
 * </ol>
 *
 * <p>Because both writes run inside one {@link Transactional} method with the default {@code
 * REQUIRED} propagation, the run and its event commit atomically — a run is never committed without
 * its outbox event and an event is never committed without durable state (invariant 3). The run id
 * is generated up front (stable across a retry) and returned only after the commit.
 *
 * <p><b>Idempotent under {@code Idempotency-Key} (S06-06).</b> The idempotency decision is owned by
 * {@link IdempotencyKeyService}, to which {@code createRun} delegates: on a key it asks the service
 * to look the run up by {@code (tenant_id, idempotency_key)} and to answer the replay. The service
 * replays a stored run with the <b>same payload fingerprint</b> (the original {@link RunDto} is
 * returned and neither a second run nor a second event is produced, so a client that retries a lost
 * response succeeds cleanly), rejects a stored run with a <b>different payload fingerprint</b>
 * under the same key with a permanent {@code 409} conflict (a reused key claims the payload too),
 * and answers {@link Optional#empty()} when no run exists yet so {@code createRun} falls through to
 * the normal create. The insert is the sole creation path, so a concurrent duplicate create
 * collides on the {@code UNIQUE (tenant_id, idempotency_key)} constraint; that collision is
 * resolved by asking the service again for the winner (replay on match, {@code 409} on mismatch)
 * instead of surfacing a raw database error.
 *
 * <p>The {@code tenantId} comes from the verified security context; it is never taken from the
 * request body or headers (invariant 1). The payload fingerprint is a SHA-256 of the request
 * payload &mdash; an opaque, tenant-scoped digest, never a secret, a full prompt or a full document
 * (invariant 8). The stored fingerprint and the {@code Idempotency-Key} are never used as an
 * authorization source.
 */
@Service
public class RunService {

  private final WorkflowRunRepository runRepository;
  private final IdempotencyKeyService idempotencyKeyService;
  private final OutboxService outboxService;
  private final WorkflowVersionService versionService;
  private final RunStateMachineService transitionService;
  private final WorkflowStepAttemptHistoryRepository attemptHistoryRepository;
  private final WorkflowStepRunRepository stepRepository;
  private final BudgetGuard budgetGuard;
  private final RunQuotaGuard runQuotaGuard;

  /**
   * The maximum page size of the run's step list (invariant 11 — pagination with a max size), the
   * same cap the module list endpoints use ({@code WorkflowDefinitionService}, {@code
   * DlqInspectionService}).
   */
  private static final int MAX_PAGE_SIZE = 100;

  /**
   * The {@code FINALIZE} node type — the run's final answer. The node-type vocabulary is the closed
   * {@code WorkflowNodeTypeRegistry} of {@code workflowdefinition.domain} (edge {@code wfexc ->
   * wfdef}); the type's owner is the {@code ai} module's finalize handler, which this module has no
   * dependency on, so the type is referenced as the plain string {@code WorkflowNode.type()} is
   * everywhere — the registry compares, never interprets.
   */
  private static final String FINALIZE_NODE_TYPE = "FINALIZE";

  @Autowired
  public RunService(
      @Autowired(required = false) WorkflowRunRepository runRepository,
      IdempotencyKeyService idempotencyKeyService,
      OutboxService outboxService,
      WorkflowVersionService versionService,
      @Autowired(required = false) RunStateMachineService transitionService,
      @Autowired(required = false) WorkflowStepAttemptHistoryRepository attemptHistoryRepository,
      @Autowired(required = false) WorkflowStepRunRepository stepRepository,
      @Autowired(required = false) BudgetGuard budgetGuard,
      @Autowired(required = false) RunQuotaGuard runQuotaGuard) {
    this.runRepository = runRepository;
    this.idempotencyKeyService = idempotencyKeyService;
    this.outboxService = outboxService;
    this.versionService = versionService;
    this.transitionService = transitionService;
    this.attemptHistoryRepository = attemptHistoryRepository;
    this.stepRepository = stepRepository;
    this.budgetGuard = budgetGuard;
    this.runQuotaGuard = runQuotaGuard;
  }

  /**
   * Start a new run pinned to the tenant's active workflow version, atomically with its outbox
   * event (S06-05), idempotently under the request {@code idempotencyKey} (S06-06).
   *
   * @param tenantId the owning tenant (from the verified security context)
   * @param createdBy the actor, e.g. an email (never a token); recorded on the run row
   * @param request the run request ({@code workflowId} plus an optional {@code idempotencyKey})
   * @param payloadFingerprint the lowercase-hex SHA-256 of the request payload, or {@code null}
   *     when the request carried no idempotency key
   * @return the created run, with its id and initial {@code QUEUED / attempt 1} state; on an
   *     idempotent replay the original run is returned, never a duplicate
   * @throws org.springframework.web.server.ResponseStatusException {@code 503} if no database,
   *     {@code 404} if the workflow has no active version owned by the tenant, {@code 409} if a
   *     reused {@code idempotencyKey} carries a different payload
   */
  @Transactional
  public RunDto createRun(
      UUID tenantId, String createdBy, CreateRunRequest request, String payloadFingerprint) {
    // No incoming trace context: the request event still carries its correlation chain id and its
    // (null) causation, only the optional traceparent is absent (S06-12); S16-21 folds in the
    // active server span's traceparent when one is current.
    return createRun(tenantId, createdBy, request, payloadFingerprint, null);
  }

  /**
   * Start a new run pinned to the tenant's active workflow version, atomically with its outbox
   * event (S06-05), idempotently under the request {@code idempotencyKey} (S06-06), and tagged with
   * the request's W3C trace parent (S06-12).
   *
   * @param tenantId the owning tenant (from the verified security context)
   * @param createdBy the actor, e.g. an email (never a token); recorded on the run row
   * @param request the run request ({@code workflowId} plus an optional {@code idempotencyKey})
   * @param payloadFingerprint the lowercase-hex SHA-256 of the request payload, or {@code null}
   *     when the request carried no idempotency key
   * @param traceparent the W3C trace-parent header of the request, or {@code null} when absent;
   *     persisted on the run row and threaded into the event's correlation headers so tracing
   *     survives (S16-21: the worker restores it as the parent of the run's step spans, folded in
   *     from the active server span when absent), never as an authorization input (invariant 1)
   * @return the created run, with its id and initial {@code QUEUED / attempt 1} state; on an
   *     idempotent replay the original run is returned, never a duplicate
   * @throws org.springframework.web.server.ResponseStatusException {@code 503} if no database,
   *     {@code 404} if the workflow has no active version owned by the tenant, {@code 409} if a
   *     reused {@code idempotencyKey} carries a different payload
   */
  @Transactional
  public RunDto createRun(
      UUID tenantId,
      String createdBy,
      CreateRunRequest request,
      String payloadFingerprint,
      String traceparent) {
    requireRepository(runRepository);
    UUID idempotencyKey = request.idempotencyKey();
    if (idempotencyKey == null) {
      return createAndPin(tenantId, createdBy, request, null, traceparent);
    }
    // Keyed create: the idempotency decision (lookup + replay/mismatch) is owned by
    // IdempotencyKeyService, to which this delegates.
    Optional<IdempotentRunView> existing =
        idempotencyKeyService.findByIdempotencyKey(tenantId, idempotencyKey);
    if (existing.isPresent()) {
      return idempotencyKeyService.answerReplay(existing.get(), payloadFingerprint, idempotencyKey);
    }
    try {
      return createAndPin(tenantId, createdBy, request, payloadFingerprint, traceparent);
    } catch (DataIntegrityViolationException duplicate) {
      // A concurrent keyed create already committed the row: resolve the winner instead of
      // surfacing the raw constraint error (at-least-once, never a duplicate run).
      Optional<IdempotentRunView> concurrent =
          idempotencyKeyService.findByIdempotencyKey(tenantId, idempotencyKey);
      if (concurrent.isPresent()) {
        return idempotencyKeyService.answerReplay(
            concurrent.get(), payloadFingerprint, idempotencyKey);
      }
      throw duplicate;
    }
  }

  /**
   * Read a tenant's run status — the {@code GET /runs/{runId}} API (get run, S07-08).
   *
   * <p>Returns the run's persisted status snapshot as a {@link RunDto}: id, the pinned version, the
   * current {@code status}, the execution {@code attempt} and the {@code created_at} time. The run
   * is loaded through the tenant-scoped {@link WorkflowRunRepository#findRun} lookup (invariant 1):
   * a run id of another tenant is indistinguishable from a missing run, so it is a {@code 404},
   * never a leak.
   *
   * @param tenantId the owning tenant (from the verified security context)
   * @param runId the run to read
   * @return the run status snapshot
   * @throws org.springframework.web.server.ResponseStatusException {@code 503} if no database,
   *     {@code 404} when no run matches {@code (tenant_id, runId)}
   */
  public RunDto getRun(UUID tenantId, UUID runId) {
    requireRepository(runRepository);
    RunView run =
        runRepository
            .findRun(tenantId, runId)
            .orElseThrow(
                () ->
                    new ResponseStatusException(
                        HttpStatus.NOT_FOUND, "no run with id " + runId + " for this tenant"));
    return runDto(run);
  }

  /**
   * Read the attempt history of a run (S07-14) — every attempt every step of the run made, grouped
   * by step and attempt, most relevant first. Each {@link AttemptRecord} carries the attempt
   * number, the worker that ran it, the outcome, the start/finish instants and the derived {@code
   * durationSeconds}, plus the <em>safe</em> error category (the {@code ErrorClass} token and a
   * redacted reason) — never the secret payload (invariant 8), so a failed retry is investigable
   * without viewing it.
   *
   * <p>The run is loaded through the tenant-scoped {@link WorkflowRunRepository#findRun} lookup
   * (invariant 1) first: a run of another tenant is a {@code 404}, never an empty list, so the read
   * never leaks another tenant's history. The attempt rows are themselves read tenant-scoped (the
   * history {@code JOIN}es {@code workflow_runs} and filters by the parent tenant). The call is
   * {@code 503 unavailable} when no database is configured.
   *
   * @param tenantId the owning tenant (from the verified security context)
   * @param runId the run whose attempt history to read
   * @return the attempt rows, ordered by {@code step_key} then {@code attempt} (empty when the run
   *     has no recorded attempt for this tenant)
   * @throws org.springframework.web.server.ResponseStatusException {@code 503} if no database,
   *     {@code 404} when no run matches {@code (tenant_id, runId)}
   */
  public List<AttemptRecord> getAttemptHistory(UUID tenantId, UUID runId) {
    requireRepository(runRepository);
    requireRepository(attemptHistoryRepository);
    runRepository
        .findRun(tenantId, runId)
        .orElseThrow(
            () ->
                new ResponseStatusException(
                    HttpStatus.NOT_FOUND, "no run with id " + runId + " for this tenant"));
    return attemptHistoryRepository.findHistory(tenantId, runId).stream()
        .map(AttemptRecord::fromRow)
        .toList();
  }

  /**
   * Read one page of a run's steps (S16-02 WS3, plan §9.2) — the {@code GET
   * /api/v1/runs/{runId}/steps} API. Each {@link StepRecord} carries the step's public identity
   * ({@code stepKey} — the graph node it runs), its {@code status}, {@code attempt}, the safe error
   * category, the redacted inline output with its schema version, and the row timestamps; the
   * internal fields ({@code output_ref}, {@code input_hash}, the {@code lease_epoch} fence, {@code
   * created_by}) are not fields of the DTO at all, so they cannot leak (invariant 8).
   *
   * <p>The steps are ordered by {@code created_at ASC, step_key ASC} (the node creation order — for
   * a freshly materialized run, the graph's definition order — with the deterministic tie-break),
   * so paging is stable across requests. The run is loaded through the tenant-scoped {@link
   * WorkflowRunRepository#findRun} lookup first (invariant 1): a run of another tenant is a {@code
   * 404}, never an empty list, exactly like the attempt history. The step query is itself
   * tenant-scoped (the {@code JOIN} filters by the parent run's {@code tenant_id}).
   *
   * <p>Malformed pagination ({@code page < 0} or {@code size < 1}) is a {@code 400}, never a silent
   * empty page; {@code size} is clamped to {@link #MAX_PAGE_SIZE} (invariant 11). The pagination
   * bounds are validated before any run lookup, so a malformed request answers {@code 400} for
   * every caller — the run's existence is never distinguishable through the error code.
   *
   * @param tenantId the owning tenant (from the verified security context)
   * @param runId the run whose steps to list
   * @param page zero-based page index
   * @param requestedSize the requested page size; larger values are clamped to {@link
   *     #MAX_PAGE_SIZE}
   * @return the page of {@link StepRecord}s plus pagination metadata
   * @throws org.springframework.web.server.ResponseStatusException {@code 503} if no database,
   *     {@code 400} on malformed pagination, {@code 404} when no run matches {@code (tenant_id,
   *     runId)}
   * @throws IllegalArgumentException when {@code tenantId} or {@code runId} is null (a malformed
   *     call the HTTP layer never produces: the path variable is bound as a {@code UUID} or
   *     rejected as a {@code 400})
   */
  public StepPageDto getSteps(UUID tenantId, UUID runId, int page, int requestedSize) {
    requireReadRepository(runRepository, "reading a run's steps");
    requireReadRepository(stepRepository, "reading a run's steps");
    if (tenantId == null) {
      throw new IllegalArgumentException(
          "tenantId must not be null — there is no tenant to scope to");
    }
    if (runId == null) {
      throw new IllegalArgumentException("runId must not be null");
    }
    if (page < 0 || requestedSize < 1) {
      throw new ResponseStatusException(
          HttpStatus.BAD_REQUEST, "pagination must use page >= 0 and size >= 1");
    }
    int size = Math.min(requestedSize, MAX_PAGE_SIZE);
    int offset = page * size;
    // The masked 404 first (the same body as GET /runs/{runId}): a run of another tenant or a
    // missing run is indistinguishable (invariant 1), never an empty list.
    runRepository
        .findRun(tenantId, runId)
        .orElseThrow(
            () ->
                new ResponseStatusException(
                    HttpStatus.NOT_FOUND, "no run with id " + runId + " for this tenant"));
    List<StepRecord> items =
        stepRepository.findStepPage(tenantId, runId, size, offset).stream()
            .map(RunService::toStepRecord)
            .toList();
    long totalElements = stepRepository.countSteps(tenantId, runId);
    int totalPages = (int) Math.ceil((double) totalElements / size);
    return new StepPageDto(
        items, page, size, totalElements, totalPages, page + 1 < totalPages, page > 0);
  }

  /**
   * Read a run's final result (S16-02 WS3, plan §9.3) — the {@code GET /api/v1/runs/{runId}/result}
   * API. The result is the redacted checkpoint output of the run's {@code FINALIZE} node — the
   * graph's last link and the run's final answer — read through the tenant-scoped {@link
   * WorkflowStepRunRepository#findCheckpoint} lookup. The engine does not parse the output at the
   * HTTP boundary (invariant 7: step outputs are untrusted content; the JSON contract belongs to
   * the handler that produced it), and the internal storage reference of an externalized payload is
   * never exposed — only the {@code outputExternalized} marker.
   *
   * <p>The run is loaded through the tenant-scoped {@link WorkflowRunRepository#findRun} lookup
   * first (invariant 1): a run of another tenant is a {@code 404}, never a result, exactly like the
   * rest of the run family. A run that has not reached {@code SUCCEEDED} yet carries no result and
   * answers {@code 409} (the repo's wrong-state vocabulary — the approval and redrive gates — the
   * same shape); a run that succeeded without a {@code FINALIZE} node, or whose {@code FINALIZE}
   * step persisted no output, answers {@code 404} (the result sub-resource does not exist).
   *
   * @param tenantId the owning tenant (from the verified security context)
   * @param runId the run whose result to read
   * @return the run's final result
   * @throws org.springframework.web.server.ResponseStatusException {@code 503} if no database,
   *     {@code 404} when no run matches {@code (tenant_id, runId)} or the succeeded run produced no
   *     result, {@code 409} when the run has not reached {@code SUCCEEDED} yet
   * @throws IllegalArgumentException when {@code tenantId} or {@code runId} is null (a malformed
   *     call the HTTP layer never produces: the path variable is bound as a {@code UUID} or
   *     rejected as a {@code 400})
   */
  public RunResultDto getResult(UUID tenantId, UUID runId) {
    requireReadRepository(runRepository, "reading a run's result");
    requireReadRepository(stepRepository, "reading a run's result");
    if (tenantId == null) {
      throw new IllegalArgumentException(
          "tenantId must not be null — there is no tenant to scope to");
    }
    if (runId == null) {
      throw new IllegalArgumentException("runId must not be null");
    }
    // The masked 404 first (the same body as GET /runs/{runId}): cross-tenant and missing are
    // indistinguishable (invariant 1).
    RunView run =
        runRepository
            .findRun(tenantId, runId)
            .orElseThrow(
                () ->
                    new ResponseStatusException(
                        HttpStatus.NOT_FOUND, "no run with id " + runId + " for this tenant"));
    if (run.status() != WorkflowRunState.SUCCEEDED) {
      throw new ResponseStatusException(
          HttpStatus.CONFLICT,
          "the run is in state "
              + run.status()
              + "; the result is available only once the run has SUCCEEDED");
    }
    // The result is the FINALIZE node's checkpoint: the run is pinned to an immutable version
    // (invariant 13), so its stored graph is the run's own execution contract.
    WorkflowGraph graph = versionService.loadGraph(tenantId, run.workflowVersionId());
    String finalizeStepKey =
        graph.nodes().stream()
            .filter(node -> FINALIZE_NODE_TYPE.equals(node.type()))
            .map(WorkflowNode::id)
            .findFirst()
            .orElse(null);
    if (finalizeStepKey == null) {
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "no result for run " + runId);
    }
    CheckpointSnapshot checkpoint =
        stepRepository.findCheckpoint(tenantId, runId, finalizeStepKey).orElse(null);
    if (checkpoint == null) {
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "no result for run " + runId);
    }
    if (checkpoint.outputInline() != null) {
      return new RunResultDto(
          runId,
          run.status().name(),
          finalizeStepKey,
          checkpoint.outputInline(),
          false,
          checkpoint.schemaVersion());
    }
    if (checkpoint.ref().isPresent()) {
      // Externalized: the marker only — the internal storage reference never crosses the HTTP
      // boundary (the repo's no-internal-keys convention).
      return new RunResultDto(
          runId, run.status().name(), finalizeStepKey, null, true, checkpoint.schemaVersion());
    }
    throw new ResponseStatusException(HttpStatus.NOT_FOUND, "no result for run " + runId);
  }

  /**
   * Build the API {@link StepRecord} from a tenant-scoped step read projection.
   *
   * @param row the tenant-scoped step row
   * @return the API DTO
   */
  private static StepRecord toStepRecord(StepReadRow row) {
    return new StepRecord(
        row.stepKey(),
        row.status().name(),
        row.attempt(),
        row.errorCode(),
        row.errorSummary(),
        row.outputInline(),
        row.outputExternalized(),
        row.outputSchemaVersion(),
        row.createdAt(),
        row.updatedAt());
  }

  /**
   * Request cancellation of a run (S07-12): move it to the cancellation-in-flight state {@code
   * CANCEL_REQUESTED}, which the worker cooperatively drains — it stops not-yet-started steps,
   * keeps completed ones, and closes the run to {@code CANCELLED} once drained.
   *
   * <p>Cancellation is two-phase and one-way (run-state-machine.md section 3): a run never goes
   * straight to the terminal {@code CANCELLED}. This method performs the first phase only. The
   * second phase — {@code CANCEL_REQUESTED} → {@code CANCELLED} — is the worker's job (invariant 4:
   * the single transition service applies it, fenced by the run's {@code lease_epoch}).
   *
   * <p>Cancel is a no-op once the run is already terminal or already cancelling: it never erases a
   * completed result (invariant 4) and never moves a run out of a terminal state, so a double
   * request is idempotent — it returns the current snapshot without a second event.
   *
   * <p>The {@code tenantId} comes from the verified security context; it is never taken from the
   * request body or headers (invariant 1).
   *
   * @param tenantId the owning tenant (from the verified security context)
   * @param runId the run to cancel
   * @param actor the cancelling actor recorded on the cancel event; {@code null} for a system actor
   * @return the run status snapshot now reflecting {@code CANCEL_REQUESTED}; the unchanged snapshot
   *     when the run is already terminal or already {@code CANCEL_REQUESTED}
   * @throws org.springframework.web.server.ResponseStatusException {@code 503} if no database,
   *     {@code 404} when no run matches {@code (tenant_id, runId)}, {@code 409} when the run is
   *     already {@code CANCELLED} or {@code CANCEL_REQUESTED}
   */
  @Transactional
  public RunDto requestCancellation(UUID tenantId, UUID runId, String actor) {
    requireRepository(runRepository);
    RunView run =
        runRepository
            .findRun(tenantId, runId)
            .orElseThrow(
                () ->
                    new ResponseStatusException(
                        HttpStatus.NOT_FOUND, "no run with id " + runId + " for this tenant"));
    // Already terminal (SUCCEEDED / FAILED / CANCELLED) or already cancelling: a no-op so a
    // duplicate request never erases a completed result or re-drains an already-draining run.
    if (run.status().isTerminal() || WorkflowRunState.CANCEL_REQUESTED.equals(run.status())) {
      return runDto(run);
    }
    // Phase 1 of two-phase cancel: a single, transactional transition + event append via the
    // transition service (invariant 4). The transition is atomic with the outbox event.
    if (transitionService == null) {
      throw new ResponseStatusException(
          HttpStatus.SERVICE_UNAVAILABLE,
          "cancelling a run is unavailable: no database connection is configured");
    }
    transitionService.transitionRun(
        tenantId, runId, WorkflowRunState.CANCEL_REQUESTED, "run.cancel", actor);
    // Re-read to reflect the new state in the returned snapshot (the event already committed
    // with the run in the transition service's transaction).
    RunView cancelled =
        runRepository
            .findRun(tenantId, runId)
            .orElseThrow(
                () ->
                    new IllegalStateException(
                        "cancel did not persist: no run after a transition to CANCEL_REQUESTED"));
    return runDto(cancelled);
  }

  /**
   * Build the API {@link RunDto} from a tenant-scoped run snapshot.
   *
   * @param run the tenant-scoped run snapshot
   * @return the API DTO
   */
  private static RunDto runDto(RunView run) {
    return new RunDto(
        run.runId(), run.workflowVersionId(), run.status().name(), run.attempt(), run.createdAt());
  }

  /**
   * Create the run against the pinned active version and append its outbox event in one transaction
   * (S06-05), storing the idempotency key and payload fingerprint alongside the row, and the
   * effective request traceparent (S16-21) so the worker can restore the run's trace.
   */
  private RunDto createAndPin(
      UUID tenantId,
      String createdBy,
      CreateRunRequest request,
      String payloadFingerprint,
      String traceparent) {
    // Pin to the single active (immutable) version of the workflow (invariant 13). A draft or a
    // foreign version is a 404, so a run can never start against anything but the locked contract.
    WorkflowVersionDto version = versionService.getActiveVersion(tenantId, request.workflowId());
    // Budget gate (S12-04): a run must not start when the tenant's durable budget is exhausted.
    // The check runs BEFORE the run is created and the outbox event appended, so an over-budget
    // tenant is rejected the moment its operation would start, before it is charged. The guard is
    // absent (no database) in the bootstrap profile, so the check is skipped then.
    if (budgetGuard != null) {
      BudgetCheckResult budget = budgetGuard.checkBudget(tenantId);
      if (!budget.allowed()) {
        throw new ResponseStatusException(
            HttpStatus.CONFLICT, "tenant budget exceeded: " + budget.reason());
      }
    }
    // Stable id across a retry; the run row and the event carry it.
    UUID runId = UUID.randomUUID();
    // Quota gate (S12-05): a run must not be created when the tenant already holds its limit of
    // non-terminal runs. The acquisition runs BEFORE the run row and the outbox event are written
    // and inside the same transaction, so an over-quota tenant is refused with no run row and no
    // event, and a committed run always holds its slot. Concurrent creations are serialized in
    // PostgreSQL (the usage-side service takes the tenant's budget-row lock before counting), so
    // the limit cannot be bypassed by a race. The guard is absent (no database) in the bootstrap
    // profile, so the check is skipped then.
    if (runQuotaGuard != null) {
      QuotaCheckResult quota = runQuotaGuard.acquireRunSlot(tenantId, runId);
      if (!quota.allowed()) {
        throw new ResponseStatusException(
            HttpStatus.CONFLICT, "tenant quota exceeded: " + quota.reason());
      }
    }
    // S16-21: the EFFECTIVE traceparent of this create — the incoming header when it carries one,
    // else the fold-in of the active server span's traceparent (the same null/blank rule
    // OutboxService.threadTraceContext applies). The run row and the run-requested event carry the
    // SAME value: the worker restores it as the parent of its step spans, so one run yields ONE
    // continuous trace. No validation or normalization here — a malformed value is stored verbatim
    // and the worker's defensive parse makes it inert (the root-span fallback).
    String effectiveTraceparent =
        (traceparent != null && !traceparent.isBlank())
            ? traceparent
            : MessagingTracing.currentTraceparent();
    runRepository.create(
        runId,
        tenantId,
        version.id(),
        request.idempotencyKey(),
        payloadFingerprint,
        createdBy,
        effectiveTraceparent);
    // Append the request event in the SAME transaction as the run: neither commits without the
    // other (invariant 3). The payload is redacted correlation metadata, never a secret/prompt. The
    // run is the whole correlation chain for a request event, so correlationId = runId and
    // causationId is null (there is no predecessor event); the EFFECTIVE traceparent (S16-21) is
    // threaded through so the run row and the event carry the SAME trace context. The tenant is
    // scoped through outbox_events.tenant_id (a real FK), never through these correlation headers
    // (invariant 1).
    OutboxEvent event =
        OutboxEvent.pending(
            runId,
            runId,
            "workflow.run.requested.v1",
            "agentflow.workflow.run-requested.v1",
            "workflow_run",
            runId,
            tenantId,
            payloadJson(runId, version.id()),
            CorrelationHeaders.of(runId.toString(), null, effectiveTraceparent).toJson());
    outboxService.enqueue(event);
    return new RunDto(runId, version.id(), WorkflowRunState.QUEUED.name(), 1, OffsetDateTime.now());
  }

  /**
   * @param repository the run repository, or {@code null} when no database is configured
   * @return the repository, or a {@code 503} when no database connection is configured (S01-02)
   */
  private <T> T requireRepository(T repository) {
    if (repository == null) {
      throw new ResponseStatusException(
          HttpStatus.SERVICE_UNAVAILABLE,
          "creating a workflow run is unavailable: no database connection is configured");
    }
    return repository;
  }

  /**
   * The read-path variant of {@link #requireRepository}: the same loud {@code 503} skeleton-boot
   * gate (S01-02), but with a reason that names the operation the caller asked for, so the run's
   * read endpoints never answer with the create-run's message.
   *
   * @param repository the repository the read needs, or {@code null} when no database is configured
   * @param operation the operation description used in the {@code 503} reason
   * @return the repository, or a {@code 503} when no database connection is configured
   */
  private <T> T requireReadRepository(T repository, String operation) {
    if (repository == null) {
      throw new ResponseStatusException(
          HttpStatus.SERVICE_UNAVAILABLE,
          operation + " is unavailable: no database connection is configured");
    }
    return repository;
  }

  /**
   * The envelope payload for a run request: redacted correlation metadata, never a secret, a full
   * prompt or a full document (invariant 8). The values are {@code UUID} ids only, so a plain
   * string build is valid JSON and needs no serializer.
   *
   * @param runId the run id the event describes
   * @param versionId the pinned active version the run executes
   * @return the JSON envelope payload
   */
  private static String payloadJson(UUID runId, UUID versionId) {
    return "{\"runId\":\"" + runId + "\",\"workflowVersionId\":\"" + versionId + "\"}";
  }
}
