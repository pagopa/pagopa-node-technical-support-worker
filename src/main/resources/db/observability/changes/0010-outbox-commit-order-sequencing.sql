--liquibase formatted sql

-- ======================================================================================
-- Commit-order outbox sequencing: projection writers no longer serialize on projection_meta. They
-- insert outbox rows without a global sequence/revision; the outbox sequencer assigns both, under the
-- projection_meta lock, only to committed rows in id order. A replay cursor therefore never skips a
-- row that commits after a later-allocated one.
-- ======================================================================================

-- changeset pagopa:0010-01-outbox-unsequenced-columns
ALTER TABLE observability.outbox_event ALTER COLUMN sequence_no DROP NOT NULL;
ALTER TABLE observability.outbox_event ALTER COLUMN aggregate_revision DROP NOT NULL;
-- rollback ALTER TABLE observability.outbox_event ALTER COLUMN aggregate_revision SET NOT NULL;
-- rollback ALTER TABLE observability.outbox_event ALTER COLUMN sequence_no SET NOT NULL;

-- changeset pagopa:0010-02-outbox-unsequenced-index
CREATE INDEX IF NOT EXISTS idx_outbox_unsequenced ON observability.outbox_event (id) WHERE sequence_no IS NULL;
-- rollback DROP INDEX IF EXISTS observability.idx_outbox_unsequenced;
