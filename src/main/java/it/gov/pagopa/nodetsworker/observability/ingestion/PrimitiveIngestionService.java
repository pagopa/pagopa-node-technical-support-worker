package it.gov.pagopa.nodetsworker.observability.ingestion;

import io.quarkus.hibernate.orm.PersistenceUnit;
import io.quarkus.narayana.jta.QuarkusTransaction;
import it.gov.pagopa.nodetsworker.observability.domain.PrimitiveBucket;
import it.gov.pagopa.nodetsworker.observability.domain.PrimitiveDirection;
import it.gov.pagopa.nodetsworker.observability.domain.PrimitiveLogic;
import it.gov.pagopa.nodetsworker.observability.ingestion.PrimitiveAdmission.Admitted;
import it.gov.pagopa.nodetsworker.observability.ingestion.PrimitiveAdmission.Kind;
import it.gov.pagopa.nodetsworker.observability.repository.models.PrimitiveCallEntity;
import it.gov.pagopa.nodetsworker.observability.repository.models.PrimitiveCountEntity;
import it.gov.pagopa.nodetsworker.observability.repository.models.PrimitiveWarningEntity;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import it.gov.pagopa.nodetsworker.observability.repository.LocalTimeouts;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.hibernate.LockOptions;
import org.hibernate.Session;
import org.jboss.logging.Logger;

/**
 * Counts primitive calls from the RE interface events (spec §3.3.2). A REQ and a RESP are paired by
 * ({@code sessionId}, {@code tipoEvento}) in the transient {@code primitive_call} table; only per-minute
 * counters survive in {@code primitive_count}. A call is a <b>warning</b>, exactly once, when its
 * response arrives more than the budget after the request, or when no response has arrived once the
 * budget has elapsed. The warning is attributed to the minute of the request, like the call itself,
 * and its request attributes are kept in {@code primitive_warning} for the detail list.
 *
 * <p>Ingestion writes run in the caller's transaction (the sweep commits its own bounded chunks) on the {@code observability} persistence unit and are
 * published as one aggregate-only outbox row, sequenced after commit. Existing {@code primitive_call}
 * rows are serialized by row locks; PostgreSQL creates missing call rows with {@code ON CONFLICT DO
 * NOTHING} and applies counter deltas with atomic upserts, so concurrent first observations do not use
 * unique-key errors as a synchronization mechanism.
 */
@ApplicationScoped
public class PrimitiveIngestionService {

  private static final Logger LOG = Logger.getLogger(PrimitiveIngestionService.class);

  private static final int DIMENSION_MAX = 64;

  /** Rows per upsert statement, well within the PostgreSQL bind-parameter limit. */
  private static final int UPSERT_BATCH = 1000;

  @Inject
  @PersistenceUnit("observability")
  EntityManager em;

  @Inject
  IngestionProjectionWriter writer;

  @ConfigProperty(name = "observability.primitives.response-budget-seconds", defaultValue = "10")
  long responseBudgetSeconds;

  @ConfigProperty(name = "observability.primitives.pending-ttl-seconds", defaultValue = "300")
  long pendingTtlSeconds;

  /** Upper bound of the rows flagged or deleted by one sweep transaction. */
  @ConfigProperty(name = "observability.primitives.sweep.chunk-size", defaultValue = "100")
  int sweepChunkSize = 100;

  /** Once spent, {@link #sweep(Instant)} stops after the current chunk; the next run resumes. */
  @ConfigProperty(name = "observability.primitives.sweep.time-budget", defaultValue = "10s")
  Duration sweepTimeBudget = Duration.ofSeconds(10);

  /** Wait for a counter row held by ingestion before a sweep chunk gives up (and its call locks). */
  @ConfigProperty(name = "observability.primitives.sweep.lock-timeout", defaultValue = "1s")
  Duration sweepLockTimeout = Duration.ofSeconds(1);

