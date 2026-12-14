package it.gov.pagopa.nodetsworker.observability.apiconfig.cache;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

public class ApiConfigCacheTestResource implements QuarkusTestResourceLifecycleManager {

  static final AtomicReference<String> LAST_REQUEST_URI = new AtomicReference<>();
  static final AtomicReference<String> LAST_SUBSCRIPTION_KEY = new AtomicReference<>();
  private static final AtomicInteger CACHE_REQUEST_COUNT = new AtomicInteger();
  private static final ConcurrentLinkedQueue<CacheResponse> CACHE_RESPONSES =
      new ConcurrentLinkedQueue<>();
  private static final String DEFAULT_BODY = """
      {
        "version": "api-version",
        "stations": {"station-1": {"name": "station"}},
        "creditorInstitutions": {"ci-1": {"name": "institution"}},
        "psps": {"psp-1": {"name": "psp"}},
        "creditorInstitutionStations": {"ci-station-1": {"name": "link"}},
        "pspBrokers": {"broker-1": {"name": "broker"}}
      }
      """;

  private HttpServer server;

  @Override
  public Map<String, String> start() {
    try {
      CACHE_RESPONSES.clear();
      CACHE_RESPONSES.add(new CacheResponse(200, DEFAULT_BODY));
      CACHE_REQUEST_COUNT.set(0);
      server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
      server.createContext("/", this::handle);
      server.start();
      return Map.of(
          "quarkus.rest-client.apiconfig-cache.url",
          "http://127.0.0.1:" + server.getAddress().getPort(),
          "apiconfig-cache.subscription-key",
          "unit-test-key");
    } catch (IOException e) {
      throw new IllegalStateException("Could not start API Config Cache test server", e);
    }
  }

  private void handle(HttpExchange exchange) throws IOException {
    LAST_REQUEST_URI.set(exchange.getRequestURI().toString());
    LAST_SUBSCRIPTION_KEY.set(exchange.getRequestHeaders().getFirst("Ocp-Apim-Subscription-Key"));

    if ("/cache/id".equals(exchange.getRequestURI().getPath())) {
      exchange.getResponseHeaders().add("X-CACHE-ID", "cache-id");
      exchange.getResponseHeaders().add("X-CACHE-VERSION", "cache-version");
      exchange.getResponseHeaders().add("X-CACHE-TIMESTAMP", "2026-12-02T00:00:00Z");
      exchange.sendResponseHeaders(204, -1);
      exchange.close();
      return;
    }

    CacheResponse queuedResponse = CACHE_RESPONSES.poll();
    CacheResponse apiResponse = queuedResponse == null
        ? new CacheResponse(200, DEFAULT_BODY)
        : queuedResponse;
    byte[] response = apiResponse.body().getBytes(StandardCharsets.UTF_8);
    exchange.getResponseHeaders().add("Content-Type", "application/json");
    exchange.sendResponseHeaders(apiResponse.status(), response.length);
    if (response.length > 0) {
      exchange.getResponseBody().write(response);
    }
    exchange.close();
    CACHE_REQUEST_COUNT.incrementAndGet();
  }

  static void enqueueCacheResponse(int status, String body) {
    CACHE_RESPONSES.add(new CacheResponse(status, body));
  }

  static int cacheRequestCount() {
    return CACHE_REQUEST_COUNT.get();
  }

  @Override
  public void stop() {
    if (server != null) {
      server.stop(0);
    }
  }

  private record CacheResponse(int status, String body) {}
}
