package com.ordersync.fixture;

import com.ordersync.model.OrderRecord;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * Generates deterministic synthetic e-commerce order datasets for local runs and tests.
 */
public final class SyntheticOrderFactory {

    private static final String[] STATUSES = {"PENDING", "PAID", "SHIPPED", "DELIVERED", "CANCELLED"};

    private SyntheticOrderFactory() {
    }

    /**
     * Builds a deterministic list of synthetic orders with stable IDs and increasing timestamps.
     */
    public static List<OrderRecord> sampleOrders(int count) {
        return sampleOrders(count, Instant.parse("2026-01-10T10:00:00Z"));
    }

    public static List<OrderRecord> sampleOrders(int count, Instant baseTime) {
        List<OrderRecord> orders = new ArrayList<>(count);
        for (int i = 1; i <= count; i++) {
            String orderId = String.format("ORD-%05d", i);
            String email = String.format("customer%03d@example.com", i);
            String status = STATUSES[(i - 1) % STATUSES.length];
            BigDecimal amount = BigDecimal.valueOf(1999 + (i * 250L), 2);
            Instant updatedAt = baseTime.plusSeconds(i * 60L);
            orders.add(new OrderRecord(orderId, email, status, amount, "USD", updatedAt, 1));
        }
        return orders;
    }
}