  /** Upper bound of each statement of a sweep chunk. */
  @ConfigProperty(name = "observability.primitives.sweep.statement-timeout", defaultValue = "10s")
  Duration sweepStatementTimeout = Duration.ofSeconds(10);

  /** JTA timeout of one sweep chunk, well below the 60 s default. */
  @ConfigProperty(name = "observability.primitives.sweep.transaction-timeout", defaultValue = "15s")
  Duration sweepTransactionTimeout = Duration.ofSeconds(15);

  @ConfigProperty(name = "quarkus.datasource.observability.db-kind", defaultValue = "postgresql")
  String observabilityDbKind;

  /** Dimension combination plus minute, the key of one counter row. */
  private record Key(Instant bucket, String service, String primitive, String direction, String psp,
      String canale, String stazione) {
  }

  /** Deterministic counter lock order, so two legs touching the same counters cannot deadlock. */
  private static final Comparator<Key> KEY_ORDER = Comparator.comparing(Key::bucket)
      .thenComparing(Key::service).thenComparing(Key::primitive).thenComparing(Key::direction)
      .thenComparing(Key::psp).thenComparing(Key::canale).thenComparing(Key::stazione);

  /**
   * Apply one admitted REQ/RESP at event time {@code at}. Returns {@code false} for a duplicate leg
   * (no change, nothing published).
   */
  public boolean apply(Admitted admitted, ReMessage msg, Instant at, Instant now) {
    PrimitiveCallEntity call = findOrCreate(admitted, msg, now);
    Map<Key, long[]> deltas = new TreeMap<>(KEY_ORDER);
    if (admitted.kind() == Kind.REQUEST) {
      if (call.getRequestAt() != null) {
        return false;
      }
      call.setRequestAt(at);
      call.setServiceIdentifier(dimension(msg.getServiceIdentifier()));
      call.setDirection(directionOf(msg));
      call.setPsp(dimension(msg.getPsp()));
      call.setCanale(dimension(msg.getCanale()));
      call.setStazione(dimension(msg.getStazione()));
      call.setPaFiscalCode(dimension(msg.getIdDominio()));
      add(deltas, call, 1, 0, 0);
      if (call.getResponseAt() != null) {
        settle(call, deltas);
      }
    } else {
      if (call.getResponseAt() != null) {
        return false;
      }
      call.setResponseAt(at);
      if (call.getRequestAt() != null) {
        settle(call, deltas);
      }
    }
    flush(deltas, now);
    return true;
  }

  /**
   * Flag the calls whose response is overdue and drop stale work rows. A request is overdue when its
   * request time and the time it was ingested are both older than the budget, so a request replayed
   * late still gets the budget to see its response.
   *
   * <p>The work is split into committed chunks of at most {@code sweep.chunk-size} rows (they join the
   * caller's transaction only when one is active) and stops once the time budget is spent; the next run
   * resumes. Rows locked by an ingestion transaction are skipped, never awaited. On PostgreSQL a chunk
   * also gives up, rolling back and releasing its call locks, when a counter row stays locked beyond
   * {@code sweep.lock-timeout}: ingestion waiting on those calls proceeds and the next run retries. Stale
   * rows are dropped only once every overdue call has been flagged, so a backlog never loses a warning.
   *
   * @return the number of calls newly flagged as warnings
   */
  public int sweep(Instant now) {
    long deadline = System.nanoTime() + sweepTimeBudget.toNanos();
    int flagged = 0;
    try {
      while (true) {
        int chunk = sweepChunk(now, sweepChunkSize);
        flagged += chunk;
        if (chunk < sweepChunkSize) {
          break;
        }
        if (System.nanoTime() - deadline >= 0) {
          return flagged;
        }
      }
      Instant stale = now.minus(Duration.ofSeconds(pendingTtlSeconds));
      int deleted;
      do {
        deleted = deleteStaleChunk(stale, sweepChunkSize);
      } while (deleted == sweepChunkSize && System.nanoTime() - deadline < 0);
    } catch (RuntimeException e) {
      if (!LocalTimeouts.isTimeout(e)) {
        throw e;
      }
      LOG.infof("Primitive sweep yielded to concurrent ingestion after %d flagged calls: %s", flagged, e);
    }
    return flagged;
  }

