package it.gov.pagopa.nodetsworker.reconciliation;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ReconciliationServiceTest {

    private static final Instant START = Instant.parse("2024-01-01T00:00:00Z");
    private static final ReconciliationNode NODE = ReconciliationNode.NDP004;

    private JdbcDataSource dataSource;
    private List<Long> lookedUp;
    private List<Long> followedUp;
    private java.util.Set<Long> failingLookups;
    private java.util.Set<Long> failingFollowUps;
    private ReconciliationService service;

    @BeforeEach
    void setUp() throws SQLException {
        dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:recon-offline;DB_CLOSE_DELAY=-1");
        try (var c = dataSource.getConnection(); var s = c.createStatement()) {
            s.execute("DROP ALL OBJECTS");
            s.execute("""
                    CREATE TABLE V_POSITION_PAYMENT_STATUS_SNAPSHOT (
                        id BIGINT PRIMARY KEY, pa_fiscal_code VARCHAR(20), notice_id VARCHAR(30),
                        creditor_reference_id VARCHAR(30), payment_token VARCHAR(100), status VARCHAR(30),
                        inserted_timestamp TIMESTAMP, inserted_by VARCHAR(100))""");
            s.execute("""
                    INSERT INTO V_POSITION_PAYMENT_STATUS_SNAPSHOT VALUES
                    (1, 'pa', 'n1', 'c1', 't1', 'NOTIFIED', TIMESTAMP '2024-01-02 10:00:00', 'u'),
                    (2, 'pa', 'n1', 'c1', 't1', 'NOTICE_SENT', TIMESTAMP '2024-01-02 11:00:00', 'u'),
                    (3, 'pa', 'n2', 'c2', 't2', 'PAID', TIMESTAMP '2024-01-02 12:00:00', 'u'),
                    (4, 'pa', 'n3', 'c3', 't3', 'NOTIFIED', TIMESTAMP '2023-12-31 12:00:00', 'u'),
                    (5, 'pa', 'n4', 'c4', 't4', 'NOTIFIED', TIMESTAMP '2024-01-03 09:00:00', 'u')""");
            s.execute("CREATE TABLE reconciliation_checkpoint (node VARCHAR(20) PRIMARY KEY, "
                    + "last_inserted_timestamp TIMESTAMP)");
            s.execute("""
                    CREATE TABLE reconciliation_item (
                        id BIGINT AUTO_INCREMENT PRIMARY KEY, node VARCHAR(20) NOT NULL,
                        pa_fiscal_code VARCHAR(20) NOT NULL, notice_id VARCHAR(30) NOT NULL,
                        payment_token VARCHAR(100) NOT NULL, creditor_reference_id VARCHAR(30),
                        snapshot_id BIGINT NOT NULL, snapshot_status VARCHAR(30) NOT NULL,
                        snapshot_inserted_ts TIMESTAMP NOT NULL, inserted_by VARCHAR(100),
                        step2_state VARCHAR(20) DEFAULT 'PENDING' NOT NULL, step2_status_code VARCHAR(50),
                        step3_state VARCHAR(20) DEFAULT 'WAITING' NOT NULL, attempts INT DEFAULT 0 NOT NULL,
                        last_error VARCHAR(1000), created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL,
                        updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL,
                        CONSTRAINT uq_item UNIQUE (node, pa_fiscal_code, notice_id, payment_token))""");
        }
        lookedUp = new ArrayList<>();
        followedUp = new ArrayList<>();
        failingLookups = new java.util.HashSet<>();
        failingFollowUps = new java.util.HashSet<>();
        service = service(10L);
    }

    private ReconciliationService service(long maxAttempts) {
        return new ReconciliationService(null,
                (node, p) -> {
                    lookedUp.add(p.id());
                    if (failingLookups.contains(p.id())) {
                        throw new IllegalStateException("SOAP transport failure");
                    }
                    return p.id() == 2L ? "PAA_PAGAMENTO_DUPLICATO" : "PAA_PAGAMENTO_SCONOSCIUTO";
                },
                (node, p) -> {
                    followedUp.add(p.id());
                    if (failingFollowUps.contains(p.id())) {
                        throw new IllegalStateException("follow-up down");
                    }
                },
                START, List.of("NOTIFIED", "NOTICE_SENT"), "PAA_PAGAMENTO_DUPLICATO", maxAttempts);
    }

    private static final String RETRY_N4 = "WHERE snapshot_id = 5 AND step2_state = 'PENDING' AND attempts = %d "
            + "AND last_error = 'Retry step2 due to statusCode [PAA_PAGAMENTO_SCONOSCIUTO]'";

    private void runOnce() {
        service.ingest(NODE, dataSource);
        service.processQueue(NODE, dataSource);
    }

    private long count(String where) throws SQLException {
        try (var c = dataSource.getConnection(); var s = c.createStatement();
             var rs = s.executeQuery("SELECT COUNT(*) FROM reconciliation_item " + where)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    @Test
    void applicationPropertiesUseDuplicatePaymentAsTheStep3Trigger() throws Exception {
        Properties properties = new Properties();
        try (var input = getClass().getClassLoader().getResourceAsStream("application.properties")) {
            assertTrue(input != null, "application.properties must be on the test classpath");
            properties.load(input);
        }

        assertEquals(
                "${RECONCILIATION_STEP3_TRIGGER_STATUS_CODE:PAA_PAGAMENTO_DUPLICATO}",
                properties.getProperty("reconciliation.step3-trigger-status-code"));
    }

    @Test
    void queuesLatestRecordPerPayment_runsBothStepsAndDeletesFinishedItems() throws SQLException {
        runOnce();

        assertEquals(List.of(2L, 5L), lookedUp);
        assertEquals(List.of(2L), followedUp);
        // Only the item whose step 2 did not match the trigger is left, queued for a retry.
        assertEquals(1, count(""));
        assertEquals(1, count(RETRY_N4.formatted(1)));
    }

    @Test
    void nonTriggerStatusIsRetriedUntilMaxAttemptsThenDeleted() throws SQLException {
        service = service(2L);

        runOnce();
        assertEquals(1, count(RETRY_N4.formatted(1)));
        service.processQueue(NODE, dataSource);
        assertEquals(1, count(RETRY_N4.formatted(2)));
        service.processQueue(NODE, dataSource);

        assertEquals(0, count(""));
        assertEquals(3, lookedUp.stream().filter(id -> id == 5L).count());
        assertEquals(List.of(2L), followedUp);
    }

    @Test
    void zeroMaxAttemptsDeletesNonTriggerItemsAtOnce() throws SQLException {
        service = service(0L);

        runOnce();

        assertEquals(List.of(2L, 5L), lookedUp);
        assertEquals(0, count(""));
    }

    @Test
    void checkpointMovesToLastExtractedAndSecondRunExtractsNothing() throws SQLException {
        runOnce();
        lookedUp.clear();

        runOnce();

        // Nothing new is extracted: only the queued step 2 retry is looked up again.
        assertEquals(List.of(5L), lookedUp);
        assertEquals(1, count(""));
        try (var c = dataSource.getConnection(); var s = c.createStatement();
             var rs = s.executeQuery("SELECT last_inserted_timestamp FROM reconciliation_checkpoint")) {
            rs.next();
            assertEquals(java.time.LocalDateTime.parse("2024-01-03T09:00:00"),
                    rs.getTimestamp(1).toLocalDateTime());
        }
    }

    @Test
    void failedStep2KeepsItemAndOthersAreStillProcessed() throws SQLException {
        failingLookups.add(2L);

        runOnce();

        assertEquals(2, count(""));
        assertEquals(1, count("WHERE snapshot_id = 2 AND step2_state = 'PENDING' AND attempts = 1 AND last_error = "
                + "'java.lang.IllegalStateException: SOAP transport failure'"));
        assertEquals(1, count(RETRY_N4.formatted(1)));
        assertTrue(followedUp.isEmpty());

        failingLookups.clear();
        lookedUp.clear();
        service.processQueue(NODE, dataSource);

        assertEquals(List.of(2L, 5L), lookedUp);
        assertEquals(List.of(2L), followedUp);
        assertEquals(1, count(""));
        assertEquals(1, count(RETRY_N4.formatted(2)));
    }

    @Test
    void failedStep3ResumesFromStep3WithoutCallingStep2Again() throws SQLException {
        failingFollowUps.add(2L);

        runOnce();

        assertEquals(1, count("WHERE step2_state = 'DONE' AND step3_state = 'PENDING' AND attempts = 1"));
        lookedUp.clear();
        failingFollowUps.clear();
        service.processQueue(NODE, dataSource);

        assertEquals(List.of(5L), lookedUp);
        assertEquals(List.of(2L, 2L), followedUp);
        assertEquals(1, count(""));
        assertEquals(1, count(RETRY_N4.formatted(2)));
    }

    @Test
    void alreadyQueuedPaymentIsNotQueuedTwice() throws SQLException {
        failingLookups.add(2L);
        runOnce();
        try (var c = dataSource.getConnection(); var s = c.createStatement()) {
            s.execute("DELETE FROM reconciliation_checkpoint");
        }

        service.ingest(NODE, dataSource);

        assertEquals(1, count("WHERE snapshot_id = 2"));
    }
}
