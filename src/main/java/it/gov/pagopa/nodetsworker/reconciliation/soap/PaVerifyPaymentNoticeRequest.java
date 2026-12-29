package it.gov.pagopa.nodetsworker.reconciliation.soap;

import static it.gov.pagopa.nodetsworker.reconciliation.soap.SoapNamespaces.PA_NS;
import static it.gov.pagopa.nodetsworker.reconciliation.soap.SoapNamespaces.SOAP_NS;

import jakarta.xml.bind.annotation.XmlAccessType;
import jakarta.xml.bind.annotation.XmlAccessorType;
import jakarta.xml.bind.annotation.XmlElement;
import jakarta.xml.bind.annotation.XmlRootElement;
import jakarta.xml.bind.annotation.XmlType;

/** JAXB mapping of the SOAP envelope sent as {@code paVerifyPaymentNotice} request. */
public final class PaVerifyPaymentNoticeRequest {

  private PaVerifyPaymentNoticeRequest() {}

  public static Envelope envelope(
      String paFiscalCode, String brokerId, String stationId, String noticeNumber) {
    QrCode qrCode = new QrCode();
    qrCode.fiscalCode = paFiscalCode;
    qrCode.noticeNumber = noticeNumber;

    PaVerifyPaymentNoticeReq request = new PaVerifyPaymentNoticeReq();
    request.idPA = paFiscalCode;
    request.idBrokerPA = brokerId;
    request.idStation = stationId;
    request.qrCode = qrCode;

    Envelope envelope = new Envelope();
    envelope.body = new Body();
    envelope.body.request = request;
    return envelope;
  }

  @XmlRootElement(name = "Envelope", namespace = SOAP_NS)
  @XmlAccessorType(XmlAccessType.FIELD)
  public static class Envelope {
    @XmlElement(name = "Body", namespace = SOAP_NS, required = true)
    Body body;
  }

  @XmlAccessorType(XmlAccessType.FIELD)
  static class Body {
    @XmlElement(name = "paVerifyPaymentNoticeReq", namespace = PA_NS, required = true)
    PaVerifyPaymentNoticeReq request;
  }

  @XmlAccessorType(XmlAccessType.FIELD)
  @XmlType(propOrder = {"idPA", "idBrokerPA", "idStation", "qrCode"})
  static class PaVerifyPaymentNoticeReq {
    @XmlElement(name = "idPA", required = true)
    String idPA;

    @XmlElement(name = "idBrokerPA", required = true)
    String idBrokerPA;

    @XmlElement(name = "idStation", required = true)
    String idStation;

    @XmlElement(name = "qrCode", required = true)
    QrCode qrCode;
  }

  @XmlAccessorType(XmlAccessType.FIELD)
  @XmlType(propOrder = {"fiscalCode", "noticeNumber"})
  static class QrCode {
    @XmlElement(name = "fiscalCode", required = true)
    String fiscalCode;

    @XmlElement(name = "noticeNumber", required = true)
    String noticeNumber;
  }
}
