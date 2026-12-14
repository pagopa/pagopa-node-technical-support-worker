package it.gov.pagopa.nodetsworker.observability.repository;

import io.quarkus.hibernate.orm.PersistenceUnit;
import io.quarkus.narayana.jta.QuarkusTransaction;
import it.gov.pagopa.nodetsworker.observability.repository.models.OutboxEntity;
import it.gov.pagopa.nodetsworker.observability.repository.models.ProjectionMetaEntity;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.hibernate.LockOptions;

/**
 * Assigns the global outbox sequence number and aggregate revision in commit order.
 *
 * <p>Projection writers run concurrently (one payment row lock each) and insert their outbox row with
 * no sequence. Allocating the sequence inside those transactions would not follow commit order: a
 * replay cursor could pass a sequence whose transaction commits later and skip it forever. Here only
 * committed rows are visible, the {@code projection_meta} lock serializes the assignment, and rows are
 * taken in id order. Changes of the same payment are serialized by its row lock, so the later one has a
 * higher id and commits after the earlier one: they are always sequenced in their write order.
 *
 * <p>The backlog is sequenced in bounded chunks, each in its own transaction, so no transaction gets
 * near the JTA timeout and progress survives a failure. A caller that finds the {@code projection_meta}
 * lock taken (another sequencer, or any other holder) returns immediately instead of queueing on it.
 * Only the scheduled outbox publisher sequences: request paths just read {@code projection_meta}.
 */
@ApplicationScoped
public class OutboxSequencer {

  private static final String SEQUENCE_CHUNK_SQL = """
      WITH meta AS (
          SELECT last_sequence, aggregate_revision FROM {h-schema}projection_meta WHERE id = 1
      ), batch AS (
          SELECT id, row_number() OVER (ORDER BY id) AS rn
          FROM (SELECT id FROM {h-schema}outbox_event
                WHERE sequence_no IS NULL ORDER BY id LIMIT :limit) pending
      ), assigned AS (
          UPDATE {h-schema}outbox_event o
          SET sequence_no = meta.last_sequence + batch.rn,
              aggregate_revision = meta.aggregate_revision + batch.rn
          FROM batch, meta
          WHERE o.id = batch.id
          RETURNING o.created_at
      ), totals AS (
          SELECT count(*) AS assigned, max(created_at) AS newest FROM assigned
      )
      UPDATE {h-schema}projection_meta m
      SET last_sequence = m.last_sequence + totals.assigned,
          aggregate_revision = m.aggregate_revision + totals.assigned,
          last_processed_at = GREATEST(m.last_processed_at, totals.newest)
      FROM totals
      WHERE m.id = 1 AND totals.assigned > 0
      RETURNING totals.assigned
      """;

  @Inject
  @PersistenceUnit("observability")
  EntityManager em;

  /** Maximum rows sequenced (and committed) per transaction. */
  @ConfigProperty(name = "observability.outbox.sequencer.chunk-size", defaultValue = "5000")
  int chunkSize = 5000;

  /** Once spent, {@link #sequencePending()} stops after the current chunk; the next call resumes. */
  @ConfigProperty(name = "observability.outbox.sequencer.time-budget", defaultValue = "10s")
  Duration timeBudget = Duration.ofSeconds(10);

  @ConfigProperty(name = "quarkus.datasource.observability.db-kind", defaultValue = "postgresql")
  String dbKind = "postgresql";

  /** {@code SET LOCAL lock_timeout} of each chunk. */
  @ConfigProperty(name = "observability.jobs.lock-timeout", defaultValue = "5s")
  Duration jobLockTimeout = Duration.ofSeconds(5);

  /** {@code SET LOCAL statement_timeout} of each chunk, below the JTA timeout. */
  @ConfigProperty(name = "observability.jobs.statement-timeout", defaultValue = "20s")
  Duration jobStatementTimeout = Duration.ofSeconds(20);

