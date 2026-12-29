package it.gov.pagopa.nodetsworker.reconciliation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import it.gov.pagopa.nodetsworker.observability.apiconfig.cache.ConfigCacheService;
import it.gov.pagopa.nodetsworker.observability.apiconfig.cache.ConfigDataV1;
import it.gov.pagopa.nodetsworker.observability.apiconfig.cache.ConfigSnapshot;
import it.gov.pagopa.nodetsworker.observability.apiconfig.cache.CreditorInstitutionStationsMapping;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class PaVerifyPaymentNoticeStatusLookupTest {

  private static final String PA_FISCAL_CODE = "12345678901";
  private static final String NOTICE_ID = "001234567890";
  private static final String STATION_ID = "station-1";
  private static final String BROKER_CODE = "broker-1";
  private static final String PA_NS = "http://pagopa-api.pagopa.gov.it/pa/paForNode.xsd";
  private static final String SOAP_NS = "http://schemas.xmlsoap.org/soap/envelope/";
  private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

  private ConfigCacheService configCache;
  private PaVerifyPaymentNoticeHttpClient httpClient;
  private PaVerifyPaymentNoticeStatusLookup lookup;

  @BeforeEach
  void setUp() {
    configCache = mock(ConfigCacheService.class);
    httpClient = mock(PaVerifyPaymentNoticeHttpClient.class);
    lookup = new PaVerifyPaymentNoticeStatusLookup(configCache, httpClient);
  }

  @Test
  void resolvesStationBuildsOneSoapRequestAndReturnsKoFaultCode() {
    ConfigSnapshot snapshot = snapshot();
    when(configCache.current()).thenReturn(Optional.of(snapshot));
    when(httpClient.post(any(), anyString())).thenReturn(response("KO", "PAA_PAGAMENTO_DUPLICATO"));

    String result = lookup.fetchStatusCode(ReconciliationNode.NDP001, payment());

    assertEquals("PAA_PAGAMENTO_DUPLICATO", result);
    verify(configCache).current();
    ArgumentCaptor<PaymentNoticeStationResolver.ResolvedStation> stationCaptor =
        ArgumentCaptor.forClass(PaymentNoticeStationResolver.ResolvedStation.class);
    ArgumentCaptor<String> bodyCaptor = ArgumentCaptor.forClass(String.class);
    verify(httpClient).post(stationCaptor.capture(), bodyCaptor.capture());
    assertEquals(STATION_ID, stationCaptor.getValue().stationId());
    assertEquals(BROKER_CODE, stationCaptor.getValue().brokerCode());
    assertEquals(1, occurrences(bodyCaptor.getValue(), "<soapenv:Body>"));
    assertEquals(
        PaVerifyPaymentNoticeXml.buildRequest(PA_FISCAL_CODE, BROKER_CODE, STATION_ID, NOTICE_ID),
        bodyCaptor.getValue());
  }

  @Test
  void returnsNullForValidOkResponse() {
    when(configCache.current()).thenReturn(Optional.of(snapshot()));
    when(httpClient.post(any(), anyString())).thenReturn(response("OK", null));

    assertNull(lookup.fetchStatusCode(ReconciliationNode.NDP001, payment()));
  }

  @Test
  void returnsOtherNonblankFaultCodeUnchanged() {
    when(configCache.current()).thenReturn(Optional.of(snapshot()));
    when(httpClient.post(any(), anyString())).thenReturn(response("KO", "PAA_PAGAMENTO_IN_CORSO"));

    assertEquals(
        "PAA_PAGAMENTO_IN_CORSO",
        lookup.fetchStatusCode(ReconciliationNode.NDP001, payment()));
  }

  @Test
  void failsExplicitlyWhenNoCurrentConfigSnapshotExists() {
    when(configCache.current()).thenReturn(Optional.empty());

    IllegalStateException exception =
        assertThrows(
            IllegalStateException.class,
            () -> lookup.fetchStatusCode(ReconciliationNode.NDP001, payment()));

    assertEquals("API Config snapshot is not available", exception.getMessage());
    verifyNoInteractions(httpClient);
  }

  @Test
  void propagatesStationResolverFailuresWithoutCallingHttpClient() {
    ConfigSnapshot snapshot =
        new ConfigSnapshot(
            "api-v1",
            "cache-v1",
            "event-v1",
            configData(),
            new CreditorInstitutionStationsMapping(Map.of()));
    when(configCache.current()).thenReturn(Optional.of(snapshot));

    assertThrows(
        IllegalStateException.class,
        () -> lookup.fetchStatusCode(ReconciliationNode.NDP001, payment()));

    verify(httpClient, never()).post(any(), anyString());
  }

  @Test
  void propagatesHttpFailuresUnchanged() {
    when(configCache.current()).thenReturn(Optional.of(snapshot()));
    RuntimeException failure = new IllegalStateException("transport failed");
    when(httpClient.post(any(), anyString())).thenThrow(failure);

    assertSame(
        failure,
        assertThrows(
            RuntimeException.class,
            () -> lookup.fetchStatusCode(ReconciliationNode.NDP001, payment())));
  }

  @Test
  void propagatesXmlResponseParsingFailures() {
    when(configCache.current()).thenReturn(Optional.of(snapshot()));
    when(httpClient.post(any(), anyString())).thenReturn("<invalid/>");

    assertThrows(
        IllegalArgumentException.class,
        () -> lookup.fetchStatusCode(ReconciliationNode.NDP001, payment()));
  }

  private static ConfigSnapshot snapshot() {
    return new ConfigSnapshot(
        "api-v1",
        "cache-v1",
        "event-v1",
        configData(),
        new CreditorInstitutionStationsMapping(
            Map.of(PA_FISCAL_CODE, Map.of("001", STATION_ID))));
  }

  private static ConfigDataV1 configData() {
    ConfigDataV1 configData = new ConfigDataV1();
    configData.setStations(
        Map.of(
            STATION_ID,
            json(
                """
                {"broker_code":"%s","connection":{"protocol":"http","ip":"127.0.0.1","port":8080},
                 "service":{"path":"/service"},"service_pof":{"target_host":"host","target_port":80,
                 "target_path":"/pof"}}
                """
                    .formatted(BROKER_CODE))));
    return configData;
  }

  private static PaymentToReconcile payment() {
    return new PaymentToReconcile(
        1L, PA_FISCAL_CODE, NOTICE_ID, "PENDING", Instant.EPOCH, "reference", "token", "test", 3L);
  }

  private static String response(String outcome, String faultCode) {
    String fault =
        faultCode == null ? "" : "<fault><faultCode>" + faultCode + "</faultCode></fault>";
    return """
        <soapenv:Envelope xmlns:soapenv="%s">
          <soapenv:Body>
            <pafn:paVerifyPaymentNoticeRes xmlns:pafn="%s">
              <outcome>%s</outcome>%s
            </pafn:paVerifyPaymentNoticeRes>
          </soapenv:Body>
        </soapenv:Envelope>
        """
        .formatted(SOAP_NS, PA_NS, outcome, fault);
  }

  private static int occurrences(String value, String target) {
    return (value.length() - value.replace(target, "").length()) / target.length();
  }

  private static com.fasterxml.jackson.databind.JsonNode json(String value) {
    try {
      return OBJECT_MAPPER.readTree(value);
    } catch (Exception exception) {
      throw new IllegalArgumentException(exception);
    }
  }
}
