package it.gov.pagopa.nodetsworker.reconciliation;

import jakarta.enterprise.context.ApplicationScoped;

/** Placeholder until the follow-up service client is implemented; failing keeps the items queued. */
@ApplicationScoped
public class NotImplementedFollowUpAction implements FollowUpAction {

    @Override
    public void execute(ReconciliationNode node, PaymentToReconcile payment) {
        throw new UnsupportedOperationException("Follow-up service call not implemented yet");
    }
}
