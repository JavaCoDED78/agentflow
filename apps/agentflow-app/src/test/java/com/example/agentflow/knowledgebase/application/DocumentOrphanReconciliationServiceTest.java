package com.example.agentflow.knowledgebase.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.example.agentflow.audit.application.AuditService;
import com.example.agentflow.audit.domain.AuditAction;
import com.example.agentflow.audit.domain.AuditResourceType;
import com.example.agentflow.knowledgebase.domain.DocumentUploadStatus;
import com.example.agentflow.knowledgebase.persistence.DocumentRepository;
import com.example.agentflow.knowledgebase.persistence.OrphanSweepRow;
import com.example.agentflow.knowledgebase.persistence.StatusRow;
import com.example.agentflow.storage.DeleteResult;
import com.example.agentflow.storage.ObjectListPage;
import com.example.agentflow.storage.ObjectMetadata;
import com.example.agentflow.storage.ObjectReference;
import com.example.agentflow.storage.ObjectStorageErrorCode;
import com.example.agentflow.storage.ObjectStorageException;
import com.example.agentflow.storage.ObjectStoragePort;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * Unit tests for the {@code S10-02F} orphan-object reconciliation, {@link
 * DocumentOrphanReconciliationService}, DB-free: {@link DocumentRepository}, {@link
 * ObjectStoragePort} and {@link AuditService} are all mocked — no {@code DataSource}, no real
 * Garage. The tests pin the reconciliation contract:
 *
 * <ul>
 *   <li>an orphan object (no row, or a {@code DELETED} row) is deleted in the live pass and
 *       reported as would-be-deleted in the dry-run pass — the dry-run never deletes and never
 *       writes an audit row;
 *   <li>a young object (an upload in flight, younger than the grace period) is never deleted — the
 *       grace protection is applied before the row check;
 *   <li>a retained row ({@code UPLOADED}/{@code QUEUED}/{@code PROCESSING}/{@code INDEXED}/{@code
 *       FAILED}) and an in-flight deletion ({@code DELETE_REQUESTED}) are never deleted;
 *   <li>every listed key — parseable or not — is accounted for exactly once; an unparseable key is
 *       reported and never deleted; a head/delete failure is surfaced, never swallowed; an audit
 *       failure after a successful delete is named (the object is gone, the audit row is missing);
 *   <li>the row side reports stale {@code FAILED} records and dangling rows, bounded, and never
 *       deletes for them.
 * </ul>
 */
@ExtendWith(MockitoExtension.class)
class DocumentOrphanReconciliationServiceTest {

  private static final UUID TENANT = UUID.fromString("11111111-2222-3333-4444-555566667777");
  private static final UUID OTHER_TENANT = UUID.fromString("99999999-1111-2222-3333-444455556666");
  private static final UUID DOCUMENT = UUID.fromString("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee");
  private static final UUID KB = UUID.fromString("ffffffff-0000-1111-2222-333344445555");
  private static final Instant NOW = Instant.parse("2026-11-29T12:00:00Z");
  private static final String OLD_KEY = "documents/" + TENANT + "/" + DOCUMENT;
  private static final String NEW_KEY =
      "documents/"
          + TENANT
          + "/"
          + UUID.fromString("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee")
          + ".pdf";

  private static final long GRACE_MS =
      60_000; // 1 minute, so the fixture ages the object by seconds

  @Mock private DocumentRepository documents;
  @Mock private ObjectStoragePort storage;
  @Mock private AuditService auditService;

  private DocumentOrphanReconciliationService service;

  @BeforeEach
  void setUp() {
    service =
        new DocumentOrphanReconciliationService(
            documents, storage, auditService, Clock.fixed(NOW, ZoneOffset.UTC));
    // lenient defaults: the global pass reads tenants (empty), row lookups see no row
    lenient().when(documents.findDistinctTenantIds(anyInt())).thenReturn(List.of());
    lenient().when(documents.findStatusesByTenantAndIds(any(), anyList())).thenReturn(List.of());
    lenient().when(documents.findStaleFailedRows(any(), any(), anyInt())).thenReturn(List.of());
    lenient().when(documents.findMostRecentRows(any(), anyInt())).thenReturn(List.of());
    lenient().when(storage.list(any(), any(), anyInt())).thenReturn(singlePage(List.of()));
  }

