package it.gov.pagopa.nodetsworker.reconciliation;

import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLOutputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import javax.xml.stream.XMLStreamWriter;
import javax.xml.namespace.QName;
import java.io.StringReader;
import java.io.StringWriter;
import java.util.ArrayDeque;
import java.util.Deque;

public final class PaVerifyPaymentNoticeXml {

    private static final String SOAP_NS = "http://schemas.xmlsoap.org/soap/envelope/";
    private static final String PA_NS = "http://pagopa-api.pagopa.gov.it/pa/paForNode.xsd";
    private static final String XSI_NS = "http://www.w3.org/2001/XMLSchema-instance";
    private static final String TNS_NS = "http://pagopa-api.pagopa.gov.it/paForNode";
    private static final String COMMON_NS = "http://pagopa-api.pagopa.gov.it/xsd/common-types/v1.0.0/";

    private PaVerifyPaymentNoticeXml() {
    }

    public static String buildRequest(String paFiscalCode, String brokerId, String stationId, String noticeId) {
        try {
            StringWriter output = new StringWriter();
            XMLStreamWriter writer = XMLOutputFactory.newFactory().createXMLStreamWriter(output);
            writer.writeStartDocument("UTF-8", "1.0");
            writer.setPrefix("soapenv", SOAP_NS);
            writer.writeStartElement("soapenv", "Envelope", SOAP_NS);
            writer.writeNamespace("soapenv", SOAP_NS);
            writer.writeStartElement("soapenv", "Body", SOAP_NS);
            writer.writeStartElement("pafn", "paVerifyPaymentNoticeReq", PA_NS);
            writer.writeNamespace("pafn", PA_NS);
            writer.writeNamespace("xsi", XSI_NS);
            writer.writeNamespace("tns", TNS_NS);
            writer.writeNamespace("common", COMMON_NS);

            writeElement(writer, "idPA", paFiscalCode);
            writeElement(writer, "idBrokerPA", brokerId);
            writeElement(writer, "idStation", stationId);
            writer.writeStartElement("qrCode");
            writeElement(writer, "fiscalCode", paFiscalCode);
            writeElement(writer, "noticeNumber", noticeId);
            writer.writeEndElement();

            writer.writeEndElement();
            writer.writeEndElement();
            writer.writeEndElement();
            writer.writeEndDocument();
            writer.close();
            return output.toString();
        } catch (XMLStreamException e) {
            throw new IllegalStateException("Unable to create paVerifyPaymentNotice SOAP request");
        }
    }

    public static String parseResponse(String xml) {
        if (xml == null) {
            throw invalidResponse();
        }

        XMLStreamReader reader = null;
        try {
            XMLInputFactory factory = XMLInputFactory.newFactory();
            factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
            factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
            factory.setProperty(XMLInputFactory.IS_REPLACING_ENTITY_REFERENCES, false);
            factory.setXMLResolver((publicID, systemID, baseURI, namespace) -> {
                throw new XMLStreamException("External XML entities are disabled");
            });
            reader = factory.createXMLStreamReader(new StringReader(xml));

            Deque<QName> elements = new ArrayDeque<>();
            boolean rootSeen = false;
            boolean bodySeen = false;
            boolean responseSeen = false;
            boolean outcomeSeen = false;
            boolean faultSeen = false;
            boolean faultCodeSeen = false;
            boolean insideFault = false;
            String outcome = null;
            String faultCode = null;
            String collecting = null;
            StringBuilder text = new StringBuilder();

            while (reader.hasNext()) {
                int event = reader.next();
                if (event == XMLStreamConstants.DTD || event == XMLStreamConstants.ENTITY_REFERENCE) {
                    throw invalidResponse();
                }
                if (event == XMLStreamConstants.START_ELEMENT) {
                    int parentDepth = elements.size();
                    String localName = reader.getLocalName();
                    String namespace = namespace(reader.getNamespaceURI());

                    if (collecting != null) {
                        throw invalidResponse();
                    }
                    if (parentDepth == 0) {
                        if (rootSeen || !SOAP_NS.equals(namespace) || !"Envelope".equals(localName)) {
                            throw invalidResponse();
                        }
                        rootSeen = true;
                    } else if (parentDepth == 1) {
                        if (bodySeen || !SOAP_NS.equals(namespace) || !"Body".equals(localName)) {
                            throw invalidResponse();
                        }
                        bodySeen = true;
                    } else if (parentDepth == 2) {
                        if (!PA_NS.equals(namespace) || !"paVerifyPaymentNoticeRes".equals(localName)) {
                            throw invalidResponse();
                        }
                        if (responseSeen) {
                            throw invalidResponse();
                        }
                        responseSeen = true;
                    } else if (parentDepth == 3 && namespace.isEmpty() && "outcome".equals(localName)) {
                        if (outcomeSeen) {
                            throw invalidResponse();
                        }
                        outcomeSeen = true;
                        collecting = "outcome";
                        text.setLength(0);
                    } else if (parentDepth == 3 && namespace.isEmpty() && "fault".equals(localName)) {
                        if (faultSeen) {
                            throw invalidResponse();
                        }
                        faultSeen = true;
                        insideFault = true;
                    } else if (parentDepth == 4 && insideFault && namespace.isEmpty()
                            && "faultCode".equals(localName)) {
                        if (faultCodeSeen) {
                            throw invalidResponse();
                        }
                        faultCodeSeen = true;
                        collecting = "faultCode";
                        text.setLength(0);
                    }
                    elements.push(reader.getName());
                } else if (event == XMLStreamConstants.CHARACTERS || event == XMLStreamConstants.CDATA
                        || event == XMLStreamConstants.SPACE) {
                    if (collecting != null) {
                        text.append(reader.getText());
                    }
                } else if (event == XMLStreamConstants.END_ELEMENT) {
                    if (elements.isEmpty()) {
                        throw invalidResponse();
                    }
                    QName current = elements.pop();
                    if (collecting != null && current.getLocalPart().equals(collecting)) {
                        String value = text.toString().trim();
                        if ("outcome".equals(collecting)) {
                            outcome = value;
                        } else {
                            faultCode = value;
                        }
                        collecting = null;
                    }
                    if (insideFault && elements.size() == 3 && "fault".equals(current.getLocalPart())
                            && namespace(current.getNamespaceURI()).isEmpty()) {
                        insideFault = false;
                    }
                }
            }

            if (!rootSeen || !bodySeen || !responseSeen || !elements.isEmpty() || !outcomeSeen
                    || outcome == null || (!"OK".equals(outcome) && !"KO".equals(outcome))) {
                throw invalidResponse();
            }
            if ("OK".equals(outcome)) {
                return null;
            }
            if (faultCode == null || faultCode.isBlank()) {
                throw invalidResponse();
            }
            return faultCode;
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

    private static void writeElement(XMLStreamWriter writer, String name, String value) throws XMLStreamException {
        writer.writeStartElement(name);
        writer.writeCharacters(value);
        writer.writeEndElement();
    }

    private static String namespace(String value) {
        return value == null ? "" : value;
    }

    private static IllegalArgumentException invalidResponse() {
        return new IllegalArgumentException("Invalid paVerifyPaymentNotice SOAP response");
    }
}
