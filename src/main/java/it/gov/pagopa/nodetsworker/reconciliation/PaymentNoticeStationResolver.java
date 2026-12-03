package it.gov.pagopa.nodetsworker.reconciliation;

import com.fasterxml.jackson.databind.JsonNode;
import it.gov.pagopa.nodetsworker.observability.apiconfig.cache.ConfigSnapshot;
import java.util.Map;

public final class PaymentNoticeStationResolver {

  public ResolvedStation resolve(ConfigSnapshot snapshot, PaymentToReconcile payment) {
    if (snapshot == null) {
      throw new IllegalArgumentException("Config snapshot must not be null");
    }
    if (payment == null) {
      throw new IllegalArgumentException("Payment must not be null");
    }

    String noticeId = payment.noticeId();
    validateNoticeId(noticeId);
    if (noticeId.charAt(0) > '3') {
      throw new IllegalStateException(
          "Unsupported auxiliary digit " + noticeId.charAt(0) + " in notice ID");
    }

    String lookupKey = lookupKey(noticeId);
    Map<String, String> creditorStations =
        snapshot.creditorInstitutionStationsMapping().value().get(payment.paFiscalCode());
    if (creditorStations == null) {
      throw new IllegalStateException(
          "No station mappings for creditor institution " + payment.paFiscalCode());
    }

    String stationCode = creditorStations.get(lookupKey);
    if (stationCode == null || stationCode.isBlank()) {
      throw new IllegalStateException(
          "No station mapping for creditor institution "
              + payment.paFiscalCode()
              + " and notice lookup key "
              + lookupKey);
    }

    var configData = snapshot.configData();
    if (configData == null || configData.getStations() == null) {
      throw new IllegalStateException("Station configuration is missing");
    }
    JsonNode station = configData.getStations().get(stationCode);
    if (station == null || !station.isObject()) {
      throw new IllegalStateException("No station record for station code " + stationCode);
    }

    JsonNode brokerCodeNode = station.get("broker_code");
    if (brokerCodeNode == null
        || !brokerCodeNode.isTextual()
        || brokerCodeNode.textValue().isBlank()) {
      throw new IllegalStateException(
          "Station " + stationCode + " is missing a nonblank broker_code");
    }

    return new ResolvedStation(
        stationCode,
        brokerCodeNode.textValue(),
        station.get("connection"),
        station.get("service"),
        station.get("service_pof"));
  }

  private static void validateNoticeId(String noticeId) {
    if (noticeId == null || noticeId.length() < 3) {
      throw new IllegalArgumentException("Notice ID must contain at least three digits");
    }
    for (int i = 0; i < noticeId.length(); i++) {
      char digit = noticeId.charAt(i);
      if (digit < '0' || digit > '9') {
        throw new IllegalArgumentException("Notice ID must contain only ASCII decimal digits");
      }
    }
  }

  private static String lookupKey(String noticeId) {
    char firstDigit = noticeId.charAt(0);
    return firstDigit == '1' || firstDigit == '2'
        ? noticeId.substring(0, 1)
        : noticeId.substring(0, 3);
  }

  public record ResolvedStation(
      String stationId,
      String brokerCode,
      JsonNode connection,
      JsonNode service,
      JsonNode servicePof) {

    public ResolvedStation {
      connection = copy(connection);
      service = copy(service);
      servicePof = copy(servicePof);
    }

    @Override
    public JsonNode connection() {
      return copy(connection);
    }

    @Override
    public JsonNode service() {
      return copy(service);
    }

    @Override
    public JsonNode servicePof() {
      return copy(servicePof);
    }

    private static JsonNode copy(JsonNode value) {
      return value == null ? null : value.deepCopy();
    }
  }
}
