package it.gov.pagopa.nodetsworker.observability.repository;

import io.quarkus.hibernate.orm.PersistenceUnit;
import it.gov.pagopa.nodetsworker.observability.repository.models.OutboxEntity;
import it.gov.pagopa.nodetsworker.observability.repository.models.ProjectionMetaEntity;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.transaction.Transactional;
import java.time.Instant;
import java.util.List;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * Assigns the global outbox sequence number and aggregate revision in commit order.
 *
 * <p>Projection writers run concurrently (one payment row lock each) and insert their outbox row with
 * no sequence. Allocating the sequence inside those transactions would not follow commit order: a
 * replay cursor could pass a sequence whose transaction commits later and skip it forever. Here only
 * committed rows are visible, the {@code projection_meta} lock serializes the assignment, and rows are
 * taken in id order. Changes of the same payment are serialized by its row lock, so the later one has a
 * higher id and commits after the earlier one: they are always sequenced in their write order.
 */
@ApplicationScoped
public class OutboxSequencer {

  @Inject
  @PersistenceUnit("observability")
  EntityManager em;

  /** Rows sequenced per statement; the whole backlog visible at the start is sequenced in one call. */
  @ConfigProperty(name = "observability.outbox.batch-size", defaultValue = "200")
  int batchSize = 200;

  /**
   * Sequence every outbox row committed so far.
   *
   * @return the number of rows sequenced
   */
  @Transactional
  public int sequencePending() {
    ProjectionMetaEntity meta = lockMeta();
    Long maxId = em.createQuery(
            "SELECT MAX(o.id) FROM OutboxEntity o WHERE o.sequenceNo IS NULL", Long.class)
        .getSingleResult();
    if (maxId == null) {
      return 0;
    }
    int assigned = 0;
    long afterId = 0;
    Instant lastCreatedAt = null;
    while (true) {
      List<OutboxEntity> page = em.createQuery(
              "SELECT o FROM OutboxEntity o WHERE o.sequenceNo IS NULL AND o.id > :after AND o.id <= :max"
                  + " ORDER BY o.id", OutboxEntity.class)
          .setParameter("after", afterId)
          .setParameter("max", maxId)
          .setMaxResults(batchSize)
          .getResultList();
      if (page.isEmpty()) {
        break;
      }
      for (OutboxEntity row : page) {
        meta.setLastSequence(meta.getLastSequence() + 1);
        meta.setAggregateRevision(meta.getAggregateRevision() + 1);
        row.setSequenceNo(meta.getLastSequence());
        row.setAggregateRevision(meta.getAggregateRevision());
        if (lastCreatedAt == null || row.getCreatedAt().isAfter(lastCreatedAt)) {
          lastCreatedAt = row.getCreatedAt();
        }
        afterId = row.getId();
      }
      assigned += page.size();
      em.flush();
      page.forEach(em::detach);
    }
    if (lastCreatedAt != null && (meta.getLastProcessedAt() == null
        || lastCreatedAt.isAfter(meta.getLastProcessedAt()))) {
      meta.setLastProcessedAt(lastCreatedAt);
    }
    return assigned;
  }

  private ProjectionMetaEntity lockMeta() {
    ProjectionMetaEntity meta = em.find(ProjectionMetaEntity.class, 1, LockModeType.PESSIMISTIC_WRITE);
    if (meta == null) {
      meta = ProjectionMetaEntity.builder()
          .id(1).aggregateRevision(1).lastSequence(0)
          .freshnessStatus("CURRENT").freshnessLagSeconds(0).freshnessGapsDetected(false)
          .lastProcessedAt(Instant.now()).lastPublishedAt(Instant.now())
          .build();
      em.persist(meta);
      em.flush();
    }
    return meta;
  }
}
