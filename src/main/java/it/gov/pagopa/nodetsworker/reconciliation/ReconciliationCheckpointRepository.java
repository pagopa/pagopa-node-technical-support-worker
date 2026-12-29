package it.gov.pagopa.nodetsworker.reconciliation;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;

/** Last extracted {@code inserted_timestamp} per node, stored on the offline database. */
public class ReconciliationCheckpointRepository {

    private static final String SELECT =
            "SELECT last_inserted_timestamp FROM reconciliation_checkpoint WHERE node = ?";
    private static final String UPDATE =
            "UPDATE reconciliation_checkpoint SET last_inserted_timestamp = ? WHERE node = ?";
    private static final String INSERT =
            "INSERT INTO reconciliation_checkpoint (node, last_inserted_timestamp) VALUES (?, ?)";

    public Optional<Instant> find(Connection connection, String node) throws SQLException {
        try (var statement = connection.prepareStatement(SELECT)) {
            statement.setString(1, node);
            try (var resultSet = statement.executeQuery()) {
                if (!resultSet.next()) {
                    return Optional.empty();
                }
                return Optional.ofNullable(resultSet.getTimestamp(1)).map(Timestamp::toInstant);
            }
        }
    }

    public void save(Connection connection, String node, Instant timestamp) throws SQLException {
        int updated;
        try (var statement = connection.prepareStatement(UPDATE)) {
            statement.setTimestamp(1, Timestamp.from(timestamp));
            statement.setString(2, node);
            updated = statement.executeUpdate();
        }
        if (updated == 0) {
            try (var statement = connection.prepareStatement(INSERT)) {
                statement.setString(1, node);
                statement.setTimestamp(2, Timestamp.from(timestamp));
                statement.executeUpdate();
            }
        }
    }
}
