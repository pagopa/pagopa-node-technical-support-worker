package it.gov.pagopa.nodetsworker.observability.apiconfig.cache;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import jakarta.ws.rs.ProcessingException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import org.jboss.logmanager.Logger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class ConfigCacheServiceTest {

  private static final List<String> CONFIG_KEYS = List.of(
      "stations",
      "creditorInstitutions",
      "creditorInstitutionStations"
  );

  private ApiConfigCacheClient client;

  @BeforeEach
  void setUp() {
    client = mock(ApiConfigCacheClient.class);
  }

  @Test
  void startupFetchPublishesSnapshotWithoutEventVersions() {
    when(client.cache(anyList())).thenReturn(config("api-1"));
    ConfigCacheService service = new ConfigCacheService(client, true);

    service.onStart(null);

    ConfigSnapshot snapshot = service.current().orElseThrow();
    assertEquals("api-1", snapshot.apiVersion());
    assertNull(snapshot.cacheVersion());
    assertNull(snapshot.eventVersion());
    ArgumentCaptor<List<String>> keys = ArgumentCaptor.forClass(List.class);
    verify(client).cache(keys.capture());
    assertEquals(CONFIG_KEYS, keys.getValue());
  }

  @Test
  void snapshotExposesTypedStationMappingWithDirectJsonShape() throws Exception {
    when(client.cache(anyList())).thenReturn(configFromJson("""
        {"version":"api-1","stations":{"station":{"enabled":true}},
         "creditorInstitutionStations":{
           "station":{"creditor_institution_code":"ci","station_code":"station","aux_digit":1}
         }}
        """));
    ConfigCacheService service = new ConfigCacheService(client, true);
    service.onStart(null);

    ConfigSnapshot snapshot = service.current().orElseThrow();
    Object mapping = stationMapping(snapshot);
    ObjectMapper mapper = new ObjectMapper();

    assertEquals("CreditorInstitutionStationsMapping", mapping.getClass().getSimpleName());
    assertEquals("{\"ci\":{\"1\":\"station\"}}", mapper.writeValueAsString(mapping));
    assertEquals(
        "{\"ci\":{\"1\":\"station\"}}",
        mapper.readTree(mapper.writeValueAsString(snapshot))
            .get("creditorInstitutionStationsMapping")
            .toString());
  }

  @Test
  void derivesMappingsOnlyForStationsWithBooleanEnabledTrue() throws Exception {
    when(client.cache(anyList())).thenReturn(configFromJson("""
        {
          "version":"api-1",
          "stations":{
            "enabled":{"enabled":true},
            "disabled":{"enabled":false},
            "without-enabled":{},
            "string-enabled":{"enabled":"true"}
          },
          "creditorInstitutionStations":{
            "enabled":{"creditor_institution_code":"ci","station_code":"enabled","aux_digit":1},
            "disabled":{"creditor_institution_code":"ci","station_code":"disabled","aux_digit":2},
            "missing":{"creditor_institution_code":"ci","station_code":"missing","aux_digit":3,"segregation_code":13,"application_code":23},
            "without-enabled":{"creditor_institution_code":"ci","station_code":"without-enabled","aux_digit":0,"segregation_code":10,"application_code":20},
            "string-enabled":{"creditor_institution_code":"ci","station_code":"string-enabled","aux_digit":0,"segregation_code":11,"application_code":21}
          }
        }
        """));
    ConfigCacheService service = new ConfigCacheService(client, true);

    service.onStart(null);

    assertEquals(
        Map.of("ci", Map.of("1", "enabled")),
        ((CreditorInstitutionStationsMapping) stationMapping(service.current().orElseThrow()))
            .asMap());
  }

  @Test
  void ignoresDisabledAndUnresolvedStationsWhenCheckingMappingConflicts() throws Exception {
    when(client.cache(anyList())).thenReturn(configFromJson("""
        {
          "version":"api-1",
          "stations":{
            "enabled":{"enabled":true},
            "disabled":{"enabled":false}
          },
          "creditorInstitutionStations":{
            "enabled":{"creditor_institution_code":"ci","station_code":"enabled","aux_digit":1},
            "disabled":{"creditor_institution_code":"ci","station_code":"disabled","aux_digit":1},
            "missing":{"creditor_institution_code":"ci","station_code":"missing","aux_digit":1}
          }
        }
        """));
    ConfigCacheService service = new ConfigCacheService(client, true);

    service.onStart(null);

    assertTrue(service.current().isPresent());
    assertEquals(
        Map.of("ci", Map.of("1", "enabled")),
        ((CreditorInstitutionStationsMapping) stationMapping(service.current().orElseThrow()))
            .asMap());
  }

  @Test
  void startupBuildsImmutableStationMappingOnceFromValidSourceRecords() throws Exception {
    String json = """
        {
          "version":"api-1",
          "stations":{
            "station-null":{"enabled":true},
            "station-zero":{"enabled":true},
            "station-one":{"enabled":true},
            "station-two":{"enabled":true},
            "station-three":{"enabled":true},
            "station-large":{"enabled":true},
            "station-decimal-seg":{"enabled":true},
            "station-exponent-app":{"enabled":true},
            "station-negative-seg":{"enabled":true},
            "station-string-app":{"enabled":true}
          },
          "creditorInstitutionStations":{
            "null-aux":{"creditor_institution_code":"ci","station_code":"station-null","segregation_code":1,"application_code":2,"aux_digit":null},
            "zero-aux":{"creditor_institution_code":"ci","station_code":"station-zero","segregation_code":4,"application_code":3,"aux_digit":0},
            "one-aux":{"creditor_institution_code":"ci","station_code":"station-one","segregation_code":7,"application_code":8,"aux_digit":1},
            "two-aux":{"creditor_institution_code":"ci","station_code":"station-two","segregation_code":7,"application_code":8,"aux_digit":2},
            "three-aux":{"creditor_institution_code":"ci","station_code":"station-three","segregation_code":5,"application_code":6,"aux_digit":3},
            "large-integer":{"creditor_institution_code":"ci","station_code":"station-large","segregation_code":922337203685477580812345,"application_code":0,"aux_digit":0},
            "decimal-segregation":{"creditor_institution_code":"ci","station_code":"station-decimal-seg","segregation_code":1.0,"application_code":12,"aux_digit":null},
            "exponent-application":{"creditor_institution_code":"ci","station_code":"station-exponent-app","segregation_code":13,"application_code":2e0,"aux_digit":null},
            "negative-segregation":{"creditor_institution_code":"ci","station_code":"station-negative-seg","segregation_code":-1,"application_code":14,"aux_digit":null},
            "string-application":{"creditor_institution_code":"ci","station_code":"station-string-app","segregation_code":15,"application_code":"16","aux_digit":null},
            "missing-aux":{"creditor_institution_code":"ci","station_code":"station-missing-aux","segregation_code":1,"application_code":2},
            "invalid-aux":{"creditor_institution_code":"ci","station_code":"station-invalid-aux","segregation_code":1,"application_code":2,"aux_digit":4},
            "blank-creditor":{"creditor_institution_code":"  ","station_code":"station-blank-ci","segregation_code":1,"application_code":2,"aux_digit":null},
            "blank-station":{"creditor_institution_code":"ci","station_code":"\\t","segregation_code":1,"application_code":2,"aux_digit":null}
          }
        }
        """;
    when(client.cache(anyList())).thenReturn(new ObjectMapper().readValue(json, ConfigDataV1.class));
    ConfigCacheService service = new ConfigCacheService(client, true);

    service.onStart(null);

    ConfigSnapshot snapshot = service.current().orElseThrow();
    Map<String, Map<String, String>> expected = new LinkedHashMap<>();
    expected.put("ci", Map.ofEntries(
        Map.entry("301", "station-null"),
        Map.entry("002", "station-null"),
        Map.entry("004", "station-zero"),
        Map.entry("003", "station-zero"),
        Map.entry("1", "station-one"),
        Map.entry("2", "station-two"),
        Map.entry("305", "station-three"),
        Map.entry("306", "station-three"),
        Map.entry("0922337203685477580812345", "station-large"),
        Map.entry("000", "station-large"),
        Map.entry("012", "station-decimal-seg"),
        Map.entry("313", "station-exponent-app"),
        Map.entry("014", "station-negative-seg"),
        Map.entry("315", "station-string-app")));

    Object mapping = stationMapping(snapshot);
    Map<String, Map<String, String>> mappingContents =
        ((CreditorInstitutionStationsMapping) mapping).asMap();
    assertEquals(expected, mappingContents);
    assertSame(mapping, stationMapping(snapshot));
    Map<?, ?> outer = mappingContents;
    Map<?, ?> inner = (Map<?, ?>) outer.get("ci");
    assertThrows(
        UnsupportedOperationException.class, () -> putRaw(outer, "new-ci", Map.of()));
    assertThrows(
        UnsupportedOperationException.class, () -> putRaw(inner, "new-key", "new-station"));
  }

  @Test
  void duplicateStationMappingsForSameStationAreAcceptedAndGroupedByCreditor() throws Exception {
    when(client.cache(anyList())).thenReturn(configFromJson("""
        {
          "version":"api-1",
          "stations":{
            "station-a":{"enabled":true},
            "station-b":{"enabled":true}
          },
          "creditorInstitutionStations":{
            "first":{"creditor_institution_code":"ci-1","station_code":"station-a","segregation_code":4,"application_code":3,"aux_digit":0},
            "duplicate":{"creditor_institution_code":"ci-1","station_code":"station-a","segregation_code":4,"application_code":3,"aux_digit":0},
            "other-creditor":{"creditor_institution_code":"ci-2","station_code":"station-b","segregation_code":4,"application_code":3,"aux_digit":0}
          }
        }
        """));
    ConfigCacheService service = new ConfigCacheService(client, true);

    service.onStart(null);

    assertEquals(
        Map.of(
            "ci-1", Map.of("004", "station-a", "003", "station-a"),
            "ci-2", Map.of("004", "station-b", "003", "station-b")),
        ((CreditorInstitutionStationsMapping) stationMapping(service.current().orElseThrow()))
            .asMap());
  }

  @Test
  void missingAndNullCodesOmitOnlyTheirOwnDerivedMappings() throws Exception {
    when(client.cache(anyList())).thenReturn(configFromJson("""
        {
          "version":"api-1",
          "stations":{
            "station-missing-segregation":{"enabled":true},
            "station-null-segregation":{"enabled":true},
            "station-missing-application":{"enabled":true},
            "station-null-application":{"enabled":true}
          },
          "creditorInstitutionStations":{
            "missing-segregation":{"creditor_institution_code":"ci","station_code":"station-missing-segregation","application_code":7,"aux_digit":0},
            "null-segregation":{"creditor_institution_code":"ci","station_code":"station-null-segregation","segregation_code":null,"application_code":8,"aux_digit":0},
            "missing-application":{"creditor_institution_code":"ci","station_code":"station-missing-application","segregation_code":9,"aux_digit":0},
            "null-application":{"creditor_institution_code":"ci","station_code":"station-null-application","segregation_code":10,"application_code":null,"aux_digit":0}
          }
        }
        """));
    ConfigCacheService service = new ConfigCacheService(client, true);

    service.onStart(null);

    assertEquals(
        Map.of(
            "ci",
            Map.of(
                "007", "station-missing-segregation",
                "008", "station-null-segregation",
                "009", "station-missing-application",
                "010", "station-null-application")),
        ((CreditorInstitutionStationsMapping) stationMapping(service.current().orElseThrow()))
            .asMap());
  }

  @Test
  void conflictingStationMappingsRetainPublishedSnapshotAndLogWarning() throws Exception {
    when(client.cache(anyList()))
        .thenReturn(configFromJson("""
            {"version":"api-1","stations":{"station-a":{"enabled":true}},
             "creditorInstitutionStations":{
               "first":{"creditor_institution_code":"ci","station_code":"station-a","aux_digit":1}
             }}
            """))
        .thenReturn(configFromJson("""
            {"version":"api-2",
             "stations":{"station-a":{"enabled":true},"station-b":{"enabled":true}},
             "creditorInstitutionStations":{
               "first":{"creditor_institution_code":"ci","station_code":"station-a","aux_digit":1},
               "conflict":{"creditor_institution_code":"ci","station_code":"station-b","aux_digit":1}
             }}
            """));
    ConfigCacheService service = new ConfigCacheService(client, true);
    service.onStart(null);
    ConfigSnapshot previous = service.current().orElseThrow();
    List<LogRecord> records = captureRefreshLogs(
        () -> service.onCacheUpdate(event("stream-1", "1")));

    assertSame(previous, service.current().orElseThrow());
    assertEquals(
        Map.of("ci", Map.of("1", "station-a")),
        ((CreditorInstitutionStationsMapping) stationMapping(previous)).asMap());
    assertTrue(records.stream()
        .anyMatch(record -> record.getMessage().contains("API Config cache refresh failed")));
  }

  @Test
  void conflictingStartupMappingLeavesSnapshotEmptyAndLogsWarning() throws Exception {
    when(client.cache(anyList())).thenReturn(configFromJson("""
        {"version":"api-1",
         "stations":{"station-a":{"enabled":true},"station-b":{"enabled":true}},
         "creditorInstitutionStations":{
           "first":{"creditor_institution_code":"ci","station_code":"station-a","aux_digit":1},
           "conflict":{"creditor_institution_code":"ci","station_code":"station-b","aux_digit":1}
         }}
        """));
    ConfigCacheService service = new ConfigCacheService(client, true);

    List<LogRecord> records = captureRefreshLogs(() -> service.onStart(null));

    assertTrue(service.current().isEmpty());
    assertTrue(records.stream()
        .anyMatch(record -> record.getMessage().contains("API Config cache refresh failed")));
  }

  @Test
  void newerEventVersionOnSameStreamRefreshesSnapshot() {
    when(client.cache(anyList())).thenReturn(config("api-1"), config("api-2"));
    ConfigCacheService service = new ConfigCacheService(client, true);
    service.onStart(null);

    service.onCacheUpdate(event("stream-1", "10"));

    ConfigSnapshot snapshot = service.current().orElseThrow();
    assertEquals("api-2", snapshot.apiVersion());
    assertEquals("stream-1", snapshot.cacheVersion());
    assertEquals("10", snapshot.eventVersion());
  }

  @Test
  void successfulRefreshPublishesSnapshotWithNewStationMapping() throws Exception {
    when(client.cache(anyList()))
        .thenReturn(configFromJson("""
            {"version":"api-1","stations":{"station-before":{"enabled":true}},
             "creditorInstitutionStations":{
               "station":{"creditor_institution_code":"ci","station_code":"station-before","segregation_code":1,"application_code":2,"aux_digit":0}
             }}
            """))
        .thenReturn(configFromJson("""
            {"version":"api-2","stations":{"station-after":{"enabled":true}},
             "creditorInstitutionStations":{
               "station":{"creditor_institution_code":"ci","station_code":"station-after","segregation_code":4,"application_code":3,"aux_digit":0}
             }}
            """));
    ConfigCacheService service = new ConfigCacheService(client, true);
    service.onStart(null);
    ConfigSnapshot previous = service.current().orElseThrow();

    service.onCacheUpdate(event("stream-1", "10"));

    ConfigSnapshot refreshed = service.current().orElseThrow();
    assertNotSame(previous, refreshed);
    assertEquals("api-2", refreshed.apiVersion());
    assertEquals(
        Map.of("ci", Map.of("004", "station-after", "003", "station-after")),
        ((CreditorInstitutionStationsMapping) stationMapping(refreshed)).asMap());
    assertEquals(
        Map.of("ci", Map.of("001", "station-before", "002", "station-before")),
        ((CreditorInstitutionStationsMapping) stationMapping(previous)).asMap());
  }

  @Test
  void duplicateAndOlderEventVersionsDoNotRefresh() {
    when(client.cache(anyList())).thenReturn(config("api-1"), config("api-2"));
    ConfigCacheService service = new ConfigCacheService(client, true);
    service.onCacheUpdate(event("stream-1", "10"));

    service.onCacheUpdate(event("stream-1", "10"));
    service.onCacheUpdate(event("stream-1", "9"));

    assertEquals("api-1", service.current().orElseThrow().apiVersion());
    verify(client).cache(anyList());
  }

  @Test
  void eventFromChangedCacheStreamRefreshes() {
    when(client.cache(anyList())).thenReturn(config("api-1"), config("api-2"));
    ConfigCacheService service = new ConfigCacheService(client, true);
    service.onCacheUpdate(event("stream-1", "100"));

    service.onCacheUpdate(event("stream-2", "1"));

    assertEquals("stream-2", service.current().orElseThrow().cacheVersion());
    assertEquals("api-2", service.current().orElseThrow().apiVersion());
  }

  @Test
  void eventWithoutCacheVersionRefreshesKnownSnapshot() {
    when(client.cache(anyList())).thenReturn(config("api-1"), config("api-2"));
    ConfigCacheService service = new ConfigCacheService(client, true);
    service.onCacheUpdate(event("stream-1", "1"));

    service.onCacheUpdate(event(null, "2"));

    assertEquals("api-2", service.current().orElseThrow().apiVersion());
    assertNull(service.current().orElseThrow().cacheVersion());
  }

  @Test
  void eventWithCacheVersionRefreshesWhenSnapshotHasNoStream() {
    when(client.cache(anyList())).thenReturn(config("api-1"));
    ConfigCacheService service = new ConfigCacheService(client, true);

    service.onCacheUpdate(event("stream-1", "1"));

    assertEquals("stream-1", service.current().orElseThrow().cacheVersion());
    verify(client).cache(anyList());
  }

  @Test
  void missingEventVersionOnKnownStreamDoesNotRefresh() {
    when(client.cache(anyList())).thenReturn(config("api-1"));
    ConfigCacheService service = new ConfigCacheService(client, true);
    service.onCacheUpdate(event("stream-1", "1"));

    service.onCacheUpdate(event("stream-1", null));

    assertEquals("1", service.current().orElseThrow().eventVersion());
    verify(client).cache(anyList());
  }

  @Test
  void comparesNumericVersionsAsBigIntegers() {
    assertTrue(ConfigCacheService.compareVersions("10", "9") > 0);
    assertEquals(0, ConfigCacheService.compareVersions("0009", "9"));
  }

  @Test
  void comparesNonNumericVersionsLexically() {
    assertTrue(ConfigCacheService.compareVersions("v9", "v10") > 0);
    assertTrue(ConfigCacheService.compareVersions("alpha", "beta") < 0);
  }

  @Test
  void comparesMixedNumericAndNonnumericVersionsLexically() {
    assertTrue(ConfigCacheService.compareVersions("v9", "10") > 0);
    assertTrue(ConfigCacheService.compareVersions("9", "v10") < 0);
  }

  @Test
  void treatsNullVersionAsLowerThanNonNullVersion() {
    assertTrue(ConfigCacheService.compareVersions("1", null) > 0);
    assertTrue(ConfigCacheService.compareVersions(null, "1") < 0);
    assertEquals(0, ConfigCacheService.compareVersions(null, null));
  }

  @Test
  void rejectsApiVersionDowngradeAndRetainsCurrentSnapshot() {
    when(client.cache(anyList())).thenReturn(config("10"), config("9"));
    ConfigCacheService service = new ConfigCacheService(client, true);
    service.onStart(null);

    service.onCacheUpdate(event("stream-1", "1"));

    assertEquals("10", service.current().orElseThrow().apiVersion());
    assertNull(service.current().orElseThrow().cacheVersion());
  }

  @Test
  void nullResponseRetainsCurrentSnapshot() {
    when(client.cache(anyList())).thenReturn(
        config("api-1"), configWithStation("api-1"), (ConfigDataV1) null);
    ConfigCacheService service = new ConfigCacheService(client, true);
    service.onStart(null);

    service.onCacheUpdate(event("stream-1", "1"));
    ConfigSnapshot previous = service.current().orElseThrow();
    assertEquals("1", previous.eventVersion());
    assertEquals(
        "station",
        previous.configData().getStations().get("station-1").get("name").asText());

    service.onCacheUpdate(event("stream-1", "2"));

    assertSame(previous, service.current().orElseThrow());
    assertEquals("api-1", service.current().orElseThrow().apiVersion());
    assertEquals("stream-1", service.current().orElseThrow().cacheVersion());
  }

  @Test
  void thrownRestFailureRetainsCurrentSnapshot() {
    when(client.cache(anyList()))
        .thenReturn(config("api-1"), configWithStation("api-1"))
        .thenThrow(new ProcessingException("REST failure"));
    ConfigCacheService service = new ConfigCacheService(client, true);
    service.onStart(null);

    service.onCacheUpdate(event("stream-1", "1"));
    ConfigSnapshot previous = service.current().orElseThrow();
    assertEquals("1", previous.eventVersion());
    assertEquals(
        "station",
        previous.configData().getStations().get("station-1").get("name").asText());
    service.onCacheUpdate(event("stream-1", "2"));

    assertSame(previous, service.current().orElseThrow());
    assertEquals("api-1", service.current().orElseThrow().apiVersion());
    assertEquals("stream-1", service.current().orElseThrow().cacheVersion());
  }

  @Test
  void refreshFailureDoesNotLogEventMetadataWithControlCharacters() {
    when(client.cache(anyList())).thenThrow(new ProcessingException("REST failure"));
    List<LogRecord> records = new ArrayList<>();
    Logger logger = Logger.getLogger(ConfigCacheService.class.getName());
    Level previousLevel = logger.getLevel();
    Handler handler = new Handler() {
      @Override
      public void publish(LogRecord record) {
        records.add(record);
      }

      @Override
      public void flush() {}

      @Override
      public void close() {}
    };
    logger.setLevel(Level.ALL);
    logger.addHandler(handler);
    try {
      new ConfigCacheService(client, true)
          .onCacheUpdate(event("stream-1\r\nforged", "2\nforged"));
    } finally {
      logger.removeHandler(handler);
      logger.setLevel(previousLevel);
    }

    assertTrue(records.stream()
        .anyMatch(record -> record.getMessage().contains("API Config cache refresh failed")));
    assertFalse(
        records.stream()
            .anyMatch(record ->
                record.getMessage().contains("\r") || record.getMessage().contains("\n")));
  }

  @Test
  void disabledStartupDoesNotCallRestClient() {
    ConfigCacheService service = new ConfigCacheService(client, false);

    service.onStart(null);

    assertTrue(service.current().isEmpty());
    verify(client, never()).cache(anyList());
  }

  @Test
  void enabledStartupFailureIsHandledAndLeavesAccessorEmpty() {
    when(client.cache(anyList())).thenThrow(new ProcessingException("deserialization failure"));
    ConfigCacheService service = new ConfigCacheService(client, true);

    service.onStart(null);

    assertFalse(service.current().isPresent());
  }

  private static CacheUpdateEvent event(String cacheVersion, String version) {
    CacheUpdateEvent event = new CacheUpdateEvent();
    event.setCacheVersion(cacheVersion);
    event.setVersion(version);
    return event;
  }

  private static ConfigDataV1 config(String version) {
    ConfigDataV1 config = new ConfigDataV1();
    config.setVersion(version);
    return config;
  }

  private static ConfigDataV1 configWithStation(String version) {
    ConfigDataV1 config = config(version);
    config.getStations().put(
        "station-1", JsonNodeFactory.instance.objectNode().put("name", "station"));
    return config;
  }

  private static ConfigDataV1 configFromJson(String json) throws Exception {
    return new ObjectMapper().readValue(json, ConfigDataV1.class);
  }

  private static Object stationMapping(ConfigSnapshot snapshot) throws Exception {
    Method accessor = null;
    for (Method method : snapshot.getClass().getMethods()) {
      if (method.getName().equals("creditorInstitutionStationsMapping")
          && method.getParameterCount() == 0) {
        accessor = method;
        break;
      }
    }
    assertNotNull(accessor, "ConfigSnapshot must expose creditorInstitutionStationsMapping()");
    return accessor.invoke(snapshot);
  }

  @SuppressWarnings({"rawtypes", "unchecked"})
  private static void putRaw(Map<?, ?> map, Object key, Object value) {
    ((Map) map).put(key, value);
  }

  private static List<LogRecord> captureRefreshLogs(Runnable action) {
    List<LogRecord> records = new ArrayList<>();
    Logger logger = Logger.getLogger(ConfigCacheService.class.getName());
    Level previousLevel = logger.getLevel();
    Handler handler = new Handler() {
      @Override
      public void publish(LogRecord record) {
        records.add(record);
      }

      @Override
      public void flush() {}

      @Override
      public void close() {}
    };
    logger.setLevel(Level.ALL);
    logger.addHandler(handler);
    try {
      action.run();
    } finally {
      logger.removeHandler(handler);
      logger.setLevel(previousLevel);
    }
    return records;
  }
}
