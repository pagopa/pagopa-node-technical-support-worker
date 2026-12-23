package it.gov.pagopa.nodetsworker.reconciliation;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.Optional;

/** Queue of the payments still to be processed, stored on the offline database. */
public class ReconciliationItemRepository {

    private static final String INSERT = """
            INSERT INTO reconciliation_item (node, pa_fiscal_code, notice_id, payment_token,
                creditor_reference_id, snapshot_id, snapshot_status, snapshot_inserted_ts, inserted_by,
                step2_state, step3_state)
            SELECT ?, ?, ?, ?, ?, ?, ?, ?, ?, 'PENDING', 'WAITING'
            WHERE NOT EXISTS (
                SELECT 1 FROM reconciliation_item
                WHERE node = ? AND pa_fiscal_code = ? AND notice_id = ? AND payment_token = ?)
            """;

    private static final String CLAIM = """
            SELECT id, pa_fiscal_code, notice_id, payment_token, creditor_reference_id, snapshot_id,
                   snapshot_status, snapshot_inserted_ts, inserted_by, step2_state, step3_state, attempts
            FROM reconciliation_item
            WHERE node = ? AND id > ? AND (step2_state = 'PENDING' OR step3_state = 'PENDING')
            ORDER BY id
            FETCH FIRST 1 ROWS ONLY
            FOR UPDATE SKIP LOCKED
            """;

    private static final String STEP2_DONE = """
            UPDATE reconciliation_item
            SET step2_state = 'DONE', step2_status_code = ?, step3_state = 'PENDING',
                last_error = NULL, updated_at = CURRENT_TIMESTAMP
            WHERE id = ?
            """;

    private static final String FAILURE = """
            UPDATE reconciliation_item
            SET attempts = attempts + 1, last_error = ?, updated_at = CURRENT_TIMESTAMP
            WHERE id = ?
            """;

    private static final int MAX_ERROR_LENGTH = 1000;

    /** Returns true when the payment was queued, false when it was already in the queue. */
    public boolean insertIfAbsent(Connection connection, ReconciliationNode node, PaymentToReconcile payment)
            throws SQLException {
        try (var statement = connection.prepareStatement(INSERT)) {
            statement.setString(1, node.key());
            statement.setString(2, payment.paFiscalCode());
            statement.setString(3, payment.noticeId());
            statement.setString(4, payment.paymentToken());
            statement.setString(5, payment.creditorReferenceId());
            statement.setLong(6, payment.id());
            statement.setString(7, payment.status());
            statement.setTimestamp(8, Timestamp.from(payment.insertedTimestamp()));
            statement.setString(9, payment.insertedBy());
            statement.setString(10, node.key());
            statement.setString(11, payment.paFiscalCode());
            statement.setString(12, payment.noticeId());
            statement.setString(13, payment.paymentToken());
            return statement.executeUpdate() > 0;
        }
    }

    /** Locks the next item after {@code afterId} with a pending step; locked rows are skipped. */
    public Optional<ReconciliationItem> claimNext(Connection connection, ReconciliationNode node, long afterId)
            throws SQLException {
        try (var statement = connection.prepareStatement(CLAIM)) {
            statement.setString(1, node.key());
            statement.setLong(2, afterId);
            try (var resultSet = statement.executeQuery()) {
                if (!resultSet.next()) {
                    return Optional.empty();
                }
                PaymentToReconcile payment = new PaymentToReconcile(
                        resultSet.getLong("snapshot_id"),
                        resultSet.getString("pa_fiscal_code"),
                        resultSet.getString("notice_id"),
                        resultSet.getString("snapshot_status"),
                        resultSet.getTimestamp("snapshot_inserted_ts").toInstant(),
                        resultSet.getString("creditor_reference_id"),
                        resultSet.getString("payment_token"),
                        resultSet.getString("inserted_by"),
                        resultSet.getLong("attempts")
                        );
                return Optional.of(new ReconciliationItem(resultSet.getLong("id"), payment,
                        resultSet.getString("step2_state"), resultSet.getString("step3_state")));
            }
        }
    }

    public void markStep2Done(Connection connection, long id, String statusCode) throws SQLException {
        try (var statement = connection.prepareStatement(STEP2_DONE)) {
            statement.setString(1, statusCode);
            statement.setLong(2, id);
            statement.executeUpdate();
        }
    }

    public void recordFailure(Connection connection, long id, String error) throws SQLException {
        try (var statement = connection.prepareStatement(FAILURE)) {
            statement.setString(1, error == null ? null : error.substring(0, Math.min(error.length(), MAX_ERROR_LENGTH)));
            statement.setLong(2, id);
            statement.executeUpdate();
        }
    }

    public void delete(Connection connection, long id) throws SQLException {
        try (var statement = connection.prepareStatement("DELETE FROM reconciliation_item WHERE id = ?")) {
            statement.setLong(1, id);
            statement.executeUpdate();
        }
    }
}
