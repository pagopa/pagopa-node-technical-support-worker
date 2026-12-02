package it.gov.pagopa.nodetsworker.reconciliation;

import jakarta.enterprise.context.ApplicationScoped;

/** Placeholder until the status service client is implemented; failing keeps the items queued. */
@ApplicationScoped
public class NotImplementedStatusLookup implements StatusLookup {

    @Override
    public String fetchStatusCode(ReconciliationNode node, PaymentToReconcile payment) {
        throw new UnsupportedOperationException("Status service call not implemented yet");
    }
}
