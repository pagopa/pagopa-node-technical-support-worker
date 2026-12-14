--liquibase formatted sql

-- ======================================================================================
-- Incremental SSE aggregate deltas: the projection writer stores, in the same transaction and under the
-- payment lock, the payment state before and after the change (JSON, raw tokens stripped). The publisher
-- derives every aggregate delta from these two states alone, so it no longer keeps the projection in
-- memory. payment_state_format tells a new row with no prior state (format set, before NULL) apart from a
-- row written before this migration (format NULL). Both states are cleared once the row is published.
-- Nullable columns with no default: metadata-only change, no table rewrite and no backfill.
-- ======================================================================================

-- changeset pagopa:0012-01-outbox-payment-states
ALTER TABLE observability.outbox_event ADD COLUMN payment_before text;
ALTER TABLE observability.outbox_event ADD COLUMN payment_after text;
ALTER TABLE observability.outbox_event ADD COLUMN payment_state_format smallint;
-- rollback ALTER TABLE observability.outbox_event DROP COLUMN payment_state_format;
-- rollback ALTER TABLE observability.outbox_event DROP COLUMN payment_after;
-- rollback ALTER TABLE observability.outbox_event DROP COLUMN payment_before;
