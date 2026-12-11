package it.gov.pagopa.nodetsworker.observability.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.hibernate.orm.PersistenceUnit;
import io.quarkus.test.TestTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.mockito.InjectSpy;
import it.gov.pagopa.nodetsworker.observability.domain.DomainAttempt;
import it.gov.pagopa.nodetsworker.observability.domain.DomainPayment;
import it.gov.pagopa.nodetsworker.observability.domain.DomainRecipient;
import it.gov.pagopa.nodetsworker.observability.domain.Filters;
import it.gov.pagopa.nodetsworker.observability.domain.ProjectionLogic;
import it.gov.pagopa.nodetsworker.observability.domain.TimelineItem;
import it.gov.pagopa.nodetsworker.observability.dto.AggregateDto;
import it.gov.pagopa.nodetsworker.observability.dto.AttemptDto;
import it.gov.pagopa.nodetsworker.observability.dto.CreditorRowDto;
import it.gov.pagopa.nodetsworker.observability.dto.PageDto;
import it.gov.pagopa.nodetsworker.observability.dto.PaymentSummaryDto;
import it.gov.pagopa.nodetsworker.observability.dto.StationRowDto;
import it.gov.pagopa.nodetsworker.observability.dto.TrafficBucketDto;
import it.gov.pagopa.nodetsworker.observability.exception.ObservabilityException;
import it.gov.pagopa.nodetsworker.observability.model.TimestampBasis;
import it.gov.pagopa.nodetsworker.observability.repository.ProjectionRepository;
import it.gov.pagopa.nodetsworker.observability.util.IsoTime;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;

/**
 * List, creditor, station and lookup reads are pushed to the database: they never materialize the whole
 * retained projection, and return what the former in-memory evaluation over the whole projection returned.
 */
@QuarkusTest
class BoundedReadsTest {

  private static final String PA1 = "93000000001";
  private static final String PA2 = "93000000002";

  @InjectSpy
  ProjectionRepository repository;

  @Inject
  ObservabilityService service;

  @Inject
  ObservabilityConfig config;

  @Inject
  @PersistenceUnit("observability")
  EntityManager em;

  private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
  private final Caller caller = Caller.implicit();

  @Test
  @TestTransaction
  void listsLookupsCreditorsAndStationsNeverLoadTheWholeProjection() {
    Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
    seed(now);
    clearInvocations(repository);

    service.payments(caller, Map.of());
    service.attempts(caller, Map.of());
    service.creditors(caller, Map.of(), "startedAttempts");
    service.stations(caller, PA1, Map.of());
    assertEquals(PA1, service.tokenLookup(caller, "tok-" + PA1 + "-1-0", null, null).getPaFiscalCode());
    assertEquals(PA1 + "-1-0", service.reveal(caller, PA1 + "-1-0").getAttemptId());

    verify(repository, never()).loadVisible(any());
  }

  @Test
  @TestTransaction
  void listPagesSeekFromTheLastKeyInsteadOfReplayingAFrozenSnapshot() {
    Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
    seed(now);
    Map<String, String> q = new LinkedHashMap<>(Map.of("paFiscalCode", PA1, "pageSize", "2"));
    PageDto<PaymentSummaryDto> first = service.payments(caller, q);
    assertEquals(List.of(notice(0), notice(1)), first.getItems().stream().map(PaymentSummaryDto::getNoticeNumber).toList());

    // A payment committed after the first page, sorting after its last row, is served by the next page.
    String late = notice(1).substring(0, 16) + "05";
    repository.persist(ProjectionMapper.toEntity(payment(PA1, late, 99, 1, now)));
    em.flush();
    q.put("cursor", first.getNextCursor());
    PageDto<PaymentSummaryDto> second = service.payments(caller, q);

    assertEquals(List.of(late, notice(2)), second.getItems().stream().map(PaymentSummaryDto::getNoticeNumber).toList());
    assertEquals(first.getSnapshotRevision(), second.getSnapshotRevision());
  }

