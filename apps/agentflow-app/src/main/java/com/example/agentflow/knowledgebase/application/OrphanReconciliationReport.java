package com.example.agentflow.knowledgebase.application;

import java.util.List;

/**
 * The bounded result of one orphan-sweep pass ({@code S10-02F}).
 *
 * <p>Two lists, each inherently bounded by the pass's own window ({@link #objectDecisions()} by the
 * examined-object bound, {@link #recordFindings()} by the row-side page bounds): the per-object
 * reconciliation outcomes and the row-side findings. The counts are exact — they are the reason the
 * pass is idempotent and the reason a re-run never double-counts: a re-run after a crash either
 * finds nothing new (the pass completed) or re-reports the same already-preserved items (the pass
 * found work and is re-running it, which is fine — nothing is double-deleted).
 *
 * @param objectsExamined the number of objects the pass examined (the full page, never truncated)
 * @param objectsDeleted the number of objects actually deleted in the live pass
 * @param objectsAuditFailed the number of live deletions whose audit write failed (the object is
 *     gone; the report names it)
 * @param objectsWouldDelete the number of dry-run candidates the pass would have deleted
 * @param objectsPreserved the number of objects kept (grace / retained / in-flight retry)
 * @param objectsReported the number of objects the pass could not act on (unparseable key,
 *     cross-tenant key, missing object, storage failure)
 * @param staleFailedRecords the number of stale {@code FAILED} records reported
 * @param danglingRows the number of dangling rows reported
 * @param objectDecisions the 1:1 outcomes for every examined object, in page order
 * @param recordFindings the row-side findings, in query order
 */
public record OrphanReconciliationReport(
    int objectsExamined,
    int objectsDeleted,
    int objectsAuditFailed,
    int objectsWouldDelete,
    int objectsPreserved,
    int objectsReported,
    int staleFailedRecords,
    int danglingRows,
    List<OrphanObjectDecision> objectDecisions,
    List<OrphanRecordFinding> recordFindings) {

  /** Compact constructor: defensive copies for the opaque record. */
  public OrphanReconciliationReport {
    objectDecisions = List.copyOf(objectDecisions);
    recordFindings = List.copyOf(recordFindings);
  }
}
