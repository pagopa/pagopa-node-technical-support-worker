package it.gov.pagopa.nodetsworker.service;

import it.gov.pagopa.nodetsworker.datasource.DatasourceRegistry;
import it.gov.pagopa.nodetsworker.exceptions.AppErrorCodeMessageEnum;
import it.gov.pagopa.nodetsworker.exceptions.AppException;
import it.gov.pagopa.nodetsworker.repository.JdbcPositionPaymentSnapshotReader;
import it.gov.pagopa.nodetsworker.repository.PositionPaymentSnapshotReader;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

@ApplicationScoped
public class OfflinePositionPaymentSnapshotReaderRouter {

    private final OfflineSnapshotRouter snapshotRouter;
    private final DatasourceRegistry datasources;
    private final String ndp001Schema;
    private final String ndp004Schema;
    private final ConcurrentMap<String, PositionPaymentSnapshotReader> readers = new ConcurrentHashMap<>();

    @Inject
    public OfflinePositionPaymentSnapshotReaderRouter(
            OfflineSnapshotRouter snapshotRouter,
            DatasourceRegistry datasources,
            @ConfigProperty(
                    name = "quarkus.hibernate-orm.offline-ndp001.database.default-schema",
                    defaultValue = "")
            Optional<String> ndp001Schema,
            @ConfigProperty(
                    name = "quarkus.hibernate-orm.database.default-schema",
                    defaultValue = "")
            Optional<String> ndp004Schema) {
        this.snapshotRouter = snapshotRouter;
        this.datasources = datasources;
        this.ndp001Schema = ndp001Schema.orElse("");
        this.ndp004Schema = ndp004Schema.orElse("");
    }

    public PositionPaymentSnapshotReader resolve(String serviceIdentifier) {
        if (serviceIdentifier == null || serviceIdentifier.isBlank()) {
            throw new AppException(AppErrorCodeMessageEnum.BAD_REQUEST);
        }
        OfflineSnapshotRouter.OfflineNode node = snapshotRouter.resolve(serviceIdentifier);
        return readers.computeIfAbsent(node.datasource(), datasource ->
                new JdbcPositionPaymentSnapshotReader(
                        datasources.dataSource(datasource), datasource, schemaFor(datasource)));
    }

    private String schemaFor(String datasource) {
        return switch (datasource) {
            case DatasourceRegistry.OFFLINE_NDP001 -> ndp001Schema;
            case DatasourceRegistry.OFFLINE_NDP004 -> ndp004Schema;
            default -> throw new IllegalStateException("Unsupported offline snapshot datasource: " + datasource);
        };
    }
}
