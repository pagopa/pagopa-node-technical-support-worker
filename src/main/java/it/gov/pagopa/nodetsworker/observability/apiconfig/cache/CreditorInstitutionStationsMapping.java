package it.gov.pagopa.nodetsworker.observability.apiconfig.cache;

import com.fasterxml.jackson.annotation.JsonValue;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

public record CreditorInstitutionStationsMapping(Map<String, Map<String, String>> value) {

  public CreditorInstitutionStationsMapping {
    value = immutableCopy(value);
  }

  @JsonValue
  public Map<String, Map<String, String>> asMap() {
    return value;
  }

  private static Map<String, Map<String, String>> immutableCopy(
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
