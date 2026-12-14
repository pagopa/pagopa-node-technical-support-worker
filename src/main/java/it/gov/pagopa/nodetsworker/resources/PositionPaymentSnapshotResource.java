package it.gov.pagopa.nodetsworker.resources;

import io.quarkus.arc.profile.IfBuildProfile;
import it.gov.pagopa.nodetsworker.models.PositionPaymentSnapshotDto;
import it.gov.pagopa.nodetsworker.service.PositionPaymentSnapshotService;
import jakarta.inject.Inject;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.MediaType;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.eclipse.microprofile.openapi.annotations.security.SecurityRequirement;

import java.util.Optional;

@Path("/paymentToken")
@Produces(MediaType.APPLICATION_JSON)
@SecurityRequirement(name = "SecurityScheme")
@IfBuildProfile(anyOf = {"build", "dev", "uat", "prod", "test", "technical_support"})
public class PositionPaymentSnapshotResource {

    @Inject
    PositionPaymentSnapshotService service;

    @ConfigProperty(name = "snapshot.offline.nodes.offline-ndp004.service-identifier", defaultValue = "")
    String defaultServiceIdentifier;

    @GET
    @Path("/{paymentToken}")
    public PositionPaymentSnapshotDto getByPaymentToken(
            @PathParam("paymentToken") String paymentToken,
            @QueryParam("serviceIdentifier") Optional<String> serviceIdentifierOpt
    ) {
        String serviceIdentifier = serviceIdentifierOpt.orElse(defaultServiceIdentifier);
        return service.getByPaymentToken(paymentToken, serviceIdentifier);
    }
}