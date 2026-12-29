package it.gov.pagopa.nodetsworker.reconciliation;

import it.gov.pagopa.nodetsworker.datasource.DatasourceRegistry;

/** A service identifier the reconciliation runs on, with the offline datasource it reads and checkpoints on. */
public enum ReconciliationNode {
    NDP001("ndp001", DatasourceRegistry.OFFLINE_NDP001),
    NDP004("ndp004", DatasourceRegistry.OFFLINE_NDP004);

    private final String key;
    private final String offlineDatasource;

    ReconciliationNode(String key, String offlineDatasource) {
        this.key = key;
        this.offlineDatasource = offlineDatasource;
    }

    public String key() {
        return key;
    }

    public String offlineDatasource() {
        return offlineDatasource;
    }

    /** Property holding the per-node switch of the activity. */
    public String enabledProperty() {
        return "reconciliation.nodes." + key + ".enabled";
    }
}