  /**
   * Sequence the committed backlog chunk by chunk, until it is drained, the {@code projection_meta}
   * lock is busy or the time budget is spent. Each chunk commits on its own (it joins the caller's
   * transaction only when one is active).
   *
   * @return the number of rows sequenced
   */
  public int sequencePending() {
    long deadline = System.nanoTime() + timeBudget.toNanos();
    int total = 0;
    while (true) {
      int assigned = sequenceChunk(chunkSize);
      total += assigned;
      if (assigned < chunkSize || System.nanoTime() - deadline >= 0) {
        return total;
      }
    }
  }

  /**
   * Sequence at most {@code limit} committed rows in id order, in one transaction.
   *
   * @return the number of rows sequenced; 0 when nothing is pending or the meta lock is busy
   */
  public int sequenceChunk(int limit) {
    return QuarkusTransaction.joiningExisting().call(() -> {
      if (isPostgres()) {
        LocalTimeouts.apply(em, jobLockTimeout, jobStatementTimeout);
      }
      ProjectionMetaEntity meta = tryLockMeta();
      if (meta == null) {
        return 0;
      }
      if (!isPostgres()) {
        return sequenceRowByRow(meta, limit);
      }
      int assigned = sequenceSetBased(limit);
      if (assigned > 0) {
        em.refresh(meta);
      }
      return assigned;
    });
  }

  private int sequenceSetBased(int limit) {
    em.flush();
    List<?> result = em.createNativeQuery(SEQUENCE_CHUNK_SQL)
        .setParameter("limit", limit)
        .getResultList();
    return result.isEmpty() ? 0 : ((Number) result.get(0)).intValue();
  }

  /** Portable fallback (H2 test profiles): same semantics, one ORM update per row. */
  private int sequenceRowByRow(ProjectionMetaEntity meta, int limit) {
    List<OutboxEntity> rows = em.createQuery(
            "SELECT o FROM OutboxEntity o WHERE o.sequenceNo IS NULL ORDER BY o.id", OutboxEntity.class)
        .setMaxResults(limit)
        .getResultList();
    Instant newest = null;
    for (OutboxEntity row : rows) {
      meta.setLastSequence(meta.getLastSequence() + 1);
      meta.setAggregateRevision(meta.getAggregateRevision() + 1);
      row.setSequenceNo(meta.getLastSequence());
      row.setAggregateRevision(meta.getAggregateRevision());
      if (newest == null || row.getCreatedAt().isAfter(newest)) {
        newest = row.getCreatedAt();
      }
    }
    if (newest != null && (meta.getLastProcessedAt() == null || newest.isAfter(meta.getLastProcessedAt()))) {
      meta.setLastProcessedAt(newest);
    }
    em.flush();
    return rows.size();
  }

  /** The locked meta row, or {@code null} when another transaction holds its lock. */
  private ProjectionMetaEntity tryLockMeta() {
    ProjectionMetaEntity meta = em.find(ProjectionMetaEntity.class, 1, LockModeType.PESSIMISTIC_WRITE,
        Map.of("jakarta.persistence.lock.timeout", LockOptions.SKIP_LOCKED));
    if (meta != null) {
      return meta;
    }
    long existing = em.createQuery("SELECT COUNT(m) FROM ProjectionMetaEntity m WHERE m.id = 1", Long.class)
        .getSingleResult();
    if (existing > 0) {
      return null;
    }
    meta = ProjectionMetaEntity.builder()
        .id(1).aggregateRevision(1).lastSequence(0)
        .freshnessStatus("CURRENT").freshnessLagSeconds(0).freshnessGapsDetected(false)
        .lastProcessedAt(Instant.now()).lastPublishedAt(Instant.now())
        .build();
    em.persist(meta);
    em.flush();
    return meta;
  }

  private boolean isPostgres() {
    return "postgresql".equalsIgnoreCase(dbKind);
  }
}
