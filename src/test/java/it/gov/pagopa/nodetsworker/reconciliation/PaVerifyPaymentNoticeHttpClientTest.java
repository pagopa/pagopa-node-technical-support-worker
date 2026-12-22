package it.gov.pagopa.nodetsworker.reconciliation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import it.gov.pagopa.nodetsworker.reconciliation.PaymentNoticeStationResolver.ResolvedStation;
import jakarta.ws.rs.client.Client;
import jakarta.ws.rs.client.ClientBuilder;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

class PaVerifyPaymentNoticeHttpClientTest {

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String XML = "<soap:Envelope>payment-secret-987</soap:Envelope>";
  private static final String SENTINEL_KEY = "subscription-secret-abc";
  private static final String SENTINEL_RESPONSE = "private-response-secret";

  @Test
  void declaresReconciliationConfigurationBindingsInApplicationProperties() throws Exception {
    Properties properties = new Properties();
    try (var input =
        PaVerifyPaymentNoticeHttpClient.class
            .getClassLoader()
            .getResourceAsStream("application.properties")) {
      assertTrue(input != null, "application.properties must be on the test classpath");
      properties.load(input);
    }

    assertEquals(
        "${RECONCILIATION_DIRECT_CONNECTION_IP:}",
        properties.getProperty("reconciliation.direct-connection-ip"));
    assertEquals(
        "${RECONCILIATION_FORWARDER_URL:}",
        properties.getProperty("reconciliation.forwarder.url"));
    assertEquals(
        "${RECONCILIATION_FORWARDER_SUBSCRIPTION_KEY:}",
        properties.getProperty("reconciliation.forwarder.subscription-key"));
    assertEquals(
        "${RECONCILIATION_HTTP_CONNECT_TIMEOUT_MS:2000}",
        properties.getProperty("reconciliation.http.connect-timeout-ms"));
    assertEquals(
        "${RECONCILIATION_HTTP_READ_TIMEOUT_MS:7000}",
        properties.getProperty("reconciliation.http.read-timeout-ms"));
  }

  @Test
  void injectsConfigurationFromRequiredKeysAndDefaults() throws Exception {
    var parameters =
        PaVerifyPaymentNoticeHttpClient.class
            .getConstructor(Optional.class, Optional.class, Optional.class, long.class, long.class)
            .getParameters();

    assertConfigProperty(parameters[0], "reconciliation.direct-connection-ip", "");
    assertConfigProperty(parameters[1], "reconciliation.forwarder.url", "");
    assertConfigProperty(parameters[2], "reconciliation.forwarder.subscription-key", "");
    assertConfigProperty(parameters[3], "reconciliation.http.connect-timeout-ms", "2000");
    assertConfigProperty(parameters[4], "reconciliation.http.read-timeout-ms", "7000");
  }

  @Test
  void representsOptionalRoutingConfigurationAsOptionalValues() throws Exception {
    var parameters =
        PaVerifyPaymentNoticeHttpClient.class
            .getConstructor(Optional.class, Optional.class, Optional.class, long.class, long.class)
            .getParameters();

    assertEquals(Optional.class, parameters[0].getType());
    assertEquals(Optional.class, parameters[1].getType());
    assertEquals(Optional.class, parameters[2].getType());
  }

  @Test
  void passesConfiguredTimeoutDefaultsToTheHttpClientBuilder() throws Exception {
    var parameters =
        PaVerifyPaymentNoticeHttpClient.class
            .getConstructor(Optional.class, Optional.class, Optional.class, long.class, long.class)
            .getParameters();
    long connectTimeout =
        Long.parseLong(
            parameters[3]
                .getAnnotation(org.eclipse.microprofile.config.inject.ConfigProperty.class)
                .defaultValue());
    long readTimeout =
        Long.parseLong(
            parameters[4]
                .getAnnotation(org.eclipse.microprofile.config.inject.ConfigProperty.class)
                .defaultValue());
    ClientBuilder builder = mock(ClientBuilder.class);
    Client client = mock(Client.class);
    when(builder.connectTimeout(anyLong(), any(TimeUnit.class))).thenReturn(builder);
    when(builder.readTimeout(anyLong(), any(TimeUnit.class))).thenReturn(builder);
    when(builder.build()).thenReturn(client);

    assertEquals(
        client,
        PaVerifyPaymentNoticeHttpClient.createClient(builder, connectTimeout, readTimeout));

    verify(builder).connectTimeout(2_000, TimeUnit.MILLISECONDS);
    verify(builder).readTimeout(7_000, TimeUnit.MILLISECONDS);
    verify(builder).build();
  }

