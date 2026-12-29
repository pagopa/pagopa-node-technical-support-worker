package it.gov.pagopa.nodetsworker.reconciliation;

/** Step 3: calls the second service for a payment whose status code matched. */
public interface FollowUpAction {
    void execute(ReconciliationNode node, PaymentToReconcile payment);
}
