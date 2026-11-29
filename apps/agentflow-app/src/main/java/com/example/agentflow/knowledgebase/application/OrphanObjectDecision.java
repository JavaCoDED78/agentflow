package com.example.agentflow.knowledgebase.application;

import java.util.UUID;

/**
 * One decision of the orphan-sweep ({@code S10-02F}) for a single listed object.
 *
 * <p>The {@code key} is the only object identifier — never the payload, never the metadata — and
 * the {@code detail} is a bounded, redacted reason string (never a filename, never a content
 * fragment). The {@code tenantId} and {@code documentId} carry the key's embedded identity so the
 * caller can group and report by tenant without re-parsing the key; both are {@code null} when the
 * key could not be parsed (an unparseable key cannot be attributed to a tenant or document).
 *
 * @param key the listed object key (never the content)
 * @param tenantId the embedded tenant the key is namespaced under, or {@code null} when the key is
 *     unparseable
 * @param documentId the embedded document id the key points at, or {@code null} when the key is
 *     unparseable
 * @param verdict the outcome vocabulary (never null)
 * @param detail a bounded, redacted reason for the verdict (never content; never a secret)
 */
public record OrphanObjectDecision(
    String key, UUID tenantId, UUID documentId, OrphanObjectVerdict verdict, String detail) {

  /**
   * @return {@code true} when the object was removed (the sweep deleted it)
   */
  public boolean objectRemoved() {
    return verdict.objectRemoved();
  }
}
