package com.ordersync.warehouse;

import com.ordersync.model.QuarantinedOrder;

import java.util.List;

/**
 * Read-only query boundary for retrieving quarantined rows for a run so incident triage
 * can construct PII-masked validation examples.
 */
@FunctionalInterface
public interface QuarantineReader {
    List<QuarantinedOrder> findQuarantinedOrders(String runId);
}