  @Test
  void sendsDirectPostUsingStationConnectionAndNormalizedPath() throws Exception {
    AtomicReference<String> requestPath = new AtomicReference<>();
    AtomicReference<String> requestContentType = new AtomicReference<>();
    AtomicReference<String> requestBody = new AtomicReference<>();
    AtomicReference<String> soapAction = new AtomicReference<>();
    try (TestServer server = new TestServer(exchange -> {
      soapAction.set(exchange.getRequestHeaders().getFirst("SOAPAction"));
      requestPath.set(exchange.getRequestURI().getPath());
      requestContentType.set(exchange.getRequestHeaders().getFirst("Content-Type"));
      requestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
      respond(exchange, 200, "direct-ok");
    })) {
      ResolvedStation station = station(server.host(), server.port(), "///soap/verify");
      try (PaVerifyPaymentNoticeHttpClient client =
          client(server.host(), "", "", 2_000, 2_000)) {
        assertEquals("direct-ok", client.post(station, XML));
      }
    }

    assertEquals("/soap/verify", requestPath.get());
    assertTrue(requestContentType.get().startsWith("text/xml"));
    assertEquals("paVerifyPaymentNotice", soapAction.get());
    assertEquals(XML, requestBody.get());
  }

  @Test
  void forwardsWhenDirectIpIsBlankAndStripsAllTrailingBaseSlashes() throws Exception {
    assertForwarded("");
  }

  @Test
  void forwardsWhenConfiguredDirectIpDiffersFromStationIp() throws Exception {
    assertForwarded("api.dev.platform.pagopa.it");
  }

  @Test
  void rejectsNon2xxWithoutExposingResponseBody() throws Exception {
    String[] logs = captureLogs(() -> {
      try (TestServer server = new TestServer(exchange -> respond(exchange, 503, SENTINEL_RESPONSE));
          PaVerifyPaymentNoticeHttpClient client =
              client("", server.url() + "////", SENTINEL_KEY, 2_000, 2_000)) {
        IllegalStateException error =
            assertThrows(IllegalStateException.class, () -> client.post(forwardedStation(), XML));
        assertTrue(error.getMessage().contains("503"));
        assertFalse(error.getMessage().contains(SENTINEL_RESPONSE));
        assertFalse(error.getMessage().contains(XML));
        assertFalse(error.getMessage().contains(SENTINEL_KEY));
      } catch (IOException e) {
        throw new AssertionError(e);
      }
    });
    assertNoSensitiveLogs(logs);
  }

  @Test
  void reportsTransportFailureWithoutExposingPaymentDataOrKey() throws Exception {
    String[] logs = captureLogs(() -> {
      try (PaVerifyPaymentNoticeHttpClient client =
          client("", "http://127.0.0.1:1", SENTINEL_KEY, 300, 300)) {
        IllegalStateException error =
            assertThrows(IllegalStateException.class, () -> client.post(forwardedStation(), XML));
        assertTrue(error.getMessage().toLowerCase().contains("transport"));
        assertFalse(error.getMessage().contains(XML));
        assertFalse(error.getMessage().contains(SENTINEL_KEY));
      }
    });
    assertNoSensitiveLogs(logs);
  }

  @Test
  void rejectsMissingForwarderUrlAndKeyWithDescriptiveErrors() {
    assertConfigError(
        () -> client("", "", SENTINEL_KEY, 1_000, 1_000),
        forwardedStation(),
        "forwarder URL");
    assertConfigError(
        () -> client("", "http://127.0.0.1:1234", " ", 1_000, 1_000),
        forwardedStation(),
        "subscription key");
  }

