package it.gov.pagopa.nodetsworker.observability.apiconfig.cache;

import io.quarkus.test.junit.QuarkusTestProfile;
import java.util.Map;

public class ConfigCacheMessagingProfile implements QuarkusTestProfile {

  @Override
  public Map<String, String> getConfigOverrides() {
    return Map.of(
        "apiconfig-cache.reader.enabled", "true",
        "mp.messaging.incoming.nodo-dei-pagamenti-cache.connector", "smallrye-in-memory",
        "quarkus.kafka.devservices.enabled", "false",
        "quarkus.scheduler.enabled", "false");
  }
}
