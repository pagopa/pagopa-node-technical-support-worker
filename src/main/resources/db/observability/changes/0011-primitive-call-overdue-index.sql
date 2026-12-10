--liquibase formatted sql

-- ======================================================================================
-- The primitive timeout sweep claims overdue calls in id order (warned = false, request seen, response
-- missing). After a downtime primitive_call holds millions of unflagged rows that can never become
-- overdue (response-only legs waiting for their TTL); this partial index contains only the candidate
-- rows, so the ORDER BY id LIMIT scan stops after the chunk instead of filtering the whole table.
-- Built CONCURRENTLY so ingestion keeps writing primitive_call during the migration.
-- ======================================================================================

-- changeset pagopa:0011-01-primitive-call-overdue-index runInTransaction:false
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_primitive_call_overdue ON observability.primitive_call (id)
    WHERE warned = false AND response_at IS NULL AND request_at IS NOT NULL;
-- rollback DROP INDEX CONCURRENTLY IF EXISTS observability.idx_primitive_call_overdue;
