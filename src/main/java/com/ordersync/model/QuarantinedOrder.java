package com.ordersync.model;

import java.math.BigDecimal;
import java.time.Instant;

/**
 * Represents a row rejected by warehouse SQL validation rules and stored in orders_quarantine.
 */
public record QuarantinedOrder(
        String runId,
        String orderId,
        String customerEmail,
        String status,
        BigDecimal amount,
        String currency,
        Instant sourceUpdatedAt,
        Integer sourceVersion,
        String rejectionReason
) {
}
