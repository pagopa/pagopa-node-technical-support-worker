package it.gov.pagopa.nodetsworker.observability.apiconfig.cache;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

public record ConfigSnapshot(
    String apiVersion,
    String cacheVersion,
    String eventVersion,
    ConfigDataV1 configData,
    Map<String, Map<String, String>> creditorInstitutionStationsMapping) {

  public ConfigSnapshot {
    configData = copy(configData);
    creditorInstitutionStationsMapping = immutableMapping(creditorInstitutionStationsMapping);
  }

  public ConfigSnapshot(
      String apiVersion, String cacheVersion, String eventVersion, ConfigDataV1 configData) {
    this(
        apiVersion,
        cacheVersion,
        eventVersion,
        configData,
        CreditorInstitutionStationsMappingFactory.create(
            configData == null ? null : configData.getCreditorInstitutionStations()));
  }

  @Override
  public ConfigDataV1 configData() {
    return copy(configData);
  }

  private static ConfigDataV1 copy(ConfigDataV1 source) {
    if (source == null) {
      return null;
    }

    ConfigDataV1 copy = new ConfigDataV1();
    copy.setVersion(source.getVersion());
    copy.setStations(copyMap(source.getStations()));
    copy.setCreditorInstitutions(copyMap(source.getCreditorInstitutions()));
    copy.setPsps(copyMap(source.getPsps()));
    copy.setCreditorInstitutionStations(copyMap(source.getCreditorInstitutionStations()));
    copy.setPspBrokers(copyMap(source.getPspBrokers()));
    return copy;
  }

  private static Map<String, JsonNode> copyMap(Map<String, JsonNode> source) {
    if (source == null) {
      return null;
    }

    Map<String, JsonNode> copy = new LinkedHashMap<>();
    source.forEach((key, value) -> copy.put(key, value == null ? null : value.deepCopy()));
    return copy;
  }

  private static Map<String, Map<String, String>> immutableMapping(
      Map<String, Map<String, String>> source) {
    if (source == null || source.isEmpty()) {
      return Map.of();
    }

    Map<String, Map<String, String>> copy = new LinkedHashMap<>();
    source.forEach((creditor, stationKeys) ->
        copy.put(creditor, Collections.unmodifiableMap(new LinkedHashMap<>(stationKeys))));
    return Collections.unmodifiableMap(copy);
  }
}
