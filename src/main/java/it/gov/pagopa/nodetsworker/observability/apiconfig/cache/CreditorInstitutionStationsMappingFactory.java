package it.gov.pagopa.nodetsworker.observability.apiconfig.cache;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigInteger;
import java.util.LinkedHashMap;
import java.util.Map;

final class CreditorInstitutionStationsMappingFactory {

  private static final BigInteger THREE = BigInteger.valueOf(3);

  private CreditorInstitutionStationsMappingFactory() {}

  static CreditorInstitutionStationsMapping create(
      Map<String, JsonNode> source, Map<String, JsonNode> stations) {
    Map<String, Map<String, String>> result = new LinkedHashMap<>();
    if (source == null) {
      return new CreditorInstitutionStationsMapping(result);
    }

    for (JsonNode record : source.values()) {
      addRecord(result, record, stations);
    }
    return new CreditorInstitutionStationsMapping(result);
  }

  private static void addRecord(
      Map<String, Map<String, String>> result,
      JsonNode record,
      Map<String, JsonNode> stations) {
    if (record == null || !record.isObject()) {
      return;
    }

    String stationCode = nonBlankText(record.get("station_code"));
    if (stationCode == null || !isEnabledStation(stations, stationCode)) {
      return;
    }

    String creditorInstitutionCode = nonBlankText(record.get("creditor_institution_code"));
    JsonNode auxDigit = record.get("aux_digit");
    if (creditorInstitutionCode == null || !validAuxDigit(auxDigit)) {
      return;
    }

    if (auxDigit.isIntegralNumber()) {
      int auxValue = auxDigit.intValue();
      if (auxValue == 1 || auxValue == 2) {
        addMapping(result, creditorInstitutionCode, Integer.toString(auxValue), stationCode);
        return;
      }
    }

    String segregationPrefix = auxDigit.isNull() || auxDigit.intValue() == 3 ? "3" : "0";
    String applicationPrefix = auxDigit.isNull() || auxDigit.intValue() == 0 ? "0" : "3";
    addCodeMapping(
        result,
        creditorInstitutionCode,
        record.get("segregation_code"),
        segregationPrefix,
        stationCode);
    addCodeMapping(
        result,
        creditorInstitutionCode,
        record.get("application_code"),
        applicationPrefix,
        stationCode);
  }

  private static boolean isEnabledStation(Map<String, JsonNode> stations, String stationCode) {
    if (stations == null) {
      return false;
    }
    JsonNode station = stations.get(stationCode);
    if (station == null || !station.isObject()) {
      return false;
    }
    JsonNode enabled = station.get("enabled");
    return enabled != null && enabled.isBoolean() && enabled.booleanValue();
  }

  private static boolean validAuxDigit(JsonNode auxDigit) {
    if (auxDigit == null || auxDigit.isMissingNode()) {
      return false;
    }
    if (auxDigit.isNull()) {
      return true;
    }
    return auxDigit.isIntegralNumber()
        && auxDigit.bigIntegerValue().signum() >= 0
        && auxDigit.bigIntegerValue().compareTo(THREE) <= 0;
  }

  private static String nonBlankText(JsonNode value) {
    if (value == null || !value.isTextual()) {
      return null;
    }
    String text = value.textValue();
    return text.isBlank() ? null : text;
  }

  private static void addCodeMapping(
      Map<String, Map<String, String>> result,
      String creditorInstitutionCode,
      JsonNode code,
      String prefix,
      String stationCode) {
    if (code != null
        && code.isIntegralNumber()
        && code.bigIntegerValue().signum() >= 0) {
      addMapping(
          result, creditorInstitutionCode, prefix + pad(code.bigIntegerValue()), stationCode);
    }
  }

  private static String pad(BigInteger code) {
    String decimal = code.toString();
    return decimal.length() < 2 ? "0" + decimal : decimal;
  }

  private static void addMapping(
      Map<String, Map<String, String>> result,
      String creditorInstitutionCode,
      String stationKey,
      String stationCode) {
    Map<String, String> stationKeys =
        result.computeIfAbsent(creditorInstitutionCode, ignored -> new LinkedHashMap<>());
    String previousStationCode = stationKeys.putIfAbsent(stationKey, stationCode);
    if (previousStationCode != null && !previousStationCode.equals(stationCode)) {
      throw new IllegalStateException(
          "Ambiguous creditor institution station mapping for creditor institution "
              + creditorInstitutionCode
              + " and station key "
              + stationKey);
    }
  }
}
