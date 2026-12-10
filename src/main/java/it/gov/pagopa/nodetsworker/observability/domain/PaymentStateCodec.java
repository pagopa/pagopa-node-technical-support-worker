package it.gov.pagopa.nodetsworker.observability.domain;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

/**
 * JSON form of a payment state stored in {@code outbox_event.payment_before/payment_after}. Raw payment
 * tokens are never written. The mapper is private so the stored format does not depend on the application
 * mapper configuration.
 */
public final class PaymentStateCodec {

  /** Value of {@code outbox_event.payment_state_format} for the states written by this codec. */
  public static final short FORMAT = 1;

  private static final ObjectMapper MAPPER = JsonMapper.builder()
      .addModule(new JavaTimeModule())
      .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
      .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
      .build();

  private PaymentStateCodec() {
    throw new IllegalStateException("Utility class");
  }

  /** Serialize a detached payment state, stripping its raw tokens in place; {@code null} stays {@code null}. */
  public static String encode(DomainPayment payment) {
    if (payment == null) {
      return null;
    }
    for (DomainAttempt attempt : payment.getAttempts()) {
      attempt.setPaymentToken(null);
    }
    try {
      return MAPPER.writeValueAsString(payment);
    } catch (Exception e) {
      throw new IllegalStateException("Cannot serialize payment state", e);
    }
  }

  public static DomainPayment decode(String json) {
    if (json == null) {
      return null;
    }
    try {
      return MAPPER.readValue(json, DomainPayment.class);
    } catch (Exception e) {
      throw new IllegalStateException("Invalid outbox payment state JSON", e);
    }
  }
}
