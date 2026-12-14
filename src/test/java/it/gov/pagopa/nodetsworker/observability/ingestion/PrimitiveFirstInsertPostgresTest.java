package it.gov.pagopa.nodetsworker.observability.ingestion;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.hibernate.orm.PersistenceUnit;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import it.gov.pagopa.nodetsworker.utils.profiles.ObservabilityPostgresProfile;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

/** PostgreSQL regression coverage for simultaneous first observations of a primitive pair. */
@QuarkusTest
@TestProfile(PrimitiveFirstInsertPostgresTest.SingleAttemptPostgresProfile.class)
@EnabledIf(value = "dockerAvailable", disabledReason = "Requires Docker for the PostgreSQL Testcontainer")
class PrimitiveFirstInsertPostgresTest {

  private static final String SESSION = "CONC-FIRST-INSERT";

  @Inject
  ReIngestionService service;

  @Inject
  @PersistenceUnit("observability")
  EntityManager em;

  public static class SingleAttemptPostgresProfile implements io.quarkus.test.junit.QuarkusTestProfile {

    @Override
    public Map<String, String> getConfigOverrides() {
      Map<String, String> overrides = new HashMap<>(new ObservabilityPostgresProfile().getConfigOverrides());
      overrides.put("%test.observability.ingestion.transaction-attempts", "1");
      return overrides;
    }

    @Override
    public List<TestResourceEntry> testResources() {
      return new ObservabilityPostgresProfile().testResources();
    }
  }

  static boolean dockerAvailable() {
    return org.testcontainers.DockerClientFactory.instance().isDockerAvailable();
  }

  @Test
  void concurrentFirstPrimitiveLegsDoNotNeedDuplicateKeyRetry() throws Exception {
    try {
      installPrimitiveCallInsertDelay();
      List<ReIngestionService.Outcome> outcomes = concurrently(List.of(
          () -> service.ingest(leg("REQ", "FIRST-REQ", "10:00:00.000")),
          () -> service.ingest(leg("RESP", "FIRST-RESP", "10:00:01.000"))));

      assertTrue(outcomes.stream().allMatch(ReIngestionService.Outcome.APPLIED::equals), outcomes.toString());
      assertEquals(2L, count("SELECT COUNT(i) FROM InboxEntity i WHERE i.uniqueId IN ('FIRST-REQ', 'FIRST-RESP')"));
      assertEquals(1L, count("SELECT COALESCE(SUM(c.requests), 0) FROM PrimitiveCountEntity c "
          + "WHERE c.serviceIdentifier = 'SVC_FIRST'"));
      assertEquals(1L, count("SELECT COALESCE(SUM(c.responses), 0) FROM PrimitiveCountEntity c "
          + "WHERE c.serviceIdentifier = 'SVC_FIRST'"));
      assertEquals(0L, count("SELECT COUNT(c) FROM PrimitiveCallEntity c WHERE c.sessionId = '" + SESSION + "'"));
    } finally {
      removePrimitiveCallInsertDelay();
    }
  }

  @Test
  void concurrentFirstCounterRowsAccumulateWithoutDuplicateKeyRetry() throws Exception {
    try {
      installPrimitiveCountInsertDelay();
      List<Callable<ReIngestionService.Outcome>> tasks = new ArrayList<>();
      for (int i = 0; i < 6; i++) {
        int event = i;
        tasks.add(() -> service.ingest(leg("REQ", "COUNT-REQ-" + event, "10:00:00.000",
            "CONC-COUNT-" + event, "SVC_COUNT_FIRST")));
      }
      List<ReIngestionService.Outcome> outcomes = concurrently(tasks);

      assertTrue(outcomes.stream().allMatch(ReIngestionService.Outcome.APPLIED::equals), outcomes.toString());
      assertEquals(6L, count("SELECT COALESCE(SUM(c.requests), 0) FROM PrimitiveCountEntity c "
          + "WHERE c.serviceIdentifier = 'SVC_COUNT_FIRST'"));
      assertEquals(1L, count("SELECT COUNT(c) FROM PrimitiveCountEntity c "
          + "WHERE c.serviceIdentifier = 'SVC_COUNT_FIRST'"));
      assertEquals(6L, count("SELECT COUNT(i) FROM InboxEntity i WHERE i.uniqueId LIKE 'COUNT-REQ-%'"));
      assertEquals(6L, count("SELECT COUNT(o) FROM OutboxEntity o "
          + "WHERE o.primitiveChanges LIKE '%SVC_COUNT_FIRST%'"));
    } finally {
      removePrimitiveCountInsertDelay();
    }
  }

