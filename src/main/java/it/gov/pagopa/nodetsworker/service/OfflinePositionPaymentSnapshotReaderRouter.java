package it.gov.pagopa.nodetsworker.service;

import it.gov.pagopa.nodetsworker.datasource.DatasourceRegistry;
import it.gov.pagopa.nodetsworker.exceptions.AppErrorCodeMessageEnum;
import it.gov.pagopa.nodetsworker.exceptions.AppException;
import it.gov.pagopa.nodetsworker.repository.JdbcPositionPaymentSnapshotReader;
import it.gov.pagopa.nodetsworker.repository.PositionPaymentSnapshotReader;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

@ApplicationScoped
public class OfflinePositionPaymentSnapshotReaderRouter {

    private final OfflineSnapshotRouter snapshotRouter;
    private final DatasourceRegistry datasources;
    private final ConcurrentMap<String, PositionPaymentSnapshotReader> readers = new ConcurrentHashMap<>();

    @Inject
    public OfflinePositionPaymentSnapshotReaderRouter(
            OfflineSnapshotRouter snapshotRouter,
            DatasourceRegistry datasources) {
        this.snapshotRouter = snapshotRouter;
        this.datasources = datasources;
    }

    public PositionPaymentSnapshotReader resolve(String serviceIdentifier) {
        if (serviceIdentifier == null || serviceIdentifier.isBlank()) {
            throw new AppException(AppErrorCodeMessageEnum.BAD_REQUEST);
        }
        OfflineSnapshotRouter.OfflineNode node = snapshotRouter.resolve(serviceIdentifier);
        return readers.computeIfAbsent(node.datasource(), datasource ->
                new JdbcPositionPaymentSnapshotReader(datasources.dataSource(datasource), datasource));
    }
}
