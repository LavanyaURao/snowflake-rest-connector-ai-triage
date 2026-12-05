package com.ordersync.model;

import java.util.List;

/**
 * Paginated JSON envelope returned by GET /api/v1/orders.
 */
public record OrdersPage(
        List<OrderRecord> orders,
        int page,
        int pageSize,
        Integer nextPage,
        boolean hasMore
) {
}