  private void installPrimitiveCallInsertDelay() {
    QuarkusTransaction.requiringNew().run(() -> {
      em.createNativeQuery("""
          CREATE FUNCTION observability.test_delay_primitive_call_insert() RETURNS trigger
          LANGUAGE plpgsql AS $$
          BEGIN
            PERFORM pg_sleep(0.2);
            RETURN NEW;
          END;
          $$
          """).executeUpdate();
      em.createNativeQuery("""
          CREATE TRIGGER test_delay_primitive_call_insert
          BEFORE INSERT ON observability.primitive_call
          FOR EACH ROW EXECUTE FUNCTION observability.test_delay_primitive_call_insert()
          """).executeUpdate();
    });
  }

  private void installPrimitiveCountInsertDelay() {
    QuarkusTransaction.requiringNew().run(() -> {
      em.createNativeQuery("""
          CREATE FUNCTION observability.test_delay_primitive_count_insert() RETURNS trigger
          LANGUAGE plpgsql AS $$
          BEGIN
            PERFORM pg_sleep(0.2);
            RETURN NEW;
          END;
          $$
          """).executeUpdate();
      em.createNativeQuery("""
          CREATE TRIGGER test_delay_primitive_count_insert
          BEFORE INSERT ON observability.primitive_count
          FOR EACH ROW EXECUTE FUNCTION observability.test_delay_primitive_count_insert()
          """).executeUpdate();
    });
  }

  private void removePrimitiveCallInsertDelay() {
    QuarkusTransaction.requiringNew().run(() -> {
      em.createNativeQuery(
          "DROP TRIGGER IF EXISTS test_delay_primitive_call_insert ON observability.primitive_call").executeUpdate();
      em.createNativeQuery("DROP FUNCTION IF EXISTS observability.test_delay_primitive_call_insert()").executeUpdate();
    });
  }

  private void removePrimitiveCountInsertDelay() {
    QuarkusTransaction.requiringNew().run(() -> {
      em.createNativeQuery(
          "DROP TRIGGER IF EXISTS test_delay_primitive_count_insert ON observability.primitive_count").executeUpdate();
      em.createNativeQuery("DROP FUNCTION IF EXISTS observability.test_delay_primitive_count_insert()").executeUpdate();
    });
  }

  private long count(String jpql) {
    return QuarkusTransaction.requiringNew().call(() ->
        ((Number) em.createQuery(jpql).getSingleResult()).longValue());
  }

  private <T> List<T> concurrently(List<Callable<T>> tasks) throws Exception {
    CyclicBarrier start = new CyclicBarrier(tasks.size());
    ExecutorService executor = Executors.newFixedThreadPool(tasks.size());
    try {
      List<Future<T>> futures = new ArrayList<>();
      for (Callable<T> task : tasks) {
        futures.add(executor.submit(() -> {
          start.await(10, TimeUnit.SECONDS);
          return task.call();
        }));
      }
      List<T> results = new ArrayList<>();
      for (Future<T> future : futures) {
        results.add(future.get(30, TimeUnit.SECONDS));
      }
      return results;
    } finally {
      executor.shutdownNow();
    }
  }

  private static ReMessage leg(String subtype, String uniqueId, String time) {
    return leg(subtype, uniqueId, time, SESSION, "SVC_FIRST");
  }

  private static ReMessage leg(String subtype, String uniqueId, String time, String session, String service) {
    ReMessage message = new ReMessage();
    message.setCategoriaEvento("INTERFACCIA");
    message.setSottoTipoEvento(subtype);
    message.setEsito("RICEVUTA");
    message.setSessionId(session);
    message.setTipoEvento("activatePaymentNotice");
    message.setUniqueId(uniqueId);
    message.setDataOraEvento("2024-06-15T" + time);
    message.setServiceIdentifier(service);
    message.setPsp("PSP1");
    return message;
  }
}
