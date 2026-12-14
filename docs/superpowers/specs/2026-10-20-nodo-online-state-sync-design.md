# Nodo Online state synchronization design

## Problem

The observability projection is populated from Registro Eventi (RE) messages
consumed through Event Hubs. For a specific payment or attempt, the current
state stored by Nodo Online is a more reliable source than a possibly delayed
or missing RE event. The worker needs a read-only connection to Nodo Online
and two on-demand endpoints that synchronize those current states into the
observability projection.

## Scope

Add two synchronous, point-look-up operations:

- Synchronize a logical payment identified by `(paFiscalCode, noticeNumber)`.
- Synchronize one attempt identified by `(paFiscalCode, noticeNumber,
  paymentToken)`.

Do not add scheduled/bulk synchronization, change the RE consumer, or copy
other payment attributes from Nodo Online.

## Architecture

Add a named Quarkus `online` PostgreSQL datasource for read-only access to the
Nodo Online database. Configure it from environment-supplied URL, username,
and password, use a read-only database role, and set each connection's
`default_transaction_read_only=on` as a second guard. Use parameterized JDBC
queries rather than ORM entities or migrations; the source schema is owned by
Nodo Online.

Add an Online repository for the current snapshots and a sync service that
coordinates source reads with writes to the existing `observability`
persistence unit. A source read completes before the projection write
transaction begins; no write is ever issued to Nodo Online. The sync endpoints
are added under `/internal/observability/sync` and use fixed paths with JSON
bodies, so the raw payment token is not included in the URI logged by the
existing request filter. They rely on the same network/gateway perimeter as
the existing `/internal` routes; no new application authentication is added.

## Source data and keys

Use the current snapshot tables defined in
`pagopa-nodo-obervability/docs/analysis/online_schema.sql`:

| Target | Source | Lookup key |
|---|---|---|
| Logical payment state | `online.position_status_snapshot` | `pa_fiscal_code`, `notice_id` |
| Attempt state | `online.position_payment_status_snapshot` | `pa_fiscal_code`, `notice_id`, `payment_token` |

When a snapshot table returns more than one row for a key, select the latest
by `updated_timestamp DESC NULLS LAST`, then `inserted_timestamp DESC`, then
`id DESC`. Bind all lookup values as SQL parameters. The source state is the
snapshot's `status`. Use `updated_timestamp`, falling back to
`inserted_timestamp`, for the transition time. These columns are
`timestamp without time zone` and are interpreted as `Europe/Rome`, then
converted to UTC using the existing `EventTime` policy: choose the earlier
offset (summer time) during the autumn overlap, and shift a nonexistent local
time forward by the DST gap in spring.

The logical state must be one of the existing logical payment states; the
attempt state must be one of the existing attempt states. An unknown source
state is an upstream contract error: do not mutate the projection, and return
an explicit server-side error.

## Endpoint contract

Add:

- `POST /internal/observability/sync/payment` with JSON
  `{ "paFiscalCode": "...", "noticeNumber": "..." }`.
- `POST /internal/observability/sync/attempt` with JSON
  `{ "paFiscalCode": "...", "noticeNumber": "...", "paymentToken": "..." }`.

Validate the EC fiscal code, NAV, and token as non-blank values with the
existing domain length/format constraints where they are defined. Return
`400` for malformed input. Return `200` with an outcome of `SYNCED` or
`NOOP`; include the resolved source state when one exists, but never return
the raw payment token. A missing Online snapshot is `NOOP`, as requested.
Database connectivity failures remain explicit server errors.

## Projection reconciliation

The current Online state is authoritative even when the RE finite-state
machine would reject it as a regression. Do not synthesize an RE event or run
the correction through the RE FSM. In a single transaction on the
`observability` persistence unit:

1. Lock or create the target logical payment and, for attempt sync, the
   matching attempt.
