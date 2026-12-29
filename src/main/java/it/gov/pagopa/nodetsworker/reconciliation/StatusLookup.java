package it.gov.pagopa.nodetsworker.reconciliation;

/** Step 2: asks the status service for the status code of the payment. */
public interface StatusLookup {
    String fetchStatusCode(ReconciliationNode node, PaymentToReconcile payment);
}