  /**
   * Flag at most {@code limit} overdue calls, in id order, in one transaction. Calls locked by a
   * concurrent ingestion are skipped and picked up by a later run.
   *
   * @return the number of calls flagged
   */
  public int sweepChunk(Instant now, int limit) {
    Instant cutoff = now.minusSeconds(responseBudgetSeconds);
    return QuarkusTransaction.joiningExisting().timeout(transactionTimeoutSeconds()).call(() -> {
      if (!isPostgres()) {
        return sweepChunkPortable(cutoff, limit, now);
      }
      LocalTimeouts.apply(em, sweepLockTimeout, sweepStatementTimeout);
      List<PrimitiveCallEntity> overdue = flagOverdue(cutoff, limit);
      Map<Key, long[]> deltas = new TreeMap<>(KEY_ORDER);
      for (PrimitiveCallEntity call : overdue) {
        add(deltas, call, 0, 0, 1);
      }
      flush(deltas, now);
      return overdue.size();
    });
  }

  private int sweepChunkPortable(Instant cutoff, int limit, Instant now) {
    List<PrimitiveCallEntity> overdue = em.createQuery(
            "SELECT c FROM PrimitiveCallEntity c WHERE c.warned = false AND c.requestAt IS NOT NULL"
                + " AND c.responseAt IS NULL AND c.requestAt <= :cutoff AND c.createdAt <= :cutoff"
                + " ORDER BY c.id",
            PrimitiveCallEntity.class)
        .setParameter("cutoff", cutoff)
        .setLockMode(LockModeType.PESSIMISTIC_WRITE)
        .setHint("jakarta.persistence.lock.timeout", LockOptions.SKIP_LOCKED)
        .setMaxResults(limit)
        .getResultList();
    Map<Key, long[]> deltas = new TreeMap<>(KEY_ORDER);
    for (PrimitiveCallEntity call : overdue) {
      call.setWarned(true);
      recordWarning(call);
      add(deltas, call, 0, 0, 1);
    }
    flush(deltas, now);
    return overdue.size();
  }

  /**
   * One statement claims the chunk ({@code SKIP LOCKED}, served by {@code idx_primitive_call_overdue}),
   * flags it and records its warnings, without loading entities into the persistence context. The
   * returned calls are detached copies carrying only the counter dimensions.
   */
  private List<PrimitiveCallEntity> flagOverdue(Instant cutoff, int limit) {
    return em.unwrap(Session.class).doReturningWork(connection -> {
      List<PrimitiveCallEntity> rows = new ArrayList<>();
      try (PreparedStatement statement = connection.prepareStatement("""
          WITH overdue AS (
              SELECT id FROM observability.primitive_call
              WHERE warned = false AND request_at IS NOT NULL AND response_at IS NULL
                AND request_at <= ? AND created_at <= ?
              ORDER BY id LIMIT ?
              FOR UPDATE SKIP LOCKED),
          flagged AS (
              UPDATE observability.primitive_call c SET warned = true
              FROM overdue o WHERE c.id = o.id
              RETURNING c.request_at, c.service_identifier, c.tipo_evento, c.direction, c.psp, c.canale,
                        c.stazione, c.pa_fiscal_code),
          warnings AS (
              INSERT INTO observability.primitive_warning
                  (called_at, service_identifier, primitive, psp, canale, pa_fiscal_code, stazione)
              SELECT request_at, service_identifier, tipo_evento, psp, canale, pa_fiscal_code, stazione
              FROM flagged)
          SELECT request_at, service_identifier, tipo_evento, direction, psp, canale, stazione FROM flagged
          """)) {
        statement.setObject(1, utc(cutoff));
        statement.setObject(2, utc(cutoff));
        statement.setInt(3, limit);
        try (ResultSet rs = statement.executeQuery()) {
          while (rs.next()) {
            rows.add(PrimitiveCallEntity.builder()
                .requestAt(rs.getObject(1, LocalDateTime.class).toInstant(ZoneOffset.UTC))
                .serviceIdentifier(rs.getString(2))
                .tipoEvento(rs.getString(3))
                .direction(rs.getString(4))
                .psp(rs.getString(5))
                .canale(rs.getString(6))
                .stazione(rs.getString(7))
                .build());
          }
        }
      }
      return rows;
    });
  }

