package it.gov.pagopa.nodetsworker.observability.apiconfig.cache;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.quarkus.test.common.QuarkusTestResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import java.util.List;
import org.eclipse.microprofile.rest.client.inject.RestClient;
import org.junit.jupiter.api.Test;

@QuarkusTest
@QuarkusTestResource(ApiConfigCacheTestResource.class)
class ApiConfigCacheClientTest {

  @Inject
  @RestClient
  ApiConfigCacheClient client;

  @Test
  void fetchesTypedCacheWithAllKeysAndSubscriptionKey() {
    ConfigDataV1 config = client.cache(List.of(
        "stations",
        "creditorInstitutions",
        "psps",
        "creditorInstitutionStations",
        "pspBrokers"));

    assertEquals("api-version", config.getVersion());
    assertEquals("station", config.getStations().get("station-1").get("name").asText());
    assertEquals("institution", config.getCreditorInstitutions().get("ci-1").get("name").asText());
    assertEquals("psp", config.getPsps().get("psp-1").get("name").asText());
    assertEquals("link", config.getCreditorInstitutionStations().get("ci-station-1").get("name").asText());
    assertEquals("broker", config.getPspBrokers().get("broker-1").get("name").asText());
    assertEquals(
        "/cache?keys=stations&keys=creditorInstitutions&keys=psps&keys=creditorInstitutionStations&keys=pspBrokers",
        ApiConfigCacheTestResource.LAST_REQUEST_URI.get());
    assertEquals("unit-test-key", ApiConfigCacheTestResource.LAST_SUBSCRIPTION_KEY.get());
  }

  @Test
  void cacheVersionStillUsesMetadataRoute() {
    try (Response response = client.cacheVersion()) {
      assertEquals(204, response.getStatus());
      assertEquals("/cache/id", ApiConfigCacheTestResource.LAST_REQUEST_URI.get());
      assertEquals("unit-test-key", ApiConfigCacheTestResource.LAST_SUBSCRIPTION_KEY.get());
      assertEquals("cache-version", response.getHeaderString(ApiConfigCacheClient.HEADER_X_CACHE_VERSION));
    }
  }
}