  private OrphanReconciliationOptions options(boolean dryRun) {
    return new OrphanReconciliationOptions(
        java.time.Duration.ofMillis(GRACE_MS), dryRun, 32, 50, 4, 16);
  }

  private static ObjectListPage singlePage(List<ObjectReference> items) {
    return new ObjectListPage(items, null, false);
  }

  private ObjectReference reference(String key) {
    return new ObjectReference("agentflow-documents", key, "application/pdf", 100L, "a".repeat(64));
  }

  private ObjectMetadata metadata(String key, Instant lastModified) {
    return new ObjectMetadata(
        "agentflow-documents",
        key,
        "application/pdf",
        100L,
        "a".repeat(64),
        lastModified,
        "etag-1");
  }

  private ObjectListPage pageOf(String... keys) {
    List<ObjectReference> refs = java.util.Arrays.stream(keys).map(this::reference).toList();
    return new ObjectListPage(refs, null, false);
  }

  private void stubStorage(
      String key, String staleLastModifiedAgo, DocumentUploadStatus rowStatus) {
    Instant lastModified = NOW.minusSeconds(3600);
    if (staleLastModifiedAgo != null) {
      lastModified = NOW.minusSeconds(Long.parseLong(staleLastModifiedAgo));
    }
    when(storage.list(eq(tenantPrefix()), isNull(), anyInt())).thenReturn(pageOf(key));
    when(storage.head(key)).thenReturn(Optional.of(metadata(key, lastModified)));
    if (rowStatus != null) {
      when(documents.findStatusesByTenantAndIds(TENANT, List.of(DOCUMENT)))
          .thenReturn(List.of(new StatusRow(DOCUMENT, rowStatus)));
    }
  }

  private static String tenantPrefix() {
    return "documents/" + TENANT + "/";
  }

  // --------------------------------------------------------------------------
  // dry-run / live deletions of orphan objects
  // --------------------------------------------------------------------------

  @Test
  void dry_run_pass_reports_would_delete_and_deletes_nothing() {
    stubStorage(OLD_KEY, null, null);

    OrphanReconciliationReport report = service.reconcileTenant(TENANT, options(true));

    assertThat(report.objectsExamined()).isEqualTo(1);
    assertThat(report.objectsDeleted()).isZero();
    assertThat(report.objectsWouldDelete()).isEqualTo(1);
    assertThat(report.objectDecisions())
        .singleElement()
        .extracting(OrphanObjectDecision::verdict)
        .isEqualTo(OrphanObjectVerdict.DRY_RUN_WOULD_DELETE);
    verify(storage, never()).delete(anyString());
    verify(auditService, never()).record(any(), any(), any(), any(), any(), anyString());
  }

  @Test
  void live_pass_deletes_an_orphan_and_records_the_audit_row() {
    stubStorage(OLD_KEY, null, null);
    when(storage.delete(OLD_KEY)).thenReturn(DeleteResult.DELETED);

    OrphanReconciliationReport report = service.reconcileTenant(TENANT, options(false));

    assertThat(report.objectsDeleted()).isEqualTo(1);
    assertThat(report.objectsAuditFailed()).isZero();
    assertThat(report.objectDecisions())
        .singleElement()
        .extracting(OrphanObjectDecision::verdict)
        .isEqualTo(OrphanObjectVerdict.DELETED);
    verify(storage).delete(OLD_KEY);
    verify(auditService)
        .record(
            eq(TENANT),
            eq("agentflow-worker"),
            eq(AuditAction.DELETE),
            eq(AuditResourceType.DOCUMENT),
            eq(DOCUMENT),
            eq("orphan-sweep: no row"));
  }

  @Test
  void a_deleted_row_whose_object_still_exists_is_deleted_in_the_live_pass() {
    stubStorage(OLD_KEY, null, DocumentUploadStatus.DELETED);
    when(storage.delete(OLD_KEY)).thenReturn(DeleteResult.DELETED);

    OrphanReconciliationReport report = service.reconcileTenant(TENANT, options(false));

    assertThat(report.objectsDeleted()).isEqualTo(1);
    assertThat(report.objectDecisions())
        .singleElement()
        .extracting(OrphanObjectDecision::verdict)
        .isEqualTo(OrphanObjectVerdict.DELETED);
    verify(auditService)
        .record(
            eq(TENANT),
            eq("agentflow-worker"),
            eq(AuditAction.DELETE),
            eq(AuditResourceType.DOCUMENT),
            eq(DOCUMENT),
            eq("orphan-sweep: row DELETED"));
  }

