# Payment-list SSE design

## Problem

`GET /api/events?scope=payment-list&keys=<PA>:<notice>,...` currently returns
`400 INVALID_REQUEST`. The events resource does not recognize `payment-list` or
the `keys` parameter, although the caller needs one stream for updates to a
selected set of payments.

## Design

Extend the existing `/api/events` SSE endpoint with a `payment-list` scope. The
`keys` query parameter is a comma-separated list of `paFiscalCode:noticeNumber`
pairs. Each fiscal code must contain exactly 11 ASCII digits and each notice
number exactly 18 ASCII digits. The list must not be empty, contain malformed
or duplicate pairs, or contain more than 100 pairs (the maximum page size,
`observability.page.max-size`). The generic 256-character query-value limit does
not apply to `keys`: a full default page of 20 pairs is 619 characters, so
`keys` is instead capped at 100 × 31 − 1 = 3099 ASCII characters (bytes). All
other query parameters keep the 256-character limit.

`payment-list` accepts only `scope` and `keys`. It has no time window or other
filters. Existing `payment`, `overview`, `creditor`, and `station` request
semantics remain unchanged.

## Authorization and missing payments

Before opening the stream, verify that every requested payment exists and is
visible to the caller. If any one is missing or not visible, return the
existing `404 NOT_FOUND` response for an unavailable payment. Do not silently
drop inaccessible keys or open a partial stream.

## Stream behavior

Emit the existing `ready` event, using the global projection revision and
including the requested scope. Subsequent events use the existing
`payment.delta` event name and payload shape, and are emitted only for changes
whose `(paFiscalCode, noticeNumber)` pair is in the requested set. If one
projection entry changes multiple selected payments, emit one delta for each
matching payment.

Treat the keys as a set: sort the validated pairs lexicographically and use
that canonical order in the scope sent in `ready` and in the scope identity
used by replay cursors. A cursor cannot be reused for a different selection,
while reordering an identical selection does not change its identity. Existing
payment scope behavior and replay behavior are preserved.

For the existing single-payment scope, also forward every unsuppressed change
for the requested pair in a history entry. This preserves the full batch when
the outbox groups multiple rows for one payment into a single entry.

## Replay and bootstrap safety

Protect replay history reads and writes with the same synchronization mechanism.
For every SSE scope, validate the replay cursor, register the client, and build
the initial replay and `ready` frames atomically with respect to publication.
Revalidate a supplied cursor within this critical section. The `ready` cursor
must represent only history already covered by the initial frames; events
published after bootstrap must remain replayable if the client disconnects
before receiving them.

Each `SseClient` represents one HTTP SSE subscription. Its live-event channel
must retain events emitted after registration but before the response subscribes
to the channel, and then deliver them after the initial frames.

Use the latest known projection revision for `ready`: at least the newest
revision in replay history, and retain a newer repository revision when one is
already available. When multiple payment deltas share one history-entry
sequence, give each a deterministic per-entry ordinal in its cursor. Reconnect
from one delta in that entry must replay later deltas from the same entry, but
not repeat the delta already acknowledged by the cursor.

## Error handling

- Missing `keys`, malformed pairs, duplicate pairs, invalid identifiers,
  unknown query parameters, or additional parameters return `400 INVALID_REQUEST`.
- If any requested payment is absent or not visible, return `404 NOT_FOUND`.
- A valid list whose payments are all visible opens the SSE stream.
- Concurrent publication, connection bootstrap, and cursor resolution do not
  corrupt replay history or silently advance the ready cursor past undelivered
  events.

## Validation

Add resource-level regression coverage for:

- A valid one-pair list emitting `ready`.
- Multiple comma-separated pairs being accepted.
- A delta for a selected payment and no delta for an unselected payment.
- Multiple selected changes in one history entry producing one delta per
  matching payment.
- Multiple changes for the requested pair in a single-payment scope are all
  forwarded.
- Reordering a key set preserving replay-cursor identity, while changing the
  set invalidates cursor reuse.
- A change published after bootstrap remains replayable from the ready cursor.
- An event emitted between bootstrap and live-channel subscription is delivered
  after the initial frames.
- Reconnecting after one of multiple deltas for a history entry replays the
  remaining deltas from that entry without duplicating the acknowledged delta.
- Concurrent history publication and replay initialization remain safe.
- Invalid or duplicate key syntax returning 400.
- An unavailable or unauthorized payment returning 404 without a partial stream.
- Existing payment and aggregate SSE behavior remaining unchanged.
