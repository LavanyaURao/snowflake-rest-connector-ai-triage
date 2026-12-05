package com.ordersync.parser;

/**
 * Thrown when an Orders API JSON response is syntactically invalid, missing the expected envelope,
 * or contains a record whose fields cannot be bound to {@link com.ordersync.model.OrderRecord}.
 */
public class OrderParseException extends RuntimeException {

    public OrderParseException(String message) {
        super(message);
    }

    public OrderParseException(String message, Throwable cause) {
        super(message, cause);
    }
}
