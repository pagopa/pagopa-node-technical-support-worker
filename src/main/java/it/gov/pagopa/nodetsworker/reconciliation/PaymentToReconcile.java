package it.gov.pagopa.nodetsworker.reconciliation;

import java.time.Instant;

public record PaymentToReconcile(
        long id,
        String paFiscalCode,
        String noticeId,
        String status,
        Instant insertedTimestamp,
        String creditorReferenceId,
        String paymentToken,
        String insertedBy,
        Long attempts
) {
}
