package it.gov.pagopa.nodetsworker.reconciliation;

import it.gov.pagopa.nodetsworker.observability.apiconfig.cache.ConfigCacheService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/** Looks up a payment notice status using the current API Config snapshot. */
@ApplicationScoped
public class PaVerifyPaymentNoticeStatusLookup implements StatusLookup {

  private final ConfigCacheService configCacheService;
  private final PaVerifyPaymentNoticeHttpClient httpClient;
  private final PaymentNoticeStationResolver stationResolver;

  @Inject
  public PaVerifyPaymentNoticeStatusLookup(
      ConfigCacheService configCacheService, PaVerifyPaymentNoticeHttpClient httpClient) {
    this.configCacheService = configCacheService;
    this.httpClient = httpClient;
    this.stationResolver = new PaymentNoticeStationResolver();
  }

  @Override
  public String fetchStatusCode(ReconciliationNode node, PaymentToReconcile payment) {
    var snapshot =
        configCacheService
            .current()
            .orElseThrow(() -> new IllegalStateException("API Config snapshot is not available"));
    var station = stationResolver.resolve(snapshot, payment);
    String request =
        PaVerifyPaymentNoticeXml.buildRequest(
            payment.paFiscalCode(), station.brokerCode(), station.stationId(), payment.noticeId());
    String response = httpClient.post(station, request);
    return PaVerifyPaymentNoticeXml.parseResponse(response);
  }
}
