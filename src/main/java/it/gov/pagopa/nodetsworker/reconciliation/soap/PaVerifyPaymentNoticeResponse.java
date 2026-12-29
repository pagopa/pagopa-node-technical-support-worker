package it.gov.pagopa.nodetsworker.reconciliation.soap;

import static it.gov.pagopa.nodetsworker.reconciliation.soap.SoapNamespaces.PA_NS;
import static it.gov.pagopa.nodetsworker.reconciliation.soap.SoapNamespaces.SOAP_NS;

import jakarta.xml.bind.annotation.XmlAccessType;
import jakarta.xml.bind.annotation.XmlAccessorType;
import jakarta.xml.bind.annotation.XmlElement;
import jakarta.xml.bind.annotation.XmlRootElement;
import java.util.ArrayList;
import java.util.List;

/**
 * JAXB mapping of the SOAP envelope returned by {@code paVerifyPaymentNotice}.
 *
 * <p>Only the fields the reconciliation needs are mapped: any other element (SOAP {@code Header},
 * {@code paymentList}, {@code companyName}, ...) is ignored by the unmarshaller. Bodies and
 * responses are lists so that duplicates can be detected and rejected.
 */
public final class PaVerifyPaymentNoticeResponse {

  private PaVerifyPaymentNoticeResponse() {}

  @XmlRootElement(name = "Envelope", namespace = SOAP_NS)
  @XmlAccessorType(XmlAccessType.FIELD)
  public static class Envelope {
    @XmlElement(name = "Body", namespace = SOAP_NS)
    public List<Body> bodies = new ArrayList<>();
  }

  @XmlAccessorType(XmlAccessType.FIELD)
  public static class Body {
    @XmlElement(name = "paVerifyPaymentNoticeRes", namespace = PA_NS)
    public List<PaVerifyPaymentNoticeRes> responses = new ArrayList<>();
  }

  @XmlAccessorType(XmlAccessType.FIELD)
  public static class PaVerifyPaymentNoticeRes {
    @XmlElement(name = "outcome")
    public String outcome;

    @XmlElement(name = "fault")
    public Fault fault;
  }

  @XmlAccessorType(XmlAccessType.FIELD)
  public static class Fault {
    @XmlElement(name = "faultCode")
    public String faultCode;

    @XmlElement(name = "faultString")
    public String faultString;

    @XmlElement(name = "id")
    public String id;

    @XmlElement(name = "description")
    public String description;
  }
}
