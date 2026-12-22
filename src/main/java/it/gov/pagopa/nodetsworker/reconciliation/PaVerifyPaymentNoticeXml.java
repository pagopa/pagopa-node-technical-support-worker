package it.gov.pagopa.nodetsworker.reconciliation;

import it.gov.pagopa.nodetsworker.reconciliation.soap.PaVerifyPaymentNoticeRequest;
import it.gov.pagopa.nodetsworker.reconciliation.soap.PaVerifyPaymentNoticeResponse.Envelope;
import it.gov.pagopa.nodetsworker.reconciliation.soap.PaVerifyPaymentNoticeResponse.PaVerifyPaymentNoticeRes;
import jakarta.xml.bind.JAXBContext;
import jakarta.xml.bind.JAXBException;
import jakarta.xml.bind.Marshaller;
import jakarta.xml.bind.Unmarshaller;
import java.io.StringReader;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;

/** Builds and parses the {@code paVerifyPaymentNotice} SOAP messages through JAXB. */
public final class PaVerifyPaymentNoticeXml {

  /** Thread-safe and expensive to build: created once. (Un)marshallers are created per call. */
  private static final JAXBContext REQUEST_CONTEXT =
      context(PaVerifyPaymentNoticeRequest.Envelope.class);
  private static final JAXBContext RESPONSE_CONTEXT = context(Envelope.class);
  private static final XMLInputFactory SECURE_INPUT_FACTORY = secureInputFactory();

  private PaVerifyPaymentNoticeXml() {}

  public static String buildRequest(
      String paFiscalCode, String brokerId, String stationId, String noticeId) {
    try {
      Marshaller marshaller = REQUEST_CONTEXT.createMarshaller();
      marshaller.setProperty(Marshaller.JAXB_ENCODING, StandardCharsets.UTF_8.name());
      StringWriter output = new StringWriter();
      marshaller.marshal(
          PaVerifyPaymentNoticeRequest.envelope(paFiscalCode, brokerId, stationId, noticeId),
          output);
      return output.toString();
    } catch (JAXBException e) {
      throw new IllegalStateException("Unable to create paVerifyPaymentNotice SOAP request");
    }
  }

  /**
   * Returns {@code null} when the outcome is OK, the PA fault code when it is KO.
   *
   * @throws IllegalArgumentException if the payload is not a single, well-formed
   *     paVerifyPaymentNoticeRes envelope; the message never contains the payload.
   */
  public static String parseResponse(String xml) {
    if (xml == null) {
      throw invalidResponse();
    }

    XMLStreamReader reader = null;
    try {
      reader =
          SECURE_INPUT_FACTORY.createFilteredReader(
              SECURE_INPUT_FACTORY.createXMLStreamReader(new StringReader(xml)),
              PaVerifyPaymentNoticeXml::rejectDtdAndEntities);
      Unmarshaller unmarshaller = RESPONSE_CONTEXT.createUnmarshaller();
      if (!(unmarshaller.unmarshal(reader) instanceof Envelope envelope)) {
        throw invalidResponse();
      }
      return faultCodeOf(envelope);
    } catch (IllegalArgumentException e) {
      throw e;
    } catch (Exception e) {
      throw invalidResponse();
    } finally {
      if (reader != null) {
        try {
          reader.close();
        } catch (XMLStreamException ignored) {
          // Closing a parser must not replace the validation result.
        }
      }
    }
  }

  private static String faultCodeOf(Envelope envelope) {
    if (envelope.bodies.size() != 1 || envelope.bodies.get(0).responses.size() != 1) {
      throw invalidResponse();
    }
    PaVerifyPaymentNoticeRes response = envelope.bodies.get(0).responses.get(0);
    String outcome = response.outcome == null ? null : response.outcome.trim();
    if ("OK".equals(outcome)) {
      return null;
    }
    if (!"KO".equals(outcome)) {
      throw invalidResponse();
    }
    String faultCode = response.fault == null ? null : response.fault.faultCode;
    if (faultCode == null || faultCode.isBlank()) {
      throw invalidResponse();
    }
    return faultCode;
  }

  private static boolean rejectDtdAndEntities(XMLStreamReader reader) {
    int event = reader.getEventType();
    if (event == XMLStreamConstants.DTD || event == XMLStreamConstants.ENTITY_REFERENCE) {
      throw invalidResponse();
    }
    return true;
  }

  private static XMLInputFactory secureInputFactory() {
    XMLInputFactory factory = XMLInputFactory.newFactory();
    factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
    factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
    factory.setProperty(XMLInputFactory.IS_REPLACING_ENTITY_REFERENCES, false);
    factory.setXMLResolver(
        (publicID, systemID, baseURI, namespace) -> {
          throw new XMLStreamException("External XML entities are disabled");
        });
    return factory;
  }

  private static JAXBContext context(Class<?> rootType) {
    try {
      return JAXBContext.newInstance(rootType);
    } catch (JAXBException e) {
      throw new IllegalStateException("Unable to initialise paVerifyPaymentNotice JAXB context", e);
    }
  }

  private static IllegalArgumentException invalidResponse() {
    return new IllegalArgumentException("Invalid paVerifyPaymentNotice SOAP response");
  }
}
