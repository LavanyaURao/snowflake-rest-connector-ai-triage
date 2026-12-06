package com.ordersync.triage;

import com.ordersync.model.RunSummary;

import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Validates LLM-generated {@link TriageReport} outputs before returning them to operators.
 * Catches structural issues, PII leaks, ungrounded claims, and diagnoses that directly contradict
 * the actual run metadata (triggering fallback to {@link RuleBasedTriageEngine}).
 */
public class TriageValidator {

    public record ValidationResult(boolean valid, String reason) {
        public static ValidationResult ok() {
            return new ValidationResult(true, null);
        }

        public static ValidationResult fail(String reason) {
            return new ValidationResult(false, reason);
        }
    }

    public ValidationResult validate(TriageReport report, TriageInput input) {
        if (report == null) {
            return ValidationResult.fail("Report is null");
        }
        if (isBlank(report.failure()) || report.failure().trim().length() < 10 || report.failure().length() > 400) {
            return ValidationResult.fail("Field 'failure' must be 10..400 non-blank characters");
        }
        if (report.evidence() == null || report.evidence().isEmpty() || report.evidence().size() > 6) {
            return ValidationResult.fail("Field 'evidence' must contain 1..6 items");
        }
        for (String item : report.evidence()) {
            if (isBlank(item)) {
                return ValidationResult.fail("Evidence list contains blank item");
            }
        }
        if (isBlank(report.nextCheck()) || report.nextCheck().trim().length() < 10 || report.nextCheck().length() > 400) {
            return ValidationResult.fail("Field 'nextCheck' must be 10..400 non-blank characters");
        }

        String combined = (report.failure() + " " + String.join(" ", report.evidence()) + " " + report.nextCheck());
        String combinedLower = combined.toLowerCase(Locale.ROOT);
        String failureLower = report.failure().toLowerCase(Locale.ROOT);

        // 1. Ensure no unmasked PII emails leaked into the report
        if (PiiMasker.containsUnmaskedEmail(combined)) {
            return ValidationResult.fail("Report contains unmasked email PII");
        }

        // 2. Grounding check: evidence must reference at least one real anchor from TriageInput
        if (!citesRealEvidence(report, input)) {
            return ValidationResult.fail("Evidence does not cite any concrete metric, error code, stage, or rejection reason from run metadata");
        }

        // 3. Contradiction / hallucination checks against real run metadata
        String stage = input.errorStage() != null ? input.errorStage() : "";
        String code = input.errorCode() != null ? input.errorCode() : "";

        // 3a. Auth failure must not be misdiagnosed as rate-limit or warehouse SQL error
        if ("EXTRACT_AUTH".equals(stage) || "HTTP_401".equals(code) || "HTTP_403".equals(code)) {
            if (mentionsRateLimit(failureLower) || mentionsWarehouseSqlFailure(failureLower)) {
                return ValidationResult.fail("Contradicts EXTRACT_AUTH metadata by blaming rate limit or warehouse SQL failure");
            }
        }

        // 3b. Rate-limit (429) must not be misdiagnosed as auth failure or warehouse SQL error
        if ("HTTP_429".equals(code)) {
            if (mentionsAuthFailure(failureLower) || mentionsWarehouseSqlFailure(failureLower)) {
                return ValidationResult.fail("Contradicts HTTP_429 metadata by blaming authentication or warehouse SQL failure");
            }
        }

        // 3c. Warehouse load failure must not be misdiagnosed as 401 auth or 429 rate-limit
        if ("WAREHOUSE_LOAD".equals(stage)) {
            if (mentionsAuthFailure(failureLower) || mentionsRateLimit(failureLower)) {
                return ValidationResult.fail("Contradicts WAREHOUSE_LOAD metadata by blaming API authentication or rate limit");
            }
        }

        // 3d. Parse failure must not be misdiagnosed as 401 auth or 429 rate-limit
        if ("PARSE".equals(stage)) {
            if (mentionsAuthFailure(failureLower) || mentionsRateLimit(failureLower)) {
                return ValidationResult.fail("Contradicts PARSE metadata by blaming authentication or rate limit");
            }
        }

        // 3e. If zero rows were rejected, report must not claim rows were quarantined/rejected
        if (input.rowsRejected() == 0 && (combinedLower.contains("quarantined") && !combinedLower.contains("0 quarantined")
                && !combinedLower.contains("no rows quarantined") && !combinedLower.contains("zero"))) {
            if (failureLower.contains("quarantin") || failureLower.contains("rejected row") || failureLower.contains("invalid status")) {
                return ValidationResult.fail("Unsupported diagnosis: claims rows were quarantined when rowsRejected=0");
            }
        }

        // 3f. If HTTP retries == 0 and not 429, must not claim rate limit retries were exhausted
        if (input.httpRetries() == 0 && !"HTTP_429".equals(code) && mentionsRateLimit(failureLower)) {
            return ValidationResult.fail("Unsupported diagnosis: blames rate limiting despite httpRetries=0 and errorCode=" + code);
        }

        // 3g. Healthy run (SUCCEEDED with 0 rejected) must not be diagnosed as a fatal outage/auth failure
        if (RunSummary.STATUS_SUCCEEDED.equals(input.status()) && input.rowsRejected() == 0) {
            if (mentionsAuthFailure(failureLower) || mentionsWarehouseSqlFailure(failureLower)) {
                return ValidationResult.fail("Contradicts SUCCEEDED run metadata by claiming authentication or warehouse failure");
            }
        }

        return ValidationResult.ok();
    }

