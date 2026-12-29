package it.gov.pagopa.nodetsworker.reconciliation;

import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import it.gov.pagopa.nodetsworker.observability.apiconfig.cache.ConfigCacheService;
import it.gov.pagopa.nodetsworker.observability.apiconfig.cache.ConfigDataV1;
import it.gov.pagopa.nodetsworker.observability.apiconfig.cache.ConfigSnapshot;
import it.gov.pagopa.nodetsworker.observability.apiconfig.cache.CreditorInstitutionStationsMapping;
import java.util.Map;
import java.util.Optional;
import org.eclipse.microprofile.config.Config;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class ReconciliationJobTest {

  @Mock ConfigCacheService configCache;
  @Mock Config config;
  @Mock ReconciliationService service;

  @InjectMocks ReconciliationJob job;

  @Test
  void skipsReconciliationWhenApiConfigSnapshotIsUnavailable() {
    lenient().when(configCache.current()).thenReturn(Optional.empty());
    enable(ReconciliationNode.NDP001);
    disable(ReconciliationNode.NDP004);

    job.reconcile();

    verifyNoInteractions(service);
  }

  @Test
  void resumesOnLaterTickWhenSnapshotBecomesAvailableEvenWithEmptyMapping() {
    ConfigSnapshot loadedSnapshot =
        new ConfigSnapshot(
            "api-v1",
            null,
            null,
            new ConfigDataV1(),
            new CreditorInstitutionStationsMapping(Map.of()));
    lenient()
        .when(configCache.current())
        .thenReturn(Optional.empty(), Optional.of(loadedSnapshot));
    enable(ReconciliationNode.NDP001);
    disable(ReconciliationNode.NDP004);

    job.reconcile();
    job.reconcile();

    verify(service).run(ReconciliationNode.NDP001);
    verify(service, never()).run(ReconciliationNode.NDP004);
    verify(configCache, org.mockito.Mockito.times(2)).current();
  }

  private void enable(ReconciliationNode node) {
    lenient()
        .when(config.getOptionalValue(node.enabledProperty(), Boolean.class))
        .thenReturn(Optional.of(true));
  }

  private void disable(ReconciliationNode node) {
    lenient()
        .when(config.getOptionalValue(node.enabledProperty(), Boolean.class))
        .thenReturn(Optional.of(false));
  }
}
