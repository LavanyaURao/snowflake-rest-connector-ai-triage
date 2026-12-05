package com.ordersync.model;

import java.time.Instant;

/**
 * Persisted audit summary of a connector sync execution.
 * Returned by GET /runs/{runId} and consumed by Day 3's AI incident triage.
 */
public record RunSummary(
        String runId,
        String status,
        int pagesFetched,
        int httpRetries,
        int rawRecordsFetched,
        int deduplicatedRecords,
        int rowsAccepted,
        int rowsRejected,
        long extractDurationMs,
        long loadDurationMs,
        String errorStage,
        String errorCode,
        String errorMessage,
        WatermarkCursor cursor,
        Instant startedAt,
        Instant finishedAt
) {
    public static final String STATUS_SUCCEEDED = "SUCCEEDED";
    public static final String STATUS_FAILED = "FAILED";
}
