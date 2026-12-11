package it.gov.pagopa.nodetsworker.observability.sse;

import it.gov.pagopa.nodetsworker.datasource.ObservabilityDatasourceDisabled;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.scheduler.Scheduled;
import it.gov.pagopa.nodetsworker.observability.domain.DomainPayment;
import it.gov.pagopa.nodetsworker.observability.domain.PaymentStateCodec;
import it.gov.pagopa.nodetsworker.observability.domain.PrimitiveBucket;
import it.gov.pagopa.nodetsworker.observability.service.FreshnessService;
import it.gov.pagopa.nodetsworker.observability.repository.ProjectionRepository;
import it.gov.pagopa.nodetsworker.observability.repository.models.OutboxEntity;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * Drains the outbox and fans out SSE deltas. The outbox is written in the projection write transaction
 * by the Event Hubs consumer (a separate component, out of scope here); this publisher is the delivery
 * half that the contract's SSE semantics require. A batch of pending rows is coalesced into a single
 * publication per the contract ("un solo delta aggregato per scope"). Each row carries the state of its
 * payment before and after the change, so no projection snapshot is kept in memory: aggregate deltas are
 * derived from the changed payments alone, for windows of any width.
 */
@ApplicationScoped
public class OutboxPublisher {

  private static final Logger LOG = Logger.getLogger(OutboxPublisher.class);
  static final int DEFAULT_BATCH_SIZE = 200;

  /** Upper bound of outbox rows drained per tick. */
  @ConfigProperty(name = "observability.outbox.batch-size", defaultValue = "200")
  int batchSize = DEFAULT_BATCH_SIZE;

  @Inject
  ProjectionRepository repository;

  @Inject
  SseHub hub;

  @Inject
  FreshnessService freshnessService;

  @Inject
  ObjectMapper objectMapper;

  @Scheduled(every = "1s", concurrentExecution = Scheduled.ConcurrentExecution.SKIP,
      skipExecutionIf = ObservabilityDatasourceDisabled.class)
  void drain() {
    try {
      poll();
    } catch (RuntimeException e) {
      LOG.debug("Outbox drain skipped", e);
    }
  }

  void poll() {
    List<OutboxEntity> rows = repository.unpublishedOutbox(batchSize);
    if (!rows.isEmpty()) {
      publish(rows);
    }
  }

  /**
   * Coalesce a batch into one publication. Rows are in {@code sequence_no} order, which for a single
   * payment is its write order (the writer holds the payment lock), so the before of the first row and
   * the after of the last row of each payment bracket the whole batch for that payment.
   */
  private void publish(List<OutboxEntity> rows) {
    List<HistoryEntry.PaymentChange> paymentChanges = new ArrayList<>();
    List<PrimitiveBucket> primitiveChanges = new ArrayList<>();
    Map<String, DomainPayment> before = new LinkedHashMap<>();
    Map<String, DomainPayment> after = new LinkedHashMap<>();
    Set<String> legacy = new HashSet<>();
    long maxSequence = 0;
    long revision = 0;
    for (OutboxEntity row : rows) {
      maxSequence = Math.max(maxSequence, row.getSequenceNo());
      revision = Math.max(revision, row.getAggregateRevision());
      if (row.getPrimitiveChanges() != null) {
        primitiveChanges.addAll(PrimitiveBucket.fromMaps(parseList(row.getPrimitiveChanges())));
      }
      if (row.getPaFiscalCode() == null) {
        continue;
      }
      String key = row.getPaFiscalCode() + "/" + row.getNoticeNumber();
      if (row.getPaymentStateFormat() == null) {
        // Written before the payment states existed: no aggregate delta can be derived for this payment.
        legacy.add(key);
      } else {
        if (!before.containsKey(key)) {
          before.put(key, PaymentStateCodec.decode(row.getPaymentBefore()));
        }
        after.put(key, PaymentStateCodec.decode(row.getPaymentAfter()));
      }
      if (row.getPaymentChanges() != null) {
        paymentChanges.add(new HistoryEntry.PaymentChange(
            row.getPaFiscalCode(), row.getNoticeNumber(),
            row.getPaymentRevision() == null ? revision : row.getPaymentRevision(),
            parse(row.getPaymentChanges()), row.isSuppressPayment()));
      }
    }
    before.keySet().removeAll(legacy);
    after.keySet().removeAll(legacy);

    HistoryEntry entry = new HistoryEntry(maxSequence, revision, Instant.now(), present(before),
        present(after), paymentChanges, freshnessService.current(), primitiveChanges);
    synchronized (hub) {
      hub.publish(entry);
      if (!legacy.isEmpty()) {
        // The aggregates of open windows are missing these changes: make every aggregate client resync.
        LOG.infof("SSE aggregate resync: %d payment(s) changed by pre-migration outbox rows", legacy.size());
        hub.expireReplay();
        hub.closeAggregateStreams();
      } else if (paymentChanges.stream().anyMatch(change ->
          Boolean.TRUE.equals(change.changes().get("deleted"))
              || hasRemovals(change.changes(), "removedAttemptIds")
              || hasRemovals(change.changes(), "removedRecipientIds"))) {
        hub.expireReplay();
      }
    }

    repository.markPublished(rows.stream().map(OutboxEntity::getId).toList(), Instant.now());
  }

  private static List<DomainPayment> present(Map<String, DomainPayment> states) {
    List<DomainPayment> out = new ArrayList<>(states.size());
    for (DomainPayment p : states.values()) {
      if (p != null) {
        out.add(p);
      }
    }
    return out;
  }

  private static boolean hasRemovals(Map<String, Object> changes, String key) {
    return changes.get(key) instanceof List<?> ids && !ids.isEmpty();
  }

  private List<Map<String, Object>> parseList(String json) {
    try {
      return objectMapper.readValue(json, new TypeReference<List<Map<String, Object>>>() {});
    } catch (Exception e) {
      throw new IllegalStateException("Invalid outbox primitive changes JSON", e);
    }
  }

  private Map<String, Object> parse(String json) {
    try {
      return objectMapper.readValue(json, new TypeReference<Map<String, Object>>() {});
    } catch (Exception e) {
      throw new IllegalStateException("Invalid outbox payment changes JSON", e);
    }
  }
}
