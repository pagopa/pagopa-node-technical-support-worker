package it.gov.pagopa.nodetsworker.observability.apiconfig.cache;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class ConfigCacheUpdatesConsumerTest {

  private ConfigCacheService service;
  private ConfigCacheUpdatesConsumer consumer;

  @BeforeEach
  void setUp() {
    service = mock(ConfigCacheService.class);
    consumer = new ConfigCacheUpdatesConsumer(service, new ObjectMapper());
  }

  @Test
  void validObjectIsForwardedAsCacheUpdateEvent() {
    consumer.consume("""
        {"cacheVersion":"stream-1","version":"42","timestamp":"2026-12-02T00:00:00Z","other":true}
        """);

    ArgumentCaptor<CacheUpdateEvent> event = ArgumentCaptor.forClass(CacheUpdateEvent.class);
    verify(service).onCacheUpdate(event.capture());
    assertEquals("stream-1", event.getValue().getCacheVersion());
    assertEquals("42", event.getValue().getVersion());
    assertEquals("2026-12-02T00:00:00Z", event.getValue().getTimestamp());
  }

  @Test
  void nullAndNonObjectRootsAreIgnored() {
    for (String message : new String[] {"null", "[]", "\"event\"", "42", "true"}) {
      consumer.consume(message);
    }

    verifyNoInteractions(service);
  }

  @Test
  void malformedJsonIsIgnored() {
    consumer.consume("{not-json");

    verifyNoInteractions(service);
  }

  @Test
  void wrongTypedKnownFieldsAreIgnored() {
    for (String field : new String[] {"cacheVersion", "version", "timestamp"}) {
      for (String value : new String[] {"42", "false", "{}", "[]"}) {
        consumer.consume("{\"%s\":%s}".formatted(field, value));
      }
    }

    verifyNoInteractions(service);
  }

  @Test
  void validEventWithNullOrMissingKnownFieldsIsForwarded() {
    consumer.consume("{\"cacheVersion\":null,\"version\":\"1\"}");

    ArgumentCaptor<CacheUpdateEvent> event = ArgumentCaptor.forClass(CacheUpdateEvent.class);
    verify(service).onCacheUpdate(event.capture());
    assertNull(event.getValue().getCacheVersion());
    assertEquals("1", event.getValue().getVersion());
    assertNull(event.getValue().getTimestamp());
  }

  @Test
  void refreshFailureDoesNotEscapeConsumer() {
    doThrow(new IllegalStateException("sensitive details"))
        .when(service)
        .onCacheUpdate(any(CacheUpdateEvent.class));

    assertDoesNotThrow(() -> consumer.consume("{\"cacheVersion\":\"stream-1\",\"version\":\"1\"}"));
  }

  @Test
  void logValuesReplaceControlCharactersAndAreBounded() {
    assertEquals("stream-1  next", ConfigCacheLogSanitizer.sanitize("stream-1\r\nnext"));
    assertEquals(
        128,
        ConfigCacheLogSanitizer.sanitize("x".repeat(256)).length());
  }
}
