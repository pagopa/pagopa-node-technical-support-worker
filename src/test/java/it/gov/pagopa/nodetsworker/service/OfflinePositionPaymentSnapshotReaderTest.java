package it.gov.pagopa.nodetsworker.service;

import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import it.gov.pagopa.nodetsworker.exceptions.AppErrorCodeMessageEnum;
import it.gov.pagopa.nodetsworker.exceptions.AppException;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

@QuarkusTest
@TestProfile(OfflinePositionPaymentSnapshotReaderTest.OfflineSchemaProfile.class)
class OfflinePositionPaymentSnapshotReaderTest {

    private static final String NDP001_SCHEMA = "offline";
    private static final String NDP004_SCHEMA = "nodo_offline";
    private static final String CREATE_TABLE = """
            CREATE TABLE IF NOT EXISTS "%s".V_POSITION_PAYMENT_STATUS_SNAPSHOT (
                ID BIGINT PRIMARY KEY,
                PA_FISCAL_CODE VARCHAR(20),
                NOTICE_ID VARCHAR(30),
                CREDITOR_REFERENCE_ID VARCHAR(30),
                PAYMENT_TOKEN VARCHAR(100),
                STATUS VARCHAR(30),
                INSERTED_TIMESTAMP TIMESTAMP,
                UPDATED_TIMESTAMP TIMESTAMP,
                FK_POSITION_PAYMENT BIGINT,
                INSERTED_BY VARCHAR(100),
                UPDATED_BY VARCHAR(100)
            )
            """;

    @Inject
    PositionPaymentSnapshotService service;

    @Inject
    @DataSource("offline-ndp001")
    javax.sql.DataSource ndp001DataSource;

    @Inject
    @DataSource("offline-ndp004")
    javax.sql.DataSource ndp004DataSource;

    @BeforeEach
    void seedIndependentOfflineSources() throws SQLException {
        clear(ndp001DataSource, NDP001_SCHEMA);
        clear(ndp004DataSource, NDP004_SCHEMA);
        insert(ndp001DataSource, NDP001_SCHEMA, 101L, "shared-token", "NDP001-PAID");
        insert(ndp004DataSource, NDP004_SCHEMA, 202L, "shared-token", "NDP004-FAILED");
        insert(ndp001DataSource, NDP001_SCHEMA, 303L, "only-ndp001", "NDP001-ONLY");
        insert(ndp004DataSource, NDP004_SCHEMA, 404L, "only-ndp004", "NDP004-ONLY");
    }

    @Test
    void getByPaymentToken_shouldReadOnlyTheOfflineSourceSelectedByServiceIdentifier() {
        assertEquals("NDP001-PAID", service.getByPaymentToken("shared-token", " NDP001 ").getStatus());
        assertEquals("NDP004-FAILED", service.getByPaymentToken("shared-token", "NDP004").getStatus());
    }

    @Test
    void getByPaymentToken_shouldNotFallBackToTheOtherOfflineNodeWhenTokenIsMissing() {
        AppException ndp001Missing = assertThrows(AppException.class,
                () -> service.getByPaymentToken("only-ndp004", "ndp001"));
        AppException ndp004Missing = assertThrows(AppException.class,
                () -> service.getByPaymentToken("only-ndp001", "NDP004"));

        assertEquals(AppErrorCodeMessageEnum.NOT_FOUND, ndp001Missing.getCodeMessage());
        assertEquals(AppErrorCodeMessageEnum.NOT_FOUND, ndp004Missing.getCodeMessage());
    }

    @Test
    void getByPaymentToken_shouldRejectMissingServiceIdentifier() {
        AppException exception = assertThrows(AppException.class,
                () -> service.getByPaymentToken("shared-token", null));

        assertEquals(AppErrorCodeMessageEnum.BAD_REQUEST, exception.getCodeMessage());
    }

    @Test
    void getByPaymentToken_shouldSurfaceSelectedOfflineNodeQueryErrorsWithoutFallback() throws SQLException {
        try (Connection connection = ndp001DataSource.getConnection();
             var statement = connection.createStatement()) {
            statement.execute("DROP TABLE \"" + NDP001_SCHEMA + "\".V_POSITION_PAYMENT_STATUS_SNAPSHOT");
        }

        AppException exception = assertThrows(AppException.class,
                () -> service.getByPaymentToken("shared-token", "ndp001"));

        assertEquals(AppErrorCodeMessageEnum.ERROR, exception.getCodeMessage());
    }

    private void clear(javax.sql.DataSource dataSource, String schema) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             var statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA IF NOT EXISTS \"" + schema + "\"");
            statement.execute(CREATE_TABLE.formatted(schema));
            statement.executeUpdate("DELETE FROM \"" + schema + "\".V_POSITION_PAYMENT_STATUS_SNAPSHOT");
        }
    }

    private void insert(
            javax.sql.DataSource dataSource,
            String schema,
            long id,
            String token,
            String status) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement("""
                     INSERT INTO "%s".V_POSITION_PAYMENT_STATUS_SNAPSHOT (ID, PAYMENT_TOKEN, STATUS)
                     VALUES (?, ?, ?)
                     """.formatted(schema))) {
            statement.setLong(1, id);
            statement.setString(2, token);
            statement.setString(3, status);
            statement.executeUpdate();
        }
    }

    public static class OfflineSchemaProfile implements io.quarkus.test.junit.QuarkusTestProfile {

        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of(
                    "OFFLINE_NDP001_DATASOURCE_SCHEMA", NDP001_SCHEMA,
                    "OFFLINE_NDP004_DATASOURCE_SCHEMA", NDP004_SCHEMA,
                    "quarkus.hibernate-orm.offline-ndp001.database.default-schema", NDP001_SCHEMA,
                    "quarkus.hibernate-orm.database.default-schema", NDP004_SCHEMA,
                    "quarkus.hibernate-orm.offline-ndp001.database.generation", "none",
                    "quarkus.hibernate-orm.offline-ndp001.sql-load-script", "no-file",
                    "quarkus.hibernate-orm.database.generation", "none",
                    "quarkus.hibernate-orm.sql-load-script", "no-file");
        }
    }
}