  @Test
  @TestTransaction
  void dbSideReadsMatchTheInMemoryEvaluationOverTheWholeProjection() {
    Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
    seed(now);
    String from = IsoTime.format(now.minus(2, ChronoUnit.HOURS));
    String to = IsoTime.format(now.minus(30, ChronoUnit.MINUTES));
    List<Map<String, String>> queries = List.of(
        Map.of(), Map.of("psp", "PSPB0"), Map.of("stazione", Filters.UNKNOWN), Map.of("logicalState", "PAID"),
        Map.of("logicalState", Filters.UNKNOWN), Map.of("attemptState", "PAYMENT_UNKNOWN"),
        Map.of("unresolvedOnly", "true"), Map.of("anomaliesOnly", "true"), Map.of("paFiscalCode", PA2),
        Map.of("from", from, "to", to), Map.of("from", from, "to", to, "live", "true"),
        Map.of("from", from, "to", to, "psp", "PSPB1"), Map.of("from", from, "to", to, "anomaliesOnly", "true"));

    for (Map<String, String> query : queries) {
      List<DomainPayment> whole = repository.loadVisible(null);
      assertJsonEquals(legacyPayments(whole, query), all(query, service::payments), "payments " + query);
      assertJsonEquals(legacyAttempts(whole, query), all(query, service::attempts), "attempts " + query);
      Map<String, String> windowOnly = new LinkedHashMap<>(query);
      windowOnly.remove("live");
      windowOnly.putIfAbsent("from", IsoTime.format(now.minus(3, ChronoUnit.HOURS)));
      windowOnly.putIfAbsent("to", IsoTime.format(now));
      assertJsonEquals(legacyCreditors(whole, windowOnly),
          service.creditors(caller, withPageSize(windowOnly, 100), "startedAttempts").getItems(),
          "creditors " + query);
      for (String pa : List.of(PA1, PA2)) {
        assertJsonEquals(legacyStations(whole, pa, windowOnly),
            service.stations(caller, pa, withPageSize(windowOnly, 100)).getItems(), "stations " + pa + query);
      }
    }
  }

  @Test
  @TestTransaction
  void tokenAndAttemptLookupsHonourTheCallerScopeAndTheOptionalKey() {
    seed(Instant.now());
    Caller restricted = new Caller("pa2", "PA", PA2, true, false);
    String token = "tok-" + PA1 + "-5-1";

    assertNull(service.tokenLookup(restricted, token, null, null).getAttemptId());
    assertNull(service.tokenLookup(caller, token, PA1, notice(4)).getAttemptId());
    assertEquals(PA1 + "-5-1", service.tokenLookup(caller, token, PA1, notice(5)).getAttemptId());
    assertNotNull(service.reveal(caller, PA1 + "-5-1").getPaymentToken());
    assertThrows(ObservabilityException.class, () -> service.reveal(restricted, PA1 + "-5-1"));
    assertThrows(ObservabilityException.class, () -> service.reveal(caller, "missing"));
  }

  // --- legacy in-memory evaluation (the reference) ------------------------------------------------------

  private List<PaymentSummaryDto> legacyPayments(List<DomainPayment> whole, Map<String, String> q) {
    Map<String, DomainPayment> byKey = new LinkedHashMap<>();
    whole.forEach(p -> byKey.put(p.key(), p));
    List<PaymentSummaryDto> items = new ArrayList<>();
    for (DomainPayment p : window(ProjectionLogic.selected(whole, QuerySupport.filters(q), null), q)) {
      items.add(ProjectionMapper.toSummaryDto(byKey.get(p.key())));
    }
    items.sort(Comparator.comparing(s -> s.getPaFiscalCode() + "/" + s.getNoticeNumber()));
    return items;
  }

