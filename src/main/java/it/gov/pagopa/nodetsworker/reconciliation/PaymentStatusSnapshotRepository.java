package it.gov.pagopa.nodetsworker.reconciliation;

import it.gov.pagopa.nodetsworker.exceptions.AppErrorCodeMessageEnum;
import it.gov.pagopa.nodetsworker.exceptions.AppException;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Read-only extraction, from the offline snapshot view, of the latest payment status in the given states. */
public class PaymentStatusSnapshotRepository {

    private static final String QUERY_TEMPLATE = """
            WITH ranked_records AS (
                SELECT *,
                       ROW_NUMBER() OVER (
                           PARTITION BY pa_fiscal_code, notice_id, payment_token
                           ORDER BY id DESC
                       ) AS rn
                FROM V_POSITION_PAYMENT_STATUS_SNAPSHOT
                WHERE inserted_timestamp > ?
                  AND status IN (%s)
            )
            SELECT id, pa_fiscal_code, notice_id, status, inserted_timestamp,
                   creditor_reference_id, payment_token, inserted_by
            FROM ranked_records
            WHERE rn = 1
            ORDER BY inserted_timestamp, id
            """;

    private final Connection connection;

    public PaymentStatusSnapshotRepository(Connection connection) {
        this.connection = connection;
    }

    public List<PaymentToReconcile> findInsertedAfter(Instant after, List<String> statuses) {
        if (statuses.isEmpty()) {
            return List.of();
        }
        String placeholders = String.join(", ", Collections.nCopies(statuses.size(), "?"));
        try (var statement = connection.prepareStatement(QUERY_TEMPLATE.formatted(placeholders))) {
            statement.setTimestamp(1, Timestamp.from(after));
            for (int i = 0; i < statuses.size(); i++) {
                statement.setString(i + 2, statuses.get(i));
            }
            List<PaymentToReconcile> payments = new ArrayList<>();
            try (var resultSet = statement.executeQuery()) {
                while (resultSet.next()) {
                    payments.add(new PaymentToReconcile(
                            resultSet.getLong("id"),
                            resultSet.getString("pa_fiscal_code"),
                            resultSet.getString("notice_id"),
                            resultSet.getString("status"),
                            resultSet.getTimestamp("inserted_timestamp").toInstant(),
                            resultSet.getString("creditor_reference_id"),
                            resultSet.getString("payment_token"),
                            resultSet.getString("inserted_by"),
                            0L
                            ));
                }
            }
            return payments;
        } catch (SQLException exception) {
            throw new AppException(exception, AppErrorCodeMessageEnum.ERROR);
        }
    }
}
