package com.ordersync.model;

import java.math.BigDecimal;
import java.time.Instant;

/**
 * Typed representation of an e-commerce order returned by the Orders API.
 * Uses a Java 17 record for immutability, value equality, and concise Jackson binding.
 */
public record OrderRecord(
        String orderId,
        String customerEmail,
        String status,
        BigDecimal amount,
        String currency,
        Instant updatedAt,
        int version
) {
    /**
     * Returns true if this record is strictly newer than {@code other}
     * based on source update timestamp and monotonic version.
     */
    public boolean isNewerThan(OrderRecord other) {
        if (other == null) {
            return true;
        }
        if (this.updatedAt != null && other.updatedAt != null) {
            int cmp = this.updatedAt.compareTo(other.updatedAt);
            if (cmp != 0) {
                return cmp > 0;
            }
        }
        return this.version >= other.version;
    }
}