  /** Delete at most {@code limit} stale work rows in one transaction, skipping rows locked by ingestion. */
  private int deleteStaleChunk(Instant stale, int limit) {
    return QuarkusTransaction.joiningExisting().timeout(transactionTimeoutSeconds()).call(() -> {
      if (!isPostgres()) {
        return em.createQuery("DELETE FROM PrimitiveCallEntity c WHERE c.createdAt <= :stale")
            .setParameter("stale", stale)
            .executeUpdate();
      }
      LocalTimeouts.apply(em, sweepLockTimeout, sweepStatementTimeout);
      return em.unwrap(Session.class).doReturningWork(connection -> {
        try (PreparedStatement statement = connection.prepareStatement("""
            DELETE FROM observability.primitive_call
            WHERE id IN (SELECT id FROM observability.primitive_call
                         WHERE created_at <= ? ORDER BY id LIMIT ?
                         FOR UPDATE SKIP LOCKED)
            """)) {
          statement.setObject(1, utc(stale));
          statement.setInt(2, limit);
          return statement.executeUpdate();
        }
      });
    });
  }

  private int transactionTimeoutSeconds() {
    return (int) Math.max(1, sweepTransactionTimeout.toSeconds());
  }

  private void settle(PrimitiveCallEntity call, Map<Key, long[]> deltas) {
    long latencyMs = Duration.between(call.getRequestAt(), call.getResponseAt()).toMillis();
    boolean late = !call.isWarned() && latencyMs > responseBudgetSeconds * 1000L;
    add(deltas, call, 0, 1, late ? 1 : 0);
    if (late) {
      recordWarning(call);
    }
    em.remove(call);
  }

  /** Keep the request attributes of a call counted as a warning, for the detail list (spec §3.3.2). */
  private void recordWarning(PrimitiveCallEntity call) {
    em.persist(PrimitiveWarningEntity.builder()
        .calledAt(call.getRequestAt())
        .serviceIdentifier(call.getServiceIdentifier())
        .primitive(call.getTipoEvento())
        .psp(call.getPsp())
        .canale(call.getCanale())
        .paFiscalCode(call.getPaFiscalCode())
        .stazione(call.getStazione())
        .build());
  }

  private PrimitiveCallEntity newCall(Admitted admitted, ReMessage msg, Instant now) {
    PrimitiveCallEntity call = PrimitiveCallEntity.builder()
        .sessionId(admitted.sessionId())
        .tipoEvento(admitted.tipoEvento())
        .serviceIdentifier(dimension(msg.getServiceIdentifier()))
        .direction(directionOf(msg))
        .psp(dimension(msg.getPsp()))
        .canale(dimension(msg.getCanale()))
        .stazione(dimension(msg.getStazione()))
        .paFiscalCode(dimension(msg.getIdDominio()))
        .warned(false)
        .createdAt(now)
        .build();
    em.persist(call);
    return call;
  }

