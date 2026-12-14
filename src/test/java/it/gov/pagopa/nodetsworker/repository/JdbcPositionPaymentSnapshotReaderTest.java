package it.gov.pagopa.nodetsworker.repository;

import it.gov.pagopa.nodetsworker.datasource.DatasourceRegistry;
import it.gov.pagopa.nodetsworker.exceptions.AppErrorCodeMessageEnum;
import it.gov.pagopa.nodetsworker.exceptions.AppException;
import it.gov.pagopa.nodetsworker.repository.models.PositionPaymentSSEntity;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class JdbcPositionPaymentSnapshotReaderTest {

    private static final String CREATE_TABLE = """
            CREATE TABLE V_POSITION_PAYMENT_STATUS_SNAPSHOT (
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

    @Test
    void findByPaymentToken_shouldMapTheNewestMatchingRow() throws Exception {
        JdbcDataSource dataSource = dataSource("jdbc:h2:mem:reader-map;DB_CLOSE_DELAY=-1");
        Instant inserted = LocalDateTime.parse("2024-01-02T03:04:05")
                .atZone(ZoneId.systemDefault()).toInstant();
        try (Connection connection = dataSource.getConnection();
             var statement = connection.createStatement()) {
            statement.execute(CREATE_TABLE);
            statement.executeUpdate("""
                    INSERT INTO V_POSITION_PAYMENT_STATUS_SNAPSHOT VALUES
                    (1, 'old', 'old', 'old', 'token', 'OLD', NULL, NULL, 10, 'old', 'old'),
                    (2, 'pa', 'notice', 'creditor', 'token', 'PAID', TIMESTAMP '2024-01-02 03:04:05',
                     TIMESTAMP '2024-01-02 03:04:06', 20, 'insert-user', 'update-user')
                    """);
        }

        Optional<PositionPaymentSSEntity> result =
                new JdbcPositionPaymentSnapshotReader(dataSource, DatasourceRegistry.OFFLINE_NDP001)
                        .findByPaymentToken("token");

        assertTrue(result.isPresent());
        PositionPaymentSSEntity entity = result.orElseThrow();
        assertEquals(2L, entity.getId());
        assertEquals("pa", entity.getPaFiscalCode());
        assertEquals("notice", entity.getNoticeId());
        assertEquals("creditor", entity.getCreditorReferenceId());
        assertEquals("token", entity.getPaymentToken());
        assertEquals("PAID", entity.getStatus());
        assertEquals(inserted, entity.getInsertedTimestamp());
        assertEquals(LocalDateTime.parse("2024-01-02T03:04:06")
                .atZone(ZoneId.systemDefault()).toInstant(), entity.getUpdatedTimestamp());
        assertEquals(20L, entity.getFkPositionPayment());
        assertEquals("insert-user", entity.getInsertedBy());
        assertEquals("update-user", entity.getUpdatedBY());
    }

    @Test
    void findByPaymentToken_shouldMapNumericForeignKeyAsLong() throws Exception {
        DataSource dataSource = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        PreparedStatement queryStatement = mock(PreparedStatement.class);
        ResultSet resultSet = mock(ResultSet.class);
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.prepareStatement(anyString())).thenReturn(queryStatement);
        when(queryStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(true);
        when(resultSet.getObject("FK_POSITION_PAYMENT", Long.class))
                .thenThrow(new SQLException("conversion to class java.lang.Long from numeric not supported"));
        when(resultSet.getLong("FK_POSITION_PAYMENT")).thenReturn(1660001L);
        when(resultSet.wasNull()).thenReturn(false);

        PositionPaymentSSEntity entity =
                new JdbcPositionPaymentSnapshotReader(dataSource, DatasourceRegistry.OFFLINE_NDP004)
                        .findByPaymentToken("token")
                        .orElseThrow();

        assertEquals(1660001L, entity.getFkPositionPayment());
        verify(resultSet).getLong("FK_POSITION_PAYMENT");
        verify(resultSet).wasNull();
    }

    @Test
    void findByPaymentToken_shouldReturnEmptyWhenNoMatchingTokenExists() throws Exception {
        JdbcDataSource dataSource = dataSource("jdbc:h2:mem:reader-empty;DB_CLOSE_DELAY=-1");
        try (Connection connection = dataSource.getConnection();
             var statement = connection.createStatement()) {
            statement.execute(CREATE_TABLE);
        }

        assertEquals(Optional.empty(),
                new JdbcPositionPaymentSnapshotReader(dataSource, DatasourceRegistry.OFFLINE_NDP001)
                        .findByPaymentToken("missing"));
    }

    @Test
    void findByPaymentToken_shouldSurfaceConnectionAcquisitionFailuresAsApplicationErrors() throws Exception {
        DataSource dataSource = mock(DataSource.class);
        when(dataSource.getConnection())
                .thenThrow(new SQLException("Acquisition timeout while waiting for new connection"));

        Logger logger = Logger.getLogger(JdbcPositionPaymentSnapshotReader.class.getName());
        LogRecord[] loggedRecords = new LogRecord[1];
        Handler handler = new Handler() {
            @Override
            public void publish(LogRecord record) {
                loggedRecords[0] = record;
            }

            @Override
            public void flush() {}

            @Override
            public void close() {}
        };
        logger.addHandler(handler);
        AppException exception;
        try {
            exception = assertThrows(AppException.class,
                    () -> new JdbcPositionPaymentSnapshotReader(dataSource, DatasourceRegistry.OFFLINE_NDP001)
                            .findByPaymentToken("token"));
        } finally {
            logger.removeHandler(handler);
        }

        assertEquals(AppErrorCodeMessageEnum.ERROR, exception.getCodeMessage());
        assertInstanceOf(SQLException.class, exception.getCause());
        assertNotNull(loggedRecords[0]);
        assertEquals("Failed to read position payment snapshot from datasource '"
                + DatasourceRegistry.OFFLINE_NDP001 + "'.", loggedRecords[0].getMessage());
        assertSame(exception.getCause(), loggedRecords[0].getThrown());
    }

    @Test
    void findByPaymentToken_shouldSurfaceSqlFailuresAsApplicationErrors() {
        JdbcDataSource dataSource = dataSource("jdbc:h2:mem:reader-sql-error;DB_CLOSE_DELAY=-1");

        AppException exception = assertThrows(AppException.class,
                () -> new JdbcPositionPaymentSnapshotReader(dataSource, DatasourceRegistry.OFFLINE_NDP001)
                        .findByPaymentToken("token"));

        assertEquals(AppErrorCodeMessageEnum.ERROR, exception.getCodeMessage());
        assertInstanceOf(SQLException.class, exception.getCause());
    }

    @Test
    void findByPaymentToken_shouldLogEffectiveConnectionSchemaWhenQueryFails() throws Exception {
        DataSource dataSource = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        PreparedStatement queryStatement = mock(PreparedStatement.class);
        PreparedStatement diagnosticStatement = mock(PreparedStatement.class);
        ResultSet diagnosticResult = mock(ResultSet.class);
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.prepareStatement(anyString())).thenReturn(queryStatement, diagnosticStatement);
        when(queryStatement.executeQuery()).thenThrow(new SQLException("relation does not exist"));
        when(diagnosticStatement.executeQuery()).thenReturn(diagnosticResult);
        when(diagnosticResult.next()).thenReturn(true);
        when(diagnosticResult.getString(1)).thenReturn("ndpspca");
        when(diagnosticResult.getString(2)).thenReturn("nodo_online");
        when(diagnosticResult.getString(3)).thenReturn("{sys,pg_catalog,nodo_online}");
        when(diagnosticResult.getString(4)).thenReturn("nodo_offline.v_position_payment_status_snapshot");
        when(diagnosticResult.getString(5)).thenReturn(null);

        Logger logger = Logger.getLogger(JdbcPositionPaymentSnapshotReader.class.getName());
        List<LogRecord> loggedRecords = new ArrayList<>();
        Handler handler = new Handler() {
            @Override
            public void publish(LogRecord record) {
                loggedRecords.add(record);
            }

            @Override
            public void flush() {}

            @Override
            public void close() {}
        };
        logger.addHandler(handler);
        try {
            assertThrows(AppException.class,
                    () -> new JdbcPositionPaymentSnapshotReader(
                            dataSource, DatasourceRegistry.OFFLINE_NDP004, "nodo_offline")
                            .findByPaymentToken("sensitive-token"));
        } finally {
            logger.removeHandler(handler);
        }

        assertTrue(loggedRecords.stream().anyMatch(record ->
                record.getMessage().contains("configuredSchema='nodo_offline'")
                        && record.getMessage().contains("database='ndpspca'")
                        && record.getMessage().contains("currentSchema='nodo_online'")
                        && record.getMessage().contains("currentSchemas='{sys,pg_catalog,nodo_online}'")
                        && record.getMessage().contains(
                                "qualifiedView='nodo_offline.v_position_payment_status_snapshot'")
                        && record.getMessage().contains("unqualifiedView='null'")));
        verify(connection).setSchema("nodo_offline");
        verify(diagnosticStatement).setString(1, "\"nodo_offline\".v_position_payment_status_snapshot");
        verify(diagnosticStatement).setString(2, "v_position_payment_status_snapshot");
        verify(diagnosticStatement, never()).setString(anyInt(), eq("sensitive-token"));
    }

    private JdbcDataSource dataSource(String url) {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL(url);
        dataSource.setUser("sa");
        dataSource.setPassword("");
        return dataSource;
    }
}
