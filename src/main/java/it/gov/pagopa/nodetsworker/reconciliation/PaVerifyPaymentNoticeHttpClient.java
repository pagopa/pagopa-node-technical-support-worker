package it.gov.pagopa.nodetsworker.reconciliation;

import it.gov.pagopa.nodetsworker.reconciliation.PaymentNoticeStationResolver.ResolvedStation;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.ProcessingException;
import jakarta.ws.rs.client.Client;
import jakarta.ws.rs.client.ClientBuilder;
import jakarta.ws.rs.client.Entity;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/** Reusable HTTP transport for payment-notice SOAP requests. */
@ApplicationScoped
public class PaVerifyPaymentNoticeHttpClient implements AutoCloseable {

  private final String directIp;
  private final String forwarderBaseUrl;
  private final String forwarderSubscriptionKey;
  private final Client client;

  @Inject
  public PaVerifyPaymentNoticeHttpClient(
      @ConfigProperty(
              name = "reconciliation.direct-connection-ip",
              defaultValue = "")
          Optional<String> directIp,
      @ConfigProperty(
              name = "reconciliation.forwarder.url",
              defaultValue = "")
          Optional<String> forwarderBaseUrl,
      @ConfigProperty(
              name = "reconciliation.forwarder.subscription-key",
              defaultValue = "")
          Optional<String> forwarderSubscriptionKey,
      @ConfigProperty(
              name = "reconciliation.http.connect-timeout-ms",
              defaultValue = "2000")
          long connectTimeoutMillis,
      @ConfigProperty(
              name = "reconciliation.http.read-timeout-ms",
              defaultValue = "7000")
          long readTimeoutMillis) {
    if (connectTimeoutMillis <= 0 || readTimeoutMillis <= 0) {
      throw new IllegalArgumentException("HTTP client timeouts must be positive");
    }
    this.directIp = directIp.orElse("");
    this.forwarderBaseUrl = forwarderBaseUrl.orElse("");
    this.forwarderSubscriptionKey = forwarderSubscriptionKey.orElse("");
    this.client = createClient(ClientBuilder.newBuilder(), connectTimeoutMillis, readTimeoutMillis);
  }

  static Client createClient(
      ClientBuilder builder, long connectTimeoutMillis, long readTimeoutMillis) {
    return builder
        .connectTimeout(connectTimeoutMillis, TimeUnit.MILLISECONDS)
        .readTimeout(readTimeoutMillis, TimeUnit.MILLISECONDS)
        .build();
  }

  public String post(ResolvedStation station, String xml) {
    if (station == null) {
      throw new IllegalArgumentException("Resolved station must not be null");
    }
    if (xml == null) {
      throw new IllegalArgumentException("Payment notice XML must not be null");
    }

    String stationIp = text(station.connection(), "ip");
    String pofPath = text(station.servicePof(), "path");
    boolean pofViaForwarder = pofPath != null && pofPath.contains("forward");
    if (directIp != null && !directIp.isBlank() && directIp.equals(stationIp) && !pofViaForwarder) {
      return postDirect(station, xml);
    }
    return postForwarded(station, xml);
  }

  private String postDirect(ResolvedStation station, String xml) {
    String protocol = text(station.connection(), "protocol");
    String host = text(station.connection(), "ip");
    int port = integer(station.connection(), "port", "station connection");
    String servicePath = text(station.servicePof(), "path");
    if (protocol == null || !(protocol.equalsIgnoreCase("http") || protocol.equalsIgnoreCase("https"))) {
      throw new IllegalArgumentException("Invalid station connection protocol");
    }
    if (host == null || hasControlCharacter(host)) {
      throw new IllegalArgumentException("Invalid station connection host");
    }
    if (port < 1 || port > 65535) {
      throw new IllegalArgumentException("Invalid station connection port");
    }
    if (servicePath == null || servicePath.isBlank() || hasControlCharacter(servicePath)) {
      throw new IllegalArgumentException("Invalid station service_pof path");
    }
    String normalizedPath = servicePath.replaceFirst("^/+", "");
    try {
      // Lower-case the scheme: the Vert.x-based client only enables TLS for a lower-case "https",
      // so an upper-case "HTTPS" would send plain HTTP to the TLS port (answered with 400).
      URI uri =
          new URI(
              protocol.toLowerCase(java.util.Locale.ROOT),
              null,
              host,
              port,
              "/" + normalizedPath,
              null,
              null);
      if (uri.getHost() == null) {
        throw new IllegalArgumentException("Invalid station connection host");
      }
      return execute(uri.toString(), xml, null, null, null);
    } catch (URISyntaxException e) {
      throw new IllegalArgumentException("Invalid station connection URL");
    }
  }