  private PrimitiveCallEntity findOrCreate(Admitted admitted, ReMessage msg, Instant now) {
    PrimitiveCallEntity call = find(admitted.sessionId(), admitted.tipoEvento());
    if (call != null) {
      return call;
    }
    if (!isPostgres()) {
      return newCall(admitted, msg, now);
    }

    em.createNativeQuery("""
        INSERT INTO observability.primitive_call
            (session_id, tipo_evento, service_identifier, direction, psp, canale, stazione,
             pa_fiscal_code, warned, created_at)
        VALUES
            (:sessionId, :tipoEvento, :serviceIdentifier, :direction, :psp, :canale, :stazione,
             :paFiscalCode, false, :createdAt)
        ON CONFLICT ON CONSTRAINT uk_primitive_call DO NOTHING
        """)
        .setParameter("sessionId", admitted.sessionId())
        .setParameter("tipoEvento", admitted.tipoEvento())
        .setParameter("serviceIdentifier", dimension(msg.getServiceIdentifier()))
        .setParameter("direction", directionOf(msg))
        .setParameter("psp", dimension(msg.getPsp()))
        .setParameter("canale", dimension(msg.getCanale()))
        .setParameter("stazione", dimension(msg.getStazione()))
        .setParameter("paFiscalCode", dimension(msg.getIdDominio()))
        .setParameter("createdAt", now)
        .executeUpdate();

    call = find(admitted.sessionId(), admitted.tipoEvento());
    if (call == null) {
      throw new IllegalStateException("Primitive call was not available after insert-or-conflict");
    }
    return call;
  }

  private PrimitiveCallEntity find(String sessionId, String tipoEvento) {
    List<PrimitiveCallEntity> rows = em.createQuery(
            "SELECT c FROM PrimitiveCallEntity c WHERE c.sessionId = :s AND c.tipoEvento = :t",
            PrimitiveCallEntity.class)
        .setParameter("s", sessionId)
        .setParameter("t", tipoEvento)
        .setLockMode(LockModeType.PESSIMISTIC_WRITE)
        .getResultList();
    return rows.isEmpty() ? null : rows.get(0);
  }

  private static void add(Map<Key, long[]> deltas, PrimitiveCallEntity call, long requests, long responses,
      long warnings) {
    Key key = new Key(PrimitiveLogic.bucketOf(call.getRequestAt()), call.getServiceIdentifier(),
        call.getTipoEvento(), call.getDirection(), call.getPsp(), call.getCanale(), call.getStazione());
    long[] sum = deltas.computeIfAbsent(key, k -> new long[3]);
    sum[0] += requests;
    sum[1] += responses;
    sum[2] += warnings;
  }

  /** Apply each counter delta under a row lock or atomic upsert, then publish one outbox row. */
  private void flush(Map<Key, long[]> deltas, Instant now) {
    List<PrimitiveBucket> changes = new ArrayList<>();
    List<Map.Entry<Key, long[]>> upserts = new ArrayList<>();
    for (Map.Entry<Key, long[]> e : deltas.entrySet()) {
      Key k = e.getKey();
      long[] d = e.getValue();
      if (d[0] == 0 && d[1] == 0 && d[2] == 0) {
        continue;
      }
      if (isPostgres()) {
        upserts.add(e);
      } else {
        List<PrimitiveCountEntity> rows = em.createQuery(
                "SELECT c FROM PrimitiveCountEntity c WHERE c.bucketStart = :b AND c.serviceIdentifier = :s"
                    + " AND c.primitive = :r AND c.direction = :d AND c.psp = :p AND c.canale = :c AND c.stazione = :z",
                PrimitiveCountEntity.class)
            .setParameter("b", k.bucket()).setParameter("s", k.service()).setParameter("r", k.primitive())
            .setParameter("d", k.direction()).setParameter("p", k.psp()).setParameter("c", k.canale())
            .setParameter("z", k.stazione())
            .setLockMode(LockModeType.PESSIMISTIC_WRITE)
            .getResultList();
        PrimitiveCountEntity row = rows.isEmpty()
            ? PrimitiveCountEntity.builder().bucketStart(k.bucket()).serviceIdentifier(k.service())
                .primitive(k.primitive()).direction(k.direction()).psp(k.psp()).canale(k.canale())
                .stazione(k.stazione()).build()
            : rows.get(0);
        row.setRequests(row.getRequests() + d[0]);
        row.setResponses(row.getResponses() + d[1]);
        row.setWarnings(row.getWarnings() + d[2]);
        if (rows.isEmpty()) {
          em.persist(row);
        }
      }
      changes.add(new PrimitiveBucket(k.bucket(), nullable(k.service()), k.primitive(), nullable(k.psp()),
          nullable(k.canale()), nullable(k.stazione()), d[0], d[1], d[2], PrimitiveDirection.parse(k.direction())));
    }
    upsertCounters(upserts);
    writer.recordPrimitiveChanges(changes, now);
  }

