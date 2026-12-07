package com.ordersync.sync;

/**
 * Thrown when the Orders API returns an invalid pagination continuation state
 * (e.g., a repeated page token, a missing nextPage when hasMore=true, or an out-of-range page token).
 * Aborts extraction cleanly before touching the warehouse or advancing the checkpoint.
 */
public class PaginationException extends RuntimeException {

    public PaginationException(String message) {
        super(message);
    }
}
