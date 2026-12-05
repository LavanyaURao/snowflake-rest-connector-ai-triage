package com.ordersync.warehouse;

/**
 * Outcome of loading a batch of orders into the target warehouse.
 */
public record LoadResult(
        int rowsAccepted,
        int rowsRejected,
        long loadDurationMs
) {
}
