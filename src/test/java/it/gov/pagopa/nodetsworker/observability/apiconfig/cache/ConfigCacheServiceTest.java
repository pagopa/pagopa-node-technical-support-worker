package it.gov.pagopa.nodetsworker.observability.apiconfig.cache;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import jakarta.ws.rs.ProcessingException;
import java.util.ArrayList;
import java.util.List;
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
      "psps",
      "creditorInstitutionStations",
      "pspBrokers");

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
}
