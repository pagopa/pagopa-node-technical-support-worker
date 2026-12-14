package it.gov.pagopa.nodetsworker.observability.repository;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.hibernate.orm.PersistenceUnit;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import it.gov.pagopa.nodetsworker.observability.repository.models.OutboxEntity;
import it.gov.pagopa.nodetsworker.observability.repository.models.ProjectionMetaEntity;
import it.gov.pagopa.nodetsworker.utils.profiles.ObservabilityPostgresProfile;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.LongStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

/**
 * Outbox sequencing on a real PostgreSQL: bounded committed chunks, no sequencing on the request path
 * and no queueing behind the projection_meta lock. The profile sets a chunk size of 10.
 */
@QuarkusTest
@TestProfile(ObservabilityPostgresProfile.class)
@EnabledIf(value = "dockerAvailable", disabledReason = "Requires Docker for the PostgreSQL Testcontainer")
class OutboxSequencerPostgresTest {

  static boolean dockerAvailable() {
    return org.testcontainers.DockerClientFactory.instance().isDockerAvailable();
  }

  private static final Instant AT = Instant.parse("2024-06-15T08:00:00Z");

  @Inject
  OutboxSequencer sequencer;

  @Inject
  ProjectionRepository repository;

  @Inject
  @PersistenceUnit("observability")
  EntityManager em;

  @BeforeEach
  void drainExistingBacklog() {
    sequencer.sequencePending();
    assertEquals(0L, unsequencedCount());
  }

  @Test
  void aChunkAssignsAtMostTheLimitAndCommitsItsProgress() {
    ProjectionMetaEntity before = meta();
    List<Long> ids = insertUnsequenced(25);

    assertEquals(10, sequencer.sequenceChunk(10));
    assertEquals(15L, unsequencedCount(), "the first chunk is committed on its own");
    assertEquals(10, sequencer.sequenceChunk(10));
    assertEquals(5, sequencer.sequenceChunk(10));
    assertEquals(0, sequencer.sequenceChunk(10));

    assertContiguousFrom(before, ids);
  }

  @Test
  void sequencePendingDrainsABacklogLargerThanTheChunkSize() {
    ProjectionMetaEntity before = meta();
    Instant base = Collections.max(List.of(Instant.now(), before.getLastProcessedAt()))
        .plusSeconds(60).truncatedTo(ChronoUnit.MICROS);
    List<Long> ids = insertUnsequenced(37, base);

    assertEquals(37, sequencer.sequencePending());

    assertEquals(0L, unsequencedCount());
    assertContiguousFrom(before, ids);
    ProjectionMetaEntity after = meta();
    assertEquals(base.plusSeconds(36), after.getLastProcessedAt().truncatedTo(ChronoUnit.MICROS),
        "last_processed_at follows the newest sequenced row");
  }

  @Test
  void aggregateRevisionOnlyReadsTheMeta() {
    long revision = meta().getAggregateRevision();
    List<Long> ids = insertUnsequenced(3);

    assertEquals(revision, repository.aggregateRevision());

    assertEquals(3L, unsequencedCount(), "the request path must not sequence the backlog");
    assertNull(row(ids.get(0)).getSequenceNo());
  }

  @Test
  void aCallerThatCannotTakeTheMetaLockReturnsImmediately() throws Exception {
    insertUnsequenced(3);
    CountDownLatch locked = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    ExecutorService executor = Executors.newFixedThreadPool(2);
    try {
      Future<?> holder = executor.submit(() -> QuarkusTransaction.requiringNew().run(() -> {
        em.find(ProjectionMetaEntity.class, 1, LockModeType.PESSIMISTIC_WRITE);
        locked.countDown();
        try {
          assertTrue(release.await(30, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      }));
      assertTrue(locked.await(10, TimeUnit.SECONDS));

      Future<Integer> contender = executor.submit(() -> sequencer.sequencePending());
      assertEquals(0, contender.get(5, TimeUnit.SECONDS), "a busy meta lock must be skipped, not awaited");
      assertEquals(3L, unsequencedCount());

      release.countDown();
      holder.get(10, TimeUnit.SECONDS);
      assertEquals(3, sequencer.sequencePending());
    } finally {
      release.countDown();
      executor.shutdownNow();
    }
  }

  private void assertContiguousFrom(ProjectionMetaEntity before, List<Long> ids) {
    List<OutboxEntity> rows = new ArrayList<>();
    ids.forEach(id -> rows.add(row(id)));
    assertEquals(LongStream.rangeClosed(1, ids.size()).map(i -> before.getLastSequence() + i).boxed().toList(),
        rows.stream().map(OutboxEntity::getSequenceNo).toList(), "sequence follows id order, no holes");
    assertEquals(LongStream.rangeClosed(1, ids.size()).map(i -> before.getAggregateRevision() + i).boxed()
        .toList(), rows.stream().map(OutboxEntity::getAggregateRevision).toList());
    ProjectionMetaEntity after = meta();
    assertEquals(before.getLastSequence() + ids.size(), after.getLastSequence());
    assertEquals(before.getAggregateRevision() + ids.size(), after.getAggregateRevision());
  }

  private List<Long> insertUnsequenced(int count) {
    return insertUnsequenced(count, AT);
  }

  private List<Long> insertUnsequenced(int count, Instant base) {
    return QuarkusTransaction.requiringNew().call(() -> {
      List<Long> ids = new ArrayList<>();
      for (int i = 0; i < count; i++) {
        OutboxEntity row = OutboxEntity.builder().createdAt(base.plusSeconds(i)).build();
        em.persist(row);
        em.flush();
        ids.add(row.getId());
      }
      return ids;
    });
  }

  private long unsequencedCount() {
    return QuarkusTransaction.requiringNew().call(() -> em.createQuery(
        "SELECT COUNT(o) FROM OutboxEntity o WHERE o.sequenceNo IS NULL", Long.class).getSingleResult());
  }

  private OutboxEntity row(long id) {
    return QuarkusTransaction.requiringNew().call(() -> em.find(OutboxEntity.class, id));
  }

  private ProjectionMetaEntity meta() {
    return QuarkusTransaction.requiringNew().call(() -> em.find(ProjectionMetaEntity.class, 1));
  }
}
