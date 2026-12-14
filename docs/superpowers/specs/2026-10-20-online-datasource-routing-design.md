# Online datasource routing design

## Problem

The payment snapshot endpoint currently routes every `serviceIdentifier` to the
same reader. In production, the payment snapshot data is split across two Nodo
Online nodes: `NDP004PROD` is on one node and `NDP001` is on another. The
snapshot lookup must query the node associated with the payment's
`serviceIdentifier`, rather than silently returning data from the wrong node.

## Scope

- Rename the existing read-only `online` datasource to `online-ndp001`.
- Rename the second read-only datasource `online-ndp004prod` to `online-ndp004`.
- Route snapshot lookup by `serviceIdentifier`.
- Reject missing or unmapped identifiers explicitly.
- Preserve the existing default datasource and JPA repository behavior, plus
  the existing `OnlineStatusRepository` use of the NDP001 datasource.

Do not add new endpoints, perform cross-node fallback, or change the snapshot
response contract.

## Architecture

Use the named Quarkus datasources `online-ndp001` for the `NDP001` node and
`online-ndp004` for the `NDP004PROD` node. Inject each as a datasource into a
JDBC snapshot reader. A small router maps a normalized `serviceIdentifier` to
the corresponding reader. Keep the current JPA repository and default
persistence unit unchanged; update `OnlineStatusRepository` to inject
`online-ndp001`.

This avoids creating additional Hibernate persistence units for a read-only
lookup and prevents the endpoint from accidentally using the default
application datasource. It also preserves the existing observability sync
source repository's use of the NDP001 connection. Queries remain
parameterized, and both Nodo Online datasources use read-only connection
initialization.

## Configuration and routing

Keep `ONLINE_DATASOURCE_URL`, `ONLINE_DATASOURCE_USERNAME`, and
`ONLINE_DATASOURCE_PASSWORD` for `online-ndp001`, associated with `NDP001`.
Keep `ONLINE_NDP004PROD_DATASOURCE_URL`,
`ONLINE_NDP004PROD_DATASOURCE_USERNAME`, and
`ONLINE_NDP004PROD_DATASOURCE_PASSWORD` for `online-ndp004`; these environment
variable names do not change with the Quarkus datasource rename. Bind the
existing variables to the renamed Quarkus datasource keys:

```properties
quarkus.datasource.online-ndp001.jdbc.url=${ONLINE_DATASOURCE_URL}
quarkus.datasource.online-ndp001.username=${ONLINE_DATASOURCE_USERNAME}
quarkus.datasource.online-ndp004.jdbc.url=${ONLINE_NDP004PROD_DATASOURCE_URL}
quarkus.datasource.online-ndp004.username=${ONLINE_NDP004PROD_DATASOURCE_USERNAME}
```

Bind the password property under `online-ndp001` to
`ONLINE_DATASOURCE_PASSWORD`, and the password property under `online-ndp004`
to `ONLINE_NDP004PROD_DATASOURCE_PASSWORD`.

Use the same datasource prefixes for their `db-kind` and
`jdbc.new-connection-sql` properties. Configure each datasource's associated
service identifier under an application-owned namespace using these keys:

```properties
snapshot.online.nodes.online-ndp001.service-identifier=ndp001
snapshot.online.nodes.online-ndp004.service-identifier=ndp004prod
```

These are the required property keys and values; deployments must not override
them with a different mapping.

Normalize request identifiers by trimming whitespace and matching
case-insensitively, so values such as `ndp004prod` and `NDP004PROD` resolve
identically.

Validate the mapping at startup: both entries are required, their association
must be exactly `ndp001` to `online-ndp001` and `ndp004prod` to `online-ndp004`,
and normalized identifiers must be unique. An invalid or incomplete mapping
prevents the application from starting rather than allowing a request to
reach an unintended datasource.

If the identifier is null, blank, or has no configured mapping, fail explicitly
with the existing `BAD_REQUEST` application error (HTTP 400) before acquiring a
connection or issuing a query. Do not fall back to either Nodo Online node or
the existing default datasource.

## Lookup flow

`PositionPaymentSnapshotService` asks `NodeSnapshotRouter` to resolve the
service identifier from the existing `serviceIdentifier` request query
parameter before looking up the payment token. The caller must supply the
identifier associated with that payment; the service passes it to the router
and does not probe another node when the payment token is absent. The router
returns the reader bound to the mapped datasource. The reader executes the
existing payment-token lookup against that node and maps the row to the
existing `PositionPaymentSSEntity` representation. A missing row retains the
current not-found behavior.

Database connection and query failures remain explicit errors; they must not
be converted into a fallback lookup or a success-shaped response.

## Testing

- Verify each configured identifier resolves to its respective reader,
  including case-insensitive and whitespace-normalized forms.
- Verify null, blank, and unknown identifiers fail without invoking either
  reader.
- Verify the snapshot service performs its lookup through the selected reader.
- Verify application startup fails when either required service-identifier
  mapping is missing or associates an identifier with the wrong datasource.
- Configure two independent H2 datasources in test profiles and verify that
  the lookup is executed against the datasource selected by the identifier.
- Verify datasource connection and SQL failures remain explicit errors and do
  not trigger a lookup against the other node.
- Keep existing default-datasource repository, `OnlineStatusRepository`, and
  resource behavior unchanged.

## Documentation

Update the application configuration documentation to list the existing
`ONLINE_DATASOURCE_*` values, the new `ONLINE_NDP004PROD_DATASOURCE_*` values,
and the service-identifier mapping. Do not include real credentials in
documentation.
