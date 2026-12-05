package com.ordersync.http;

/**
 * Thrown for non-retryable client errors (e.g., 400 Bad Request, 404 Not Found).
 */
public class ApiClientException extends RuntimeException {
    private final int statusCode;

    public ApiClientException(int statusCode, String message) {
        super(message);
        this.statusCode = statusCode;
    }

    public int getStatusCode() {
        return statusCode;
    }
}
