package com.ordersync.triage;

import java.util.List;

/**
 * Strictly structured, PII-masked metadata payload sent to the incident triage model.
 * Contains zero raw emails, passwords, API keys, or full order payloads.
 */
public record TriageInput(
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
        String sanitizedErrorMessage,
        List<MaskedValidationExample> maskedValidationExamples
) {
}
