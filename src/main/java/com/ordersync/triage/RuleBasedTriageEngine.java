package com.ordersync.triage;

import com.ordersync.model.RunSummary;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Deterministic rule-based incident triage engine.
 * Serves both as the baseline for evaluation (Requirement 8) and the guaranteed fallback
 * whenever the LLM is unavailable, times out, or fails output validation (Requirement 7).
 */
public class RuleBasedTriageEngine {

    public TriageReport triage(TriageInput input) {
        return triageWithSource(input, TriageReport.SOURCE_RULE_BASED, null);
    }

    public TriageReport triageAsFallback(TriageInput input, String fallbackReason) {
        return triageWithSource(input, TriageReport.SOURCE_RULE_BASED_FALLBACK, fallbackReason);
    }

    private TriageReport triageWithSource(TriageInput input, String source, String fallbackReason) {
        String status = input.status();
        String stage = input.errorStage() != null ? input.errorStage() : "";
        String code = input.errorCode() != null ? input.errorCode() : "";

        // 1. Authentication / authorization failure (401 / 403)
        if ("EXTRACT_AUTH".equals(stage) || "HTTP_401".equals(code) || "HTTP_403".equals(code)) {
            return new TriageReport(
                    "Orders API authentication failed (" + (code.isBlank() ? "HTTP_401" : code) + ") and aborted immediately without retries.",
                    List.of(
                            "runId=" + input.runId() + " failed at stage=" + stage + " with errorCode=" + code,
                            "httpRetries=" + input.httpRetries() + " (auth failures fail fast by design), pagesFetched=" + input.pagesFetched(),
                            "errorMessage=" + safeMsg(input.sanitizedErrorMessage())
                    ),
                    "Verify ORDERS_API_USER and ORDERS_API_PASSWORD environment variables, confirm credentials have not expired or rotated, then re-run the sync.",
                    source,
                    fallbackReason
            );
        }

        // 2. Rate limit exhausted (429)
        if ("HTTP_429".equals(code)) {
            return new TriageReport(
                    "Orders API rate limit (HTTP_429) persisted past bounded retries during extraction.",
                    List.of(
                            "runId=" + input.runId() + " failed at stage=" + stage + " with errorCode=HTTP_429",
                            "pagesFetched=" + input.pagesFetched() + ", httpRetries=" + input.httpRetries() + ", extractDurationMs=" + input.extractDurationMs(),
                            "errorMessage=" + safeMsg(input.sanitizedErrorMessage())
                    ),
                    "Inspect API rate-limit quotas and Retry-After headers, reduce sync concurrency or increase pageSize, then replay from the preserved checkpoint.",
                    source,
                    fallbackReason
            );
        }

        // 3. Transient server outage (5xx)
        if ("EXTRACT_TRANSIENT".equals(stage) && code.startsWith("HTTP_5")) {
            return new TriageReport(
                    "Upstream Orders API returned persistent server errors (" + code + ") exceeding bounded retries.",
                    List.of(
                            "runId=" + input.runId() + " failed at stage=" + stage + " with errorCode=" + code,
                            "pagesFetched=" + input.pagesFetched() + ", httpRetries=" + input.httpRetries() + ", extractDurationMs=" + input.extractDurationMs(),
                            "errorMessage=" + safeMsg(input.sanitizedErrorMessage())
                    ),
                    "Check Orders API upstream health/status logs for " + code + " errors and replay the sync once upstream recovers (checkpoint was not advanced).",
                    source,
                    fallbackReason
            );
        }

        // 4. Network drop or HTTP timeout
        if ("EXTRACT_TRANSIENT".equals(stage) || "NETWORK_OR_TIMEOUT".equals(code)) {
            return new TriageReport(
                    "Orders API extraction failed due to network error or request timeout (" + (code.isBlank() ? "NETWORK_OR_TIMEOUT" : code) + ").",
                    List.of(
                            "runId=" + input.runId() + " failed at stage=" + stage + " with errorCode=" + code,
                            "pagesFetched=" + input.pagesFetched() + ", httpRetries=" + input.httpRetries() + ", extractDurationMs=" + input.extractDurationMs(),
                            "errorMessage=" + safeMsg(input.sanitizedErrorMessage())
                    ),
                    "Verify network reachability and upstream endpoint latency; confirm requestTimeout is sufficient and replay safely.",
                    source,
                    fallbackReason
            );
        }

        // 5. Malformed JSON / parse failure
        if ("PARSE".equals(stage) || "MALFORMED_PAYLOAD".equals(code)) {
            return new TriageReport(
                    "Response parsing failed due to malformed JSON or unexpected field types in the Orders API payload.",
                    List.of(
                            "runId=" + input.runId() + " failed at stage=PARSE with errorCode=" + code,
                            "pagesFetched=" + input.pagesFetched() + ", rowsAccepted=0 (aborted before warehouse load)",
                            "errorMessage=" + safeMsg(input.sanitizedErrorMessage())
                    ),
                    "Inspect the raw Orders API JSON payload for page " + Math.max(1, input.pagesFetched()) + " and check for upstream schema changes or truncated responses.",
                    source,
                    fallbackReason
            );
        }

        // 5b. Invalid or repeated pagination continuation token
        if ("EXTRACT_PAGINATION".equals(stage) || "INVALID_PAGINATION_TOKEN".equals(code)) {
            return new TriageReport(
                    "Orders API pagination aborted due to a repeated or invalid continuation page token; checkpoint was not advanced.",
                    List.of(
                            "runId=" + input.runId() + " failed at stage=EXTRACT_PAGINATION with errorCode=" + code,
                            "pagesFetched=" + input.pagesFetched() + ", rowsAccepted=0 (aborted before warehouse load)",
                            "errorMessage=" + safeMsg(input.sanitizedErrorMessage())
                    ),
                    "Inspect the Orders API pagination response around page " + Math.max(1, input.pagesFetched())
                            + " for duplicate or missing nextPage tokens, then replay once fixed.",
                    source,
                    fallbackReason
            );
        }

        // 6. Non-retryable client error (400 / 404)
        if ("EXTRACT_CLIENT".equals(stage)) {
            return new TriageReport(
                    "Orders API rejected the request with non-retryable client error (" + code + ").",
                    List.of(
                            "runId=" + input.runId() + " failed at stage=" + stage + " with errorCode=" + code,
                            "pagesFetched=" + input.pagesFetched() + ", httpRetries=" + input.httpRetries(),
                            "errorMessage=" + safeMsg(input.sanitizedErrorMessage())
                    ),
                    "Check ORDERS_API_BASE_URL, query parameters (page/pageSize/updatedSince), and API contract version.",
                    source,
                    fallbackReason
            );
        }

        // 7. Warehouse SQL / commit failure
        if ("WAREHOUSE_LOAD".equals(stage) || "SQL_COMMIT_ERROR".equals(code)) {
            return new TriageReport(
                    "Warehouse SQL load failed before commit; transaction was rolled back and the checkpoint was preserved.",
                    List.of(
                            "runId=" + input.runId() + " failed at stage=WAREHOUSE_LOAD with errorCode=" + code,
                            "pagesFetched=" + input.pagesFetched() + ", deduplicatedRecords=" + input.deduplicatedRecords() + ", loadDurationMs=" + input.loadDurationMs(),
                            "errorMessage=" + safeMsg(input.sanitizedErrorMessage())
                    ),
                    "Check Snowflake warehouse status (COMPUTE_WH), role privileges, and JDBC connectivity, then replay the run (checkpoint did not advance).",
                    source,
                    fallbackReason
            );
        }

        // 8. Any other FAILED run
        if (RunSummary.STATUS_FAILED.equals(status)) {
            return new TriageReport(
                    "Sync run failed unexpectedly at stage=" + (stage.isBlank() ? "UNKNOWN" : stage) + " (" + code + ").",
                    List.of(
                            "runId=" + input.runId() + " status=FAILED, errorStage=" + stage + ", errorCode=" + code,
                            "pagesFetched=" + input.pagesFetched() + ", httpRetries=" + input.httpRetries(),
                            "errorMessage=" + safeMsg(input.sanitizedErrorMessage())
                    ),
                    "Review application logs for runId=" + input.runId() + " and verify connector configuration before replaying.",
                    source,
                    fallbackReason
            );
        }

        // 9. Succeeded with SQL-quarantined data quality rejections
        if (input.rowsRejected() > 0) {
            Set<String> reasons = new LinkedHashSet<>();
            List<String> evidence = new ArrayList<>();
            evidence.add("runId=" + input.runId() + " status=SUCCEEDED with rowsAccepted=" + input.rowsAccepted()
                    + " and rowsRejected=" + input.rowsRejected());
            if (input.maskedValidationExamples() != null && !input.maskedValidationExamples().isEmpty()) {
                for (MaskedValidationExample ex : input.maskedValidationExamples()) {
                    if (ex.rejectionReason() != null) {
                        reasons.add(ex.rejectionReason());
                    }
                }
                MaskedValidationExample sample = input.maskedValidationExamples().get(0);
                evidence.add("SQL quarantine reasons observed: " + String.join(", ", reasons)
                        + " (sample orderId=" + sample.orderId() + ", status=" + sample.status() + ")");
            }
            if (input.httpRetries() > 0) {
                evidence.add("Recovered from " + input.httpRetries() + " transient HTTP retry(s) during extraction");
            }

            return new TriageReport(
                    "Sync succeeded with " + input.rowsRejected() + " invalid order row(s) quarantined by SQL validation rules.",
                    evidence,
                    "Query SELECT * FROM ORDERS_QUARANTINE WHERE RUN_ID = '" + input.runId()
                            + "' and notify the upstream Orders API team about " + (reasons.isEmpty() ? "rejected rows" : String.join(", ", reasons)) + ".",
                    source,
                    fallbackReason
            );
        }

        // 10. Healthy run (with or without transient retries)
        if (input.httpRetries() > 0) {
            return new TriageReport(
                    "No failure: sync succeeded after recovering from " + input.httpRetries() + " transient HTTP retry(s).",
                    List.of(
                            "runId=" + input.runId() + " status=SUCCEEDED, pagesFetched=" + input.pagesFetched() + ", httpRetries=" + input.httpRetries(),
                            "rowsAccepted=" + input.rowsAccepted() + ", rowsRejected=0, extractDurationMs=" + input.extractDurationMs() + ", loadDurationMs=" + input.loadDurationMs()
                    ),
                    "No immediate replay needed; monitor upstream Orders API latency and retry trends if retries keep rising.",
                    source,
                    fallbackReason
            );
        }

        return new TriageReport(
                "No failure detected: sync completed cleanly.",
                List.of(
                        "runId=" + input.runId() + " status=SUCCEEDED, pagesFetched=" + input.pagesFetched() + ", httpRetries=0",
                        "rowsAccepted=" + input.rowsAccepted() + ", rowsRejected=0, extractDurationMs=" + input.extractDurationMs() + ", loadDurationMs=" + input.loadDurationMs()
                ),
                "No action required.",
                source,
                fallbackReason
        );
    }

    private static String safeMsg(String msg) {
        return (msg == null || msg.isBlank()) ? "(none)" : msg;
    }
}
