# Service identifiers endpoint

## Goal

Expose the effective service identifiers configured for the online NDP001 and
NDP004 data sources through `GET /api/serviceIdentifiers`.

## Design

Add the endpoint to the existing `ObservabilityResource`, which already owns the
`/api` read endpoints. Inject the effective values of the existing
`snapshot.online.nodes.online-ndp001.service-identifier` and
`snapshot.online.nodes.online-ndp004.service-identifier` configuration
properties. These properties resolve from `ONLINE_NDP001_IDENTIFIER` and
`ONLINE_NDP004_IDENTIFIER`, with their existing defaults.

Return a JSON array of strings in stable NDP001, NDP004 order, for example
`["ndp001","ndp004prod"]` when the defaults are active. The endpoint accepts no
query parameters and uses the resource's existing JSON response behavior.

## Testing and API documentation

Add a REST test that verifies HTTP 200 and the exact two-element JSON array.
Update the checked-in OpenAPI document with the endpoint and its array response
schema.

## Scope

Do not add a new resource, change the configuration defaults, or return the
names of environment variables instead of their effective values.
