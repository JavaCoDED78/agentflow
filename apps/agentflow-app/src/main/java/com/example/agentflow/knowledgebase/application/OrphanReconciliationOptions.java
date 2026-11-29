package com.example.agentflow.knowledgebase.application;

import java.time.Duration;

/**
 * The bounded settings for one orphan-sweep pass ({@code S10-02F}).
 *
 * <p>Every bound is a hard cap — the pass never scans more than the window it was given: the object
 * side is capped by {@link #maxObjectsPerPass()}, the page size by {@link #listPageSize()}, the
 * row-side tenant window by {@link #maxTenantsPerPass()} and the per-tenant row scan by {@link
 * #maxRowsPerTenant()}. The grace period protects a young object (an upload in flight) from
 * deletion.
 *
 * @param gracePeriod the minimum age an object must be before it is deletable (an in-flight upload
 *     stays young by construction)
 * @param dryRun when {@code true}, no object is deleted and no audit row is written — the pass only
 *     reports
 * @param maxObjectsPerPass the maximum number of objects the pass examines (never unbounded)
 * @param listPageSize the list page size (1–100, the storage contract's bound)
 * @param maxTenantsPerPass the maximum number of tenants the row-side scan covers per pass
 * @param maxRowsPerTenant the maximum number of rows the row-side scan reads per tenant per pass
 */
public record OrphanReconciliationOptions(
    Duration gracePeriod,
    boolean dryRun,
    int maxObjectsPerPass,
    int listPageSize,
    int maxTenantsPerPass,
    int maxRowsPerTenant) {

  /**
   * Compact constructor.
   *
   * @throws IllegalArgumentException on null grace period, a non-positive bound or a page size
   *     outside the storage contract
   */
  public OrphanReconciliationOptions {
    if (gracePeriod == null || gracePeriod.isNegative() || gracePeriod.isZero()) {
      throw new IllegalArgumentException("gracePeriod must be positive");
    }
    if (maxObjectsPerPass < 1) {
      throw new IllegalArgumentException("maxObjectsPerPass must be at least 1");
    }
    if (listPageSize < 1 || listPageSize > 100) {
      throw new IllegalArgumentException("listPageSize must be between 1 and 100");
    }
    if (maxTenantsPerPass < 1) {
      throw new IllegalArgumentException("maxTenantsPerPass must be at least 1");
    }
    if (maxRowsPerTenant < 1) {
      throw new IllegalArgumentException("maxRowsPerTenant must be at least 1");
    }
  }
}
