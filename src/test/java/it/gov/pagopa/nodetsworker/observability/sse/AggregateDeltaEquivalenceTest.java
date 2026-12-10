package it.gov.pagopa.nodetsworker.observability.sse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.gov.pagopa.nodetsworker.observability.domain.DomainAttempt;
import it.gov.pagopa.nodetsworker.observability.domain.DomainPayment;
import it.gov.pagopa.nodetsworker.observability.domain.DomainRecipient;
import it.gov.pagopa.nodetsworker.observability.domain.PaymentStateCodec;
import it.gov.pagopa.nodetsworker.observability.domain.ProjectionLogic;
import it.gov.pagopa.nodetsworker.observability.domain.TimelineItem;
import it.gov.pagopa.nodetsworker.observability.model.TimestampBasis;
import it.gov.pagopa.nodetsworker.observability.repository.ProjectionRepository;
import it.gov.pagopa.nodetsworker.observability.repository.models.OutboxEntity;
import it.gov.pagopa.nodetsworker.observability.service.AggregationService;
import it.gov.pagopa.nodetsworker.observability.service.Caller;
import it.gov.pagopa.nodetsworker.observability.service.FreshnessService;
import it.gov.pagopa.nodetsworker.observability.service.ObservabilityConfig;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.sse.OutboundSseEvent;
import jakarta.ws.rs.sse.Sse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * The incremental aggregate delta (derived from the before/after states of the changed payments only)
 * must equal the delta between full recomputations of the projection before and after each batch, for
 * every window and selection, including windows far wider than any snapshot horizon.
 */
class AggregateDeltaEquivalenceTest {

  private static final ObjectMapper MAPPER = new ObjectMapper().findAndRegisterModules();
  private static final Instant NOW = Instant.parse("2026-12-10T12:00:00Z");
  private static final List<String> PAS = List.of("00000000001", "00000000002", "00000000003");
  private static final List<String> LOGICAL = List.of("INSERTED", "PAYING", "PAID", "CANCELLED", "NOTIFIED");
  private static final List<String> ATTEMPT = List.of("PAYMENT_RESERVED", "PAYMENT_SENT", "PAYMENT_ACCEPTED",
      "PAYMENT_REFUSED", "PAYMENT_UNKNOWN", "PAYMENT_SEND_ERROR", "NOTICE_GENERATED", "NOTICE_SENT");
  private static final List<String> RECIPIENT = List.of("NOTICE_GENERATED", "NOTICE_SENT", "NOTICE_STORED",
      "NOTICE_PENDING");
  private static final List<String> PSPS = List.of("PSP1", "PSP2", "PSP3");
  private static final List<String> CANALI = List.of("C1", "C2");
  private static final List<String> STAZIONI = List.of("S1", "S2");

  private record Subscriber(Caller caller, Map<String, String> scope, Instant from, Instant to) {
    boolean live() {
      return "true".equals(scope.get("live"));
    }
  }

  private static final Caller ALL = Caller.implicit();
  private static final Caller ONLY_PA1 = new Caller("pa1", "operator", PAS.get(0), false, false);

  private static final List<Subscriber> SUBSCRIBERS = List.of(
      new Subscriber(ALL, Map.of("scope", "overview"), NOW.minus(Duration.ofDays(30)), NOW),
      new Subscriber(ALL, Map.of("scope", "overview", "live", "true"), NOW.minus(Duration.ofDays(60)),
          NOW.minus(Duration.ofDays(1))),
      new Subscriber(ALL, Map.of("scope", "overview"), NOW.minus(Duration.ofHours(6)), NOW),
      new Subscriber(ALL, Map.of("scope", "overview", "psp", "PSP2"), NOW.minus(Duration.ofDays(30)), NOW),
      new Subscriber(ALL, Map.of("scope", "overview", "anomaliesOnly", "true"),
          NOW.minus(Duration.ofDays(30)), NOW),
      new Subscriber(ALL, Map.of("scope", "overview", "unresolvedOnly", "true"),
          NOW.minus(Duration.ofDays(30)), NOW),
      new Subscriber(ALL, Map.of("scope", "creditor", "paFiscalCode", PAS.get(1)),
          NOW.minus(Duration.ofDays(20)), NOW.minus(Duration.ofDays(2))),
      new Subscriber(ALL, Map.of("scope", "station", "paFiscalCode", PAS.get(0), "stazione", "S1"),
          NOW.minus(Duration.ofDays(30)), NOW),
      new Subscriber(ONLY_PA1, Map.of("scope", "overview", "logicalState", "PAID"),
          NOW.minus(Duration.ofDays(30)), NOW));

