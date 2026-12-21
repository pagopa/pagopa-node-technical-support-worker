package it.gov.pagopa.nodetsworker.observability.apiconfig.cache;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.smallrye.reactive.messaging.annotations.Blocking;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.reactive.messaging.Incoming;
import org.jboss.logging.Logger;

@ApplicationScoped
public class ConfigCacheUpdatesConsumer {

  private static final Logger LOG = Logger.getLogger(ConfigCacheUpdatesConsumer.class);
  private static final String[] KNOWN_FIELDS = {"cacheVersion", "version", "timestamp"};

  private final ConfigCacheService service;
  private final ObjectMapper objectMapper;

  @Inject
  public ConfigCacheUpdatesConsumer(ConfigCacheService service, ObjectMapper objectMapper) {
    this.service = service;
    this.objectMapper = objectMapper;
  }

  @Incoming("nodo-dei-pagamenti-cache")
  @Blocking
  public void consume(String message) {
    final JsonNode root;
    try {
      root = objectMapper.readTree(message);
    } catch (JsonProcessingException exception) {
      LOG.warnf(
          "Ignoring malformed API Config cache update JSON: failureType=%s",
          exception.getClass().getSimpleName());
      return;
    }

    if (root == null || !root.isObject()) {
      LOG.warn("Ignoring API Config cache update: expected a JSON object");
      return;
    }

    for (String field : KNOWN_FIELDS) {
      JsonNode value = root.get(field);
      if (value != null && !value.isNull() && !value.isTextual()) {
        LOG.warnf(
            "Ignoring API Config cache update: field=%s expected=string-or-null received=%s",
            field,
            value.getNodeType());
        return;
      }
    }

    CacheUpdateEvent event = new CacheUpdateEvent();
    event.setCacheVersion(textValue(root, "cacheVersion"));
    event.setVersion(textValue(root, "version"));
    event.setTimestamp(textValue(root, "timestamp"));
    LOG.infof(
        "Received API Config cache update event: cacheVersion=%s version=%s",
        ConfigCacheLogSanitizer.sanitize(event.getCacheVersion()),
        ConfigCacheLogSanitizer.sanitize(event.getVersion()));

    try {
      service.onCacheUpdate(event);
    } catch (RuntimeException exception) {
      LOG.warnf(
          "API Config cache update refresh failed: cacheVersion=%s version=%s failureType=%s",
          ConfigCacheLogSanitizer.sanitize(event.getCacheVersion()),
          ConfigCacheLogSanitizer.sanitize(event.getVersion()),
          exception.getClass().getSimpleName());
    }
  }

  private static String textValue(JsonNode root, String field) {
    JsonNode value = root.get(field);
    return value == null || value.isNull() ? null : value.textValue();
  }
}
