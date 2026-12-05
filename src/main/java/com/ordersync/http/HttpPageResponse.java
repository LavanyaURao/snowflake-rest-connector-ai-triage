package com.ordersync.http;

/**
 * Raw HTTP response metadata and body for a fetched page of orders.
 */
public record HttpPageResponse(
        int statusCode,
        String body,
        int retriesUsed,
        long elapsedMs
) {
}
