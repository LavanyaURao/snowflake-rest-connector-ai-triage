package com.ordersync.triage;

/**
 * Isolated LLM provider boundary for incident triage generation.
 */
public interface LlmTriageClient {
    TriageReport generateTriage(TriageInput input);
}
