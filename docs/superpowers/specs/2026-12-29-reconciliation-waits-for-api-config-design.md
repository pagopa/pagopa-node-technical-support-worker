# Reconciliation waits for API Config design

## Goal

Do not process reconciliation nodes until API Config has published a snapshot containing the derived creditor-institution station mapping.

## Design

At the start of each scheduled `ReconciliationJob` execution, check whether `ConfigCacheService.current()` contains a snapshot. If it does not, skip the current tick without invoking `ReconciliationService`; the next scheduled tick retries the check. This avoids starting reconciliation while API Config is still loading or when its initial load has failed, without blocking application startup or introducing scheduler lifecycle coordination.

A published snapshot means the mapping derivation completed successfully. The mapping may be empty; its contents are not required to be non-empty for the cache to count as loaded. Once a snapshot exists, preserve the current per-node enablement checks and service invocation behavior.

## Validation

Add focused tests verifying that:

- With no published API Config snapshot, `ReconciliationService` is not invoked.
- With a published snapshot, enabled nodes are still reconciled and disabled nodes remain skipped.
- A cache becoming available after an earlier skipped tick allows reconciliation on a later invocation.
