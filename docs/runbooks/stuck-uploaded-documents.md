# Runbook — Stuck `UPLOADED` documents (ingestion events skipped by committed offsets)

> **Status:** Accepted
> **Owner:** engineering (on-call)
> **Task:** `S16-02` follow-up (registered finding; first instance 2026-12-11)
> **Upstream reference:** `ingestion-failures.md` (FAILED documents), `dlq-redrive.md` (controlled
> idempotent re-trigger precedent), `outbox-age.md` (publisher stall), `durable-execution.md`
> (outbox → Kafka → inbox delivery model)

## Symptoms and impact

Documents stay `UPLOADED` indefinitely — the ingestion pipeline neither advances them to `INDEXED`
nor fails them to `FAILED`. Retrieval over the knowledge base silently misses their chunks; no run
is stuck (the workflow side is independent), but the knowledge base serves stale results.

## Diagnostics

1. List the stuck documents and their age (oldest first):

   ```sql
   SELECT id, knowledge_base_id, tenant_id, status, created_at
   FROM documents
   WHERE status = 'UPLOADED'
     AND created_at < now() - interval '15 minutes'
   ORDER BY created_at;
   ```

   `UPLOADED` within the last minutes is normal — ingestion is asynchronous.

2. Check the ingestion events for the affected topic — were they published at all?

   ```sql
   SELECT status, count(*), max(created_at)
   FROM outbox_events
   WHERE topic = 'agentflow.document.ingestion-requested.v1'
   GROUP BY status;
   ```

   `PENDING` rows mean the publisher is not draining — follow `outbox-age.md` first.

3. Check the consumer side: the topic end-offset advances and the consumer-group lag for
   `agentflow.document.ingestion-requested.v1` drains (`kafka-lag.md`); the worker log shows
   `DocumentIndexingWorker` assignment lines.

## Likely causes

- **The publisher driver was not running** when the event was committed —
  `OutboxPublisherLifecycle` is gated by `agentflow.kafka.producer.enabled` +
  `agentflow.database.enabled` (both off by default); events stay `PENDING`.
- **The consumer group skipped the event.** If no ingestion worker was subscribed when the message
  was published, the group's committed offsets move past it — a worker restart does not replay
  already-skipped messages (Kafka semantics: committed offsets, not retention). The event is
  `SENT`, the document stays `UPLOADED`. This is the 2026-12-11 instance: three documents published
  while the worker was not yet subscribed.
- **The ingestion loop is gated off** — `agentflow.worker.ingestion-loop-enabled` defaults to off;
  without it no consumer exists, the event sits in the topic and the lag grows.

## Safe actions

**Precondition — the original bytes must still exist.** The re-trigger re-drives extraction; it
never re-uploads. Verify the document row's storage reference resolves (object present in the
bucket, checksum intact). If the bytes are gone the document is unrecoverable — use the controlled
delete below.

### 1. Re-trigger (preferred — non-destructive)

Commit a fresh `ingestion-requested` outbox row for the document. The envelope mirrors an existing
`SENT` row for the topic — copy one and replace only the ids and timestamps:

- `id` / `event_id`: NEW UUIDs. The inbox dedups on the event id — reusing the id of a skipped
  event would be correctly dropped as a duplicate; a fresh id is a fresh delivery.
- `tenant_id`, `aggregate_id` (the document id), and the `payload`
  (`{"documentId":"…","knowledgeBaseId":"…"}`): from the stuck document row.
- `event_key`: `<tenantId>:<documentId>` — mirror the existing row's exact shape.
- `headers`: fresh `correlationId` (the established convention is the document id) and a valid
  `traceparent` (`00-<32 hex>-<16 hex>-01`).
- `status` `PENDING`, `publish_attempts` `0`, `created_at` `now()`, the rest NULL.

```sql
-- template; fill from the stuck row and a SENT example
-- (psql via: docker exec agentflow-postgres psql -U agentflow -d agentflow)
INSERT INTO outbox_events
  (id, event_id, tenant_id, aggregate_type, aggregate_id, topic, event_key, payload, headers,
   status, publish_attempts, next_attempt_at, last_error, created_at, published_at, claimed_at)
VALUES
  ('<new-uuid>', '<new-uuid>', '<tenant-id>', 'document', '<document-id>',
   'agentflow.document.ingestion-requested.v1', '<tenant-id>:<document-id>',
   '{"documentId":"<document-id>","knowledgeBaseId":"<kb-id>"}',
   '{"correlationId":"<document-id>","traceparent":"00-<32hex>-<16hex>-01"}',
   'PENDING', 0, NULL, NULL, now(), NULL, NULL);
```

With the app/worker running (publisher cadence `agentflow.outbox.publisher.poll-interval-ms`,
ingestion loop enabled), the event publishes within one cadence and the worker indexes the
document. Watch the publisher and worker log lines, then re-run the diagnostics query.

### 2. Controlled delete (fallback — bytes unrecoverable, or debris that must not be re-indexed)

Delete exactly the stuck rows by exact id — never a status-wide delete:

```sql
DELETE FROM documents
 WHERE id = '<document-id>' AND tenant_id = '<tenant-id>';
DELETE FROM document_chunks
 WHERE document_id = '<document-id>' AND tenant_id = '<tenant-id>';
```

This is the local/demo-debris path. Production deletions go through the API delete flow
(`DocumentDeleteService`: `DELETE_REQUESTED` → cleanup sweep → `DELETED`), which writes the audit
record and deletes the object; the SQL above bypasses the audit and leaves the object for the
orphan sweep to reconcile (`S10-02F`, `knowledgebase/AGENTS.md`).

## Recovery criterion

The diagnostics query returns no `UPLOADED` document older than the threshold; every re-triggered
document reaches `INDEXED` (or `FAILED` with a recorded error — then follow `ingestion-failures.md`);
the consumer-group lag for the topic is zero.

## Verified instance (2026-12-11)

Three documents (`d925269f-…`, `fc57a7bf-…`, `d7aaa6d6-…`; tenant `11111111-…`, KB `161765c7-…`)
were stuck `UPLOADED` — their events were published before the ingestion worker subscribed. They
were re-triggered with fresh outbox rows (template above): all three reached `INDEXED`; the
database holds 21 documents, all `INDEXED`, zero `UPLOADED`. The full E2E regression passed after
the cleanup.