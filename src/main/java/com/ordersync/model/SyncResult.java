package com.ordersync.model;

/**
 * Summary of a single connector sync execution.
 */
public record SyncResult(
        String runId,
        int pagesFetched,
        int httpRetries,
        int rawRecordsFetched,
        int deduplicatedRecords,
        int rowsAccepted,
        int rowsRejected,
        long extractDurationMs,
        long loadDurationMs,
        WatermarkCursor lastCursor
) {
}
