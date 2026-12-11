# Creditor institution stations mapping design

## Goal

Derive `creditorInstitutionStationsMapping` from the `creditorInstitutionStations` object returned by API Config. Build it once for each successfully loaded cache and keep it available with that cache snapshot, rather than recreating it on every access.

## Design

Add a dedicated immutable mapping DTO/value object with the shape:

```json
{
  "creditorInstitutionStationsMapping": {
    "<creditor_institution_code>": {
      "<station-key>": "<station_code>"
    }
  }
}
```

During `ConfigCacheService.refresh`, derive the mapping from the fetched `ConfigDataV1` before publishing a new `ConfigSnapshot`. Store the single derived mapping instance in the snapshot alongside the API Config data. Use immutable maps in the DTO so repeated snapshot access can return the cached DTO without recomputing or copying the mapping. If deriving the mapping fails, do not publish the new snapshot; the previous snapshot remains available.

## Key generation

For each source record, use `creditor_institution_code` as the outer key and `station_code` as the mapped value. Both fields must be JSON strings containing at least one non-whitespace character; otherwise omit that record. For `segregation_code` and `application_code`, accept only non-negative JSON integer tokens (no decimal point or exponent), parsing them without narrowing to a fixed-width integer type. If a component is absent, null, or malformed, omit only the generated key that depends on it. Format accepted values as exact decimal strings padded with zeroes to at least two digits (for example, `1` becomes `01`), without truncating values longer than two digits.

| `aux_digit` | Generated key(s) |
|---|---|
| `null` | `3` + padded `segregation_code`; `0` + padded `application_code` |
| `0` | `0` + padded `segregation_code`; `0` + padded `application_code` |
| `1` or `2` | The single key `1` or `2`, without either code appended |
| `3` | `3` + padded `segregation_code`; `3` + padded `application_code` |

Accept `aux_digit` only as a JSON null or a JSON integer token (no decimal point or exponent) with value 0 through 3. If it is absent or has another type/value, omit that record. If a record produces the same key more than once for the same station, it is a harmless duplicate. If a key for the same creditor institution is associated with different station codes, treat that as an ambiguity: fail the new refresh and retain the prior snapshot, rather than silently choosing a station or publishing a partial mapping. Keep the existing refresh failure contract: log a warning, do not propagate the failure to the refresh caller, and leave the cache unavailable if no snapshot has yet been published.

## Validation

Unit tests should cover all supported `aux_digit` cases, absent or invalid `aux_digit`, absent/null/non-string/empty/whitespace-only creditor or station fields, absent/null/malformed/negative code components, rejection of decimal and exponent-form tokens for both code components and `aux_digit`, zero-padding, large integer code values, grouping by creditor institution, duplicate keys for the same station, and conflicting station codes. A refresh-level test should verify that a conflict leaves the previously published snapshot unchanged, that a conflict on initial load leaves the cache empty without propagating an exception, and that a valid refresh publishes the derived mapping. Verify that repeated access returns the same cached mapping instance and that neither outer nor nested maps can be mutated.
