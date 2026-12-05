package com.ordersync.http;

/**
 * Thrown when retries are exhausted for transient upstream failures (429, 5xx, timeouts, network I/O).
 */
public class TransientApiException extends RuntimeException {
    private final int lastStatusCode;
    private final int attempts;

    public TransientApiException(String message, int lastStatusCode, int attempts, Throwable cause) {
        super(message, cause);
        this.lastStatusCode = lastStatusCode;
        this.attempts = attempts;
    }

    public TransientApiException(String message, int lastStatusCode, int attempts) {
        this(message, lastStatusCode, attempts, null);
    }

    public int getLastStatusCode() {
        return lastStatusCode;
    }

    public int getAttempts() {
        return attempts;
    }
}