  private final Random random = new Random(20261210L);
  private int noticeCounter;
  private int idCounter;

  @Test
  void incrementalDeltasEqualFullRecomputationAcrossRandomBatches() throws Exception {
    Map<String, DomainPayment> projection = new LinkedHashMap<>();
    for (int i = 0; i < 40; i++) {
      DomainPayment p = newPayment();
      projection.put(p.key(), p);
    }

    OutboxPublisher publisher = new OutboxPublisher();
    publisher.repository = mock(ProjectionRepository.class);
    publisher.hub = mock(SseHub.class);
    publisher.freshnessService = mock(FreshnessService.class);
    publisher.objectMapper = MAPPER;
    SseHub hub = newHub();
    List<List<OutboundSseEvent>> received = new ArrayList<>();
    for (Subscriber s : SUBSCRIBERS) {
      SseClient client = new SseClient("c" + received.size(), s.caller(), s.scope(), s.from(), s.to());
      List<OutboundSseEvent> events = new ArrayList<>();
      client.processor().subscribe().with(events::add);
      hub.register(client);
      received.add(events);
    }

    long sequence = 0;
    int nonEmptyDeltas = 0;
    for (int batch = 0; batch < 150; batch++) {
      List<DomainPayment> fullBefore = copies(projection.values());
      List<OutboxEntity> rows = new ArrayList<>();
      int size = 1 + random.nextInt(6);
      for (int r = 0; r < size; r++) {
        DomainPayment before;
        DomainPayment after;
        if (projection.isEmpty() || random.nextInt(8) == 0) {
          before = null;
          after = newPayment();
        } else {
          List<DomainPayment> current = new ArrayList<>(projection.values());
          before = copy(current.get(random.nextInt(current.size())));
          after = random.nextInt(12) == 0 ? null : mutate(copy(before));
        }
        String key = before != null ? before.key() : after.key();
        if (after == null) {
          projection.remove(key);
        } else {
          projection.put(key, copy(after));
        }
        sequence++;
        DomainPayment any = before != null ? before : after;
        rows.add(OutboxEntity.builder().id(sequence).sequenceNo(sequence).aggregateRevision(sequence)
            .paFiscalCode(any.getPaFiscalCode()).noticeNumber(any.getNoticeNumber()).paymentChanges("{}")
            .paymentBefore(PaymentStateCodec.encode(before)).paymentAfter(PaymentStateCodec.encode(after))
            .paymentStateFormat(PaymentStateCodec.FORMAT).createdAt(NOW).build());
      }
      List<DomainPayment> fullAfter = copies(projection.values());

      clearInvocations(publisher.hub);
      when(publisher.repository.unpublishedOutbox(anyInt())).thenReturn(rows);
      publisher.poll();
      ArgumentCaptor<HistoryEntry> captured = ArgumentCaptor.forClass(HistoryEntry.class);
      verify(publisher.hub).publish(captured.capture());
      HistoryEntry entry = captured.getValue();
      assertTrue(entry.before().size() + entry.after().size() <= 2 * size, "only the changed payments");
      received.forEach(List::clear);
      hub.publish(entry);

      for (int s = 0; s < SUBSCRIBERS.size(); s++) {
        Subscriber sub = SUBSCRIBERS.get(s);
        Map<String, Object> expected = AggregateDeltaBuilder.additiveChanges(
            aggregate(fullBefore, sub, entry), aggregate(fullAfter, sub, entry));
        assertEquals(1, received.get(s).size());
        JsonNode actual = MAPPER.valueToTree(received.get(s).get(0).getData()).path("changes");
        assertFalse(actual.has("durationSnapshot"), "quantiles are not sent with incremental deltas");
        ObjectNode actualAdditive = ((ObjectNode) actual.deepCopy());
        actualAdditive.remove("primitives");
        JsonNode normalizedExpected = normalize(MAPPER.valueToTree(expected));
        assertEquals(normalizedExpected, normalize(actualAdditive), "batch " + batch + " subscriber " + s);
        if (!isZero(normalizedExpected)) {
          nonEmptyDeltas++;
        }
      }
    }
    assertTrue(nonEmptyDeltas > 300, "the random walk exercises non-trivial deltas: " + nonEmptyDeltas);
  }

