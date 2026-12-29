package it.gov.pagopa.nodetsworker.reconciliation;

import it.gov.pagopa.nodetsworker.observability.apiconfig.cache.ConfigCacheService;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.Config;
import org.jboss.logging.Logger;

/** Periodically reconciles the payments of every node whose activity switch is on. */
@ApplicationScoped
public class ReconciliationJob {

    private static final Logger LOG = Logger.getLogger(ReconciliationJob.class);

    @Inject
    Config config;

    @Inject
    ConfigCacheService configCache;

    @Inject
    ReconciliationService service;

    @Scheduled(every = "{reconciliation.interval:5m}",
            concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void reconcile() {
        if (configCache.current().isEmpty()) {
            LOG.debug("Reconciliation skipped: API Config snapshot is not available yet");
            return;
        }
        for (ReconciliationNode node : ReconciliationNode.values()) {
            if (!config.getOptionalValue(node.enabledProperty(), Boolean.class).orElse(false)) {
                continue;
            }
            try {
                service.run(node);
            } catch (RuntimeException e) {
                LOG.errorf(e, "Reconciliation of %s failed", node.key());
            }
        }
    }
}
