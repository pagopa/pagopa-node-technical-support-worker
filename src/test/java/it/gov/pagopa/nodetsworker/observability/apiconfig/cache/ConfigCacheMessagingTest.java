package it.gov.pagopa.nodetsworker.observability.apiconfig.cache;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.quarkus.test.common.QuarkusTestResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.smallrye.reactive.messaging.memory.InMemoryConnector;
import jakarta.inject.Inject;
import java.time.Duration;
import java.util.function.BooleanSupplier;
import org.eclipse.microprofile.reactive.messaging.spi.Connector;
import org.junit.jupiter.api.Test;

@QuarkusTest
@TestProfile(ConfigCacheMessagingProfile.class)
@QuarkusTestResource(ApiConfigCacheTestResource.class)
class ConfigCacheMessagingTest {

  @Inject
  @Connector("smallrye-in-memory")
  InMemoryConnector connector;

  @Inject
  ConfigCacheService service;

  @Test
  void validEventRefreshesCache() throws InterruptedException {
    int startingRequests = ApiConfigCacheTestResource.cacheRequestCount();
    ApiConfigCacheTestResource.enqueueCacheResponse(200, "{\"version\":\"api-version-z\"}");

    connector.source("nodo-dei-pagamenti-cache")
        .send("{\"cacheVersion\":\"valid-stream\",\"version\":\"1\"}");

    await(() ->
        ApiConfigCacheTestResource.cacheRequestCount() == startingRequests + 1
            && service.current()
                .map(snapshot -> "1".equals(snapshot.eventVersion())
                    && "valid-stream".equals(snapshot.cacheVersion()))
                .orElse(false));
    assertEquals("valid-stream", service.current().orElseThrow().cacheVersion());
  }

  @Test
  void malformedMessageDoesNotBlockLaterValidEvent() throws InterruptedException {
    int startingRequests = ApiConfigCacheTestResource.cacheRequestCount();
    ApiConfigCacheTestResource.enqueueCacheResponse(200, "{\"version\":\"api-version-z\"}");

    connector.source("nodo-dei-pagamenti-cache").send("{invalid");
    connector.source("nodo-dei-pagamenti-cache")
        .send("{\"cacheVersion\":\"malformed-stream\",\"version\":\"2\"}");

    await(() ->
        ApiConfigCacheTestResource.cacheRequestCount() == startingRequests + 1
            && service.current()
                .map(snapshot -> "2".equals(snapshot.eventVersion())
                    && "malformed-stream".equals(snapshot.cacheVersion()))
                .orElse(false));
  }

  @Test
  void refreshFailureDoesNotStopProcessingNewerEvents() throws InterruptedException {
    int startingRequests = ApiConfigCacheTestResource.cacheRequestCount();
    ApiConfigCacheTestResource.enqueueCacheResponse(500, "upstream failure");
    ApiConfigCacheTestResource.enqueueCacheResponse(
        200,
        """
        {"version":"api-version-z","stations":{"station-2":{"name":"new"}}}
        """);

    connector.source("nodo-dei-pagamenti-cache")
        .send("{\"cacheVersion\":\"stream-1\",\"version\":\"1\"}");
    await(() -> ApiConfigCacheTestResource.cacheRequestCount() == startingRequests + 1);

    connector.source("nodo-dei-pagamenti-cache")
        .send("{\"cacheVersion\":\"stream-1\",\"version\":\"2\"}");

    await(() ->
        ApiConfigCacheTestResource.cacheRequestCount() == startingRequests + 2
            && service.current()
                .map(snapshot -> "2".equals(snapshot.eventVersion())
                    && "api-version-z".equals(snapshot.apiVersion())
                    && snapshot.configData().getStations().containsKey("station-2"))
                .orElse(false));
    assertEquals(
        "new",
        service.current().orElseThrow().configData().getStations()
            .get("station-2").get("name").asText());
  }

  private static void await(BooleanSupplier condition) throws InterruptedException {
    long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
    while (System.nanoTime() < deadline) {
      if (condition.getAsBoolean()) {
        return;
      }
      Thread.sleep(20);
    }
    if (!condition.getAsBoolean()) {
      throw new AssertionError("Condition was not satisfied within five seconds");
    }
  }
}
