package com.ordersync.fixture;

/**
 * Programmable faults that {@link OrdersFixtureServer} can inject on requests
 * to test authentication failures, rate limits, transient outages, timeouts, and bad payloads.
 */
public record FixtureFault(
        Type type,
        int statusCode,
        int retryAfterSeconds,
        long delayMs,
        String customBody
) {
    public enum Type {
        RATE_LIMIT,
        TRANSIENT_SERVER_ERROR,
        MALFORMED_JSON,
        MALFORMED_RECORD,
        SLOW_RESPONSE
    }

    public static FixtureFault rateLimit(int retryAfterSeconds) {
        return new FixtureFault(
                Type.RATE_LIMIT,
                429,
                retryAfterSeconds,
                0,
                "{\"error\":\"rate_limited\",\"message\":\"Too many requests\"}"
        );
    }

    public static FixtureFault transientServerError(int statusCode) {
        return new FixtureFault(
                Type.TRANSIENT_SERVER_ERROR,
                statusCode,
                0,
                0,
                "{\"error\":\"service_unavailable\",\"message\":\"Temporary upstream failure\"}"
        );
    }

    public static FixtureFault malformedJson() {
        return new FixtureFault(
                Type.MALFORMED_JSON,
                200,
                0,
                0,
                "{\"orders\":[{\"orderId\":\"ORD-9999\",\"amount\":42.50"
        );
    }

    public static FixtureFault malformedRecord() {
        return new FixtureFault(
                Type.MALFORMED_RECORD,
                200,
                0,
                0,
                """
                {
                  "orders": [
                    {
                      "orderId": "ORD-BAD-1",
                      "customerEmail": "broken@example.com",
                      "status": "PAID",
                      "amount": "not-a-number",
                      "currency": "USD",
                      "updatedAt": "2026-01-10T10:00:00Z",
                      "version": 1
                    }
                  ],
                  "page": 1,
                  "pageSize": 2,
                  "nextPage": null,
                  "hasMore": false
                }
                """
        );
    }

    public static FixtureFault slowResponse(long delayMs) {
        return new FixtureFault(Type.SLOW_RESPONSE, 200, 0, delayMs, null);
    }
}
