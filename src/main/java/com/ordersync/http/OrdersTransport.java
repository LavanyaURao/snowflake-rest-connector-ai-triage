package com.ordersync.http;

import com.ordersync.model.WatermarkCursor;

/**
 * Isolated HTTP transport boundary for fetching raw paginated JSON responses from the Orders API.
 */
public interface OrdersTransport {
    HttpPageResponse fetchOrdersPage(int page, int pageSize, WatermarkCursor cursor);
}