  // --------------------------------------------------------------------------
  // grace / retention / retry / row preserving
  // --------------------------------------------------------------------------

  @Test
  void an_object_younger_than_the_grace_period_is_preserved_even_in_live_mode() {
    Instant young = NOW.minusSeconds(30); // inside the 1-minute grace
    when(storage.list(any(), isNull(), anyInt())).thenReturn(pageOf(OLD_KEY));
    when(storage.head(OLD_KEY)).thenReturn(Optional.of(metadata(OLD_KEY, young)));

    OrphanReconciliationReport report = service.reconcileTenant(TENANT, options(false));

    assertThat(report.objectsPreserved()).isEqualTo(1);
    assertThat(report.objectsDeleted()).isZero();
    assertThat(report.objectDecisions())
        .singleElement()
        .extracting(OrphanObjectDecision::verdict)
        .isEqualTo(OrphanObjectVerdict.PRESERVED_ACTIVE_UPLOAD);
    verify(storage, never()).delete(anyString());
    verify(auditService, never()).record(any(), any(), any(), any(), any(), anyString());
  }

  @Test
  void a_retained_row_preserves_the_object() {
    stubStorage(OLD_KEY, null, DocumentUploadStatus.INDEXED);

    OrphanReconciliationReport report = service.reconcileTenant(TENANT, options(false));

    assertThat(report.objectsPreserved()).isEqualTo(1);
    assertThat(report.objectsDeleted()).isZero();
    assertThat(report.objectDecisions())
        .singleElement()
        .extracting(OrphanObjectDecision::verdict)
        .isEqualTo(OrphanObjectVerdict.PRESERVED_RETAINED);
    verify(storage, never()).delete(anyString());
  }

  @Test
  void a_failed_row_preserves_its_object() {
    stubStorage(OLD_KEY, null, DocumentUploadStatus.FAILED);

    OrphanReconciliationReport report = service.reconcileTenant(TENANT, options(false));

    assertThat(report.objectsPreserved()).isEqualTo(1);
    assertThat(report.objectDecisions())
        .singleElement()
        .extracting(OrphanObjectDecision::verdict)
        .isEqualTo(OrphanObjectVerdict.PRESERVED_RETAINED);
    verify(storage, never()).delete(anyString());
  }

  @Test
  void an_in_flight_deletion_is_preserved_for_the_cleanup_sweep() {
    stubStorage(OLD_KEY, null, DocumentUploadStatus.DELETE_REQUESTED);

    OrphanReconciliationReport report = service.reconcileTenant(TENANT, options(false));

    assertThat(report.objectsPreserved()).isEqualTo(1);
    assertThat(report.objectDecisions())
        .singleElement()
        .extracting(OrphanObjectDecision::verdict)
        .isEqualTo(OrphanObjectVerdict.PRESERVED_IN_FLIGHT_RETRY);
    verify(storage, never()).delete(anyString());
  }

  // --------------------------------------------------------------------------
  // failure paths
  // --------------------------------------------------------------------------

  @Test
  void an_unparseable_key_is_reported_and_never_deleted() {
    when(storage.list(any(), isNull(), anyInt())).thenReturn(pageOf("not-a-document-key"));

    OrphanReconciliationReport report = service.reconcileTenant(TENANT, options(false));

    assertThat(report.objectsExamined()).isEqualTo(1);
    assertThat(report.objectDecisions())
        .singleElement()
        .extracting(OrphanObjectDecision::verdict)
        .isEqualTo(OrphanObjectVerdict.REPORTED_UNPARSEABLE_KEY);
    verify(storage, never()).delete(anyString());
    verify(storage, never()).head(anyString());
  }

