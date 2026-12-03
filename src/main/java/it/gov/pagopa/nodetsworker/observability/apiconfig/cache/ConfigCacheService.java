package it.gov.pagopa.nodetsworker.observability.apiconfig.cache;

import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.eclipse.microprofile.rest.client.inject.RestClient;
import org.jboss.logging.Logger;

@ApplicationScoped
public class ConfigCacheService {

  private static final Logger LOG = Logger.getLogger(ConfigCacheService.class);
  private static final List<String> CONFIG_KEYS = List.of(
      "stations",
      "creditorInstitutions",
      "psps",
      "creditorInstitutionStations",
      "pspBrokers");

  private final ApiConfigCacheClient client;
  private final boolean enabled;
  private final AtomicReference<ConfigSnapshot> snapshot = new AtomicReference<>();
  private final ReentrantLock refreshLock = new ReentrantLock();

  @Inject
  public ConfigCacheService(
      @RestClient ApiConfigCacheClient client,
      @ConfigProperty(name = "apiconfig-cache.reader.enabled", defaultValue = "false") boolean enabled) {
    this.client = client;
    this.enabled = enabled;
  }

  void onStart(@Observes StartupEvent event) {
    if (enabled) {
      refresh(null, true);
    }
  }

  public Optional<ConfigSnapshot> current() {
    return Optional.ofNullable(snapshot.get());
  }

  public void onCacheUpdate(CacheUpdateEvent event) {
    if (enabled && event != null) {
      refresh(event, false);
    }
  }

  static int compareVersions(String left, String right) {
    if (left == null || right == null) {
      return left == right ? 0 : left == null ? -1 : 1;
    }

    try {
      return new BigInteger(left).compareTo(new BigInteger(right));
    } catch (NumberFormatException exception) {
      return left.compareTo(right);
    }
  }

  private void refresh(CacheUpdateEvent event, boolean startup) {
    refreshLock.lock();
    try {
      ConfigSnapshot current = snapshot.get();
      if (!startup && !shouldRefresh(event, current)) {
        return;
      }

      ConfigDataV1 config = client.cache(CONFIG_KEYS);
      if (config == null) {
        throw new IllegalStateException("API Config returned a null response");
      }

      String cacheVersion = startup ? null : event.getCacheVersion();
      String eventVersion = startup ? null : event.getVersion();
      if (current != null && compareVersions(config.getVersion(), current.apiVersion()) < 0) {
        LOG.warnf(
            "Rejected API Config cache downgrade: fetchedApiVersion=%s currentApiVersion=%s",
            config.getVersion(),
            current.apiVersion());
        return;
      }

      Map<String, Map<String, String>> stationMapping =
          CreditorInstitutionStationsMappingFactory.create(
              config.getCreditorInstitutionStations());
      snapshot.set(
          new ConfigSnapshot(
              config.getVersion(), cacheVersion, eventVersion, config, stationMapping));
    } catch (RuntimeException exception) {
      LOG.warnf(
          "API Config cache refresh failed: cacheVersion=%s eventVersion=%s failureType=%s",
          ConfigCacheLogSanitizer.sanitize(event == null ? null : event.getCacheVersion()),
          ConfigCacheLogSanitizer.sanitize(event == null ? null : event.getVersion()),
          exception.getClass().getSimpleName());
    } finally {
      refreshLock.unlock();
    }
  }

  private boolean shouldRefresh(CacheUpdateEvent event, ConfigSnapshot current) {
    if (current == null
        || event.getCacheVersion() == null
        || current.cacheVersion() == null
        || !event.getCacheVersion().equals(current.cacheVersion())) {
      return true;
    }
    return compareVersions(event.getVersion(), current.eventVersion()) > 0;
  }
}
