package it.gov.pagopa.nodetsworker.reconciliation;

/** A queued payment with the state of its steps. */
public record ReconciliationItem(
        long id,
        PaymentToReconcile payment,
        String step2State,
        String step3State) {

    public static final String PENDING = "PENDING";
    public static final String DONE = "DONE";
    public static final String WAITING = "WAITING";

    public boolean step2Pending() {
        return PENDING.equals(step2State);
    }

    public boolean step3Pending() {
        return PENDING.equals(step3State);
    }
}
