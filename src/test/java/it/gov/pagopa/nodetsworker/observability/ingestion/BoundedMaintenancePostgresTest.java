package it.gov.pagopa.nodetsworker.observability.ingestion;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.hibernate.orm.PersistenceUnit;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import it.gov.pagopa.nodetsworker.observability.repository.ProjectionRepository;
import it.gov.pagopa.nodetsworker.observability.repository.models.PrimitiveCallEntity;
import it.gov.pagopa.nodetsworker.utils.profiles.ObservabilityPostgresProfile;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

/**
 * Scheduled maintenance on a real PostgreSQL after a downtime-sized backlog: every transaction handles a
 * bounded chunk and commits it, so no run approaches the JTA timeout and progress survives a failure.
 * The profile sets a primitive sweep chunk and a retention delete batch of 10 rows.
 */
@QuarkusTest
@TestProfile(ObservabilityPostgresProfile.class)
@EnabledIf(value = "dockerAvailable", disabledReason = "Requires Docker for the PostgreSQL Testcontainer")
class BoundedMaintenancePostgresTest {

  static boolean dockerAvailable() {
    return org.testcontainers.DockerClientFactory.instance().isDockerAvailable();
  }

  private static final Instant T0 = Instant.parse("2024-06-15T08:00:00Z");
  private static final Instant NOW = T0.plusSeconds(60);
  private static final String SVC = "SVC_BOUNDED";

  @Inject
  PrimitiveIngestionService primitives;

  @Inject
  ReIngestionService ingestion;

  @Inject
  ProjectionRepository repository;

  @Inject
  @PersistenceUnit("observability")
  EntityManager em;

  @BeforeEach
  @AfterEach
  void clean() {
    QuarkusTransaction.requiringNew().run(() -> {
      em.createNativeQuery("DROP TRIGGER IF EXISTS poison_delete ON observability.primitive_call").executeUpdate();
      em.createNativeQuery("DROP TRIGGER IF EXISTS poison_delete ON observability.ingestion_inbox").executeUpdate();
      em.createNativeQuery("DROP TRIGGER IF EXISTS slow_warning ON observability.primitive_warning").executeUpdate();
      em.createNativeQuery("DELETE FROM observability.primitive_call").executeUpdate();
      em.createNativeQuery("DELETE FROM observability.primitive_warning WHERE service_identifier = :s")
          .setParameter("s", SVC).executeUpdate();
      em.createNativeQuery("DELETE FROM observability.primitive_count WHERE service_identifier = :s")
          .setParameter("s", SVC).executeUpdate();
      em.createNativeQuery("DELETE FROM observability.ingestion_inbox WHERE unique_id LIKE 'BOUNDED-%'")
          .executeUpdate();
    });
  }

  @Test
  void aSweepChunkFlagsAtMostTheLimitAndCommitsIt() {
    insertOverdue(25);

    assertEquals(10, primitives.sweepChunk(NOW, 10));
    assertEquals(10L, count("SELECT COUNT(*) FROM observability.primitive_call WHERE warned"),
        "the chunk is committed on its own");

    assertEquals(15, primitives.sweep(NOW));
    assertEquals(25L, count("SELECT COUNT(*) FROM observability.primitive_call WHERE warned"));
    assertEquals(25L, count("SELECT COALESCE(SUM(warnings), 0) FROM observability.primitive_count"
        + " WHERE service_identifier = '" + SVC + "'"));
    assertEquals(25L, count("SELECT COUNT(*) FROM observability.primitive_warning"
        + " WHERE service_identifier = '" + SVC + "'"));
  }

