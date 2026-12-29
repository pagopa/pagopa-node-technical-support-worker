package it.gov.pagopa.nodetsworker.reconciliation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import it.gov.pagopa.nodetsworker.observability.apiconfig.cache.ConfigDataV1;
import it.gov.pagopa.nodetsworker.observability.apiconfig.cache.CreditorInstitutionStationsMapping;
import it.gov.pagopa.nodetsworker.observability.apiconfig.cache.ConfigSnapshot;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class PaymentNoticeStationResolverTest {

  private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
  private static final String CREDITOR_CODE = "12345678901";
  private static final String SENTINEL_PA_CODE = "98765432109";
  private static final String SENTINEL_NOTICE_ID = "312987654321";
  private static final String SENTINEL_NOTICE_PREFIX = "312";
  private static final String SENTINEL_STATION_CODE = "secret-station-code";
  private static final PaymentNoticeStationResolver RESOLVER = new PaymentNoticeStationResolver();

  @Test
  void resolvesAuxiliaryDigitsUsingRequiredNoticePrefixesAndPreservesLeadingZeroes() {
    assertStation("001", station("station-aux-0", "broker-0", "http://station-0", 8080,
        "/service-0", "host-0", 9080, "/pof-0"));
    assertStation("0123456789", station("station-aux-0", "broker-0", "http://station-0", 8080,
        "/service-0", "host-0", 9080, "/pof-0"));
    assertStation("312", station("station-aux-3", "broker-3", "http://station-3", 8083,
        "/service-3", "host-3", 9083, "/pof-3"));
    assertStation("312999", station("station-aux-3", "broker-3", "http://station-3", 8083,
        "/service-3", "host-3", 9083, "/pof-3"));
    assertStation("100", station("station-aux-1", "broker-1", "http://station-1", 8081,
        "/service-1", "host-1", 9081, "/pof-1"));
    assertStation("200", station("station-aux-2", "broker-2", "http://station-2", 8082,
        "/service-2", "host-2", 9082, "/pof-2"));
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "1", "12"})
  void rejectsNoticeIdsShorterThanThreeCharacters(String noticeId) {
    assertThrows(IllegalArgumentException.class, () -> resolve(snapshot(), noticeId, CREDITOR_CODE));
  }

  @Test
  void rejectsNullNoticeId() {
    assertThrows(IllegalArgumentException.class, () -> resolve(snapshot(), null, CREDITOR_CODE));
  }

  @ParameterizedTest
  @ValueSource(strings = {"１２３", "12A", "1 2"})
  void rejectsNonAsciiDecimalNoticeIds(String noticeId) {
    assertThrows(IllegalArgumentException.class, () -> resolve(snapshot(), noticeId, CREDITOR_CODE));
  }

  @ParameterizedTest
  @ValueSource(ints = {4, 5, 6, 7, 8, 9})
  void rejectsUnsupportedAuxiliaryDigits(int auxDigit) {
    ConfigDataV1 configData = configData();
    configData.getCreditorInstitutionStations().put(
        "unsupported",
        json("""
            {"creditor_institution_code":"%s","station_code":"station-aux-0","aux_digit":%d}
            """.formatted(CREDITOR_CODE, auxDigit)));
    ConfigSnapshot invalidAuxSnapshot =
        new ConfigSnapshot("api-v1", "cache-v1", "event-v1", configData);

    assertThrows(IllegalStateException.class,
        () -> resolve(invalidAuxSnapshot, auxDigit + "23", CREDITOR_CODE));
  }

  @ParameterizedTest
  @ValueSource(ints = {4, 5, 6, 7, 8, 9})
  void rejectsUnsupportedAuxiliaryDigitsEvenWhenMappingIsInjected(int auxDigit) {
    String stationId = "station-aux-" + auxDigit;
    ConfigDataV1 configData = configData();
    configData.getStations().put(stationId, stationNode(
        "broker-" + auxDigit,
        "http://station-" + auxDigit,
        8080 + auxDigit,
        "/service-" + auxDigit,
        "host-" + auxDigit,
        9080 + auxDigit,
        "/pof-" + auxDigit));
    ConfigSnapshot injectedMappingSnapshot = new ConfigSnapshot(
        "api-v1",
        "cache-v1",
        "event-v1",
        configData,
        new CreditorInstitutionStationsMapping(
            Map.of(CREDITOR_CODE, Map.of(auxDigit + "23", stationId))));

    assertThrows(
        IllegalStateException.class,
        () -> resolve(injectedMappingSnapshot, auxDigit + "23", CREDITOR_CODE));
  }

  @Test
  void rejectsNullSnapshot() {
    assertThrows(IllegalArgumentException.class, () -> resolve(null, "001", CREDITOR_CODE));
  }

  @Test
  void rejectsNullPayment() {
    assertThrows(IllegalArgumentException.class, () -> RESOLVER.resolve(snapshot(), null));
  }

  @Test
  void rejectsMissingCreditorMapping() {
    assertSafeResolverFailure(snapshot(), "No station mappings for payment creditor");
  }

  @Test
  void rejectsMissingLookupKey() {
    assertSafeResolverFailure(
        snapshotWithMapping(Map.of("001", "station-aux-0")),
        "No station mapping for payment notice");
  }

  @Test
  void rejectsStationCodeWithoutStationRecord() {
    ConfigDataV1 configData = configData();
    ConfigSnapshot missingStationSnapshot =
        snapshotWithMapping(configData, Map.of(SENTINEL_NOTICE_PREFIX, SENTINEL_STATION_CODE));
    assertSafeResolverFailure(missingStationSnapshot, "Configured station record is unavailable");
  }

  @Test
  void rejectsStationWithoutBrokerCode() {
    ConfigDataV1 configData = configData();
    configData.getStations().put(SENTINEL_STATION_CODE, json("""
            {"connection":{"protocol":"http"}}
            """));
    assertSafeResolverFailure(
        snapshotWithMapping(
            configData, Map.of(SENTINEL_NOTICE_PREFIX, SENTINEL_STATION_CODE)),
        "Configured station is missing required broker_code");
  }

  @Test
  void rejectsStationWithBlankBrokerCode() {
    assertThrows(IllegalStateException.class,
        () -> resolve(snapshotWithStation("station-aux-0", """
            {"enabled":true,"broker_code":"  ","connection":{"protocol":"http"}}
            """), "001", CREDITOR_CODE));
  }

  private static void assertStation(String noticeId, ExpectedStation expected) {
    PaymentNoticeStationResolver.ResolvedStation resolved =
        resolve(snapshot(), noticeId, CREDITOR_CODE);

    assertEquals(expected.stationId(), resolved.stationId());
    assertEquals(expected.brokerCode(), resolved.brokerCode());
    assertEquals(json(expected.connection()), resolved.connection());
    assertEquals(json(expected.service()), resolved.service());
    assertEquals(json(expected.servicePof()), resolved.servicePof());
  }

  private static PaymentNoticeStationResolver.ResolvedStation resolve(
      ConfigSnapshot snapshot, String noticeId, String creditorCode) {
    return RESOLVER.resolve(snapshot, new PaymentToReconcile(
        1L, creditorCode, noticeId, "PENDING", Instant.EPOCH, "reference", "token", "test", 3L));
  }

  private static ConfigSnapshot snapshot() {
    ConfigDataV1 configData = configData();
    return new ConfigSnapshot("api-v1", "cache-v1", "event-v1", configData);
  }

  private static ConfigSnapshot snapshotWithStation(String stationId, String stationValue) {
    ConfigDataV1 configData = configData();
    configData.getStations().put(stationId, json(stationValue));
    return new ConfigSnapshot("api-v1", "cache-v1", "event-v1", configData);
  }

  private static ConfigSnapshot snapshotWithMapping(Map<String, String> mappings) {
    return snapshotWithMapping(configData(), mappings);
  }

  private static ConfigSnapshot snapshotWithMapping(
      ConfigDataV1 configData, Map<String, String> mappings) {
    return new ConfigSnapshot(
        "api-v1",
        "cache-v1",
        "event-v1",
        configData,
        new CreditorInstitutionStationsMapping(Map.of(SENTINEL_PA_CODE, mappings)));
  }

  private static void assertSafeResolverFailure(ConfigSnapshot snapshot, String expectedMessage) {
    IllegalStateException exception =
        assertThrows(
            IllegalStateException.class,
            () -> resolve(snapshot, SENTINEL_NOTICE_ID, SENTINEL_PA_CODE));

    assertEquals(expectedMessage, exception.getMessage());
    String exceptionText = exception.toString();
    assertFalse(exceptionText.contains(SENTINEL_PA_CODE));
    assertFalse(exceptionText.contains(SENTINEL_NOTICE_ID));
    assertFalse(exceptionText.contains(SENTINEL_NOTICE_PREFIX));
    assertFalse(exceptionText.contains(SENTINEL_STATION_CODE));
  }

  private static ConfigDataV1 configData() {
    ConfigDataV1 configData = new ConfigDataV1();
    Map<String, JsonNode> mappings = new LinkedHashMap<>();
    mappings.put("aux-0", json("""
        {"creditor_institution_code":"%s","station_code":"station-aux-0","aux_digit":0,
         "segregation_code":12,"application_code":1}
        """.formatted(CREDITOR_CODE)));
    mappings.put("aux-1", json("""
        {"creditor_institution_code":"%s","station_code":"station-aux-1","aux_digit":1}
        """.formatted(CREDITOR_CODE)));
    mappings.put("aux-2", json("""
        {"creditor_institution_code":"%s","station_code":"station-aux-2","aux_digit":2}
        """.formatted(CREDITOR_CODE)));
    mappings.put("aux-3", json("""
        {"creditor_institution_code":"%s","station_code":"station-aux-3","aux_digit":3,
         "segregation_code":12,"application_code":1}
        """.formatted(CREDITOR_CODE)));
    configData.setCreditorInstitutionStations(mappings);

    Map<String, JsonNode> stations = new LinkedHashMap<>();
    stations.put("station-aux-0", stationNode("broker-0", "http://station-0", 8080,
        "/service-0", "host-0", 9080, "/pof-0"));
    stations.put("station-aux-1", stationNode("broker-1", "http://station-1", 8081,
        "/service-1", "host-1", 9081, "/pof-1"));
    stations.put("station-aux-2", stationNode("broker-2", "http://station-2", 8082,
        "/service-2", "host-2", 9082, "/pof-2"));
    stations.put("station-aux-3", stationNode("broker-3", "http://station-3", 8083,
        "/service-3", "host-3", 9083, "/pof-3"));
    configData.setStations(stations);
    return configData;
  }

  private static JsonNode stationNode(
      String brokerCode, String ip, int port, String path,
      String targetHost, int targetPort, String targetPath) {
    return json("""
        {"enabled":true,"broker_code":"%s","connection":{"protocol":"http","ip":"%s","port":%d},
         "service":{"path":"%s"},
         "service_pof":{"target_host":"%s","target_port":%d,"target_path":"%s"}}
        """.formatted(brokerCode, ip, port, path, targetHost, targetPort, targetPath));
  }

  private static ExpectedStation station(
      String stationId, String brokerCode, String ip, int port, String path,
      String targetHost, int targetPort, String targetPath) {
    return new ExpectedStation(
        stationId,
        brokerCode,
        """
        {"protocol":"http","ip":"%s","port":%d}
        """.formatted(ip, port),
        """
        {"path":"%s"}
        """.formatted(path),
        """
        {"target_host":"%s","target_port":%d,"target_path":"%s"}
        """.formatted(targetHost, targetPort, targetPath));
  }

  private static JsonNode json(String value) {
    try {
      return OBJECT_MAPPER.readTree(value);
    } catch (Exception exception) {
      throw new IllegalArgumentException(exception);
    }
  }

  private record ExpectedStation(
      String stationId, String brokerCode, String connection, String service, String servicePof) {}
}
