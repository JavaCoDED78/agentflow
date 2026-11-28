package com.example.agentflow.workflowexecution.persistence;

import com.example.agentflow.storage.ObjectReference;
import java.util.Optional;

/**
 * The persisted step checkpoint (S07-07): the stored output's schema version, its inline output and
 * / or the object-storage reference for a large payload. The row is read from {@code
 * workflow_step_runs.output_schema_version / output_inline / output_ref}.
 *
 * <p>An inline checkpoint carries {@link #outputInline()} and no {@link #ref()}; an externalized
 * (large-payload) checkpoint carries the {@link #ref()} and a {@code null} {@link #outputInline()}.
 * The two are mutually exclusive in the row (the {@code output_ref IS NULL OR output_inline IS
 * NULL} CHECK, V3_3_15) — exactly one of the two is present, never both and never neither (assuming
 * a well-formed row).
 *
 * @param schemaVersion the stored output-schema version (nullable when no output exists)
 * @param outputInline the redacted inline output (nullable when the output was externalized)
 * @param ref the stored object-storage reference for a large payload (nullable when the output is
 *     stored inline)
 */
public record CheckpointSnapshot(
    String schemaVersion, String outputInline, Optional<ObjectReference> ref) {

  /**
   * Convenient 2-argument form for an inline-only checkpoint (the storage reference is absent).
   *
   * @param schemaVersion the stored output-schema version
   * @param outputInline the redacted inline output
   */
  public CheckpointSnapshot(String schemaVersion, String outputInline) {
    this(schemaVersion, outputInline, Optional.empty());
  }
}
