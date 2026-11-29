package com.example.agentflow.knowledgebase.application;

/**
 * The closed vocabulary of row-side findings the orphan-sweep ({@code S10-02F}) surfaces. The sweep
 * reports these for the operator; it never deletes anything for them (the row is the retention
 * edge).
 *
 * <ul>
 *   <li>{@link #STALE_FAILED_RECORD} — a tenant-owned {@code FAILED} row whose {@code updated_at}
 *       is older than the grace period (the record is detected and reported; the manual retry is
 *       the human's edge)
 *   <li>{@link #DANGLING_ROW} — a tenant-owned row whose stored object is absent from storage
 *       (detected, reported — the row is authoritative and the loss is surfaced, never silently
 *       dropped)
 * </ul>
 */
public enum OrphanRecordKind {
  STALE_FAILED_RECORD,
  DANGLING_ROW;
}
