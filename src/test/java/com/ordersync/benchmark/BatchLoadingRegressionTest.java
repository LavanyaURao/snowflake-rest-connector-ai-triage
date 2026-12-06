package com.ordersync.benchmark;

import com.ordersync.fixture.SyntheticOrderFactory;
import com.ordersync.model.OrderRecord;
import com.ordersync.model.WatermarkCursor;
import com.ordersync.warehouse.JdbcWarehouseLoader;
import com.ordersync.warehouse.LoadResult;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression tests protecting the batched JDBC loading optimization.
 * Ensures JdbcWarehouseLoader defaults to batched writes, drastically reduces JDBC write calls,
 * and produces identical final warehouse state compared to per-row inserts.
 */
class BatchLoadingRegressionTest {

    @Test
    void defaultLoaderUsesBatchedWritesInsteadOfPerRowInserts() {
        JdbcWarehouseLoader loader = JdbcWarehouseLoader.forH2InMemory(
                "reg_batch_" + UUID.randomUUID().toString().replace("-", ""));
        List<OrderRecord> orders = SyntheticOrderFactory.sampleOrders(1000);
        WatermarkCursor cursor = new WatermarkCursor(orders.get(999).updatedAt(), orders.get(999).orderId());

        LoadResult result = loader.loadBatch("run-batch-regression", orders, cursor);

        assertEquals(1000, result.rowsAccepted());
        assertEquals(0, result.rowsRejected());
        assertEquals(1000, loader.findAllFinalOrders().size());
        // With default batchSize=250, 1,000 rows must execute in exactly 4 JDBC batch calls (not 1,000)
        assertEquals(4L, loader.getLastLandingWriteCalls(),
                "Regression detected: landing writes fell back from batched executeBatch() to per-row calls");
    }

    @Test
    void batchedLoadingMatchesPerRowResultsWithDramaticallyFewerJdbcCalls() {
        List<OrderRecord> orders = SyntheticOrderFactory.sampleOrders(1000);
        WatermarkCursor cursor = new WatermarkCursor(orders.get(999).updatedAt(), orders.get(999).orderId());

        JdbcWarehouseLoader perRow = JdbcWarehouseLoader.forH2InMemory(
                "reg_row_" + UUID.randomUUID().toString().replace("-", ""));
        perRow.setUseBatching(false);
        LoadResult rowRes = perRow.loadBatch("run-row", orders, cursor);

        JdbcWarehouseLoader batched = JdbcWarehouseLoader.forH2InMemory(
                "reg_opt_" + UUID.randomUUID().toString().replace("-", ""));
        batched.setUseBatching(true);
        batched.setBatchSize(250);
        LoadResult batchRes = batched.loadBatch("run-batch", orders, cursor);

        assertEquals(rowRes.rowsAccepted(), batchRes.rowsAccepted());
        assertEquals(perRow.findAllFinalOrders(), batched.findAllFinalOrders(),
                "Batched loading must produce byte-for-byte identical ORDERS_FINAL rows");
        assertEquals(1000L, perRow.getLastLandingWriteCalls());
        assertEquals(4L, batched.getLastLandingWriteCalls());
        assertTrue(batched.getLastLandingWriteCalls() <= perRow.getLastLandingWriteCalls() / 100,
                "Batched writes must reduce JDBC write round-trips by at least 100x on 1,000 rows");
    }
}
