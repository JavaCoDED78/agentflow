package com.example.agentflow.knowledgebase.application;

/**
 * The closed vocabulary of what the orphan-sweep ({@code S10-02F}) did with one listed object (or
 * why it deliberately did nothing). It is a reconciliation outcome, never a lifecycle transition.
 *
 * <ul>
 *   <li>{@link #DELETED} — live pass: the object was deleted and the audit row recorded
 *   <li>{@link #DRY_RUN_WOULD_DELETE} — dry-run pass: the object was a safe orphan candidate,
 *       nothing was deleted
 *   <li>{@link #PRESERVED_ACTIVE_UPLOAD} — the object is younger than the grace period: an upload
 *       is in flight
 *   <li>{@link #PRESERVED_RETAINED} — the object is retained by the lifecycle (a live or {@code
 *       FAILED} row holds it)
 *   <li>{@link #PRESERVED_IN_FLIGHT_RETRY} — the row is {@code DELETE_REQUESTED}: the object
 *       belongs to the cleanup sweep
 *   <li>{@link #REPORTED_UNPARSEABLE_KEY} — the listed key does not match the document convention
 *   <li>{@link #REPORTED_CROSS_TENANT} — the embedded tenant does not match the requested tenant
 *       (per-tenant pass)
 *   <li>{@link #REPORTED_MISSING_OBJECT} — the listed key is gone at head time
 *   <li>{@link #REPORTED_STORAGE_FAILURE} — head/delete failed; the item is left for the next pass
 *   <li>{@link #REPORTED_AUDIT_FAILURE} — the object was deleted but the audit write failed
 * </ul>
 */
public enum OrphanObjectVerdict {
  DELETED,
  DRY_RUN_WOULD_DELETE,
  PRESERVED_ACTIVE_UPLOAD,
  PRESERVED_RETAINED,
  PRESERVED_IN_FLIGHT_RETRY,
  REPORTED_UNPARSEABLE_KEY,
  REPORTED_CROSS_TENANT,
  REPORTED_MISSING_OBJECT,
  REPORTED_STORAGE_FAILURE,
  REPORTED_AUDIT_FAILURE;

  /**
   * @return {@code true} for the verdicts that mean the object was deleted (the sweep removed it in
   *     the live pass), whether the audit recorded successfully or failed
   */
  public boolean objectRemoved() {
    return this == DELETED || this == REPORTED_AUDIT_FAILURE;
  }

  /**
   * @return {@code true} for the verdicts the object was kept (nothing was deleted)
   */
  public boolean objectKept() {
    return this == PRESERVED_ACTIVE_UPLOAD
        || this == PRESERVED_RETAINED
        || this == PRESERVED_IN_FLIGHT_RETRY
        || this == DRY_RUN_WOULD_DELETE
        || this == REPORTED_UNPARSEABLE_KEY
        || this == REPORTED_CROSS_TENANT
        || this == REPORTED_MISSING_OBJECT
        || this == REPORTED_STORAGE_FAILURE;
  }
}
