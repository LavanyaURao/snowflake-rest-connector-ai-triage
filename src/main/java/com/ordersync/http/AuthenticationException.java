package com.ordersync.http;

/**
 * Thrown immediately when the Orders API rejects credentials (HTTP 401 or 403).
 * Never retried.
 */
public class AuthenticationException extends RuntimeException {
    private final int statusCode;

    public AuthenticationException(int statusCode, String message) {
        super(message);
        this.statusCode = statusCode;
    }

    public int getStatusCode() {
        return statusCode;
    }
}