  @Test
  void a_head_failure_is_reported_and_nothing_is_deleted() {
    when(storage.list(any(), isNull(), anyInt())).thenReturn(pageOf(OLD_KEY));
    when(storage.head(OLD_KEY))
        .thenThrow(new ObjectStorageException(ObjectStorageErrorCode.UNAVAILABLE, "outage"));

    OrphanReconciliationReport report = service.reconcileTenant(TENANT, options(false));

    assertThat(report.objectsReported()).isEqualTo(1);
    assertThat(report.objectsDeleted()).isZero();
    assertThat(report.objectDecisions())
        .singleElement()
        .extracting(OrphanObjectDecision::verdict)
        .isEqualTo(OrphanObjectVerdict.REPORTED_STORAGE_FAILURE);
    verify(storage, never()).delete(anyString());
  }

  @Test
  void a_list_page_whose_keys_vanish_at_head_time_is_reported() {
    when(storage.list(any(), isNull(), anyInt())).thenReturn(pageOf(OLD_KEY));
    when(storage.head(OLD_KEY)).thenReturn(Optional.empty());

    OrphanReconciliationReport report = service.reconcileTenant(TENANT, options(false));

    assertThat(report.objectDecisions())
        .singleElement()
        .extracting(OrphanObjectDecision::verdict)
        .isEqualTo(OrphanObjectVerdict.REPORTED_MISSING_OBJECT);
    verify(storage, never()).delete(anyString());
  }

  @Test
  void a_delete_failure_is_reported_and_never_re_deleted_on_the_same_pass() {
    stubStorage(OLD_KEY, null, null);
    when(storage.delete(OLD_KEY))
        .thenThrow(new ObjectStorageException(ObjectStorageErrorCode.UNAVAILABLE, "outage"));

    OrphanReconciliationReport report = service.reconcileTenant(TENANT, options(false));

    assertThat(report.objectsReported()).isEqualTo(1);
    assertThat(report.objectsDeleted()).isZero();
    assertThat(report.objectDecisions())
        .singleElement()
        .extracting(OrphanObjectDecision::verdict)
        .isEqualTo(OrphanObjectVerdict.REPORTED_STORAGE_FAILURE);
  }

  @Test
  void a_failed_audit_after_a_successful_delete_is_named_honestly() {
    stubStorage(OLD_KEY, null, null);
    when(storage.delete(OLD_KEY)).thenReturn(DeleteResult.DELETED);
    doThrow(new IllegalStateException("audit down"))
        .when(auditService)
        .record(any(), any(), any(), any(), any(), anyString());

    OrphanReconciliationReport report = service.reconcileTenant(TENANT, options(false));

    assertThat(report.objectsDeleted()).isEqualTo(1);
    assertThat(report.objectsAuditFailed()).isEqualTo(1);
    assertThat(report.objectDecisions())
        .singleElement()
        .extracting(OrphanObjectDecision::verdict)
        .isEqualTo(OrphanObjectVerdict.REPORTED_AUDIT_FAILURE);
  }

  // --------------------------------------------------------------------------
  // tenant scoping
  // --------------------------------------------------------------------------

  @Test
  void the_tenant_scoped_pass_scans_only_the_tenant_prefix() {
    stubStorage(OLD_KEY, null, null);

    service.reconcileTenant(TENANT, options(true));

    verify(storage).list(eq(tenantPrefix()), isNull(), anyInt());
    verify(storage, never()).delete(anyString());
  }

