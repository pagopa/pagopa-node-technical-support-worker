package it.gov.pagopa.nodetsworker.observability.service;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import it.gov.pagopa.nodetsworker.utils.profiles.ObservabilityPostgresProfile;
import org.junit.jupiter.api.condition.EnabledIf;

/** The database-side list, creditor, station and lookup reads on PostgreSQL (collation, keyset, EXISTS). */
@QuarkusTest
@TestProfile(ObservabilityPostgresProfile.class)
@EnabledIf(value = "dockerAvailable", disabledReason = "Requires Docker for the PostgreSQL Testcontainer")
class BoundedReadsPostgresTest extends BoundedReadsTest {

  static boolean dockerAvailable() {
    return org.testcontainers.DockerClientFactory.instance().isDockerAvailable();
  }
}
