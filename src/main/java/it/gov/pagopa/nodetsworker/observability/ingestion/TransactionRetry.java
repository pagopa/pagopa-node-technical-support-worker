package it.gov.pagopa.nodetsworker.observability.ingestion;

import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.narayana.jta.QuarkusTransactionException;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.persistence.LockTimeoutException;
import jakarta.persistence.PessimisticLockException;
import java.sql.SQLException;
import java.util.Set;
import java.util.function.Supplier;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.hibernate.exception.LockAcquisitionException;
import org.jboss.logging.Logger;

/**
 * Runs a projection write in its own transaction and retries it when it loses a race to a concurrent
 * writer: a unique-key violation (two first observations of the same payment, inbox entry, primitive
 * call or counter), a deadlock or a serialization/lock-timeout failure. The retry re-reads the committed
 * state, so a redelivery becomes a no-op and a creation becomes an update.
 *
 * <p>Inside an existing transaction the work runs inline: the caller owns its outcome.
 */
@ApplicationScoped
public class TransactionRetry {

  private static final Logger LOG = Logger.getLogger(TransactionRetry.class);

  /** unique_violation, serialization_failure, deadlock_detected, H2 lock timeout, H2 duplicate key. */
  private static final Set<String> TRANSIENT_SQL_STATES = Set.of("23505", "40001", "40P01", "HYT00", "90131");

  @ConfigProperty(name = "observability.ingestion.transaction-attempts", defaultValue = "5")
  int maxAttempts = 5;

  public <T> T call(Supplier<T> work) {
    if (QuarkusTransaction.isActive()) {
      return work.get();
    }
    for (int attempt = 1; ; attempt++) {
      try {
        return QuarkusTransaction.requiringNew().call(work::get);
      } catch (RuntimeException e) {
        if (attempt >= maxAttempts || !isTransient(e)) {
          throw unwrap(e);
        }
        LOG.debugf("Concurrent projection write conflict, retrying (attempt %d): %s", attempt, e);
        backoff(attempt);
      }
    }
  }

  static boolean isTransient(Throwable error) {
    for (Throwable t = error; t != null; t = t.getCause() == t ? null : t.getCause()) {
      if (t instanceof LockAcquisitionException || t instanceof PessimisticLockException
          || t instanceof LockTimeoutException) {
        return true;
      }
      if (t instanceof SQLException sql && sql.getSQLState() != null
          && TRANSIENT_SQL_STATES.contains(sql.getSQLState())) {
        return true;
      }
    }
    return false;
  }

  private static RuntimeException unwrap(RuntimeException e) {
    if (e instanceof QuarkusTransactionException && e.getCause() instanceof RuntimeException cause) {
      return cause;
    }
    return e;
  }

  private static void backoff(int attempt) {
    try {
      Thread.sleep(Math.min(200L, 10L * (1L << attempt)) + (long) (Math.random() * 10));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Interrupted while retrying a projection write", e);
    }
  }
}
