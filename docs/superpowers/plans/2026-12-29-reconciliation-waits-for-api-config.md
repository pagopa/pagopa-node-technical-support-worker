# Reconciliation API Config Readiness Implementation Plan

> **For agentic workers:** REQUIRED: Use superpowers:subagent-driven-development (if subagents available) or superpowers:executing-plans to implement this plan. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Keep scheduled reconciliation from invoking node processing until API Config has published a snapshot with the derived station mapping.

**Architecture:** Inject `ConfigCacheService` into `ReconciliationJob` and check for a published snapshot at the start of each scheduled tick. If absent, log that this tick is skipped and return; normal scheduled retries will resume work once a snapshot is available. Preserve existing per-node configuration and service behavior after the guard.

**Tech Stack:** Java 17, Quarkus scheduler/CDI, MicroProfile Config, JUnit 5, Mockito, Maven Wrapper.

Run the Maven Wrapper with JDK 17; the repository uses Lombok 1.18.26, which does not compile with the default JDK 25 in this workspace.

---

## Chunk 1: Gate scheduled reconciliation on API Config readiness

### Task 1: Add focused scheduler readiness tests

**Files:**
- Create: `src/test/java/it/gov/pagopa/nodetsworker/reconciliation/ReconciliationJobTest.java`

- [ ] **Step 1: Test that an absent snapshot skips the tick**

  Create `ReconciliationJobTest` in the same package with `@ExtendWith(MockitoExtension.class)`, `@Mock` fields for `ConfigCacheService`, MicroProfile `Config`, and `ReconciliationService`, plus an `@InjectMocks ReconciliationJob`. Stub `ConfigCacheService.current()` to return `Optional.empty()` and explicitly stub `reconciliation.nodes.ndp001.enabled` to `Optional.of(true)`. Invoke `reconcile()` directly and assert `verifyNoInteractions(service)`. This makes the test fail against the current job, which would call the enabled node; `@InjectMocks` also allows the test to compile before the cache field is added, then injects it after implementation.

- [ ] **Step 2: Test retry on a later tick and preserved node switches**

  Configure `ConfigCacheService.current()` to return `Optional.empty()` on the first invocation and a published `ConfigSnapshot` with an empty `creditorInstitutionStationsMapping` on the next. Configure the node flags so NDP001 is enabled and NDP004 is disabled. Call `reconcile()` twice; assert `ReconciliationService.run(NDP001)` is called once and `run(NDP004)` is never called. This verifies that snapshot availability, not mapping non-emptiness, gates readiness.

- [ ] **Step 3: Run the tests and confirm they fail before implementation**

  Run with JDK 17: `./mvnw -Dtest=ReconciliationJobTest test`

  Expected: The absent-snapshot test fails because the current job invokes enabled nodes without checking cache readiness; the later-tick test fails because `ReconciliationJob` has no cache dependency yet.

### Task 2: Skip scheduled ticks until API Config publishes a snapshot

**Files:**
- Modify: `src/main/java/it/gov/pagopa/nodetsworker/reconciliation/ReconciliationJob.java`
- Test: `src/test/java/it/gov/pagopa/nodetsworker/reconciliation/ReconciliationJobTest.java`

- [ ] **Step 1: Inject the config cache and add the readiness guard**

  Inject `ConfigCacheService` into `ReconciliationJob`. At the beginning of `reconcile()`, check `current()`. If empty, log a concise skip message and return before reading node enablement or invoking `ReconciliationService`. Treat any published snapshot as loaded even when its station mapping is empty. Do not block startup or modify the scheduler interval.

- [ ] **Step 2: Run the focused tests**

  Run with JDK 17: `./mvnw -Dtest=ReconciliationJobTest test`

  Expected: PASS; an empty cache skips reconciliation, a later invocation proceeds once a snapshot is published, and existing per-node enablement remains effective.

- [ ] **Step 3: Run related reconciliation tests**

  Run with JDK 17: `./mvnw -Dtest=ReconciliationJobTest,ReconciliationServiceTest,PaymentNoticeStationResolverTest,PaVerifyPaymentNoticeStatusLookupTest test`

  Expected: PASS with no failures or errors.

- [ ] **Step 4: Commit the implementation**

  ```bash
  git add src/main/java/it/gov/pagopa/nodetsworker/reconciliation/ReconciliationJob.java \
    src/test/java/it/gov/pagopa/nodetsworker/reconciliation/ReconciliationJobTest.java
  git commit -m "fix: wait for API Config before reconciliation" \
    -m "Co-authored-by: Copilot App <223556219+Copilot@users.noreply.github.com>"
  ```
