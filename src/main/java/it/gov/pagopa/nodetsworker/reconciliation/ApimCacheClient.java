package it.gov.pagopa.nodetsworker.reconciliation;

import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.core.Response;
import org.eclipse.microprofile.rest.client.annotation.ClientHeaderParam;
import org.eclipse.microprofile.rest.client.inject.RegisterRestClient;

/** APIM cache API (through APIM) evicting cache entries. */
@RegisterRestClient(configKey = "apim-cache")
public interface ApimCacheClient {

  @DELETE
  @Path("/cache/{key}")
  @ClientHeaderParam(
      name = "Ocp-Apim-Subscription-Key",
      value = "${reconciliation.apim-cache.subscription-key}")
  Response delete(@PathParam("key") String key);
}