  @Test
  void rejectsEachMissingDirectConnectionComponent() {
    for (String connection : List.of(
        "{\"ip\":\"127.0.0.1\",\"port\":1234}",
        "{\"protocol\":\"http\",\"ip\":\"bad host\",\"port\":1234}",
        "{\"protocol\":\"http\",\"ip\":\"127.0.0.1\"}")) {
      ResolvedStation station = station(connection, "{}", "{\"path\":\"/verify\"}");
      assertConfigError(
          () -> client(station.connection().path("ip").asText(), "", "", 1_000, 1_000),
          station,
          "station connection");
    }
    ResolvedStation missingPath = station(
        "{\"protocol\":\"http\",\"ip\":\"127.0.0.1\",\"port\":1234}", "{}", "{}");
    assertConfigError(
        () -> client("127.0.0.1", "", "", 1_000, 1_000),
        missingPath,
        "service_pof path");
  }

  @Test
  void rejectsEachMissingForwarderTargetComponent() {
    for (String servicePof : List.of(
        "{\"target_port\":8080,\"target_path\":\"/verify\"}",
        "{\"target_host\":\"localhost\",\"target_path\":\"/verify\"}",
        "{\"target_host\":\"localhost\",\"target_port\":8080}",
        "{}")) {
      ResolvedStation station =
          station("{\"protocol\":\"http\",\"ip\":\"127.0.0.1\",\"port\":1234}", "{}", servicePof);
      assertConfigError(
          () -> client("other-host", "http://127.0.0.1:1234", SENTINEL_KEY, 1_000, 1_000),
          station,
          "service_pof");
    }
  }

  @Test
  void rejectsUnusableForwarderUrlAndNonpositiveTimeouts() {
    try (PaVerifyPaymentNoticeHttpClient client =
        client("", "not-an-absolute-url", SENTINEL_KEY, 1_000, 1_000)) {
      assertThrows(
          IllegalArgumentException.class, () -> client.post(forwardedStation(), XML));
    }
    assertThrows(
        IllegalArgumentException.class, () -> client("", "", "", 0, 1_000));
    assertThrows(
        IllegalArgumentException.class, () -> client("", "", "", 1_000, -1));
  }

  @Test
  void acceptsServicePathsWithOrWithoutLeadingSlashAndUsesOneSeparator() throws Exception {
    for (String path : List.of("verify", "///verify")) {
      AtomicReference<String> requestPath = new AtomicReference<>();
      try (TestServer server = new TestServer(exchange -> {
        requestPath.set(exchange.getRequestURI().getPath());
        respond(exchange, 200, "ok");
      });
          PaVerifyPaymentNoticeHttpClient client =
              client(server.host(), "", "", 2_000, 2_000)) {
        assertEquals("ok", client.post(station(server.host(), server.port(), path), XML));
      }
      assertEquals("/verify", requestPath.get());
    }
  }

  private static void assertForwarded(String directIp) throws Exception {
    AtomicReference<String> requestPath = new AtomicReference<>();
    AtomicReference<String> requestBody = new AtomicReference<>();
    AtomicReference<String> subscriptionKey = new AtomicReference<>();
    AtomicReference<String> hostUrl = new AtomicReference<>();
    AtomicReference<String> hostPort = new AtomicReference<>();
    AtomicReference<String> hostPath = new AtomicReference<>();
    AtomicReference<String> soapAction = new AtomicReference<>();
    try (TestServer server = new TestServer(exchange -> {
      requestPath.set(exchange.getRequestURI().getPath());
      requestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
      soapAction.set(exchange.getRequestHeaders().getFirst("SOAPAction"));
      subscriptionKey.set(exchange.getRequestHeaders().getFirst("Ocp-Apim-Subscription-Key"));
      hostUrl.set(exchange.getRequestHeaders().getFirst("X-Host-Url"));
      hostPort.set(exchange.getRequestHeaders().getFirst("X-Host-Port"));
      hostPath.set(exchange.getRequestHeaders().getFirst("X-Host-Path"));
      respond(exchange, 200, "forwarded-ok");
    });
        PaVerifyPaymentNoticeHttpClient client =
            client(directIp, server.url() + "////", SENTINEL_KEY, 2_000, 2_000)) {
      assertEquals("forwarded-ok", client.post(forwardedStation(), XML));
    }

    assertEquals("/forward", requestPath.get());
    assertEquals(XML, requestBody.get());
    assertEquals(SENTINEL_KEY, subscriptionKey.get());
    assertEquals("https://station.example", hostUrl.get());
    assertEquals("8443", hostPort.get());
    assertEquals("/pof/verify", hostPath.get());
    assertEquals("paVerifyPaymentNotice", soapAction.get());
  }

