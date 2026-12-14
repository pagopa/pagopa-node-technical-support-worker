package it.gov.pagopa.nodetsworker.observability.ingestion;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.hibernate.orm.PersistenceUnit;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import it.gov.pagopa.nodetsworker.observability.repository.OutboxSequencer;
import it.gov.pagopa.nodetsworker.observability.repository.models.OutboxEntity;
import it.gov.pagopa.nodetsworker.observability.repository.models.PaymentEntity;
import it.gov.pagopa.nodetsworker.utils.profiles.ObservabilityPostgresProfile;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.IntFunction;
import java.util.stream.LongStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

/**
 * Concurrent ingestion on a real PostgreSQL: no global writer lock, per-payment order and atomicity,
 * inbox deduplication of concurrent redeliveries and an outbox sequence assigned in commit order.
 */
@QuarkusTest
@TestProfile(ObservabilityPostgresProfile.class)
@EnabledIf(value = "dockerAvailable", disabledReason = "Requires Docker for the PostgreSQL Testcontainer")
class ConcurrentIngestionPostgresTest {

  static boolean dockerAvailable() {
    return org.testcontainers.DockerClientFactory.instance().isDockerAvailable();
  }

  private static final String PA = "90000000077";
  private static final Instant AT = Instant.parse("2024-06-15T08:00:00Z");
  private static final int WORKERS = 8;

  @Inject
  ReIngestionService service;

  @Inject
  IngestionProjectionWriter writer;

  @Inject
  OutboxSequencer sequencer;

  @Inject
  @PersistenceUnit("observability")
  EntityManager em;

  @Test
  void concurrentRedeliveriesOfTheSameEventApplyOnce() throws Exception {
    String notice = "770000000000000001";
    List<ReIngestionService.Outcome> outcomes = concurrently(WORKERS,
        i -> () -> service.ingest(position(notice, "PAYING", "DUP-1", "2024-06-15T10:00:00.000")));

    assertEquals(1, outcomes.stream().filter(ReIngestionService.Outcome.APPLIED::equals).count());
    assertEquals(WORKERS - 1, outcomes.stream().filter(ReIngestionService.Outcome.NOOP::equals).count());
    assertEquals(1L, count("SELECT COUNT(i) FROM InboxEntity i WHERE i.uniqueId = 'DUP-1'"));
    assertEquals(1, outbox(notice).size());
    assertEquals(1, payment(notice).getTimeline().size());
  }

  @Test
  void concurrentEventsForTheSamePaymentKeepContiguousRevisionsInSequenceOrder() throws Exception {
    String notice = "770000000000000002";
    List<ReIngestionService.Outcome> outcomes = concurrently(WORKERS,
        i -> () -> service.ingest(payment(notice, "TKN-SAME-" + i, "PAYING", "SAME-" + i,
            "2024-06-15T10:00:0" + i + ".000")));

    assertTrue(outcomes.stream().allMatch(ReIngestionService.Outcome.APPLIED::equals), outcomes.toString());
    assertEquals(WORKERS, payment(notice).getProjectionRevision());
    assertEquals(WORKERS, payment(notice).getAttempts().size());

    sequencer.sequencePending();
    List<OutboxEntity> rows = outbox(notice);
    assertEquals(WORKERS, rows.size());
    assertEquals(LongStream.rangeClosed(1, WORKERS).boxed().toList(),
        rows.stream().map(OutboxEntity::getPaymentRevision).toList(),
        "sequence order must follow the per-payment revision order");
  }

  @Test
  void aWriterHoldingOnePaymentDoesNotBlockAnotherPayment() throws Exception {
    String held = "770000000000000003";
    String other = "770000000000000004";
    CountDownLatch locked = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    ExecutorService executor = Executors.newFixedThreadPool(2);
    try {
      Future<Boolean> holder = executor.submit(() -> QuarkusTransaction.requiringNew().call(() -> {
        boolean changed = writer.reconcileLogical(PA, held, "PAYING", AT);
        locked.countDown();
        assertTrue(release.await(30, TimeUnit.SECONDS));
        return changed;
      }));
      assertTrue(locked.await(10, TimeUnit.SECONDS));

      Future<ReIngestionService.Outcome> independent = executor.submit(
          () -> service.ingest(position(other, "PAYING", "INDEP-1", "2024-06-15T10:00:00.000")));
      assertEquals(ReIngestionService.Outcome.APPLIED, independent.get(5, TimeUnit.SECONDS),
          "a different payment must not wait for the held transaction");

      release.countDown();
      assertTrue(holder.get(10, TimeUnit.SECONDS));
      assertEquals(1, outbox(held).size());
      assertEquals(1, outbox(other).size());
    } finally {
      release.countDown();
      executor.shutdownNow();
    }
  }

  @Test
  void outboxRowsAreSequencedInCommitOrderSoReplayNeverSkipsALateCommit() throws Exception {
    String late = "770000000000000005";
    String early = "770000000000000006";
    CountDownLatch written = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    ExecutorService executor = Executors.newSingleThreadExecutor();
    try {
      // The first transaction inserts its outbox row (lower id) but commits last.
      Future<Boolean> holder = executor.submit(() -> QuarkusTransaction.requiringNew().call(() -> {
        boolean changed = writer.reconcileLogical(PA, late, "PAYING", AT);
        em.flush();
        written.countDown();
        assertTrue(release.await(30, TimeUnit.SECONDS));
        return changed;
      }));
      assertTrue(written.await(10, TimeUnit.SECONDS));
      assertTrue(writer.reconcileLogical(PA, early, "PAYING", AT));
      sequencer.sequencePending();
      OutboxEntity earlyRow = outbox(early).get(0);
      assertNotNull(earlyRow.getSequenceNo());
      assertTrue(outbox(late).isEmpty(), "an uncommitted row is not visible to the sequencer");

      release.countDown();
      assertTrue(holder.get(10, TimeUnit.SECONDS));
      sequencer.sequencePending();
      OutboxEntity lateRow = outbox(late).get(0);
      assertTrue(lateRow.getId() < earlyRow.getId(), "the late commit allocated the lower id");
      assertNotNull(lateRow.getSequenceNo());
      assertTrue(lateRow.getSequenceNo() > earlyRow.getSequenceNo(),
          "a replay cursor at the early row must still deliver the late commit");
      assertSequencesContiguous();
    } finally {
      release.countDown();
      executor.shutdownNow();
    }
  }