  private List<AttemptDto> legacyAttempts(List<DomainPayment> whole, Map<String, String> q) {
    List<AttemptDto> items = new ArrayList<>();
    for (DomainPayment p : window(ProjectionLogic.selected(whole, QuerySupport.filters(q), null), q)) {
      for (DomainAttempt a : p.getAttempts()) {
        items.add(ProjectionMapper.toSafeAttemptDto(a, p));
      }
    }
    items.sort(Comparator.comparing(AttemptDto::getAttemptId));
    return items;
  }

  private List<DomainPayment> window(List<DomainPayment> payments, Map<String, String> q) {
    if (!q.containsKey("from")) {
      return payments;
    }
    Instant[] w = QuerySupport.window(q, Instant.now(), config);
    return ProjectionLogic.withinWindow(payments, w[0], w[1], QuerySupport.live(q));
  }

  private List<CreditorRowDto> legacyCreditors(List<DomainPayment> whole, Map<String, String> q) {
    Instant[] w = QuerySupport.window(q, Instant.now(), config);
    TreeSet<String> pas = new TreeSet<>();
    ProjectionLogic.selected(whole, QuerySupport.filters(q), null).forEach(p -> pas.add(p.getPaFiscalCode()));
    List<CreditorRowDto> rows = new ArrayList<>();
    for (String pa : pas) {
      Map<String, String> scoped = new LinkedHashMap<>(q);
      scoped.put("paFiscalCode", pa);
      AggregateDto m = AggregationService.aggregate(ProjectionLogic.selected(whole, QuerySupport.filters(scoped), null),
          w[0], w[1], Instant.now(), 0, false);
      rows.add(CreditorRowDto.builder().paFiscalCode(pa).startedAttempts(started(m.getTraffic()))
          .counts(m.getCounts()).logicalStates(m.getLogicalStates()).unresolved(m.getUnresolved()).build());
    }
    rows.sort((a, b) -> {
      long diff = b.getStartedAttempts() - a.getStartedAttempts();
      return diff != 0 ? (int) Long.signum(diff) : a.getPaFiscalCode().compareTo(b.getPaFiscalCode());
    });
    return rows;
  }

  private List<StationRowDto> legacyStations(List<DomainPayment> whole, String pa, Map<String, String> q) {
    Instant[] w = QuerySupport.window(q, Instant.now(), config);
    Map<String, String> scoped = new LinkedHashMap<>(q);
    scoped.put("paFiscalCode", pa);
    List<DomainPayment> data = ProjectionLogic.selected(whole, QuerySupport.filters(scoped), null);
    TreeSet<String> stazioni = new TreeSet<>(Comparator.comparing(String::valueOf));
    data.forEach(p -> p.getAttempts().forEach(a -> stazioni.add(a.getStazione())));
    List<StationRowDto> rows = new ArrayList<>();
    for (String stazione : stazioni) {
      Filters f = Filters.builder().stazione(stazione == null ? Filters.UNKNOWN : stazione).build();
      AggregateDto m = AggregationService.aggregate(ProjectionLogic.selected(data, f, null), w[0], w[1],
          Instant.now(), 0, false);
      rows.add(StationRowDto.builder().stazione(stazione).traffic(m.getTraffic()).startedAttempts(started(m.getTraffic()))
          .logicalStates(m.getLogicalStates()).attemptStates(m.getAttemptStates()).unresolved(m.getUnresolved())
          .build());
    }
    return rows;
  }

  private static long started(List<TrafficBucketDto> traffic) {
    return traffic.stream().mapToLong(TrafficBucketDto::getStartedAttempts).sum();
  }

  // --- helpers ------------------------------------------------------------------------------------------

  private interface Lister<T> {
    PageDto<T> list(Caller caller, Map<String, String> q);
  }

  private <T> List<T> all(Map<String, String> query, Lister<T> lister) {
    Map<String, String> q = withPageSize(query, 3);
    List<T> out = new ArrayList<>();
    while (true) {
      PageDto<T> page = lister.list(caller, q);
      out.addAll(page.getItems());
      if (page.getNextCursor() == null) {
        return out;
      }
      q.put("cursor", page.getNextCursor());
    }
  }