  @Test
  void aCallLockedByIngestionIsSkippedNotAwaited() throws Exception {
    List<Long> ids = insertOverdue(3);
    CountDownLatch locked = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    ExecutorService executor = Executors.newFixedThreadPool(2);
    try {
      Future<?> holder = executor.submit(() -> QuarkusTransaction.requiringNew().run(() -> {
        em.find(PrimitiveCallEntity.class, ids.get(0), LockModeType.PESSIMISTIC_WRITE);
        locked.countDown();
        try {
          assertTrue(release.await(30, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      }));
      assertTrue(locked.await(10, TimeUnit.SECONDS));

      Future<Integer> sweep = executor.submit(() -> primitives.sweep(NOW));
      assertEquals(2, sweep.get(5, TimeUnit.SECONDS), "a locked call must be skipped, not awaited");

      release.countDown();
      holder.get(10, TimeUnit.SECONDS);
      assertEquals(1, primitives.sweep(NOW));
    } finally {
      release.countDown();
      executor.shutdownNow();
    }
  }

  @Test
  void staleCallsAreDeletedInCommittedBatches() {
    insertStale(25);
    installPoison("primitive_call", "OLD.session_id = 'BOUNDED-24'");

    assertThrows(RuntimeException.class, () -> primitives.sweep(T0.plusSeconds(3600)));

    assertTrue(count("SELECT COUNT(*) FROM observability.primitive_call") <= 15,
        "batches deleted before the failing one stay committed");
  }

  @Test
  void expiredInboxRowsAreDeletedInCommittedBatches() {
    QuarkusTransaction.requiringNew().run(() -> {
      for (int i = 0; i < 25; i++) {
        em.createNativeQuery("INSERT INTO observability.ingestion_inbox (unique_id, outcome, processed_at,"
                + " expires_at) VALUES (:id, 'APPLIED', :at, :at)")
            .setParameter("id", "BOUNDED-" + String.format("%02d", i))
            .setParameter("at", T0.plusSeconds(i))
            .executeUpdate();
      }
    });
    installPoison("ingestion_inbox", "OLD.unique_id = 'BOUNDED-24'");

    assertThrows(RuntimeException.class, () -> repository.sweepExpired(NOW, T0.minusSeconds(86_400)));

    assertTrue(count("SELECT COUNT(*) FROM observability.ingestion_inbox WHERE unique_id LIKE 'BOUNDED-%'") <= 15,
        "batches deleted before the failing one stay committed");
  }

  @Test
  void ingestionOfABackloggedCallDoesNotWaitForTheWholeSweep() throws Exception {
    insertOverdue(60);
    QuarkusTransaction.requiringNew().run(() -> {
      em.createNativeQuery("CREATE OR REPLACE FUNCTION observability.slow_warning() RETURNS trigger AS $$"
          + " BEGIN PERFORM pg_sleep(0.05); RETURN NEW; END; $$ LANGUAGE plpgsql").executeUpdate();
      em.createNativeQuery("CREATE TRIGGER slow_warning BEFORE INSERT ON observability.primitive_warning"
          + " FOR EACH ROW EXECUTE FUNCTION observability.slow_warning()").executeUpdate();
    });
    ExecutorService executor = Executors.newSingleThreadExecutor();
    try {
      Future<Integer> sweep = executor.submit(() -> primitives.sweep(NOW));
      Thread.sleep(300);

      long started = System.nanoTime();
      assertEquals(ReIngestionService.Outcome.APPLIED, ingestion.ingest(response("BOUNDED-59")));
      long waitedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

      assertEquals(59, sweep.get(30, TimeUnit.SECONDS));
      assertTrue(waitedMs < 1500, "ingestion waited " + waitedMs + " ms behind the sweep");
    } finally {
      executor.shutdownNow();
    }
  }

  @Test
  void aSweepBlockedOnACounterReleasesTheCallsItLockedSoIngestionProceeds() throws Exception {
    insertCall("BOUNDED-A", "PSP-A");
    insertCall("BOUNDED-B", "PSP-B");
    QuarkusTransaction.requiringNew().run(() -> em.createNativeQuery(
            "INSERT INTO observability.primitive_count (bucket_start, service_identifier, primitive, direction,"
                + " psp, canale, stazione, requests, responses, warnings)"
                + " VALUES (:b, :s, 'activatePaymentNotice', 'UNKNOWN', 'PSP-A', 'CH', 'ST', 1, 0, 0)")
        .setParameter("b", T0).setParameter("s", SVC).executeUpdate());
    CountDownLatch locked = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    ExecutorService executor = Executors.newFixedThreadPool(3);
    try {
      // A concurrent writer holds the hot counter of call A, the first key the sweep upserts.
      Future<?> holder = executor.submit(() -> QuarkusTransaction.requiringNew().run(() -> {
        em.createNativeQuery("SELECT id FROM observability.primitive_count WHERE service_identifier = :s"
            + " AND psp = 'PSP-A' FOR UPDATE").setParameter("s", SVC).getResultList();
        locked.countDown();
        awaitQuietly(release, 60);
      }));
      assertTrue(locked.await(10, TimeUnit.SECONDS));
      Future<Integer> sweep = executor.submit(() -> primitives.sweep(NOW));
      Thread.sleep(300);

      Future<ReIngestionService.Outcome> ingest = executor.submit(() -> ingestion.ingest(response("BOUNDED-B")));
      assertEquals(ReIngestionService.Outcome.APPLIED, ingest.get(8, TimeUnit.SECONDS),
          "the sweep must give up the call locks instead of holding them while it waits for a counter");
      sweep.get(10, TimeUnit.SECONDS);

      release.countDown();
      holder.get(10, TimeUnit.SECONDS);
      primitives.sweep(NOW);
      assertEquals(1L, count("SELECT COALESCE(SUM(warnings), 0) FROM observability.primitive_count"
          + " WHERE service_identifier = '" + SVC + "'"), "call A is flagged once by a later run");
      assertEquals(1L, count("SELECT COALESCE(SUM(responses), 0) FROM observability.primitive_count"
          + " WHERE service_identifier = '" + SVC + "' AND psp = 'PSP-B'"));
    } finally {
      release.countDown();
      executor.shutdownNow();
    }
  }

  @Test
  void ingestionGivesUpOnALockedCallInsteadOfWaitingForTheTransactionTimeout() throws Exception {
    List<Long> ids = insertCall("BOUNDED-B", "PSP-B");
    CountDownLatch locked = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    ExecutorService executor = Executors.newFixedThreadPool(2);
    try {
      Future<?> holder = executor.submit(() -> QuarkusTransaction.requiringNew().run(() -> {
        em.find(PrimitiveCallEntity.class, ids.get(0), LockModeType.PESSIMISTIC_WRITE);
        locked.countDown();
        awaitQuietly(release, 60);
      }));
      assertTrue(locked.await(10, TimeUnit.SECONDS));

      Future<ReIngestionService.Outcome> ingest = executor.submit(() -> ingestion.ingest(response("BOUNDED-B")));
      ExecutionException failure = assertThrows(ExecutionException.class, () -> ingest.get(25, TimeUnit.SECONDS),
          "each ingestion attempt must stop waiting after the lock timeout");
      assertTrue(TransactionRetry.isTransient(failure.getCause()), "a lock timeout is reported as transient");
      assertEquals(0L, count("SELECT COUNT(*) FROM observability.ingestion_inbox"
          + " WHERE unique_id = 'BOUNDED-RESP-BOUNDED-B'"), "the rolled back event leaves no inbox claim");

      release.countDown();
      holder.get(10, TimeUnit.SECONDS);
    } finally {
      release.countDown();
      executor.shutdownNow();
    }
  }

  @Test
  void theOverdueScanUsesAPartialIndexWithMillionsOfUnflaggedRows() {
    QuarkusTransaction.requiringNew().run(() -> {
      // Downtime backlog: response-only rows never become overdue but stay unflagged until the TTL.
      em.createNativeQuery("INSERT INTO observability.primitive_call (session_id, tipo_evento, response_at,"
              + " service_identifier, psp, canale, stazione, warned, created_at)"
              + " SELECT 'BOUNDED-R' || g, 'activatePaymentNotice', :t, :s, 'PSP', 'CH', 'ST', false, :t"
              + " FROM generate_series(1, 200000) g")
          .setParameter("t", T0).setParameter("s", SVC).executeUpdate();
      em.createNativeQuery("INSERT INTO observability.primitive_call (session_id, tipo_evento, request_at,"
              + " service_identifier, psp, canale, stazione, warned, created_at)"
              + " SELECT 'BOUNDED-Q' || g, 'activatePaymentNotice', :t, :s, 'PSP', 'CH', 'ST', g % 2 = 0, :t"
              + " FROM generate_series(1, 2000) g")
          .setParameter("t", T0).setParameter("s", SVC).executeUpdate();
    });
    QuarkusTransaction.requiringNew().run(() ->
        em.createNativeQuery("ANALYZE observability.primitive_call").executeUpdate());

    String plan = QuarkusTransaction.requiringNew().call(() -> {
      @SuppressWarnings("unchecked")
      List<Object> rows = em.createNativeQuery("EXPLAIN SELECT id FROM observability.primitive_call"
              + " WHERE warned = false AND request_at IS NOT NULL AND response_at IS NULL"
              + " AND request_at <= :c AND created_at <= :c ORDER BY id LIMIT 100 FOR UPDATE SKIP LOCKED")
          .setParameter("c", NOW).getResultList();
      return String.join("\n", rows.stream().map(String::valueOf).toList());
    });

    assertTrue(plan.contains("idx_primitive_call_overdue"), plan);
  }

  private static void awaitQuietly(CountDownLatch latch, int seconds) {
    try {
      latch.await(seconds, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private List<Long> insertCall(String session, String psp) {
    return QuarkusTransaction.requiringNew().call(() -> {
      PrimitiveCallEntity call = PrimitiveCallEntity.builder()
          .sessionId(session).tipoEvento("activatePaymentNotice").requestAt(T0)
          .serviceIdentifier(SVC).direction("UNKNOWN").psp(psp).canale("CH").stazione("ST")
          .paFiscalCode("77777777777").warned(false).createdAt(T0).build();
      em.persist(call);
      em.flush();
      return List.of(call.getId());
    });
  }

  private static ReMessage response(String session) {
    ReMessage message = new ReMessage();
    message.setCategoriaEvento("INTERFACCIA");
    message.setSottoTipoEvento("RESP");
    message.setEsito("INVIATA");
    message.setSessionId(session);
    message.setTipoEvento("activatePaymentNotice");
    message.setUniqueId("BOUNDED-RESP-" + session);
    message.setDataOraEvento("2024-06-15T08:00:05.000");
    message.setServiceIdentifier(SVC);
    return message;
  }

  private List<Long> insertOverdue(int n) {
    return insert(n, T0);
  }

  private void insertStale(int n) {
    insert(n, null);
  }

  private List<Long> insert(int n, Instant requestAt) {
    return QuarkusTransaction.requiringNew().call(() -> {
      List<Long> ids = new ArrayList<>();
      for (int i = 0; i < n; i++) {
        PrimitiveCallEntity call = PrimitiveCallEntity.builder()
            .sessionId("BOUNDED-" + i).tipoEvento("activatePaymentNotice").requestAt(requestAt)
            .responseAt(requestAt == null ? T0 : null)
            .serviceIdentifier(SVC).direction("UNKNOWN").psp("PSP").canale("CH").stazione("ST")
            .paFiscalCode("77777777777").warned(false).createdAt(T0).build();
        em.persist(call);
        em.flush();
        ids.add(call.getId());
      }
      return ids;
    });
  }

  /** Make deleting one specific row fail, to observe which earlier batches were committed. */
  private void installPoison(String table, String condition) {
    QuarkusTransaction.requiringNew().run(() -> {
      em.createNativeQuery("CREATE OR REPLACE FUNCTION observability.poison_delete() RETURNS trigger AS $$"
          + " BEGIN IF " + condition + " THEN RAISE EXCEPTION 'poisoned row'; END IF; RETURN OLD; END;"
          + " $$ LANGUAGE plpgsql").executeUpdate();
      em.createNativeQuery("CREATE TRIGGER poison_delete BEFORE DELETE ON observability." + table
          + " FOR EACH ROW EXECUTE FUNCTION observability.poison_delete()").executeUpdate();
    });
  }

  private long count(String sql) {
    return QuarkusTransaction.requiringNew().call(() ->
        ((Number) em.createNativeQuery(sql).getSingleResult()).longValue());
  }
}