  @Test
  void concurrentPrimitiveLegsNeverLoseCounterUpdates() throws Exception {
    String svc = "SVC_CONC";
    List<ReIngestionService.Outcome> outcomes = concurrently(WORKERS * 2, i -> () -> {
      String session = "CONC-S" + (i / 2);
      return service.ingest(i % 2 == 0
          ? leg("REQ", session, "CONC-REQ-" + i, "10:00:00.000", svc)
          : leg("RESP", session, "CONC-RESP-" + i, "10:00:01.000", svc));
    });

    assertTrue(outcomes.stream().allMatch(ReIngestionService.Outcome.APPLIED::equals), outcomes.toString());
    assertEquals(WORKERS, count("SELECT COALESCE(SUM(c.requests), 0) FROM PrimitiveCountEntity c "
        + "WHERE c.serviceIdentifier = '" + svc + "'"));
    assertEquals(WORKERS, count("SELECT COALESCE(SUM(c.responses), 0) FROM PrimitiveCountEntity c "
        + "WHERE c.serviceIdentifier = '" + svc + "'"));
    assertEquals(0L, count("SELECT COUNT(c) FROM PrimitiveCallEntity c WHERE c.sessionId LIKE 'CONC-S%'"));
  }

  private void assertSequencesContiguous() {
    QuarkusTransaction.requiringNew().run(() -> {
      Object[] stats = em.createQuery("SELECT MIN(o.sequenceNo), MAX(o.sequenceNo), COUNT(o.sequenceNo) "
          + "FROM OutboxEntity o", Object[].class).getSingleResult();
      long min = (Long) stats[0];
      long max = (Long) stats[1];
      assertEquals(max - min + 1, (Long) stats[2], "assigned sequence numbers must have no holes");
    });
  }

  private <T> List<T> concurrently(int workers, IntFunction<Callable<T>> task) throws Exception {
    CyclicBarrier start = new CyclicBarrier(workers);
    ExecutorService executor = Executors.newFixedThreadPool(workers);
    try {
      List<Future<T>> futures = new ArrayList<>();
      for (int i = 0; i < workers; i++) {
        Callable<T> work = task.apply(i);
        futures.add(executor.submit(() -> {
          start.await(10, TimeUnit.SECONDS);
          return work.call();
        }));
      }
      List<T> results = new ArrayList<>();
      for (Future<T> future : futures) {
        results.add(future.get(60, TimeUnit.SECONDS));
      }
      return results;
    } finally {
      executor.shutdownNow();
    }
  }

  private long count(String jpql) {
    return QuarkusTransaction.requiringNew().call(() ->
        ((Number) em.createQuery(jpql).getSingleResult()).longValue());
  }

  private List<OutboxEntity> outbox(String notice) {
    return QuarkusTransaction.requiringNew().call(() -> em.createQuery(
            "SELECT o FROM OutboxEntity o WHERE o.paFiscalCode = :pa AND o.noticeNumber = :notice "
                + "ORDER BY o.sequenceNo NULLS LAST, o.id", OutboxEntity.class)
        .setParameter("pa", PA).setParameter("notice", notice).getResultList());
  }

  private PaymentEntity payment(String notice) {
    return QuarkusTransaction.requiringNew().call(() -> {
      PaymentEntity payment = em.createQuery(
              "SELECT p FROM PaymentEntity p WHERE p.paFiscalCode = :pa AND p.noticeNumber = :notice",
              PaymentEntity.class)
          .setParameter("pa", PA).setParameter("notice", notice).getSingleResult();
      payment.getTimeline().size();
      payment.getAttempts().size();
      return payment;
    });
  }

  private static ReMessage position(String notice, String bareState, String uniqueId, String dataOra) {
    ReMessage m = new ReMessage();
    m.setEsito("CAMBIO_STATO");
    m.setStatus("position_" + bareState);
    m.setIdDominio(PA);
    m.setNoticeNumber(notice);
    m.setUniqueId(uniqueId);
    m.setDataOraEvento(dataOra);
    return m;
  }

  private static ReMessage payment(String notice, String token, String bareState, String uniqueId,
      String dataOra) {
    ReMessage m = position(notice, bareState, uniqueId, dataOra);
    m.setStatus("payment_" + bareState);
    m.setPaymentToken(token);
    m.setServiceIdentifier("SVC_A");
    return m;
  }

  private static ReMessage leg(String subType, String session, String uniqueId, String time, String svc) {
    ReMessage m = new ReMessage();
    m.setCategoriaEvento("INTERFACCIA");
    m.setSottoTipoEvento(subType);
    m.setEsito("RICEVUTA");
    m.setSessionId(session);
    m.setTipoEvento("activatePaymentNotice");
    m.setUniqueId(uniqueId);
    m.setDataOraEvento("2024-06-15T" + time);
    m.setServiceIdentifier(svc);
    m.setPsp("PSP1");
    return m;
  }
}
