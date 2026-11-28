package com.example.agentflow.workflowexecution.domain;

import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * The object-key convention for a large-payload step checkpoint in object storage (Garage,
 * S3-compatible) — {@code S07-07}.
 *
 * <p>The key is generated <b>server-side</b> from server-issued identifiers, never from the
 * client's step key, payload or any other caller-supplied value (invariant 1 / ADR-024 rule 6):
 *
 * <pre>
 *   checkpoints/&lt;tenantId&gt;/&lt;runId&gt;/&lt;stepRunId&gt;
 * </pre>
 *
 * <ul>
 *   <li><b>tenantId</b> — the verified tenant (invariant 1). It is a namespacing prefix only; the
 *       caller must pass the tenant taken from the verified security context / the run row
 *       re-checked against PostgreSQL, never from the request body, query or a Kafka header.
 *   <li><b>runId</b> — the server-issued UUID of the {@code workflow_runs} row.
 *   <li><b>stepRunId</b> — the server-issued UUID of the {@code workflow_step_runs} row. It is kept
 *       stable for the life of the row, so the same step always maps to the same key and a retried
 *       upload replaces the same object rather than creating a second logical one (ADR-024:
 *       replace-on-repeat).
 * </ul>
 *
 * <p>The key carries no extension: the checkpoint payload is opaque content ({@code
 * application/octet-stream}), so there is no sanitised content-type hint to append. Because the key
 * is built from UUIDs (lowercase hex + dashes) under a single fixed {@code checkpoints/} root, it
 * can never carry a path separator, a {@code ..} traversal or a caller filename — a hostile or
 * prompt-injected value cannot change it. Tenant isolation stays an app-layer decision (invariant
 * 1) — the key is only a namespacing defence-in-depth — and the row is always looked up by {@code
 * (tenant_id, run_id, step_key)} before the key is ever used to read or write an object, so another
 * tenant's key is indistinguishable from a missing one.
 */
public final class CheckpointObjectKey {

  /** The fixed, server-owned path root every checkpoint object key lives under. */
  public static final String ROOT = "checkpoints/";

  /**
   * Canonical shape: {@code checkpoints/&lt;tenantId&gt;/&lt;runId&gt;/&lt;stepRunId&gt;} where the
   * three UUIDs are lowercase ({@code UUID#toString()} form). The {@code matches()} anchor means no
   * further {@code /}, no {@code ..} and no control character can ever be part of a key.
   */
  private static final Pattern KEY_PATTERN =
      Pattern.compile(
          "checkpoints/"
              + "([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})/"
              + "([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})/"
              + "([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})");

  private final String value;

  /**
   * @param value the fully-formed object key; validated against {@link #KEY_PATTERN}. Used on the
   *     read path to parse a key the app generated, so it must accept exactly the keys {@link
   *     #of(UUID, UUID, UUID)} can emit.
   */
  public CheckpointObjectKey(String value) {
    String v = Objects.requireNonNull(value, "value must not be null");
    if (!KEY_PATTERN.matcher(v).matches()) {
      throw new IllegalArgumentException(
          "invalid object key (expected " + ROOT + "<tenantId>/<runId>/<stepRunId>): " + value);
    }
    this.value = v;
  }

  /**
   * Build the key for a step's large-payload checkpoint from three server-issued UUIDs.
   *
   * @param tenantId the verified tenant the object belongs to (the namespacing prefix)
   * @param runId the server-issued id of the {@code workflow_runs} row
   * @param stepRunId the server-issued id of the {@code workflow_step_runs} row
   * @return {@code checkpoints/<tenantId>/<runId>/<stepRunId>}
   */
  public static CheckpointObjectKey of(UUID tenantId, UUID runId, UUID stepRunId) {
    Objects.requireNonNull(tenantId, "tenantId must not be null");
    Objects.requireNonNull(runId, "runId must not be null");
    Objects.requireNonNull(stepRunId, "stepRunId must not be null");
    return new CheckpointObjectKey(ROOT + tenantId + "/" + runId + "/" + stepRunId);
  }

  /**
   * @return the fully-formed object key
   */
  public String value() {
    return value;
  }

  @Override
  public String toString() {
    return value;
  }
}
