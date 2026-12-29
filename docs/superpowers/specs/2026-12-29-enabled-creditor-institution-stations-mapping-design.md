# Enabled creditor institution station mapping design

## Goal

Build `creditorInstitutionStationsMapping` only from mappings whose referenced station is enabled in the same API Config snapshot. Disabled or unresolved stations must not contribute mappings or trigger ambiguity errors.

## Design

When deriving the mapping from `ConfigDataV1.creditorInstitutionStations`, resolve each record's `station_code` against `ConfigDataV1.stations`. Include the record only if that station entry exists and its `enabled` property is the JSON boolean `true`. Exclude records when the station is missing, `enabled` is absent, or `enabled` is false or any non-boolean value.

Apply this eligibility filter before generating station keys and checking for ambiguous mappings. Preserve the existing key-generation rules and snapshot behavior. Conflicting station codes for the same creditor institution and station key remain an error only when both records reference enabled stations; the refresh must retain its existing behavior of keeping the previous snapshot on derivation failure.

The filter changes only the derived mapping. It does not modify API Config data, the mapping's JSON shape, or how station records are represented.

## Validation

Add focused coverage that verifies:

- A mapping is included when its referenced station exists and has `enabled: true`.
- Disabled stations, missing station entries, and absent, false, or non-boolean `enabled` values are excluded.
- An otherwise conflicting mapping to a disabled or unresolved station does not make the derivation ambiguous.
- Conflicting mappings to two enabled stations still fail derivation and preserve the previously published snapshot.
- Existing station-key generation and mapping shape remain unchanged for eligible records.
