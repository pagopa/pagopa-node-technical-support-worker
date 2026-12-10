package it.gov.pagopa.nodetsworker.observability.repository;

import jakarta.persistence.EntityManager;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import org.hibernate.Session;

/**
 * PostgreSQL {@code lock_timeout}/{@code statement_timeout} scoped to the current transaction
 * ({@code SET LOCAL}), so a job or an ingestion write gives up on a busy row instead of holding its
 * connection and its own locks until the JTA timeout.
 */
public final class LocalTimeouts {

  /** {@code lock_not_available} (lock_timeout) and {@code query_canceled} (statement_timeout). */
  private static final java.util.Set<String> TIMEOUT_SQL_STATES = java.util.Set.of("55P03", "57014");

  private LocalTimeouts() {
  }

  /** A {@code null} duration leaves that setting unchanged; zero disables it for the transaction. */
  public static void apply(EntityManager em, Duration lockTimeout, Duration statementTimeout) {
    em.unwrap(Session.class).doWork(connection -> {
      set(connection, "lock_timeout", lockTimeout);
      set(connection, "statement_timeout", statementTimeout);
    });
  }

  private static void set(Connection connection, String setting, Duration value) throws SQLException {
    if (value == null) {
      return;
    }
    try (PreparedStatement statement = connection.prepareStatement("SELECT set_config(?, ?, true)")) {
      statement.setString(1, setting);
      statement.setString(2, value.isZero() ? "0" : Long.toString(Math.max(1, value.toMillis())));
      statement.execute();
    }
  }

  /** Whether {@code error} was raised by one of these timeouts. */
  public static boolean isTimeout(Throwable error) {
    for (Throwable t = error; t != null; t = t.getCause() == t ? null : t.getCause()) {
      if (t instanceof SQLException sql && sql.getSQLState() != null && TIMEOUT_SQL_STATES.contains(sql.getSQLState())) {
        return true;
      }
      if (t instanceof jakarta.persistence.LockTimeoutException
          || t instanceof org.hibernate.exception.LockTimeoutException) {
        return true;
      }
    }
    return false;
  }

}