  @Test
  void a_missing_database_fails_loudly_with_503() {
    DocumentOrphanReconciliationService broken =
        new DocumentOrphanReconciliationService(
            null, storage, auditService, Clock.fixed(NOW, ZoneOffset.UTC));

    assertThatThrownBy(() -> broken.reconcileTenant(TENANT, options(true)))
        .isInstanceOf(ResponseStatusException.class)
        .satisfies(
            e ->
                assertThat(((ResponseStatusException) e).getStatusCode())
                    .isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));
  }

  @Test
  void reconcileAll_discovers_orphans_of_a_row_less_tenant() {
    // the global pass scans the whole documents/ root, so a tenant with no rows at all is
    // reconciled
    String key = "documents/" + OTHER_TENANT + "/" + DOCUMENT;
    when(storage.list(eq("documents/"), isNull(), anyInt())).thenReturn(pageOf(key));
    when(storage.head(key)).thenReturn(Optional.of(metadata(key, NOW.minusSeconds(3600))));
    when(storage.delete(key)).thenReturn(DeleteResult.DELETED);

    OrphanReconciliationReport report = service.reconcileAll(options(false));

    assertThat(report.objectsDeleted()).isEqualTo(1);
    verify(storage).delete(key);
    verify(auditService)
        .record(
            eq(OTHER_TENANT),
            eq("agentflow-worker"),
            eq(AuditAction.DELETE),
            eq(AuditResourceType.DOCUMENT),
            eq(DOCUMENT),
            anyString());
  }

  @Test
  void a_stored_key_carrying_a_content_type_hint_is_deleted_exactly_as_written() {
    when(storage.list(any(), isNull(), anyInt())).thenReturn(pageOf(NEW_KEY));
    when(storage.head(NEW_KEY)).thenReturn(Optional.of(metadata(NEW_KEY, NOW.minusSeconds(3600))));
    when(storage.delete(NEW_KEY)).thenReturn(DeleteResult.DELETED);

    OrphanReconciliationReport report = service.reconcileTenant(TENANT, options(false));

    assertThat(report.objectsDeleted()).isEqualTo(1);
    verify(storage).delete(NEW_KEY);
  }

  // --------------------------------------------------------------------------
  // row side: stale FAILED records and dangling rows
  // --------------------------------------------------------------------------

  @Test
  void the_row_side_reports_a_stale_failed_record_without_deleting() {
    String key = "documents/" + TENANT + "/" + DOCUMENT;
    when(storage.list(any(), isNull(), anyInt())).thenReturn(pageOf(key));
    when(storage.head(key)).thenReturn(Optional.of(metadata(key, NOW.minusSeconds(3600))));
    when(documents.findStaleFailedRows(eq(TENANT), any(), anyInt()))
        .thenReturn(
            List.of(
                new OrphanSweepRow(
                    TENANT, DOCUMENT, key, DocumentUploadStatus.FAILED, NOW.minusSeconds(7200))));

    OrphanReconciliationReport report = service.reconcileTenant(TENANT, options(true));

    assertThat(report.staleFailedRecords()).isEqualTo(1);
    assertThat(report.recordFindings())
        .singleElement()
        .extracting(OrphanRecordFinding::kind)
        .isEqualTo(OrphanRecordKind.STALE_FAILED_RECORD);
    verify(storage, never()).delete(anyString());
  }

  @Test
  void the_row_side_reports_a_dangling_live_row_without_deleting() {
    when(storage.list(any(), isNull(), anyInt())).thenReturn(singlePage(List.of()));
    UUID liveDocument = UUID.fromString("bbbbbbbb-0000-1111-2222-333344445555");
    String liveKey = "documents/" + TENANT + "/" + liveDocument;
    when(documents.findMostRecentRows(eq(TENANT), anyInt()))
        .thenReturn(
            List.of(
                new OrphanSweepRow(
                    TENANT,
                    liveDocument,
                    liveKey,
                    DocumentUploadStatus.PROCESSING,
                    NOW.minusSeconds(60))));
    when(storage.head(liveKey)).thenReturn(Optional.empty());

    OrphanReconciliationReport report = service.reconcileTenant(TENANT, options(true));

    assertThat(report.danglingRows()).isEqualTo(1);
    assertThat(report.recordFindings())
        .singleElement()
        .extracting(OrphanRecordFinding::kind)
        .isEqualTo(OrphanRecordKind.DANGLING_ROW);
    verify(storage, never()).delete(anyString());
  }

  @Test
  void a_dangling_check_for_a_deleted_row_is_not_reported() {
    when(storage.list(any(), isNull(), anyInt())).thenReturn(singlePage(List.of()));
    UUID deletedDocument = UUID.fromString("cccccccc-0000-1111-2222-333344445555");
    String deletedKey = "documents/" + TENANT + "/" + deletedDocument;
    when(documents.findMostRecentRows(eq(TENANT), anyInt()))
        .thenReturn(
            List.of(
                new OrphanSweepRow(
                    TENANT,
                    deletedDocument,
                    deletedKey,
                    DocumentUploadStatus.DELETED,
                    NOW.minusSeconds(60))));
    OrphanReconciliationReport report = service.reconcileTenant(TENANT, options(true));

    // a DELETED row with no object is the expected state of a completed deletion — never a finding
    assertThat(report.danglingRows()).isZero();
  }
}