  private static void assertConfigProperty(
      java.lang.reflect.Parameter parameter, String expectedName, String expectedDefault) {
    org.eclipse.microprofile.config.inject.ConfigProperty property =
        parameter.getAnnotation(org.eclipse.microprofile.config.inject.ConfigProperty.class);
    assertEquals(expectedName, property.name());
    assertEquals(expectedDefault, property.defaultValue());
  }

  private static void assertConfigError(
      Supplier<PaVerifyPaymentNoticeHttpClient> clientSupplier,
      ResolvedStation station,
      String expected) {
    String[] logs = captureLogs(() -> {
      try (PaVerifyPaymentNoticeHttpClient client = clientSupplier.get()) {
        IllegalArgumentException error =
            assertThrows(IllegalArgumentException.class, () -> client.post(station, XML));
        assertTrue(error.getMessage().toLowerCase().contains(expected.toLowerCase()));
        assertFalse(error.getMessage().contains(XML));
        assertFalse(error.getMessage().contains(SENTINEL_KEY));
      }
    });
    assertNoSensitiveLogs(logs);
  }

  private static void assertNoSensitiveLogs(String[] logs) {
    for (String log : logs) {
      assertFalse(log.contains("payment-secret-987"));
      assertFalse(log.contains(SENTINEL_KEY));
      assertFalse(log.contains(SENTINEL_RESPONSE));
    }
  }

  private static String[] captureLogs(Runnable action) {
    List<String> messages = new ArrayList<>();
    java.util.logging.Logger root =
        java.util.logging.LogManager.getLogManager().getLogger("");
    java.util.logging.Handler handler = new java.util.logging.Handler() {
      @Override
      public void publish(java.util.logging.LogRecord record) {
        messages.add(record.getMessage());
      }

      @Override
      public void flush() {}

      @Override
      public void close() {}
    };
    root.addHandler(handler);
    try {
      action.run();
    } finally {
      root.removeHandler(handler);
    }
    return messages.toArray(String[]::new);
  }

  private static PaVerifyPaymentNoticeHttpClient client(
      String directIp, String forwarderUrl, String key, long connectTimeout, long readTimeout) {
    return new PaVerifyPaymentNoticeHttpClient(
        Optional.ofNullable(directIp),
        Optional.ofNullable(forwarderUrl),
        Optional.ofNullable(key),
        connectTimeout,
        readTimeout);
  }

  private static ResolvedStation forwardedStation() {
    return station(
        "{\"protocol\":\"https\",\"ip\":\"station-ip\",\"port\":443}",
        "{}",
        "{\"target_host\":\"https://station.example\",\"target_port\":8443,"
            + "\"target_path\":\"/pof/verify\"}");
  }

  private static ResolvedStation station(String ip, int port, String path) {
    return station(
        "{\"protocol\":\"http\",\"ip\":\"" + ip + "\",\"port\":" + port + "}",
        "{}",
        "{\"path\":\"" + path + "\"}");
  }

  private static ResolvedStation station(
      String connectionJson, String serviceJson, String servicePofJson) {
    return new ResolvedStation(
        "station-1",
        "broker-1",
        json(connectionJson),
        json(serviceJson),
        json(servicePofJson));
  }

  private static JsonNode json(String value) {
    try {
      return JSON.readTree(value);
    } catch (IOException e) {
      throw new AssertionError(e);
    }
  }

  private static void respond(
      com.sun.net.httpserver.HttpExchange exchange, int status, String body) throws IOException {
    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
    exchange.sendResponseHeaders(status, bytes.length);
    exchange.getResponseBody().write(bytes);
    exchange.close();
  }

  private static final class TestServer implements AutoCloseable {
    private final HttpServer server;

    private TestServer(com.sun.net.httpserver.HttpHandler handler) throws IOException {
      server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
      server.createContext("/", handler);
      server.start();
    }

    private String host() {
      return "127.0.0.1";
    }

    private int port() {
      return server.getAddress().getPort();
    }

    private String url() {
      return "http://" + host() + ":" + port();
    }

    @Override
    public void close() {
      server.stop(0);
    }
  }
}
