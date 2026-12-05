package com.ordersync.model;

import java.time.Instant;
import java.util.Objects;

/**
 * Composite incremental sync cursor ordered by (updatedAt, orderId).
 * Ordering by both timestamp and stable ID guarantees deterministic pagination
 * without skipping records that share the same timestamp.
 */
public record WatermarkCursor(Instant updatedAt, String orderId) implements Comparable<WatermarkCursor> {

    public WatermarkCursor {
        Objects.requireNonNull(updatedAt, "updatedAt must not be null");
        Objects.requireNonNull(orderId, "orderId must not be null");
    }

    @Override
    public int compareTo(WatermarkCursor other) {
        int tsCompare = this.updatedAt.compareTo(other.updatedAt);
        if (tsCompare != 0) {
            return tsCompare;
        }
        return this.orderId.compareTo(other.orderId);
    }
}
