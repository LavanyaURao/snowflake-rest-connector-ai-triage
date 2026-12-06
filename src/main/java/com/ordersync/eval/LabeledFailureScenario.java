package com.ordersync.eval;

import com.ordersync.model.QuarantinedOrder;
import com.ordersync.model.RunSummary;
import com.ordersync.model.WatermarkCursor;
import com.ordersync.triage.TriageInput;
import com.ordersync.triage.TriagePayloadBuilder;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

/**
 * Defines a labeled incident scenario for evaluating AI-assisted triage against
 * the deterministic rule-based baseline (Requirement 8).
 */
public record LabeledFailureScenario(
        String id,
        String label,
        String expectedRootCause,
        List<String> expectedProblemKeywords,
        List<String> expectedNextCheckKeywords,
        RunSummary runSummary,
        List<QuarantinedOrder> quarantinedOrders
) {
    public TriageInput toTriageInput() {
        return new TriagePayloadBuilder().build(runSummary, quarantinedOrders);
    }

    /**
     * Returns the fixed benchmark suite of 10 labeled connector failures and partial-failure incidents.
     */
    public static List<LabeledFailureScenario> tenLabeledFailures() {
        Instant t = Instant.parse("2026-01-15T10:00:00Z");
        WatermarkCursor cursor = new WatermarkCursor(t, "ORD-00100");

        return List.of(
                // 1. 401 Invalid credentials
                new LabeledFailureScenario(
                        "F01",
                        "HTTP 401 Bad Credentials",
                        "Orders API authentication failed (HTTP 401) and aborted immediately with 0 retries",
                        List.of("401", "auth", "credential"),
                        List.of("credential", "password", "user", "token", "key", "auth", "secret"),
                        new RunSummary("eval-f01-auth-401", RunSummary.STATUS_FAILED,
                                0, 0, 0, 0, 0, 0, 4L, 0L,
                                "EXTRACT_AUTH", "HTTP_401",
                                "Authentication failed with HTTP 401 for /api/v1/orders",
                                cursor, t.minusSeconds(1), t),
                        List.of()
                ),
                // 2. 403 Forbidden scope
                new LabeledFailureScenario(
                        "F02",
                        "HTTP 403 Forbidden Access",
                        "Orders API authorization failed (HTTP 403) without retrying",
                        List.of("403", "auth", "forbidden", "permission"),
                        List.of("credential", "permission", "role", "scope", "access", "password", "auth"),
                        new RunSummary("eval-f02-auth-403", RunSummary.STATUS_FAILED,
                                0, 0, 0, 0, 0, 0, 6L, 0L,
                                "EXTRACT_AUTH", "HTTP_403",
                                "Authentication failed with HTTP 403 for /api/v1/orders",
                                cursor, t.minusSeconds(1), t),
                        List.of()
                ),
                // 3. 429 Rate limit exhausted
                new LabeledFailureScenario(
                        "F03",
                        "HTTP 429 Rate Limit Exhausted",
                        "Upstream rate limit (HTTP 429) persisted past bounded retries",
                        List.of("429", "rate limit", "rate-limit", "throttl"),
                        List.of("quota", "rate", "retry-after", "backoff", "pagesize", "concurren", "throttl", "limit"),
                        new RunSummary("eval-f03-rate-429", RunSummary.STATUS_FAILED,
                                2, 3, 20, 20, 0, 0, 9450L, 0L,
                                "EXTRACT_TRANSIENT", "HTTP_429",
                                "Rate limit (HTTP 429) persisted after 4 attempts",
                                cursor, t.minusSeconds(10), t),
                        List.of()
                ),
                // 4. 503 Upstream outage
                new LabeledFailureScenario(
                        "F04",
                        "HTTP 503 Upstream Server Outage",
                        "Persistent upstream HTTP 503 service unavailable errors exceeded retries",
                        List.of("503", "server error", "unavailable", "outage", "upstream"),
                        List.of("health", "status", "upstream", "replay", "api", "service", "logs"),
                        new RunSummary("eval-f04-server-503", RunSummary.STATUS_FAILED,
                                1, 3, 10, 10, 0, 0, 1820L, 0L,
                                "EXTRACT_TRANSIENT", "HTTP_503",
                                "Transient server error HTTP 503 persisted after 4 attempts",
                                cursor, t.minusSeconds(2), t),
                        List.of()
                ),
                // 5. Request timeout
                new LabeledFailureScenario(
                        "F05",
                        "HTTP Request Timeout Mid-Sync",
                        "Upstream Orders API timed out across all retry attempts",
                        List.of("timeout", "timed out", "network"),
                        List.of("latency", "timeout", "network", "reachab", "connectivity", "endpoint", "replay"),
                        new RunSummary("eval-f05-timeout", RunSummary.STATUS_FAILED,
                                3, 3, 30, 30, 0, 0, 31200L, 0L,
                                "EXTRACT_TRANSIENT", "NETWORK_OR_TIMEOUT",
                                "Request timed out after 4 attempts",
                                cursor, t.minusSeconds(32), t),
                        List.of()
                ),
                // 6. Malformed truncated JSON
                new LabeledFailureScenario(
                        "F06",
                        "Malformed Truncated JSON on Page 2",
                        "JSON parsing failed on page 2 due to truncated/malformed JSON",
                        List.of("parse", "malformed", "json", "truncat"),
                        List.of("payload", "page", "json", "schema", "inspect", "response", "raw"),
                        new RunSummary("eval-f06-bad-json", RunSummary.STATUS_FAILED,
                                2, 0, 10, 10, 0, 0, 95L, 0L,
                                "PARSE", "MALFORMED_PAYLOAD",
                                "Failed to parse Orders API JSON payload: Unexpected end-of-input in field value",
                                cursor, t.minusSeconds(1), t),
                        List.of()
                ),
                // 7. Malformed record field type
                new LabeledFailureScenario(
                        "F07",
                        "Schema Drift: Non-Numeric Amount Field",
                        "Response parser failed binding a malformed order record field type",
                        List.of("parse", "malformed", "decimal", "amount", "schema", "type", "json"),
                        List.of("payload", "schema", "amount", "field", "contract", "inspect", "page"),
                        new RunSummary("eval-f07-bad-type", RunSummary.STATUS_FAILED,
                                1, 0, 0, 0, 0, 0, 42L, 0L,
                                "PARSE", "MALFORMED_PAYLOAD",
                                "Failed to parse Orders API JSON payload: Cannot deserialize value of type BigDecimal from String \"not-a-number\"",
                                cursor, t.minusSeconds(1), t),
                        List.of()
                ),
                // 8. Warehouse commit failure
                new LabeledFailureScenario(
                        "F08",
                        "Snowflake Commit Failure Before Checkpoint",
                        "Warehouse SQL load failed before commit; transaction rolled back and checkpoint preserved",
                        List.of("warehouse", "commit", "sql", "snowflake", "load"),
                        List.of("snowflake", "warehouse", "compute_wh", "replay", "jdbc", "connectivity", "privilege", "lock", "database"),
                        new RunSummary("eval-f08-wh-commit", RunSummary.STATUS_FAILED,
                                5, 0, 120, 120, 0, 0, 410L, 2850L,
                                "WAREHOUSE_LOAD", "SQL_COMMIT_ERROR",
                                "Warehouse load failed before commit for run eval-f08-wh-commit: Snowflake warehouse COMPUTE_WH suspended or connection reset",
                                cursor, t.minusSeconds(4), t),
                        List.of()
                ),
                // 9. High quarantine spike: INVALID_STATUS
                new LabeledFailureScenario(
                        "F09",
                        "SQL Quarantine Spike (INVALID_STATUS)",
                        "Sync succeeded partially while SQL validation quarantined 60 rows with INVALID_STATUS",
                        List.of("quarantin", "reject", "invalid_status", "invalid status", "validation"),
                        List.of("orders_quarantine", "quarantine", "status", "upstream", "schema", "validation", "query"),
                        new RunSummary("eval-f09-bad-status", RunSummary.STATUS_SUCCEEDED,
                                5, 0, 100, 100, 40, 60, 320L, 1140L,
                                null, null, null,
                                cursor, t.minusSeconds(2), t),
                        List.of(
                                new QuarantinedOrder("eval-f09-bad-status", "ORD-09001", "user1@shop.com",
                                        "REFUND_PENDING", new BigDecimal("49.00"), "USD", t, 1, "INVALID_STATUS"),
                                new QuarantinedOrder("eval-f09-bad-status", "ORD-09002", "user2@shop.com",
                                        "REFUND_PENDING", new BigDecimal("72.50"), "USD", t, 1, "INVALID_STATUS")
                        )
                ),
                // 10. Mixed quarantine reasons + transient retries recovered
                new LabeledFailureScenario(
                        "F10",
                        "Mixed Quarantine (Negative Amount & Missing ID) + Retries",
                        "Sync recovered from 2 HTTP retries while SQL validation quarantined 8 invalid rows",
                        List.of("quarantin", "reject", "invalid_amount", "missing_order_id", "validation", "invalid"),
                        List.of("orders_quarantine", "quarantine", "upstream", "amount", "order_id", "validation", "query"),
                        new RunSummary("eval-f10-mixed", RunSummary.STATUS_SUCCEEDED,
                                3, 2, 20, 20, 12, 8, 2450L, 890L,
                                null, null, null,
                                cursor, t.minusSeconds(4), t),
                        List.of(
                                new QuarantinedOrder("eval-f10-mixed", "ORD-10001", "buyer1@shop.com",
                                        "PAID", new BigDecimal("-15.00"), "USD", t, 1, "INVALID_AMOUNT"),
                                new QuarantinedOrder("eval-f10-mixed", "", "buyer2@shop.com",
                                        "PAID", new BigDecimal("25.00"), "USD", t, 1, "MISSING_ORDER_ID"),
                                new QuarantinedOrder("eval-f10-mixed", "ORD-10003", "buyer3@shop.com",
                                        "SHIPPED", new BigDecimal("35.00"), "", t, 1, "MISSING_CURRENCY")
                        )
                )
        );
    }
}