  private static it.gov.pagopa.nodetsworker.observability.dto.AggregateDto aggregate(
      List<DomainPayment> payments, Subscriber sub, HistoryEntry entry) {
    List<DomainPayment> selected = ProjectionLogic.selected(payments,
        it.gov.pagopa.nodetsworker.observability.service.QuerySupport.filters(sub.scope()),
        sub.caller().allowedPa());
    return AggregationService.aggregate(selected, sub.from(), sub.to(), entry.createdAt(), entry.revision(),
        sub.live());
  }

  // --- normalization: order-insensitive rows, totalMs rounded (averageMs * samples is floating) ----------

  private static JsonNode normalize(JsonNode node) {
    if (node.isObject()) {
      ObjectNode out = MAPPER.createObjectNode();
      node.fields().forEachRemaining(e -> out.set(e.getKey(), normalize(e.getValue())));
      if (out.has("totalMs")) {
        out.put("totalMs", Math.round(out.get("totalMs").asDouble()));
      }
      return out;
    }
    if (node.isArray()) {
      List<JsonNode> rows = new ArrayList<>();
      node.forEach(n -> {
        JsonNode normalized = normalize(n);
        boolean floatingResidue = normalized.has("totalMs") && normalized.get("samples").asLong() == 0
            && normalized.get("totalMs").asLong() == 0;
        if (!floatingResidue) {
          rows.add(normalized);
        }
      });
      rows.sort(Comparator.comparing(JsonNode::toString));
      ArrayNode out = MAPPER.createArrayNode();
      rows.forEach(out::add);
      return out;
    }
    if (node.isNumber()) {
      return MAPPER.getNodeFactory().numberNode(node.asLong());
    }
    return node;
  }

  private static boolean isZero(JsonNode node) {
    if (node.isObject() || node.isArray()) {
      for (JsonNode child : node) {
        if (!isZero(child)) {
          return false;
        }
      }
      return true;
    }
    return !node.isNumber() || node.asLong() == 0;
  }

  // --- random projection -----------------------------------------------------------------------------

  private DomainPayment newPayment() {
    DomainPayment p = DomainPayment.builder()
        .paFiscalCode(pick(PAS)).noticeNumber(String.format("3%017d", ++noticeCounter)).build();
    int logical = random.nextInt(3);
    for (int i = 0; i < logical; i++) {
      p.getTimeline().add(item(LOGICAL));
    }
    int attempts = random.nextInt(3);
    for (int i = 0; i < attempts; i++) {
      p.getAttempts().add(newAttempt());
    }
    if (random.nextInt(3) == 0) {
      p.getRecipients().add(newRecipient());
    }
    return p;
  }

  private DomainAttempt newAttempt() {
    Instant start = time();
    DomainAttempt a = DomainAttempt.builder().attemptId("a" + (++idCounter)).paymentToken("tok-" + idCounter)
        .psp(maybe(PSPS)).canale(maybe(CANALI)).stazione(maybe(STAZIONI)).serviceIdentifier(maybe(List.of("NDP001")))
        .attemptStartedAt(start).startTimestampBasis(TimestampBasis.SOURCE_EVENT).build();
    int items = 1 + random.nextInt(3);
    Instant at = start;
    for (int i = 0; i < items; i++) {
      at = at.plusMillis(random.nextInt(5_000_000));
      a.getTimeline().add(new TimelineItem(pick(ATTEMPT), at, basis(), "t"));
    }
    return a;
  }