  private String postForwarded(ResolvedStation station, String xml) {
    if (forwarderBaseUrl == null || forwarderBaseUrl.isBlank()) {
      throw new IllegalArgumentException("Forwarder URL must be configured");
    }
    if (forwarderSubscriptionKey == null
        || forwarderSubscriptionKey.isBlank()
        || hasControlCharacter(forwarderSubscriptionKey)) {
      throw new IllegalArgumentException("Forwarder subscription key must be configured");
    }
    JsonValues target = targetValues(station);
    URI baseUri;
    try {
      baseUri = URI.create(forwarderBaseUrl);
    } catch (IllegalArgumentException e) {
      throw new IllegalArgumentException("Forwarder URL must be an absolute HTTP(S) URL");
    }
    if (!baseUri.isAbsolute()
        || !("http".equalsIgnoreCase(baseUri.getScheme())
            || "https".equalsIgnoreCase(baseUri.getScheme()))
        || baseUri.getHost() == null
        || baseUri.getUserInfo() != null
        || baseUri.getQuery() != null
        || baseUri.getFragment() != null) {
      throw new IllegalArgumentException("Forwarder URL must be an absolute HTTP(S) URL");
    }
    String base = forwarderBaseUrl.replaceFirst("/+$", "");
    return execute(
        base + "/forward", xml, target.host(), target.port(), target.path());
  }

  private String execute(
      String url, String xml, String targetHost, String targetPort, String targetPath) {
    try (Response response =
        request(url, targetHost, targetPort, targetPath)
            .post(Entity.entity(xml, MediaType.TEXT_XML))) {
      int status = response.getStatus();
      if (status < 200 || status >= 300) {
        throw new IllegalStateException(
            "Payment notice HTTP request failed with status " + status);
      }
      return response.readEntity(String.class);
    } catch (ProcessingException e) {
      throw new IllegalStateException("Payment notice HTTP transport failure");
    }
  }

  private jakarta.ws.rs.client.Invocation.Builder request(
      String url, String targetHost, String targetPort, String targetPath) {
    jakarta.ws.rs.client.Invocation.Builder request =
        client.target(url).request().header("SOAPAction", "paVerifyPaymentNotice");
    if (targetHost != null) {
      request
          .header("Ocp-Apim-Subscription-Key", forwarderSubscriptionKey)
          .header("X-Host-Url", targetHost)
          .header("X-Host-Port", targetPort)
          .header("X-Host-Path", targetPath);
    }
    return request;
  }

  private static JsonValues targetValues(ResolvedStation station) {
    String host = text(station.servicePof(), "target_host");
    String path = text(station.servicePof(), "target_path");
    int port = integer(station.servicePof(), "target_port", "service_pof");
    if (host == null || host.isBlank() || hasControlCharacter(host)) {
      throw new IllegalArgumentException("Invalid station service_pof target_host");
    }
    if (port < 1 || port > 65535) {
      throw new IllegalArgumentException("Invalid station service_pof target_port");
    }
    if (path == null || path.isBlank() || hasControlCharacter(path)) {
      throw new IllegalArgumentException("Invalid station service_pof target_path");
    }
    return new JsonValues(host, Integer.toString(port), path);
  }

  private static String text(com.fasterxml.jackson.databind.JsonNode node, String field) {
    if (node == null) {
      return null;
    }
    var value = node.get(field);
    return value != null && value.isTextual() ? value.textValue() : null;
  }

  private static int integer(
      com.fasterxml.jackson.databind.JsonNode node, String field, String description) {
    if (node == null) {
      throw new IllegalArgumentException("Invalid " + description + ": missing " + field);
    }
    var value = node.get(field);
    if (value == null || !value.isIntegralNumber() || !value.canConvertToInt()) {
      throw new IllegalArgumentException("Invalid " + description + ": missing or invalid " + field);
    }
    return value.intValue();
  }

  private static boolean hasControlCharacter(String value) {
    return value.chars().anyMatch(Character::isISOControl);
  }

  @PreDestroy
  @Override
  public void close() {
    client.close();
  }

  private record JsonValues(String host, String port, String path) {}
}