  private static Map<String, String> withPageSize(Map<String, String> query, int size) {
    Map<String, String> q = new LinkedHashMap<>(query);
    q.put("pageSize", String.valueOf(size));
    return q;
  }

  private void assertJsonEquals(Object expected, Object actual, String message) {
    assertEquals(mapper.valueToTree(expected), mapper.valueToTree(actual), message);
  }

  private void seed(Instant now) {
    for (int i = 0; i < 12; i++) {
      repository.persist(ProjectionMapper.toEntity(payment(PA1, i, i, now)));
      repository.persist(ProjectionMapper.toEntity(payment(PA2, i, i + 5, now)));
    }
    em.flush();
    em.clear();
  }

  private static String notice(int index) {
    return String.format("31000000%08d00", index);
  }

  /** A deterministic mix of states, dimensions, unknown values, anomalies and activity times. */
  private static DomainPayment payment(String pa, int index, int variant, Instant now) {
    return payment(pa, notice(index), index, variant, now);
  }

  private static DomainPayment payment(String pa, String notice, int index, int variant, Instant now) {
    Instant at = now.minus(15L * variant, ChronoUnit.MINUTES);
    List<DomainAttempt> attempts = new ArrayList<>();
    int attemptCount = variant % 4 == 3 ? 0 : 1 + variant % 2;
    for (int a = 0; a < attemptCount; a++) {
      List<String> states = switch ((variant + a) % 3) {
        case 0 -> List.of("PAYING", "PAID");
        case 1 -> List.of("PAYING", "PAYMENT_UNKNOWN");
        default -> List.of("PAYING");
      };
      List<TimelineItem> timeline = new ArrayList<>();
      for (int s = 0; s < states.size(); s++) {
        timeline.add(new TimelineItem(states.get(s), at.plusSeconds(s + a), TimestampBasis.SOURCE_EVENT, "t" + s));
      }
      if ((variant + a) % 5 == 0) {
        timeline.add(new TimelineItem(states.get(states.size() - 1), at.plusSeconds(9), TimestampBasis.ANOMALY, "x"));
      }
      attempts.add(DomainAttempt.builder()
          .attemptId(pa + "-" + index + "-" + a).paymentToken("tok-" + pa + "-" + index + "-" + a)
          .serviceIdentifier("NDP00" + (variant % 2 + 1)).psp("PSPB" + (variant + a) % 2)
          .stazione(variant % 3 == 0 ? null : "STB" + a).canale("CHB" + a)
          .attemptStartedAt(at.plusSeconds(a)).startTimestampBasis(TimestampBasis.SOURCE_EVENT)
          .firstSeenAt(at).expiresAt(now.plus(60, ChronoUnit.DAYS)).timeline(timeline).build());
    }
    List<DomainRecipient> recipients = new ArrayList<>();
    if (variant % 2 == 0) {
      recipients.add(DomainRecipient.builder().recipientId(pa + "-" + index + "-r").stazioneRecipient("STR")
          .firstSeenAt(at).expiresAt(now.plus(60, ChronoUnit.DAYS))
          .timeline(new ArrayList<>(List.of(new TimelineItem("NOTICE_GENERATED", at.plusSeconds(40),
              TimestampBasis.SOURCE_EVENT, "actualGenerate")))).build());
    }
    List<TimelineItem> logical = new ArrayList<>();
    if (variant % 6 != 5) {
      logical.add(new TimelineItem("PAYING", at, TimestampBasis.SOURCE_EVENT, "activate"));
      if (variant % 2 == 0) {
        logical.add(new TimelineItem("PAID", at.plusSeconds(3), TimestampBasis.INFERRED, "outcome"));
      }
    }
    return DomainPayment.builder().paFiscalCode(pa).noticeNumber(notice).projectionRevision(index + 1L)
        .timeline(logical).attempts(attempts).recipients(recipients).build();
  }
}
