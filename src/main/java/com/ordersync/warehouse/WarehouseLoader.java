package com.ordersync.warehouse;

import com.ordersync.model.OrderRecord;
import com.ordersync.model.WatermarkCursor;

import java.util.List;
import java.util.Optional;

/**
 * Isolated warehouse persistence boundary.
 * Day 1 uses {@link InMemoryWarehouseLoader} for unit tests; Day 2 plugs in
 * H2 SQL and real Snowflake JDBC implementations behind this exact interface.
 */
public interface WarehouseLoader {

    Optional<WatermarkCursor> readCheckpoint();

    LoadResult loadBatch(String runId, List<OrderRecord> orders, WatermarkCursor nextCursor);
}
