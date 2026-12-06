package com.ordersync.triage;

import com.ordersync.model.QuarantinedOrder;
import com.ordersync.model.RunSummary;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Builds a minimal, strictly structured, PII-masked {@link TriageInput} from run metadata
 * and quarantined validation rows (capped to at most 5 examples).
 */
public class TriagePayloadBuilder {

    public static final int MAX_VALIDATION_EXAMPLES = 5;

    public TriageInput build(RunSummary summary, List<QuarantinedOrder> quarantinedOrders) {
        Objects.requireNonNull(summary, "summary must not be null");

        List<MaskedValidationExample> maskedExamples = new ArrayList<>();
        if (quarantinedOrders != null) {
            int limit = Math.min(quarantinedOrders.size(), MAX_VALIDATION_EXAMPLES);
            for (int i = 0; i < limit; i++) {
                QuarantinedOrder q = quarantinedOrders.get(i);
                maskedExamples.add(new MaskedValidationExample(
                        q.orderId(),
                        PiiMasker.maskEmail(q.customerEmail()),
                        q.status(),
                        q.amount(),
                        q.currency(),
                        q.rejectionReason()
                ));
            }
        }

        return new TriageInput(
                summary.runId(),
                summary.status(),
                summary.pagesFetched(),
                summary.httpRetries(),
                summary.rawRecordsFetched(),
                summary.deduplicatedRecords(),
                summary.rowsAccepted(),
                summary.rowsRejected(),
                summary.extractDurationMs(),
                summary.loadDurationMs(),
                summary.errorStage(),
                summary.errorCode(),
                PiiMasker.sanitizeErrorText(summary.errorMessage()),
                List.copyOf(maskedExamples)
        );
    }
}
