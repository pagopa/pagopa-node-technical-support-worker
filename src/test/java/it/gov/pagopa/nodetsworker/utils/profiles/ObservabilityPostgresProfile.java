package it.gov.pagopa.nodetsworker.utils.profiles;

import io.quarkus.test.junit.QuarkusTestProfile;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import org.testcontainers.containers.PostgreSQLContainer;

/**
 * Runs the observability persistence unit on a real PostgreSQL (Testcontainers) with the Liquibase
 * changelog, so row locks, unique-key waits and commit visibility match production.
 */
public class ObservabilityPostgresProfile implements QuarkusTestProfile {

  @Override
  public Map<String, String> getConfigOverrides() {
    return Map.of(
        "%test.quarkus.datasource.observability.db-kind", "postgresql",
        "%test.quarkus.datasource.observability.jdbc.driver", "org.postgresql.Driver",
        "%test.quarkus.datasource.observability.jdbc.max-size", "32",
        "%test.quarkus.hibernate-orm.observability.database.generation", "none",
        "%test.quarkus.hibernate-orm.observability.database.default-schema", "observability",
        "%test.quarkus.liquibase.observability.migrate-at-start", "true",
        "%test.quarkus.liquibase.observability.default-schema-name", "observability",
        // Small chunks so tests exercise backlogs processed across several transactions.
        "%test.observability.outbox.sequencer.chunk-size", "10",
        "%test.observability.primitives.sweep.chunk-size", "10",
        "%test.observability.retention.delete-batch-size", "10");
  }

  @Override
  public List<TestResourceEntry> testResources() {
    return List.of(new TestResourceEntry(Resource.class));
  }

  public static class Resource implements io.quarkus.test.common.QuarkusTestResourceLifecycleManager {

    private PostgreSQLContainer<?> postgres;

    @Override
    public Map<String, String> start() {
      postgres = new PostgreSQLContainer<>("postgres:15-alpine")
          .withDatabaseName("nodo").withUsername("observability").withPassword("password");
      postgres.start();
      try (Connection connection = DriverManager.getConnection(postgres.getJdbcUrl(),
          postgres.getUsername(), postgres.getPassword());
          Statement statement = connection.createStatement()) {
        statement.execute("CREATE SCHEMA IF NOT EXISTS observability");
      } catch (Exception e) {
        throw new IllegalStateException("Cannot bootstrap the observability schema", e);
      }
      String url = postgres.getJdbcUrl();
      url += (url.contains("?") ? "&" : "?") + "currentSchema=observability";
      return Map.of(
          "%test.quarkus.datasource.observability.jdbc.url", url,
          "%test.quarkus.datasource.observability.username", postgres.getUsername(),
          "%test.quarkus.datasource.observability.password", postgres.getPassword());
    }

    @Override
    public void stop() {
      if (postgres != null) {
        postgres.stop();
      }
    }
  }
}
