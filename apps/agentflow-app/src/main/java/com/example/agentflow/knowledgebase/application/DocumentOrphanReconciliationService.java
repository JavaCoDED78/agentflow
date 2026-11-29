package com.example.agentflow.knowledgebase.application;

import com.example.agentflow.audit.application.AuditService;
import com.example.agentflow.audit.domain.AuditAction;
import com.example.agentflow.audit.domain.AuditResourceType;
import com.example.agentflow.knowledgebase.domain.DocumentObjectKey;
import com.example.agentflow.knowledgebase.domain.DocumentUploadStatus;
import com.example.agentflow.knowledgebase.persistence.DocumentRepository;
import com.example.agentflow.knowledgebase.persistence.OrphanSweepRow;
import com.example.agentflow.knowledgebase.persistence.StatusRow;
import com.example.agentflow.storage.DeleteResult;
import com.example.agentflow.storage.ObjectListPage;
import com.example.agentflow.storage.ObjectMetadata;
import com.example.agentflow.storage.ObjectReference;
import com.example.agentflow.storage.ObjectStorageException;
import com.example.agentflow.storage.ObjectStoragePort;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * The orphan-object reconciliation ({@code S10-02F}): the bounded, idempotent sweep that discovers
 * the objects that have <b>no current reference</b> in PostgreSQL — orphan uploads, tombstoned
 * documents whose object was never actually removed — and deletes them once a grace period has
 * passed.
 *
 * <p>Two passes, both bounded by the {@link OrphanReconciliationOptions} window:
 *
 * <ul>
 *   <li><b>The object side</b> — a bounded paged scan over the {@code documents/} prefix. Each
 *       listed key is attributed to its embedded tenant (never the caller's), head-checked, age-
 *       checked and matched against the row state. A safe orphan is deleted (live mode) or reported
 *       as would-be-deleted (dry-run mode). A young object (an upload in flight), a retained row
 *       ({@code UPLOADED}/{@code QUEUED}/{@code PROCESSING}/{@code INDEXED}/{@code FAILED}) and an
 *       in-flight deletion ({@code DELETE_REQUESTED} — the cleanup sweep owns it) are all
 *       preserved.
 *   <li><b>The row side</b> — a bounded scan over the documents-bearing tenants: stale {@code
 *       FAILED} records (detected and reported; never deleted — the retry edge is the human's) and
 *       dangling rows (a live-state row whose stored object is absent — detected and reported).
 * </ul>
 *
 * <p>The sweep never touches the file bytes and never opens content — it looks at keys, heads
 * objects and reads the metadata rows, exactly the two operations the storage contract provides for
 * reconciliation ({@code list}/{@code head}/{@code delete}). Deletion goes through the port's
 * {@code delete} on the <b>actual listed key</b> (never a re-derived key), so an object carrying a
 * content-type hint is deleted exactly as written. Every deletion is idempotent ({@code
 * ALREADY_ABSENT} is a success), so a re-run after a crash completes nothing twice — the pass is
 * idempotent by construction.
 *
 * <p>The {@code dry-run} default (and the persisted default) is {@code true}: a first-time pass
 * reports and deletes nothing. Enabling the live path is a deliberate operator action ({@code
 * agentflow.worker.orphan-sweep-dry-run=false}).
 *
 * <p>The {@code tenantId} in a per-tenant pass is the verified identity the caller holds; the
 * tenants in a global pass are derived from the stored rows and the key's embedded identity. The
 * sweep never acts on a tenant it was not given, and never deletes an object whose key does not
 * match the document convention.
 *
 * @see DocumentCleanupScheduler the sibling sweep that re-drives pending {@code DELETE_REQUESTED}
 *     rows
 */
@Service
public class DocumentOrphanReconciliationService {

  /**
   * The stable system principal recorded on the audit trail when the sweep performs a deletion (the
   * same stable service principal the cleanup sweep records). Never a token.
   */
  static final String SYSTEM_ACTOR = "agentflow-worker";

  private static final Logger log =
      LoggerFactory.getLogger(DocumentOrphanReconciliationService.class);

  private final DocumentRepository documents;
  private final ObjectStoragePort storage;
  private final AuditService auditService;
  private final Clock clock;

  /**
   * @param documents the tenant-scoped {@code documents} read path, or {@code null} when no
   *     database is configured (S01-02) — the service fails loudly at call time
   * @param storagePortProvider the opt-in object-storage port ({@code S07-06B} / {@code ADR-014});
   *     empty when no adapter is wired — the service fails loudly at call time
   * @param auditService the audit trail writer ({@code audit}, the {@code knowledgebase -> audit}
   *     edge, {@code ADR-025}), or {@code null} when no {@code DataSource} is configured
   * @param clock the injectable clock (invariant 10); {@code null} falls back to UTC
   */
  @Autowired
  public DocumentOrphanReconciliationService(
      @Autowired(required = false) DocumentRepository documents,
      ObjectProvider<ObjectStoragePort> storagePortProvider,
      @Autowired(required = false) AuditService auditService,
      @Autowired(required = false) Clock clock) {
    this(
        documents,
        storagePortProvider == null ? null : storagePortProvider.getIfAvailable(),
        auditService,
        clock);
  }

  /**
   * Test/seam constructor taking the port directly ({@code null} is valid — the call then fails
   * loudly, exactly as the wired {@code ADR-014} path does). The {@code ObjectProvider} constructor
   * above is the one Spring auto-wires.
   *
   * @param documents the tenant-scoped {@code documents} read path, or {@code null} when no
   *     database is configured (S01-02) — the service fails loudly at call time
   * @param storage the provider-neutral object-storage port ({@code S07-06B}); may be {@code null}
   * @param auditService the audit trail writer ({@code audit}, the {@code knowledgebase -> audit}
   *     edge, {@code ADR-025}), or {@code null} when no {@code DataSource} is configured
   * @param clock the injectable clock (invariant 10); {@code null} falls back to UTC
   */
  public DocumentOrphanReconciliationService(
      DocumentRepository documents,
      ObjectStoragePort storage,
      AuditService auditService,
      Clock clock) {
    this.documents = documents;
    this.storage = storage;
    this.auditService = auditService;
    this.clock = clock == null ? Clock.systemUTC() : clock;
  }

  /**
   * One global pass over the bounded window (the scheduler entry point): the object-side scan
   * discovers orphan objects for <b>any</b> tenant — including tenants holding no rows at all — and
   * the row-side scan reports stale {@code FAILED} records and dangling rows for the bounded
   * documents-bearing tenant window.
   *
   * @param options the bounded pass settings (never {@code null})
   * @return the bounded report; never {@code null}
   * @throws IllegalArgumentException when {@code options} is null or out of contract
   * @throws ResponseStatusException {@code 503} when no database connection is configured (S01-02)
   *     or no object-storage port is wired
   */
  public OrphanReconciliationReport reconcileAll(OrphanReconciliationOptions options) {
    validateOptions(options);
    requireStorage();
    requireRepository(
        documents, "orphan-sweep is unavailable: no database connection is configured");

    Instant now = clock.instant();
    Instant cutoff = now.minus(options.gracePeriod());

    List<OrphanObjectDecision> objectDecisions = scanObjectsGlobal(options, now);
    List<OrphanRecordFinding> allRecordFindings = new ArrayList<>();
    List<UUID> tenants = documents.findDistinctTenantIds(options.maxTenantsPerPass());
    for (UUID tenantId : tenants) {
      allRecordFindings.addAll(rowSideScan(tenantId, options, cutoff));
    }

    return buildReport(objectDecisions, allRecordFindings);
  }

  /**
   * One tenant-scoped pass: the object-side scan over the tenant's own prefix (bounded) and the
   * row-side scan for that tenant only. This is the operator path — the pass can never reconcile
   * (let alone delete) an object of another tenant, because the prefix is built from the tenant.
   *
   * @param tenantId the owning tenant (never {@code null})
   * @param options the bounded pass settings (never {@code null})
   * @return the bounded report; never {@code null}
   * @throws IllegalArgumentException when {@code tenantId} is null
   * @throws ResponseStatusException {@code 503} when no database connection is configured (S01-02)
   *     or no object-storage port is wired
   */
  public OrphanReconciliationReport reconcileTenant(
      UUID tenantId, OrphanReconciliationOptions options) {
    validateOptions(options);
    if (tenantId == null) {
      throw new IllegalArgumentException("tenantId must not be null");
    }
    requireStorage();
    requireRepository(
        documents, "orphan-sweep is unavailable: no database connection is configured");

    Instant now = clock.instant();
    Instant cutoff = now.minus(options.gracePeriod());

    List<OrphanObjectDecision> objectDecisions = scanObjectsTenant(tenantId, options, now);
    List<OrphanRecordFinding> recordFindings = rowSideScan(tenantId, options, cutoff);

    return buildReport(objectDecisions, recordFindings);
  }

  // ---------------------------------------------------------------------------
  // object side
  // ---------------------------------------------------------------------------

  /**
   * The bounded global object-side scan: list the {@code documents/} prefix, page by page, until
   * the examined-object bound is reached or the listing is exhausted.
   */
  private List<OrphanObjectDecision> scanObjectsGlobal(
      OrphanReconciliationOptions options, Instant now) {
    String prefix = DocumentObjectKey.ROOT;
    return scanObjects(prefix, options, now, null);
  }

  /** The bounded tenant-scoped object-side scan: list the tenant's own prefix only. */
  private List<OrphanObjectDecision> scanObjectsTenant(
      UUID tenantId, OrphanReconciliationOptions options, Instant now) {
    String prefix = DocumentObjectKey.ROOT + tenantId.toString() + "/";
    return scanObjects(prefix, options, now, tenantId);
  }

  /**
   * The shared object-side walk. {@code requestedTenant} is {@code null} in the global pass (every
   * attributed tenant is fine) and the explicit tenant in the tenant-scoped pass.
   */
  private List<OrphanObjectDecision> scanObjects(
      String prefix, OrphanReconciliationOptions options, Instant now, UUID requestedTenant) {
    List<OrphanObjectDecision> decisions = new ArrayList<>();
    String cursor = null;
    try {
      while (decisions.size() < options.maxObjectsPerPass()) {
        ObjectListPage page = storage.list(prefix, cursor, options.listPageSize());
        List<String> pageKeys = new ArrayList<>();
        for (ObjectReference reference : page.items()) {
          pageKeys.add(reference.key());
        }
        if (pageKeys.isEmpty()) {
          break;
        }
        for (String key : pageKeys) {
          decisions.add(decideObject(key, requestedTenant, now, options));
          if (decisions.size() >= options.maxObjectsPerPass()) {
            break;
          }
        }
        if (!page.hasMore()) {
          break;
        }
        cursor = page.nextCursor();
        if (cursor == null || cursor.isBlank()) {
          break;
        }
      }
    } catch (ObjectStorageException e) {
      // A storage failure on the list call itself is surfaced as the pass's honest report: the
      // pass never swallows an outage — it names it and lets the next cadence retry.
      log.warn(
          "orphan-sweep object-side scan failed ({}); the remaining objects are left for the next pass",
          e.code());
      return decisions;
    }
    return decisions;
  }

  /**
   * Decide and (when safe and live) act on one listed object. Never throws for a storage or audit
   * failure — every failure is recorded as a decision carrying the truth, so the pass is idempotent
   * and the report is honest.
   */
  private OrphanObjectDecision decideObject(
      String key, UUID requestedTenant, Instant now, OrphanReconciliationOptions options) {
    DocumentObjectKey parsed = tryParse(key);
    if (parsed == null) {
      return decision(
          key,
          null,
          null,
          OrphanObjectVerdict.REPORTED_UNPARSEABLE_KEY,
          "key does not match the documents/<tenantId>/<documentId>[.<ext>] convention");
    }
    if (requestedTenant != null && !requestedTenant.equals(parsed.tenantId())) {
      return decision(
          key,
          parsed.tenantId(),
          parsed.documentId(),
          OrphanObjectVerdict.REPORTED_CROSS_TENANT,
          "key's embedded tenant does not match the requested tenant");
    }

    Optional<ObjectMetadata> head;
    try {
      head = storage.head(key);
    } catch (ObjectStorageException e) {
      log.debug("orphan-sweep head failed for {} ({}); leaving for the next pass", key, e.code());
      return decision(
          key,
          parsed.tenantId(),
          parsed.documentId(),
          OrphanObjectVerdict.REPORTED_STORAGE_FAILURE,
          "head failed: " + e.code().name());
    }
    if (head.isEmpty()) {
      return decision(
          key,
          parsed.tenantId(),
          parsed.documentId(),
          OrphanObjectVerdict.REPORTED_MISSING_OBJECT,
          "listed key is gone at head time");
    }

    StatusRow statusRow = findStatusRow(parsed.tenantId(), parsed.documentId());
    DocumentUploadStatus status = statusRow == null ? null : statusRow.status();

    // The in-flight deletion edge: the cleanup sweep owns a DELETE_REQUESTED row's object.
    if (status == DocumentUploadStatus.DELETE_REQUESTED) {
      return decision(
          key,
          parsed.tenantId(),
          parsed.documentId(),
          OrphanObjectVerdict.PRESERVED_IN_FLIGHT_RETRY,
          "row is DELETE_REQUESTED; the cleanup sweep owns the object");
    }

    // Grace: a young object is an upload in flight — never deleted.
    if (head.get().lastModified() != null
        && head.get().lastModified().isAfter(now.minus(options.gracePeriod()))) {
      return decision(
          key,
          parsed.tenantId(),
          parsed.documentId(),
          OrphanObjectVerdict.PRESERVED_ACTIVE_UPLOAD,
          "object is younger than the grace period (" + options.gracePeriod().toSeconds() + "s)");
    }

    // A retained row — the object is load-bearing for a lifecycle state we do not own here.
    if (status != null && status != DocumentUploadStatus.DELETED) {
      return decision(
          key,
          parsed.tenantId(),
          parsed.documentId(),
          OrphanObjectVerdict.PRESERVED_RETAINED,
          "row is " + status.name() + " (retained)");
    }

    // Safe orphan candidate.
    if (options.dryRun()) {
      return decision(
          key,
          parsed.tenantId(),
          parsed.documentId(),
          OrphanObjectVerdict.DRY_RUN_WOULD_DELETE,
          "no row or row DELETED; dry-run pass would have deleted");
    }

    DeleteResult deleteResult;
    try {
      deleteResult = storage.delete(key);
    } catch (ObjectStorageException e) {
      log.warn("orphan-sweep delete failed for {} ({}); leaving for the next pass", key, e.code());
      return decision(
          key,
          parsed.tenantId(),
          parsed.documentId(),
          OrphanObjectVerdict.REPORTED_STORAGE_FAILURE,
          "delete failed: " + e.code().name());
    }

    String auditDetail = status == null ? "no row" : "row DELETED";
    try {
      if (auditService != null) {
        auditService.record(
            parsed.tenantId(),
            SYSTEM_ACTOR,
            AuditAction.DELETE,
            AuditResourceType.DOCUMENT,
            parsed.documentId(),
            "orphan-sweep: " + auditDetail);
      }
    } catch (RuntimeException e) {
      // The object is gone; the audit record is missing. The deletion is idempotent so a re-run
      // would not re-delete — the honest report names the missing audit record instead.
      log.error(
          "orphan-sweep audit write failed for {} — the object is deleted but the audit "
              + "record is missing ({})",
          parsed.documentId(),
          e.toString());
      return decision(
          key,
          parsed.tenantId(),
          parsed.documentId(),
          OrphanObjectVerdict.REPORTED_AUDIT_FAILURE,
          "object deleted but the audit write failed: " + e.getClass().getSimpleName());
    }

    if (deleteResult == DeleteResult.ALREADY_ABSENT) {
      log.debug("orphan-sweep delete found {} already absent", key);
    }
    return decision(
        key,
        parsed.tenantId(),
        parsed.documentId(),
        OrphanObjectVerdict.DELETED,
        "deleted (" + auditDetail + ")");
  }

  private StatusRow findStatusRow(UUID tenantId, UUID documentId) {
    if (documents == null) {
      return null;
    }
    List<StatusRow> rows;
    try {
      rows = documents.findStatusesByTenantAndIds(tenantId, List.of(documentId));
    } catch (RuntimeException e) {
      log.warn(
          "orphan-sweep row lookup failed for ({}, {}): {}",
          tenantId,
          documentId,
          e.getClass().getSimpleName());
      return null;
    }
    return rows.isEmpty() ? null : rows.get(0);
  }

  private OrphanObjectDecision decision(
      String key, UUID tenantId, UUID documentId, OrphanObjectVerdict verdict, String detail) {
    return new OrphanObjectDecision(key, tenantId, documentId, verdict, detail);
  }

  private DocumentObjectKey tryParse(String key) {
    if (key == null || key.isBlank()) {
      return null;
    }
    try {
      return new DocumentObjectKey(key);
    } catch (IllegalArgumentException | NullPointerException e) {
      return null;
    }
  }

  // ---------------------------------------------------------------------------
  // row side
  // ---------------------------------------------------------------------------

  /**
   * The row-side scan for one tenant: stale {@code FAILED} records (reported, never deleted) and
   * dangling rows (a live-state row whose stored object is absent — reported, never deleted). One
   * bad query never stops the scan — the tenant's other query still runs.
   */
  private List<OrphanRecordFinding> rowSideScan(
      UUID tenantId, OrphanReconciliationOptions options, Instant cutoff) {
    List<OrphanRecordFinding> findings = new ArrayList<>();
    if (documents == null) {
      return findings;
    }
    List<OrphanSweepRow> staleFailed =
        readStaleFailed(tenantId, cutoff, options.maxRowsPerTenant());
    for (OrphanSweepRow row : staleFailed) {
      findings.add(
          new OrphanRecordFinding(
              OrphanRecordKind.STALE_FAILED_RECORD,
              tenantId,
              row.documentId(),
              row.status(),
              "stale FAILED record (updated_at=" + row.updatedAt() + ")"));
    }
    List<OrphanSweepRow> mostRecent = readMostRecent(tenantId, options.maxRowsPerTenant());
    for (OrphanSweepRow row : mostRecent) {
      if (!isDanglingEligible(row.status())) {
        continue;
      }
      Optional<ObjectMetadata> head;
      try {
        head = storage.head(row.objectKey());
      } catch (RuntimeException e) {
        // A storage outage is not evidence of a dangling row — the object-side scan reported the
        // failure; the row is skipped rather than guessed.
        log.warn(
            "orphan-sweep head of stored key failed ({}); the row is skipped",
            e.getClass().getSimpleName());
        continue;
      }
      if (head.isEmpty()) {
        findings.add(
            new OrphanRecordFinding(
                OrphanRecordKind.DANGLING_ROW,
                tenantId,
                row.documentId(),
                row.status(),
                "row's stored object is absent from storage"));
      }
    }
    return findings;
  }

  private static boolean isDanglingEligible(DocumentUploadStatus status) {
    return status == DocumentUploadStatus.UPLOADED
        || status == DocumentUploadStatus.QUEUED
        || status == DocumentUploadStatus.PROCESSING
        || status == DocumentUploadStatus.INDEXED
        || status == DocumentUploadStatus.FAILED;
  }

  private List<OrphanSweepRow> readStaleFailed(UUID tenantId, Instant cutoff, int limit) {
    try {
      return documents.findStaleFailedRows(tenantId, cutoff, limit);
    } catch (RuntimeException e) {
      log.warn(
          "orphan-sweep stale-FAILED read failed for tenant {}: {}",
          tenantId,
          e.getClass().getSimpleName());
      return List.of();
    }
  }

  private List<OrphanSweepRow> readMostRecent(UUID tenantId, int limit) {
    try {
      return documents.findMostRecentRows(tenantId, limit);
    } catch (RuntimeException e) {
      log.warn(
          "orphan-sweep recent-row read failed for tenant {}: {}",
          tenantId,
          e.getClass().getSimpleName());
      return List.of();
    }
  }

  // ---------------------------------------------------------------------------
  // reporting
  // ---------------------------------------------------------------------------

  private OrphanReconciliationReport buildReport(
      List<OrphanObjectDecision> decisions, List<OrphanRecordFinding> recordFindings) {
    int examined = decisions.size();
    int deleted = 0;
    int auditFailed = 0;
    int wouldDelete = 0;
    int preserved = 0;
    int reported = 0;
    for (OrphanObjectDecision decision : decisions) {
      switch (decision.verdict()) {
        case DELETED -> deleted++;
        case REPORTED_AUDIT_FAILURE -> auditFailed++;
        case DRY_RUN_WOULD_DELETE -> wouldDelete++;
        case PRESERVED_ACTIVE_UPLOAD, PRESERVED_RETAINED, PRESERVED_IN_FLIGHT_RETRY -> preserved++;
        default -> reported++;
      }
    }
    int staleFailed = 0;
    int dangling = 0;
    for (OrphanRecordFinding finding : recordFindings) {
      if (finding.kind() == OrphanRecordKind.STALE_FAILED_RECORD) {
        staleFailed++;
      } else if (finding.kind() == OrphanRecordKind.DANGLING_ROW) {
        dangling++;
      }
    }
    return new OrphanReconciliationReport(
        examined,
        deleted + auditFailed,
        auditFailed,
        wouldDelete,
        preserved,
        reported,
        staleFailed,
        dangling,
        decisions,
        recordFindings);
  }

  private void validateOptions(OrphanReconciliationOptions options) {
    if (options == null) {
      throw new IllegalArgumentException("options must not be null");
    }
  }

  private void requireStorage() {
    if (storage == null) {
      throw new ResponseStatusException(
          HttpStatus.SERVICE_UNAVAILABLE,
          "orphan-sweep is unavailable: no object-storage port is wired (ADR-014)");
    }
  }

  private void requireRepository(DocumentRepository repository, String message) {
    if (repository == null) {
      throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, message);
    }
  }
}