    private boolean citesRealEvidence(TriageReport report, TriageInput input) {
        String evidenceText = String.join(" ", report.evidence()).toLowerCase(Locale.ROOT);
        Set<String> validAnchors = new LinkedHashSet<>();

        if (!isBlank(input.runId())) {
            validAnchors.add(input.runId().toLowerCase(Locale.ROOT));
        }
        if (!isBlank(input.errorStage())) {
            validAnchors.add(input.errorStage().toLowerCase(Locale.ROOT));
        }
        if (!isBlank(input.errorCode())) {
            validAnchors.add(input.errorCode().toLowerCase(Locale.ROOT));
            // Also accept bare HTTP status number like "401", "429", "503" if errorCode is "HTTP_503"
            if (input.errorCode().startsWith("HTTP_")) {
                validAnchors.add(input.errorCode().substring("HTTP_".length()).toLowerCase(Locale.ROOT));
            }
        }
        if (input.rowsRejected() > 0) {
            validAnchors.add(String.valueOf(input.rowsRejected()));
        }
        if (input.rowsAccepted() > 0) {
            validAnchors.add(String.valueOf(input.rowsAccepted()));
        }
        if (input.httpRetries() > 0) {
            validAnchors.add(String.valueOf(input.httpRetries()));
        }
        if (input.pagesFetched() > 0) {
            validAnchors.add(String.valueOf(input.pagesFetched()));
        }
        if (input.maskedValidationExamples() != null) {
            for (MaskedValidationExample ex : input.maskedValidationExamples()) {
                if (!isBlank(ex.rejectionReason())) {
                    validAnchors.add(ex.rejectionReason().toLowerCase(Locale.ROOT));
                }
                if (!isBlank(ex.orderId())) {
                    validAnchors.add(ex.orderId().toLowerCase(Locale.ROOT));
                }
            }
        }

        for (String anchor : validAnchors) {
            if (evidenceText.contains(anchor)) {
                return true;
            }
        }
        return false;
    }

    private static boolean mentionsRateLimit(String text) {
        return text.contains("429") || text.contains("rate limit") || text.contains("rate-limit") || text.contains("throttl");
    }

    private static boolean mentionsAuthFailure(String text) {
        return text.contains("401") || text.contains("403") || text.contains("authenticat") || text.contains("invalid credential");
    }

    private static boolean mentionsWarehouseSqlFailure(String text) {
        return text.contains("snowflake") && (text.contains("outage") || text.contains("commit fail") || text.contains("sql error") || text.contains("warehouse crash"));
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
