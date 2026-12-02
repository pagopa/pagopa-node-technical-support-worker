package it.gov.pagopa.nodetsworker.observability.apiconfig.cache;

public record ConfigSnapshot(
    String apiVersion,
    String cacheVersion,
    String eventVersion,
    ConfigDataV1 configData) {
}
