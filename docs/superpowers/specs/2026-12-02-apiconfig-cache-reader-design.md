# API Config cache reader

## Goal

Allow the technical-support worker to keep a local snapshot of the API Config
configuration and refresh it when a new cache update event arrives, following
the behavior of `ConfigCacheUpdatesConsumer` and `ConfigCacheService` in
`pagopa-payment-options-service`.

The reader is opt-in. `apiconfig-cache.reader.enabled` defaults to `false` and
controls both the initial REST read and the Kafka consumer.

## Design

Add a Kafka incoming channel for `nodo-dei-pagamenti-cache`. Its event payload
contains `cacheVersion`, `version`, and `timestamp`. If there is no snapshot,
the event triggers a fetch. If either the event or snapshot has no
`cacheVersion`, or their `cacheVersion` values differ, it denotes a different
or unknown stream and triggers a fetch. For the same non-null
`cacheVersion`, compare event `version` values numerically, falling back to
lexicographic comparison for non-numeric values; refresh only when the incoming
version is greater. A missing event version is not newer than a known version.
When enabled, the worker also performs one initial REST read at startup so it
can serve configuration before the first event.

Extend the existing API Config Cache REST client to fetch the configuration
from `/cache` with the keys `stations`, `creditorInstitutions`, `psps`,
`creditorInstitutionStations`, and `pspBrokers`, using the existing
`apiconfig-cache.subscription-key`. Keep the existing `/cache/id` metadata
operation unchanged. The `/cache` response's `version` field is the API
version used for downgrade protection; `cacheVersion` and event `version` come
from Kafka. Represent the payload with a typed `ConfigDataV1` DTO that
tolerates unknown fields. A null response body is a failed fetch and must not
replace a current snapshot; absent collections use empty defaults.

An application-scoped cache service owns the snapshot and exposes it to
internal callers as an `Optional`. It serializes refreshes and publishes a
complete snapshot atomically, including the API version, cache version, and
event version. The startup snapshot has null cache/event versions because no
event has been observed yet. Duplicate or older events do not cause
unnecessary refreshes. A fetched API version older than the currently served
version is rejected; version ordering is numeric with lexicographic fallback,
and null is lower than a non-null version. If a refresh fails, retain the last
good snapshot. A failed startup fetch is logged and does not prevent the worker
from starting; a failed event-triggered refresh is logged and not rethrown, so
message processing continues.

The consumer receives messages as JSON text and parses them into the event
model. Malformed JSON and JSON `null` are warning-logged and ignored without
stopping the channel. Configure the incoming channel's `enabled` property from
`apiconfig-cache.reader.enabled`, with the same `false` default. Keep Kafka
broker, topic, and security settings environment-configurable, using
`nodo-dei-pagamenti-cache` as the default topic. Tests must run without an
external broker; consumer tests use the in-memory connector.

The principal alternative is periodic REST polling. It is not selected because
the requested behavior is event-triggered. Adding only a consumer is also not
selected because it would neither fetch nor cache the configuration.

## Failure handling

- Malformed JSON and JSON `null` events are ignored and logged at warning
  level.
- An event with a missing cache version triggers a fetch as an unknown stream;
  for the same known cache stream, a missing event version does not trigger a
  refresh when the current event version is known.
- A failed remote fetch keeps the current snapshot intact.
- If no valid snapshot exists yet, the cache accessor returns `Optional.empty()`
  rather than presenting a partial or fabricated configuration.
- Logs include only event/version metadata and failure type; they do not include
  the subscription key or the full configuration payload.

## Verification

Add focused tests for disabled behavior, startup initialization, first event
refresh, duplicate/older event suppression, changed cache stream refresh,
rejection of API-version downgrades, atomic snapshot retention after REST
failure, and continued event processing after refresh failure. Run the Maven
tests covering the new cache and consumer, then the project test suite if
feasible.

## Scope

This change adds the configuration reader and an internal snapshot accessor. It
does not add public REST endpoints, change the existing cache-version
observability response, or integrate the new configuration into a specific
business workflow.
