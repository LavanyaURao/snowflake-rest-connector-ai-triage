package com.ordersync.triage;

import java.util.List;

/**
 * Structured incident triage report attached to a run summary.
 */
public record TriageReport(
        String failure,
        List<String> evidence,
        String nextCheck,
        String source,
        String fallbackReason
) {
    public static final String SOURCE_GEMINI_AI = "GEMINI_AI";
    public static final String SOURCE_RULE_BASED = "RULE_BASED";
    public static final String SOURCE_RULE_BASED_FALLBACK = "RULE_BASED_FALLBACK";
}
