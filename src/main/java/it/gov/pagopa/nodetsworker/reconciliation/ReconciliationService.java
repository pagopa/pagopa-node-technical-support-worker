package it.gov.pagopa.nodetsworker.reconciliation;

import it.gov.pagopa.nodetsworker.datasource.DatasourceRegistry;
import it.gov.pagopa.nodetsworker.exceptions.AppErrorCodeMessageEnum;
import it.gov.pagopa.nodetsworker.exceptions.AppException;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Two phases per node: {@code ingest} queues the payments extracted from the snapshot view,
 * {@code processQueue} runs step 2 (status lookup) and step 3 (follow-up) on the queued items.
 * Items are removed when finished, so restarts and failures resume from the queue.
 */
@ApplicationScoped
public class ReconciliationService {

    private static final Logger LOG = Logger.getLogger(ReconciliationService.class);

    private final DatasourceRegistry datasources;
    private final StatusLookup statusLookup;
    private final FollowUpAction followUp;
    private final Instant startTimestamp;
    private final List<String> statuses;
    private final String triggerStatusCode;
    private final Long maxAttempts;

    private final ReconciliationCheckpointRepository checkpoints = new ReconciliationCheckpointRepository();
    private final ReconciliationItemRepository items = new ReconciliationItemRepository();

    @Inject
    public ReconciliationService(
            DatasourceRegistry datasources,
            StatusLookup statusLookup,
            FollowUpAction followUp,
            @ConfigProperty(name = "reconciliation.start-timestamp") Instant startTimestamp,
            @ConfigProperty(name = "reconciliation.statuses", defaultValue = "NOTIFIED,NOTICE_SENT")
            List<String> statuses,
            @ConfigProperty(name = "reconciliation.step3-trigger-status-code") String triggerStatusCode,
            @ConfigProperty(name = "reconciliation.step2-max-attempts") Long maxAttempts) {
        this.datasources = datasources;
        this.statusLookup = statusLookup;
        this.followUp = followUp;
        this.startTimestamp = startTimestamp;
        this.statuses = statuses;
        this.triggerStatusCode = triggerStatusCode;
        this.maxAttempts = maxAttempts;
    }

    /** Runs the node when its offline datasource is active. */
    public void run(ReconciliationNode node) {
        if (!datasources.isEnabled(node.offlineDatasource())) {
            LOG.warnf("Reconciliation of %s skipped: datasource %s is not active",
                    node.key(), node.offlineDatasource());
            return;
        }
        DataSource dataSource = datasources.dataSource(node.offlineDatasource());
        ingest(node, dataSource);
        processQueue(node, dataSource);
    }

    /** Queues the new payments and moves the checkpoint in the same transaction. */
    void ingest(ReconciliationNode node, DataSource dataSource) {
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try {
                Instant from = checkpoints.find(connection, node.key()).orElse(startTimestamp);
                List<PaymentToReconcile> payments = new PaymentStatusSnapshotRepository(connection)
                        .findInsertedAfter(from, statuses);
                int queued = 0;
                for (PaymentToReconcile payment : payments) {
                    if (items.insertIfAbsent(connection, node, payment)) {
                        queued++;
                    }
                }
                if (!payments.isEmpty()) {
                    checkpoints.save(connection, node.key(), payments.get(payments.size() - 1).insertedTimestamp());
                }
                connection.commit();
                LOG.infof("Reconciliation %s: %d payments after %s, %d newly queued",
                        node.key(), payments.size(), from, queued);
            } catch (SQLException | RuntimeException e) {
                connection.rollback();
                throw e;
            }
        } catch (SQLException e) {
            throw new AppException(e, AppErrorCodeMessageEnum.ERROR);
        }
    }

    /** One step per transaction on a locked item; a failing item is recorded and does not stop the others. */
    void processQueue(ReconciliationNode node, DataSource dataSource) {
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            long cursor = 0;
            while (true) {
                Optional<ReconciliationItem> claimed = items.claimNext(connection, node, cursor);
                if (claimed.isEmpty()) {
                    connection.rollback();
                    return;
                }
                ReconciliationItem item = claimed.get();
                try {
                    boolean sameItemAgain = executeStep(node, connection, item);
                    connection.commit();
                    cursor = sameItemAgain ? item.id() - 1 : item.id();
                } catch (RuntimeException e) {
                    connection.rollback();
                    LOG.warnf(e, "Reconciliation %s: item %d failed", node.key(), item.id());
                    items.recordFailure(connection, item.id(), e.toString());
                    connection.commit();
                    cursor = item.id();
                }
            }
        } catch (SQLException e) {
            throw new AppException(e, AppErrorCodeMessageEnum.ERROR);
        }
    }

    /** Returns true when the item must be picked up again for its next step. */
    private boolean executeStep(ReconciliationNode node, Connection connection, ReconciliationItem item)
            throws SQLException {
        if (item.step2Pending()) {
            String statusCode = statusLookup.fetchStatusCode(node, item.payment());
            // PAA_PAGAMENTO_DUPLICATO -> then step 3

            if (triggerStatusCode.equals(statusCode)) {
                items.markStep2Done(connection, item.id(), statusCode);
                return true;
            }

            if (item.payment().attempts() >= this.maxAttempts) {
                items.delete(connection, item.id());
            }
            else {
                items.recordFailure(connection, item.id(), String.format("Retry step2 due to statusCode [%s]", (statusCode != null) ? statusCode : "PAYABLE"));
            }
            return false;
        }
        followUp.execute(node, item.payment());
        items.delete(connection, item.id());
        return false;
    }
}