  private DomainRecipient newRecipient() {
    DomainRecipient r = DomainRecipient.builder().recipientId("r" + (++idCounter))
        .stazioneRecipient(pick(STAZIONI)).firstSeenAt(time()).build();
    r.getTimeline().add(item(RECIPIENT));
    return r;
  }

  private DomainPayment mutate(DomainPayment p) {
    switch (random.nextInt(8)) {
      case 0 -> p.getTimeline().add(item(LOGICAL));
      case 1 -> p.getAttempts().add(newAttempt());
      case 2 -> {
        if (!p.getAttempts().isEmpty()) {
          p.getAttempts().remove(random.nextInt(p.getAttempts().size()));
        }
      }
      case 3 -> p.getRecipients().add(newRecipient());
      case 4 -> {
        if (!p.getRecipients().isEmpty()) {
          p.getRecipients().get(random.nextInt(p.getRecipients().size())).getTimeline().add(item(RECIPIENT));
        }
      }
      case 5 -> {
        if (!p.getRecipients().isEmpty()) {
          p.getRecipients().remove(random.nextInt(p.getRecipients().size()));
        }
      }
      default -> {
        if (p.getAttempts().isEmpty()) {
          p.getAttempts().add(newAttempt());
        } else {
          DomainAttempt a = p.getAttempts().get(random.nextInt(p.getAttempts().size()));
          a.getTimeline().add(new TimelineItem(pick(ATTEMPT), time(), basis(), "t"));
        }
      }
    }
    p.setProjectionRevision(p.getProjectionRevision() + 1);
    return p;
  }

  private TimelineItem item(List<String> states) {
    TimestampBasis basis = basis();
    return new TimelineItem(pick(states), basis == TimestampBasis.ANOMALY ? null : time(), basis, "t");
  }

  private TimestampBasis basis() {
    int r = random.nextInt(10);
    return r == 0 ? TimestampBasis.ANOMALY : r == 1 ? TimestampBasis.INFERRED : TimestampBasis.SOURCE_EVENT;
  }

  /** Activity spread over the last 62 days (beyond the widest window) and a little after {@code NOW}. */
  private Instant time() {
    return NOW.minus(Duration.ofDays(62)).plusSeconds(random.nextInt(63 * 24 * 3600));
  }

  private String pick(List<String> values) {
    return values.get(random.nextInt(values.size()));
  }

  private String maybe(List<String> values) {
    return random.nextInt(5) == 0 ? null : pick(values);
  }

  private static DomainPayment copy(DomainPayment p) {
    return PaymentStateCodec.decode(PaymentStateCodec.encode(p));
  }

  private static List<DomainPayment> copies(java.util.Collection<DomainPayment> payments) {
    return payments.stream().map(AggregateDeltaEquivalenceTest::copy).toList();
  }

  private static SseHub newHub() {
    SseHub hub = new SseHub();
    hub.config = mock(ObservabilityConfig.class);
    when(hub.config.sseReplayLimit()).thenReturn(100);
    when(hub.config.sseReplayTtlSeconds()).thenReturn(300L);
    Sse sse = mock(Sse.class);
    OutboundSseEvent.Builder builder = mock(OutboundSseEvent.Builder.class);
    AtomicReference<Object> data = new AtomicReference<>();
    AtomicReference<String> name = new AtomicReference<>();
    when(sse.newEventBuilder()).thenReturn(builder);
    when(builder.id(anyString())).thenReturn(builder);
    when(builder.name(anyString())).thenAnswer(inv -> {
      name.set(inv.getArgument(0));
      return builder;
    });
    when(builder.mediaType(any(MediaType.class))).thenReturn(builder);
    when(builder.data(any())).thenAnswer(inv -> {
      data.set(inv.getArgument(0));
      return builder;
    });
    when(builder.build()).thenAnswer(inv -> {
      OutboundSseEvent event = mock(OutboundSseEvent.class);
      Object captured = data.get();
      String capturedName = name.get();
      when(event.getData()).thenReturn(captured);
      when(event.getName()).thenReturn(capturedName);
      return event;
    });
    hub.bindSse(sse);
    return hub;
  }
}
