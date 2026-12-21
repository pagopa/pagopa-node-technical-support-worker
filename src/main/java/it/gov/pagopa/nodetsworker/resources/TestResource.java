package it.gov.pagopa.nodetsworker.resources;

import it.gov.pagopa.nodetsworker.exceptions.AppErrorCodeMessageEnum;
import it.gov.pagopa.nodetsworker.reconciliation.ReconciliationNode;
import it.gov.pagopa.nodetsworker.reconciliation.ReconciliationService;
import it.gov.pagopa.nodetsworker.resources.response.InfoResponse;
import it.gov.pagopa.nodetsworker.service.WorkerService;
import it.gov.pagopa.nodetsworker.util.AppMessageUtil;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.media.Content;
import org.eclipse.microprofile.openapi.annotations.media.Schema;
import org.eclipse.microprofile.openapi.annotations.responses.APIResponse;
import org.eclipse.microprofile.openapi.annotations.responses.APIResponses;
import org.eclipse.microprofile.openapi.annotations.tags.Tag;
import org.jboss.logging.Logger;

import java.util.Arrays;

@Path("/test")
@Tag(name = "Test", description = "Test operations")
public class TestResource {

  @Inject Logger log;

  @ConfigProperty(name = "app.name", defaultValue = "app")
  String name;

  @ConfigProperty(name = "app.version", defaultValue = "0.0.0")
  String version;

  @ConfigProperty(name = "app.environment", defaultValue = "local")
  String environment;

  @Inject
  private ReconciliationService reconciliationService;

  @Produces(MediaType.APPLICATION_JSON)
  @GET
  @Path("/reconciliation")
  public void reconciliation() {
    log.infof("Test environment: [%s] - name: [%s] - version: [%s]", environment, name, version);

    reconciliationService.run(ReconciliationNode.NDP001);
  }
}
