package com.example.agentflow.knowledgebase.persistence;

import com.example.agentflow.knowledgebase.domain.DocumentUploadStatus;
import java.util.UUID;

/**
 * The minimal {@code (id, status)} projection the orphan-sweep ({@code S10-02F}) reads from the
 * {@code documents} table: the identity of the row and its current lifecycle state.
 *
 * <p>It deliberately omits the {@code tenant_id} and the object locator the indexing/cleanup
 * projections carry — the batch read is always scoped by the {@code (tenant_id, id)} pair in the
 * query itself, so the tenant is known to the caller (the sweep) and never needs to be carried.
 *
 * @param id the document id
 * @param status the current lifecycle state
 */
public record StatusRow(UUID id, DocumentUploadStatus status) {}