2. If a target already has the source state, return `NOOP` without appending a
   duplicate transition or outbox row.
   3. Otherwise, append exactly one transition for each state being
      synchronized, using the source state and source timestamp. Add
      `SOURCE_SYNC` to `TimestampBasis` to distinguish authoritative corrections
      from RE events or inferred predecessors. Do not invent intermediate
      timeline states.
4. Update the entity's current state, increment its projection revision and
   the aggregate sequence/revision, and persist the matching outbox delta in
   the same transaction. The existing publisher then delivers the correction
   over SSE.

If the Online record exists but the projection record does not, create it.
For an attempt sync without a projection parent, also look up the matching
logical Online snapshot. If present, create the parent with one logical
transition to that source state (`SOURCE_SYNC`, using that snapshot's
timestamp); otherwise create it with null logical state, an empty logical timeline,
and `timelineIncomplete: true`. The payment-state clarity design supersedes the
earlier inferred `PAYING` fallback: an attempt cannot establish a logical state.
Create the attempt with one
`SOURCE_SYNC` transition to its source state. If the parent already exists,
do not alter its state as a side effect of attempt sync. For either creation
path, include the parent transition (when created) and attempt change in the
same outbox delta. Increment the payment projection revision and aggregate
revision/sequence once per request, and write one outbox row atomically. No
Online snapshot for the requested target means `NOOP` and no projection
mutation.

## Concurrent projection writes

The observability projection has one shared `projection_meta` row that
allocates both the global aggregate revision and unique outbox sequence. Every
projection writer, including RE ingestion and Online sync, must acquire a
pessimistic write lock on this row before looking up or locking a payment.
Keep that lock through the transaction so concurrent writes cannot lose
revision increments, reuse a sequence, or race while creating the same
previously absent payment. All writer paths must use the same lock ordering:
metadata first, payment second.

Seed `projection_meta` row `id = 1` idempotently in Liquibase with the existing
initial metadata defaults (`aggregate_revision = 1`, `last_sequence = 0`,
`freshness_status = CURRENT`, zero lag, no gaps). This ensures the lock row
exists before requests are served, including when two first writes arrive
concurrently. This deliberately serializes projection mutations on the
singleton metadata row; correctness of revisions and event ordering takes
precedence over parallel writes.

## Error handling and idempotency

- Invalid request keys return `400` with no database mutation.
- A missing Online snapshot returns `200 NOOP`.
- Repeating a sync after the same state was already applied returns `200
  NOOP` and does not produce a new revision or SSE delta.
- An unsupported Online state fails explicitly without changing the
  projection.
- Online or projection database errors fail the request; they are not
  converted into a success-shaped response.
- Projection updates, revision changes, and outbox rows are atomic within the
  observability transaction. The Online snapshot read is separate because the
  source connection is read-only.

## Validation

Add tests for:

- Online repository queries selecting snapshots by their complete keys and
  choosing the latest row deterministically.
- Source `timestamp without time zone` conversion using `Europe/Rome`,
  including the earlier-offset policy for an autumn overlap and forward-shift
  behavior for a nonexistent spring local time.
- Both endpoints validating keys and returning `SYNCED`/`NOOP` as specified.
- Missing source records not mutating the projection.
- Creating a missing payment/attempt projection from Online state.
- Attempt creation with a missing parent, both when the logical Online
  snapshot exists and when its logical state must remain absent, asserting
  timeline entries, one revision increment, and one outbox/SSE delta.
- An authoritative correction overriding an FSM regression without inventing
  intermediate states.
- Same-state syncs producing no additional transition, revision, outbox row,
  or SSE delta.
- Transactional revision/outbox behavior and explicit failures for database
  errors or unknown source states.
- Concurrent writes to distinct payments and simultaneous first writes for
  the same previously absent payment serialize on `projection_meta`, produce
  unique outbox sequences, and do not lose revisions or duplicate payments.
- Existing RE ingestion and observability behavior remaining unchanged.
