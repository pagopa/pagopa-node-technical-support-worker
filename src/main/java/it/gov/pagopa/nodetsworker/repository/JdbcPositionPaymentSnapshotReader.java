package it.gov.pagopa.nodetsworker.repository;

import it.gov.pagopa.nodetsworker.exceptions.AppErrorCodeMessageEnum;
import it.gov.pagopa.nodetsworker.exceptions.AppException;
import it.gov.pagopa.nodetsworker.repository.models.PositionPaymentSSEntity;
import org.jboss.logging.Logger;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.Optional;

public class JdbcPositionPaymentSnapshotReader implements PositionPaymentSnapshotReader {

    private static final Logger LOG = Logger.getLogger(JdbcPositionPaymentSnapshotReader.class);

    private static final String FIND_BY_PAYMENT_TOKEN = """
            SELECT ID, PA_FISCAL_CODE, NOTICE_ID, CREDITOR_REFERENCE_ID, PAYMENT_TOKEN, STATUS,
                   INSERTED_TIMESTAMP, UPDATED_TIMESTAMP, FK_POSITION_PAYMENT, INSERTED_BY, UPDATED_BY
            FROM V_POSITION_PAYMENT_STATUS_SNAPSHOT
            WHERE PAYMENT_TOKEN = ?
            ORDER BY ID DESC
            LIMIT 1
            """;

    private static final String CONNECTION_DIAGNOSTICS = """
            SELECT current_database(),
                   current_schema(),
                   current_schemas(true)::text,
                   to_regclass(?)::text,
                   to_regclass(?)::text
            """;

    private static final String SNAPSHOT_VIEW = "v_position_payment_status_snapshot";

    private final DataSource dataSource;
    private final String datasourceName;
    private final String schemaName;

    public JdbcPositionPaymentSnapshotReader(DataSource dataSource, String datasourceName) {
        this(dataSource, datasourceName, "");
    }

    public JdbcPositionPaymentSnapshotReader(DataSource dataSource, String datasourceName, String schemaName) {
        this.dataSource = dataSource;
        this.datasourceName = datasourceName;
        this.schemaName = schemaName;
    }

    @Override
    public Optional<PositionPaymentSSEntity> findByPaymentToken(String paymentToken) {
        try (var connection = dataSource.getConnection()) {
            try {
                if (schemaName != null && !schemaName.isBlank()) {
                    connection.setSchema(schemaName);
                }
                try (var statement = connection.prepareStatement(FIND_BY_PAYMENT_TOKEN)) {
                    statement.setString(1, paymentToken);
                    try (ResultSet resultSet = statement.executeQuery()) {
                        if (!resultSet.next()) {
                            return Optional.empty();
                        }
                        return Optional.of(map(resultSet));
                    }
                }
            } catch (SQLException exception) {
                logConnectionDiagnostics(connection, exception);
                throw exception;
            }
        } catch (SQLException exception) {
            LOG.error("Failed to read position payment snapshot from datasource '" + datasourceName + "'.",
                    exception);
            throw new AppException(exception, AppErrorCodeMessageEnum.ERROR);
        }
    }

    private void logConnectionDiagnostics(Connection connection, SQLException originalException) {
        try (var statement = connection.prepareStatement(CONNECTION_DIAGNOSTICS)) {
            statement.setString(1, qualifiedViewName());
            statement.setString(2, SNAPSHOT_VIEW);
            try (ResultSet resultSet = statement.executeQuery()) {
                if (resultSet.next()) {
                    LOG.errorf(
                            "JDBC connection diagnostic for datasource '%s': configuredSchema='%s', "
                                    + "database='%s', currentSchema='%s', currentSchemas='%s', "
                                    + "qualifiedView='%s', unqualifiedView='%s'.",
                            datasourceName,
                            schemaName,
                            resultSet.getString(1),
                            resultSet.getString(2),
                            resultSet.getString(3),
                            resultSet.getString(4),
                            resultSet.getString(5));
                } else {
                    LOG.warn("JDBC connection diagnostic returned no rows for datasource '" + datasourceName + "'.");
                }
            }
        } catch (SQLException diagnosticException) {
            originalException.addSuppressed(diagnosticException);
            LOG.warn("Unable to retrieve JDBC connection diagnostics for datasource '" + datasourceName + "'.",
                    diagnosticException);
        }
    }

    private String qualifiedViewName() {
        if (schemaName == null || schemaName.isBlank()) {
            return null;
        }
        return "\"" + schemaName.replace("\"", "\"\"") + "\"." + SNAPSHOT_VIEW;
    }

    private PositionPaymentSSEntity map(ResultSet resultSet) throws SQLException {
        return PositionPaymentSSEntity.builder()
                .id(resultSet.getLong("ID"))
                .paFiscalCode(resultSet.getString("PA_FISCAL_CODE"))
                .noticeId(resultSet.getString("NOTICE_ID"))
                .creditorReferenceId(resultSet.getString("CREDITOR_REFERENCE_ID"))
                .paymentToken(resultSet.getString("PAYMENT_TOKEN"))
                .status(resultSet.getString("STATUS"))
                .insertedTimestamp(toInstant(resultSet.getTimestamp("INSERTED_TIMESTAMP")))
                .updatedTimestamp(toInstant(resultSet.getTimestamp("UPDATED_TIMESTAMP")))
                .fkPositionPayment(getNullableLong(resultSet, "FK_POSITION_PAYMENT"))
                .insertedBy(resultSet.getString("INSERTED_BY"))
                .updatedBY(resultSet.getString("UPDATED_BY"))
                .build();
    }

    private Long getNullableLong(ResultSet resultSet, String columnName) throws SQLException {
        long value = resultSet.getLong(columnName);
        return resultSet.wasNull() ? null : value;
    }

    private java.time.Instant toInstant(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant();
    }
}