  /**
   * One multi-row atomic upsert in {@link #KEY_ORDER} (PostgreSQL locks the rows in VALUES order, the
   * same order every writer uses). It runs on the transaction's JDBC connection: it touches only
   * {@code primitive_count}, which no entity change maps to, so neither an auto-flush of the persistence
   * context nor Hibernate's bulk-operation cache invalidation is needed.
   */
  private void upsertCounters(List<Map.Entry<Key, long[]>> all) {
    for (int from = 0; from < all.size(); from += UPSERT_BATCH) {
      upsertBatch(all.subList(from, Math.min(all.size(), from + UPSERT_BATCH)));
    }
  }

  private void upsertBatch(List<Map.Entry<Key, long[]>> upserts) {
    StringBuilder sql = new StringBuilder("""
        INSERT INTO observability.primitive_count AS current
            (bucket_start, service_identifier, primitive, direction, psp, canale, stazione,
             requests, responses, warnings)
        VALUES
        """);
    for (int i = 0; i < upserts.size(); i++) {
      sql.append(i == 0 ? "" : ",").append("(?, ?, ?, ?, ?, ?, ?, ?, ?, ?)");
    }
    sql.append("""

        ON CONFLICT ON CONSTRAINT uk_primitive_count
        DO UPDATE SET
            requests = current.requests + EXCLUDED.requests,
            responses = current.responses + EXCLUDED.responses,
            warnings = current.warnings + EXCLUDED.warnings
        """);
    em.unwrap(Session.class).doWork(connection -> {
      try (PreparedStatement statement = connection.prepareStatement(sql.toString())) {
        int p = 1;
        for (Map.Entry<Key, long[]> e : upserts) {
          Key key = e.getKey();
          long[] delta = e.getValue();
          statement.setObject(p++, utc(key.bucket()));
          statement.setString(p++, key.service());
          statement.setString(p++, key.primitive());
          statement.setString(p++, key.direction());
          statement.setString(p++, key.psp());
          statement.setString(p++, key.canale());
          statement.setString(p++, key.stazione());
          statement.setLong(p++, delta[0]);
          statement.setLong(p++, delta[1]);
          statement.setLong(p++, delta[2]);
        }
        statement.executeUpdate();
      }
    });
  }

  /** {@code timestamp} columns hold UTC wall-clock time, as Hibernate writes an {@link Instant}. */
  private static LocalDateTime utc(Instant instant) {
    return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
  }

  private boolean isPostgres() {
    return "postgresql".equalsIgnoreCase(observabilityDbKind);
  }

  /** Direction from the RE parties of the event; a request, which is authoritative, replaces one set by a response. */
  private static String directionOf(ReMessage msg) {
    return PrimitiveDirection.of(msg.getFruitore(), msg.getErogatore()).name();
  }

  /** Empty string is the stored form of "not available". */
  private static String dimension(String value) {
    if (value == null || value.isBlank()) {
      return "";
    }
    String trimmed = value.trim();
    return trimmed.length() > DIMENSION_MAX ? trimmed.substring(0, DIMENSION_MAX) : trimmed;
  }

  private static String nullable(String stored) {
    return stored.isEmpty() ? null : stored;
  }
}
