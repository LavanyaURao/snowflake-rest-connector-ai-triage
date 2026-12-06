package com.ordersync.triage;

import com.ordersync.model.QuarantinedOrder;
import com.ordersync.model.RunSummary;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Objects;

/**
 * Orchestrates incident triage for a sync run:
 * 1) Builds strictly structured, PII-masked metadata via {@link TriagePayloadBuilder}
 * 2) Calls the configured {@link LlmTriageClient} (Gemini API)
 * 3) Validates the AI output via {@link TriageValidator}
 * 4) Falls back deterministically to {@link RuleBasedTriageEngine} on timeout, unavailability, or failed validation
 */
public class IncidentTriageService {

    private static final Logger log = LoggerFactory.getLogger(IncidentTriageService.class);

    private final LlmTriageClient llmClient;
    private final RuleBasedTriageEngine ruleEngine;
    private final TriageValidator validator;
    private final TriagePayloadBuilder payloadBuilder;

    public IncidentTriageService(
            LlmTriageClient llmClient,
            RuleBasedTriageEngine ruleEngine,
            TriageValidator validator
    ) {
        this.llmClient = llmClient; // Nullable -> falls back cleanly to rule-based engine
        this.ruleEngine = Objects.requireNonNull(ruleEngine, "ruleEngine must not be null");
        this.validator = Objects.requireNonNull(validator, "validator must not be null");
        this.payloadBuilder = new TriagePayloadBuilder();
    }

    public static IncidentTriageService withDefaults(LlmTriageClient llmClient) {
        return new IncidentTriageService(llmClient, new RuleBasedTriageEngine(), new TriageValidator());
    }

    public TriageReport triage(RunSummary summary, List<QuarantinedOrder> quarantinedOrders) {
        TriageInput input = payloadBuilder.build(summary, quarantinedOrders);
        return triageInput(input);
    }

    public TriageReport triageInput(TriageInput input) {
        if (llmClient == null) {
            return ruleEngine.triageAsFallback(input, "MODEL_UNAVAILABLE: No LLM client configured");
        }

        try {
            TriageReport aiReport = llmClient.generateTriage(input);
            TriageValidator.ValidationResult validation = validator.validate(aiReport, input);
            if (validation.valid()) {
                return new TriageReport(
                        aiReport.failure(),
                        aiReport.evidence(),
                        aiReport.nextCheck(),
                        TriageReport.SOURCE_GEMINI_AI,
                        null
                );
            }
            log.warn("AI triage failed validation for run {}: {} -> falling back to rule-based report",
                    input.runId(), validation.reason());
            return ruleEngine.triageAsFallback(input, "VALIDATION_FAILED: " + validation.reason());
        } catch (LlmUnavailableException e) {
            String reason = (e.isTimedOut() ? "MODEL_TIMEOUT: " : "MODEL_UNAVAILABLE: ") + e.getMessage();
            log.warn("AI triage unavailable for run {} ({}) -> falling back to rule-based report",
                    input.runId(), reason);
            return ruleEngine.triageAsFallback(input, reason);
        } catch (RuntimeException e) {
            String reason = "MODEL_ERROR: " + e.getMessage();
            log.warn("Unexpected AI triage error for run {} ({}) -> falling back to rule-based report",
                    input.runId(), reason);
            return ruleEngine.triageAsFallback(input, reason);
        }
    }
}
