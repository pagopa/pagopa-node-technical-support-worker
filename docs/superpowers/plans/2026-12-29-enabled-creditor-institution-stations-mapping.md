# Enabled Creditor Institution Station Mapping Implementation Plan

> **For agentic workers:** REQUIRED: Use superpowers:subagent-driven-development (if subagents available) or superpowers:executing-plans to implement this plan. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Include a creditor-institution station mapping only when its referenced station exists in the same API Config data and has JSON boolean `enabled: true`.

**Architecture:** Keep mapping construction in `CreditorInstitutionStationsMappingFactory`, adding the stations map as an input and filtering records before generating keys or checking ambiguity. Pass the snapshot's station map at both existing derivation sites; preserve key generation, output shape, and refresh failure semantics.

**Tech Stack:** Java 17, Jackson `JsonNode`, JUnit 5, Maven Wrapper.

---

## Chunk 1: Filter derived mappings by station eligibility

### Task 1: Specify the eligibility behavior with failing tests

**Files:**
- Test: `src/test/java/it/gov/pagopa/nodetsworker/observability/apiconfig/cache/ConfigCacheServiceTest.java`
- Test fixture: `src/test/java/it/gov/pagopa/nodetsworker/reconciliation/PaymentNoticeStationResolverTest.java`

- [ ] **Step 1: Add focused eligibility and ambiguity tests**

  In `ConfigCacheServiceTest`, add a case with mappings referencing an enabled station, a disabled station, no station entry, a station without `enabled`, and a station with the string value `"true"` for `enabled`. Assert that only the mapping referencing the enabled station is present; the string value must not be coerced to a JSON boolean. Add a case where records that would conflict on the same station key reference one enabled station and disabled or unresolved stations; assert that derivation succeeds with only the enabled mapping. Keep the existing conflicting-enabled-stations refresh and startup tests as regression coverage, and add `enabled: true` station entries to their fixtures.

- [ ] **Step 2: Make existing derived-mapping fixtures eligible**

  In `ConfigCacheServiceTest`, add station entries with `enabled: true` for the station codes used by the mapping-shape, key-generation, duplicate, and successful-refresh fixtures. In `PaymentNoticeStationResolverTest`, mark the station nodes used with the four-argument `ConfigSnapshot` constructor as enabled so those tests continue to exercise valid mappings under the new contract.

- [ ] **Step 3: Run the targeted tests and confirm the new behavior fails**

  Run: `./mvnw -Dtest=ConfigCacheServiceTest,PaymentNoticeStationResolverTest test`

  Expected: FAIL in the new eligibility assertions because the current factory does not filter by station state; existing eligible-mapping and resolver tests should otherwise remain valid.

### Task 2: Filter before deriving keys and checking ambiguity

**Files:**
- Modify: `src/main/java/it/gov/pagopa/nodetsworker/observability/apiconfig/cache/CreditorInstitutionStationsMappingFactory.java`
- Modify: `src/main/java/it/gov/pagopa/nodetsworker/observability/apiconfig/cache/ConfigCacheService.java`
- Modify: `src/main/java/it/gov/pagopa/nodetsworker/observability/apiconfig/cache/ConfigSnapshot.java`

- [ ] **Step 1: Pass the station map to both factory call sites**

  Extend the factory input to accept `ConfigDataV1.stations`. Pass `config.getStations()` from `ConfigCacheService.refresh` and pass the stations map from `ConfigSnapshot`'s four-argument constructor, handling a null `ConfigDataV1` consistently with its existing null-safe mapping derivation.

- [ ] **Step 2: Apply the exact eligibility check before key generation**

  For each link record, resolve its `station_code` in the stations map. Continue only when the referenced station exists as an object and its `enabled` node is a JSON boolean whose value is `true`. Treat missing maps, missing stations, absent `enabled`, false, and every non-boolean value as ineligible. Leave key generation, immutable mapping construction, ambiguity detection, and refresh error handling unchanged; ambiguity must be evaluated only among eligible records.

- [ ] **Step 3: Run the targeted tests**

  Run: `./mvnw -Dtest=ConfigCacheServiceTest,PaymentNoticeStationResolverTest test`

  Expected: PASS, including the eligibility matrix, filtered-conflict case, existing enabled-conflict snapshot retention, mapping key generation, and resolver regressions.

- [ ] **Step 4: Commit the implementation**

  ```bash
  git add src/main/java/it/gov/pagopa/nodetsworker/observability/apiconfig/cache/CreditorInstitutionStationsMappingFactory.java \
    src/main/java/it/gov/pagopa/nodetsworker/observability/apiconfig/cache/ConfigCacheService.java \
    src/main/java/it/gov/pagopa/nodetsworker/observability/apiconfig/cache/ConfigSnapshot.java \
    src/test/java/it/gov/pagopa/nodetsworker/observability/apiconfig/cache/ConfigCacheServiceTest.java \
    src/test/java/it/gov/pagopa/nodetsworker/reconciliation/PaymentNoticeStationResolverTest.java
  git commit -m "fix: exclude disabled stations from mapping" \
    -m "Co-authored-by: Copilot App <223556219+Copilot@users.noreply.github.com>"
  ```
