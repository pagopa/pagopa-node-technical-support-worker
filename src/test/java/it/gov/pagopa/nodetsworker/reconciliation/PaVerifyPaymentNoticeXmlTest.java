package it.gov.pagopa.nodetsworker.reconciliation;

import org.junit.jupiter.api.Test;
import org.w3c.dom.Document;
import org.w3c.dom.Element;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PaVerifyPaymentNoticeXmlTest {

    private static final String SOAP_NS = "http://schemas.xmlsoap.org/soap/envelope/";
    private static final String PA_NS = "http://pagopa-api.pagopa.gov.it/pa/paForNode.xsd";
    private static final String XSI_NS = "http://www.w3.org/2001/XMLSchema-instance";
    private static final String TNS_NS = "http://pagopa-api.pagopa.gov.it/paForNode";
    private static final String COMMON_NS = "http://pagopa-api.pagopa.gov.it/xsd/common-types/v1.0.0/";

    @Test
    void buildsRequestWithRequiredNamespacesUnqualifiedFieldsAndEscapedValues() throws Exception {
        String paFiscalCode = "pa&<>";
        String broker = "broker&<>";
        String station = "station&<>";
        String noticeId = "notice&<>";

        Document document = parse(PaVerifyPaymentNoticeXml.buildRequest(paFiscalCode, broker, station, noticeId));
        Element envelope = document.getDocumentElement();
        Element body = firstChild(envelope, "Body");
        Element request = firstChild(body, "paVerifyPaymentNoticeReq");

        assertEquals(SOAP_NS, envelope.getNamespaceURI());
        assertEquals(SOAP_NS, body.getNamespaceURI());
        assertEquals(PA_NS, request.getNamespaceURI());
        assertEquals("pafn", request.getPrefix());
        assertEquals(XSI_NS, request.lookupNamespaceURI("xsi"));
        assertEquals(TNS_NS, request.lookupNamespaceURI("tns"));
        assertEquals(COMMON_NS, request.lookupNamespaceURI("common"));

        assertEquals(paFiscalCode, childText(request, "idPA"));
        assertEquals(broker, childText(request, "idBrokerPA"));
        assertEquals(station, childText(request, "idStation"));
        Element qrCode = firstChild(request, "qrCode");
        assertEquals(paFiscalCode, childText(qrCode, "fiscalCode"));
        assertEquals(noticeId, childText(qrCode, "noticeNumber"));
        assertUnqualified(firstChild(request, "idPA"));
        assertUnqualified(firstChild(request, "idBrokerPA"));
        assertUnqualified(firstChild(request, "idStation"));
        assertUnqualified(qrCode);
        assertUnqualified(firstChild(qrCode, "fiscalCode"));
        assertUnqualified(firstChild(qrCode, "noticeNumber"));
    }

    @Test
    void buildsRequestFieldsInXsdSequenceOrder() throws Exception {
        Document document = parse(PaVerifyPaymentNoticeXml.buildRequest("77777777777", "broker", "station", "302000000000000001"));
        Element request = firstChild(firstChild(document.getDocumentElement(), "Body"), "paVerifyPaymentNoticeReq");

        assertEquals(List.of("idPA", "idBrokerPA", "idStation", "qrCode"), childNames(request));
        assertEquals(List.of("fiscalCode", "noticeNumber"), childNames(firstChild(request, "qrCode")));
        assertEquals("soapenv", document.getDocumentElement().getPrefix());
    }

    @Test
    void parsesDuplicatePaymentNoticeFaultCode() {
        assertEquals("PAA_PAGAMENTO_DUPLICATO",
                PaVerifyPaymentNoticeXml.parseResponse(response("KO",
                        "<fault xmlns=\"\"><faultCode>PAA_PAGAMENTO_DUPLICATO</faultCode></fault>")));
    }

    @Test
    void preservesSurroundingWhitespaceInFaultCode() {
        assertEquals(" PAA_PAGAMENTO_DUPLICATO ",
                PaVerifyPaymentNoticeXml.parseResponse(response("KO",
                        "<fault xmlns=\"\"><faultCode> PAA_PAGAMENTO_DUPLICATO </faultCode></fault>")));
    }

    @Test
    void parsesAnyNonblankKoFaultCodeWithoutInterpretingIt() {
        assertEquals("PAA_NOT_READY",
                PaVerifyPaymentNoticeXml.parseResponse(response("KO",
                        "<fault xmlns=\"\"><faultCode>PAA_NOT_READY</faultCode></fault>")));
    }

    @Test
    void parsesOkWithoutFaultAsNull() {
        assertNull(PaVerifyPaymentNoticeXml.parseResponse(response("OK", "")));
    }

    @Test
    void parsesRealOkResponseWithSoapHeaderAndPaymentDetails() {
        String xml = """
                <soapenv:Envelope xmlns:soapenv="http://schemas.xmlsoap.org/soap/envelope/" xmlns:paf="http://pagopa-api.pagopa.gov.it/pa/paForNode.xsd">
                    <soapenv:Header/>
                    <soapenv:Body>
                        <paf:paVerifyPaymentNoticeRes>
                            <outcome>OK</outcome>
                            <paymentList>
                                <paymentOptionDescription>
                                    <amount>50.35</amount>
                                    <options>EQ</options>
                                    <dueDate>2030-07-31</dueDate>
                                    <detailDescription>pagamentoTest</detailDescription>
                                    <allCCP>true</allCCP>
                                </paymentOptionDescription>
                            </paymentList>
                            <paymentDescription>Pagamento di Test - Mocker</paymentDescription>
                            <fiscalCodePA>15376371009</fiscalCodePA>
                            <companyName>companyName</companyName>
                            <officeName>officeName</officeName>
                        </paf:paVerifyPaymentNoticeRes>
                    </soapenv:Body>
                </soapenv:Envelope>
                """;

        assertNull(PaVerifyPaymentNoticeXml.parseResponse(xml));
    }

    @Test
    void parsesKoResponseWithXmlDeclarationAndSoapHeader() {
        String xml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <soapenv:Envelope xmlns:soapenv="%s" xmlns:paf="%s">
                  <soapenv:Header><anything xmlns="urn:x">ignored</anything></soapenv:Header>
                  <soapenv:Body>
                    <paf:paVerifyPaymentNoticeRes>
                      <outcome>KO</outcome>
                      <fault>
                        <faultCode>PAA_PAGAMENTO_DUPLICATO</faultCode>
                        <faultString>duplicato</faultString>
                        <id>15376371009</id>
                      </fault>
                    </paf:paVerifyPaymentNoticeRes>
                  </soapenv:Body>
                </soapenv:Envelope>
                """.formatted(SOAP_NS, PA_NS);

        assertEquals("PAA_PAGAMENTO_DUPLICATO", PaVerifyPaymentNoticeXml.parseResponse(xml));
    }

    @Test
    void rejectsWrongRootElement() {
        assertInvalidResponse("""
                <Body xmlns="%s"><paVerifyPaymentNoticeRes xmlns="%s"><outcome xmlns="">OK</outcome></paVerifyPaymentNoticeRes></Body>
                """.formatted(SOAP_NS, PA_NS));
    }

    @Test
    void rejectsMultiplePaymentNoticeResponsesInSoapBody() {
        String xml = """
                <Envelope xmlns="%s"><Body>
                  <paVerifyPaymentNoticeRes xmlns="%s"><outcome xmlns="">OK</outcome></paVerifyPaymentNoticeRes>
                  <paVerifyPaymentNoticeRes xmlns="%s"/>
                </Body></Envelope>
                """.formatted(SOAP_NS, PA_NS, PA_NS);

        assertInvalidResponse(xml);
    }

    @Test
    void rejectsMultipleSoapBodiesWhenFirstIsEmpty() {
        String xml = """
                <Envelope xmlns="%s"><Body/><Body>
                  <paVerifyPaymentNoticeRes xmlns="%s"><outcome xmlns="">OK</outcome></paVerifyPaymentNoticeRes>
                </Body></Envelope>
                """.formatted(SOAP_NS, PA_NS);

        assertInvalidResponse(xml);
    }

    @Test
    void parsesResponseUsingDifferentNamespacePrefixes() {
        String xml = """
                <s:Envelope xmlns:s="%s">
                  <s:Body>
                    <p:paVerifyPaymentNoticeRes xmlns:p="%s">
                      <outcome>KO</outcome><fault><faultCode>PAA_OTHER</faultCode></fault>
                    </p:paVerifyPaymentNoticeRes>
                  </s:Body>
                </s:Envelope>
                """.formatted(SOAP_NS, PA_NS);

        assertEquals("PAA_OTHER", PaVerifyPaymentNoticeXml.parseResponse(xml));
    }

    @Test
    void rejectsMalformedXmlWithoutIncludingPayloadInException() {
        assertInvalidResponse("<broken>");
    }

    @Test
    void rejectsMissingOrUnknownOutcome() {
        assertInvalidResponse(response("", ""));
        assertInvalidResponse(response("MAYBE", ""));
    }

    @Test
    void rejectsWrongSoapResponseElement() {
        assertInvalidResponse(responseWithResultElement("someOtherResponse", "OK", ""));
    }

    @Test
    void rejectsCorrectLocalNamesInWrongNamespace() {
        String xml = """
                <Envelope xmlns="%s"><Body>
                  <paVerifyPaymentNoticeRes xmlns="urn:wrong"><outcome>OK</outcome></paVerifyPaymentNoticeRes>
                </Body></Envelope>
                """.formatted(SOAP_NS);

        assertInvalidResponse(xml);
    }

    @Test
    void rejectsKoWithMissingBlankOrWhitespaceFaultCode() {
        assertInvalidResponse(response("KO", ""));
        assertInvalidResponse(response("KO", "<fault xmlns=\"\"><faultCode></faultCode></fault>"));
        assertInvalidResponse(response("KO", "<fault xmlns=\"\"><faultCode> \n\t </faultCode></fault>"));
    }

    @Test
    void rejectsDtdAndExternalEntityWithoutExposingPayload() {
        String xml = """
                <!DOCTYPE Envelope [
                  <!ENTITY external SYSTEM "file:///definitely-not-readable-by-this-test">
                ]>
                <Envelope xmlns="%s"><Body>
                  <paVerifyPaymentNoticeRes xmlns="%s"><outcome>&external;</outcome></paVerifyPaymentNoticeRes>
                </Body></Envelope>
                """.formatted(SOAP_NS, PA_NS);

        assertInvalidResponse(xml);
    }

    private static String response(String outcome, String rest) {
        return responseWithResultElement("paVerifyPaymentNoticeRes", outcome, rest);
    }

    private static String responseWithResultElement(String resultElement, String outcome, String rest) {
        return """
                <Envelope xmlns="%s"><Body>
                  <%s xmlns="%s">%s%s</%s>
                </Body></Envelope>
                """.formatted(SOAP_NS, resultElement, PA_NS,
                outcome.isEmpty() ? "" : "<outcome xmlns=\"\">" + outcome + "</outcome>", rest, resultElement);
    }

    private static Document parse(String xml) throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(true);
        return factory.newDocumentBuilder().parse(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
    }

    private static Element firstChild(Element parent, String localName) {
        for (var child = parent.getFirstChild(); child != null; child = child.getNextSibling()) {
            if (child instanceof Element element && localName.equals(element.getLocalName())) {
                return element;
            }
        }
        throw new AssertionError("Missing child " + localName);
    }

    private static List<String> childNames(Element parent) {
        List<String> names = new ArrayList<>();
        for (var child = parent.getFirstChild(); child != null; child = child.getNextSibling()) {
            if (child instanceof Element element) {
                names.add(element.getLocalName());
            }
        }
        return names;
    }

    private static String childText(Element parent, String localName) {
        return firstChild(parent, localName).getTextContent();
    }

    private static void assertUnqualified(Element element) {
        assertNull(element.getNamespaceURI());
    }

    private static void assertInvalidResponse(String xml) {
        IllegalArgumentException exception = assertThrows(IllegalArgumentException.class,
                () -> PaVerifyPaymentNoticeXml.parseResponse(xml));
        assertNotNull(exception.getMessage());
        assertTrue(!exception.getMessage().isBlank());
        assertTrue(!exception.getMessage().contains(xml));
    }
}
