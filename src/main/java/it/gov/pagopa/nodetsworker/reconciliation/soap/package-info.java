/**
 * JAXB model of the {@code paVerifyPaymentNotice} SOAP exchange (paForNode XSD).
 *
 * <p>The {@link jakarta.xml.bind.annotation.XmlNs} entries fix the prefixes written on marshalling;
 * {@code elementFormDefault} is left unset, so fields without an explicit namespace are
 * unqualified, as the XSD requires.
 */
@XmlSchema(
    xmlns = {
      @XmlNs(prefix = "soapenv", namespaceURI = SoapNamespaces.SOAP_NS),
      @XmlNs(prefix = "pafn", namespaceURI = SoapNamespaces.PA_NS),
      @XmlNs(prefix = "xsi", namespaceURI = SoapNamespaces.XSI_NS),
      @XmlNs(prefix = "tns", namespaceURI = SoapNamespaces.TNS_NS),
      @XmlNs(prefix = "common", namespaceURI = SoapNamespaces.COMMON_NS)
    })
package it.gov.pagopa.nodetsworker.reconciliation.soap;

import jakarta.xml.bind.annotation.XmlNs;
import jakarta.xml.bind.annotation.XmlSchema;
