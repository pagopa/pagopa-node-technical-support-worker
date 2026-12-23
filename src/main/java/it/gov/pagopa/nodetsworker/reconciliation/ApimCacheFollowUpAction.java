package it.gov.pagopa.nodetsworker.reconciliation;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.ProcessingException;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Response;
import org.eclipse.microprofile.rest.client.inject.RestClient;
import org.jboss.logging.Logger;

/**
 * Step 3: evicts the node cache entries of a payment through the APIM cache service, deleting
 * {@code nodo_*_<pa_fiscal_code>_<notice_id>} and {@code nodo_*_<payment_token>}.
 */
@ApplicationScoped
public class ApimCacheFollowUpAction implements FollowUpAction {

  private static final Logger LOG = Logger.getLogger(ApimCacheFollowUpAction.class);

  private final ApimCacheClient client;

  @Inject
  public ApimCacheFollowUpAction(@RestClient ApimCacheClient client) {
    this.client = client;
  }

  @Override
  public void execute(ReconciliationNode node, PaymentToReconcile payment) {
    if (payment == null) {
      throw new IllegalArgumentException("Payment must not be null");
    }
    requireValue(payment.paFiscalCode(), "pa_fiscal_code");
    requireValue(payment.noticeId(), "notice_id");
    requireValue(payment.paymentToken(), "payment_token");

    delete("nodo_*_" + payment.paFiscalCode() + "_" + payment.noticeId());
    delete("nodo_*_" + payment.paymentToken());
  }

  private void delete(String key) {
    int status;
    try (Response response = client.delete(key)) {
      status = response.getStatus();
    } catch (WebApplicationException e) {
      status = e.getResponse().getStatus();
    } catch (ProcessingException e) {
      throw new IllegalStateException("APIM cache HTTP transport failure", e);
    }
    if (status == Response.Status.NOT_FOUND.getStatusCode()) {
      // Nothing cached under this key: the eviction goal is already met.
      LOG.debugf("APIM cache key %s not found", key);
      return;
    }
    if (status < 200 || status >= 300) {
      throw new IllegalStateException("APIM cache DELETE failed with status " + status);
    }
    LOG.debugf("APIM cache key %s deleted", key);
  }

  private static void requireValue(String value, String field) {
    if (value == null || value.isBlank()) {
      throw new IllegalArgumentException("Payment " + field + " must not be blank");
    }
  }
}
