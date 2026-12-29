# Payment reconciliation step 2 design

## Goal

Implement step 2 of payment reconciliation by issuing one `paVerifyPaymentNotice`
SOAP request for each queued `PaymentToReconcile`. Resolve the PA station and
broker from the API Config cache and route the request either directly to the
station or through the configured forwarder.

## Request data and station resolution

The SOAP body is a `paVerifyPaymentNoticeReq` inside the SOAP 1.1 envelope, with
the PagoPA `paForNode` namespace declarations and these values:

- `idPA`: `PaymentToReconcile.paFiscalCode`
- `qrCode.fiscalCode`: `PaymentToReconcile.paFiscalCode`
- `qrCode.noticeNumber`: `PaymentToReconcile.noticeId`
- `idBrokerPA`: the selected station's `broker_code`
- `idStation`: the selected station code

The request element `pafn:paVerifyPaymentNoticeReq` is in
`http://pagopa-api.pagopa.gov.it/pa/paForNode.xsd`. Its child elements
(`idPA`, `idBrokerPA`, `idStation`, `qrCode`, `fiscalCode`, and
`noticeNumber`) are unqualified. The envelope and all PagoPA namespace
declarations use the namespace URIs listed below in the Response section,
matching the supplied SOAP example.

Resolve the station from the current `ConfigSnapshot`:

1. Use `paFiscalCode` in `creditorInstitutionStationsMapping`.
2. Require `noticeId` to contain at least three decimal digits. Its first digit
   is the aux digit; preserve leading zeroes. Use only that first digit as the
   lookup key for aux digit `1` or `2`; for aux digit `0` or `3`, use the first
   three digits. Those keys are already derived by the mapping from the
   station's application/segregation codes. Non-digit values, shorter values,
   or aux digits `4` through `9` are invalid and fail the lookup.
3. Use the resulting station code to look up the station in `configData.stations`.
4. Read `broker_code`, `connection.protocol`, `connection.ip`,
   `connection.port`, `service_pof.path`, and `service_pof.target_host`,
   `service_pof.target_port`, `service_pof.target_path` from that station as
   needed by the selected route.

Missing cache data, mapping keys, station entries, or required station fields
are explicit lookup failures. The existing reconciliation queue catches these
failures, records them for the item, and leaves the item pending for a later
retry.

## HTTP routing and configuration

Use a reusable Quarkus-compatible JAX-RS HTTP client and submit the same XML
body as `application/xml`.

- **Direct:** only when `reconciliation.direct-connection-ip` is non-blank and
  equals `connection.ip`, POST to
  `connection.protocol://connection.ip:connection.port/service_pof.path`.
  Require protocol, host, port, and `service_pof.path`. Treat it as a relative
  path; remove leading slashes before joining it to the authority with exactly
  one slash, while preserving its internal and trailing path characters.
- **Forwarder:** otherwise POST to
  `reconciliation.forwarder.url/forward`. Set
  `Ocp-Apim-Subscription-Key` from
  `reconciliation.forwarder.subscription-key`, and set `X-Host-Url`,
  `X-Host-Port`, and `X-Host-Path` from the station's `service_pof` fields.

Configure these properties in `application.properties` with the listed
environment-variable overrides:

| Property | Environment variable | Default |
|---|---|---|
| `reconciliation.direct-connection-ip` | `RECONCILIATION_DIRECT_CONNECTION_IP` | empty (direct routing disabled) |
| `reconciliation.forwarder.url` | `RECONCILIATION_FORWARDER_URL` | empty (forwarding fails explicitly until configured) |
| `reconciliation.forwarder.subscription-key` | `RECONCILIATION_FORWARDER_SUBSCRIPTION_KEY` | empty (forwarding fails explicitly until configured) |
| `reconciliation.http.connect-timeout-ms` | `RECONCILIATION_HTTP_CONNECT_TIMEOUT_MS` | `2000` |
| `reconciliation.http.read-timeout-ms` | `RECONCILIATION_HTTP_READ_TIMEOUT_MS` | `7000` |

For the forwarder, remove trailing slashes from the configured base URL before
appending `/forward`, yielding exactly one separator. Missing forwarder URL or
subscription key is an explicit failure, not a successful fallback. Do not log
the subscription key or payment identifiers.

## Response and queue behavior

The request uses the SOAP 1.1 namespace
`http://schemas.xmlsoap.org/soap/envelope/`, PagoPA namespaces
`http://pagopa-api.pagopa.gov.it/paForNode`,
`http://pagopa-api.pagopa.gov.it/xsd/common-types/v1.0.0/`, and
`http://pagopa-api.pagopa.gov.it/pa/paForNode.xsd`, matching the supplied
request example. The exact request shape is:

```xml
<soapenv:Envelope xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
    xmlns:soapenv="http://schemas.xmlsoap.org/soap/envelope/"
    xmlns:tns="http://pagopa-api.pagopa.gov.it/paForNode"
    xmlns:common="http://pagopa-api.pagopa.gov.it/xsd/common-types/v1.0.0/"
    xmlns:pafn="http://pagopa-api.pagopa.gov.it/pa/paForNode.xsd">
  <soapenv:Body>
    <pafn:paVerifyPaymentNoticeReq>
      <idPA>PA_FISCAL_CODE</idPA>
      <idBrokerPA>BROKER_CODE</idBrokerPA>
      <idStation>STATION_CODE</idStation>
      <qrCode>
        <fiscalCode>PA_FISCAL_CODE</fiscalCode>
        <noticeNumber>NOTICE_ID</noticeNumber>
      </qrCode>
    </pafn:paVerifyPaymentNoticeReq>
  </soapenv:Body>
</soapenv:Envelope>
```

Parse the SOAP response by namespace URI and local name, independent of prefix.
The expected response element is `paVerifyPaymentNoticeRes` in
`http://pagopa-api.pagopa.gov.it/pa/paForNode.xsd`, inside SOAP 1.1 `Envelope`
and `Body`. Its `outcome` and `fault/faultCode` children are unqualified, as in
the supplied sample. A `KO` outcome must contain a fault code, which is returned
to the existing `ReconciliationService` comparison. An `OK` outcome returns no
trigger code and completes the item without step 3. Other valid fault codes
also complete the item without step 3. Any other/missing outcome, an invalid
SOAP structure, or a KO without a fault code is an error and preserves the
existing retry behavior.

`PAA_PAGAMENTO_DUPLICATO` is the step-3 trigger and becomes the default value of
`reconciliation.step3-trigger-status-code`, which remains overridable. Matching
that code marks step 2 done and causes the existing queue flow to invoke step 3.
Other valid fault codes do not match the trigger and complete the queued item
without step 3. Transport errors, non-success HTTP responses, malformed XML,
an uninterpretable SOAP response, or a KO response without a fault code fail
explicitly, preserving the existing retry behavior.

Build the request using an XML writer so fiscal codes and notice numbers are
escaped correctly. Disable DTD and external entity processing when parsing
responses.

## Validation

Add focused tests for request XML values/namespaces and escaping; aux-digit
station-key derivation; station and broker resolution; rejection of invalid
notice IDs and unsupported aux digits; direct and forwarder URLs, headers, and
body; response parsing with namespace-prefix variation; OK, trigger, and
non-trigger outcomes; missing configuration/mapping; HTTP errors; malformed
XML; and retry-preserving failures. Use a local HTTP server for transport
tests, without making external requests.
