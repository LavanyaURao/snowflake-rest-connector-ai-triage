package com.ordersync.triage;

/**
 * Thrown when the external LLM triage endpoint is unreachable, unconfigured, times out,
 * or returns an HTTP/protocol error. Triggers transparent fallback to {@link RuleBasedTriageEngine}.
 */
public class LlmUnavailableException extends RuntimeException {

    private final boolean timedOut;

    public LlmUnavailableException(String message, boolean timedOut) {
        super(message);
        this.timedOut = timedOut;
    }

    public LlmUnavailableException(String message, boolean timedOut, Throwable cause) {
        super(message, cause);
        this.timedOut = timedOut;
    }

    public boolean isTimedOut() {
        return timedOut;
    }
}
