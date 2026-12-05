package com.ordersync.warehouse;

import com.ordersync.fixture.SyntheticOrderFactory;
import com.ordersync.model.OrderRecord;
import com.ordersync.model.QuarantinedOrder;
import com.ordersync.model.RunSummary;
import com.ordersync.model.WatermarkCursor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

class JdbcWarehouseLoaderTest {

    private JdbcWarehouseLoader loader;

    @BeforeEach
    void setUp() {
        loader = JdbcWarehouseLoader.forH2InMemory("test_wh_" + UUID.randomUUID().toString().replace("-", ""));
    }

    @Test
    void validatesInSqlQuarantinesInvalidRowsAndMergesValidRows() {
        Instant t1 = Instant.parse("2026-01-10T10:01:00Z");
        List<OrderRecord> batch = List.of(
                new OrderRecord("ORD-00001", "a@example.com", "PAID", new BigDecimal("50.00"), "USD", t1, 1),
                new OrderRecord("ORD-00002", "b@example.com", "UNKNOWN_STATUS", new BigDecimal("20.00"), "USD", t1, 1),
                new OrderRecord("ORD-00003", "c@example.com", "PAID", new BigDecimal("-10.00"), "USD", t1, 1),
                new OrderRecord("", "d@example.com", "PAID", new BigDecimal("15.00"), "USD", t1, 1),
                new OrderRecord("ORD-00005", "e@example.com", "SHIPPED", new BigDecimal("30.00"), "USD", null, 1),
                new OrderRecord("ORD-00006", "f@example.com", "DELIVERED", new BigDecimal("40.00"), "", t1, 1)
        );
        WatermarkCursor cursor = new WatermarkCursor(t1, "ORD-00001");

        LoadResult result = loader.loadBatch("run-validate", batch, cursor);

        assertEquals(1, result.rowsAccepted());
        assertEquals(5, result.rowsRejected());
        assertEquals(1, loader.findAllFinalOrders().size());
        assertEquals("ORD-00001", loader.findAllFinalOrders().get(0).orderId());

        List<QuarantinedOrder> quarantined = loader.findQuarantinedOrders("run-validate");
        assertEquals(5, quarantined.size());
        Map<String, String> reasonsByOrder = quarantined.stream()
                .collect(Collectors.toMap(q -> q.orderId() == null ? "" : q.orderId(), QuarantinedOrder::rejectionReason));
        assertEquals("INVALID_STATUS", reasonsByOrder.get("ORD-00002"));
        assertEquals("INVALID_AMOUNT", reasonsByOrder.get("ORD-00003"));
        assertEquals("MISSING_ORDER_ID", reasonsByOrder.get(""));
        assertEquals("MISSING_UPDATED_AT", reasonsByOrder.get("ORD-00005"));
        assertEquals("MISSING_CURRENCY", reasonsByOrder.get("ORD-00006"));
        assertEquals(cursor, loader.readCheckpoint().orElseThrow());
    }

    @Test
    void repeatRunIsIdempotentWithZeroDuplicates() {
        List<OrderRecord> orders = SyntheticOrderFactory.sampleOrders(4);
        WatermarkCursor cursor = new WatermarkCursor(
                orders.get(3).updatedAt(),
                orders.get(3).orderId()
        );

        LoadResult first = loader.loadBatch("run-1", orders, cursor);
        LoadResult repeat = loader.loadBatch("run-2", orders, cursor);

        assertEquals(4, first.rowsAccepted());
        assertEquals(4, repeat.rowsAccepted());
        assertEquals(4, loader.findAllFinalOrders().size(), "Repeat run must not create duplicate rows");
    }

    @Test
    void mergesUpdatedOrderAndIgnoresStaleOlderVersion() {
        Instant t1 = Instant.parse("2026-01-10T10:00:00Z");
        Instant t2 = Instant.parse("2026-01-10T11:00:00Z");
        Instant t0 = Instant.parse("2026-01-10T09:00:00Z");

        OrderRecord v1 = new OrderRecord("ORD-100", "u@example.com", "PENDING", new BigDecimal("99.00"), "USD", t1, 1);
        loader.loadBatch("run-v1", List.of(v1), new WatermarkCursor(t1, "ORD-100"));

        // Newer version should update orders_final
        OrderRecord v2 = new OrderRecord("ORD-100", "u@example.com", "DELIVERED", new BigDecimal("99.00"), "USD", t2, 2);
        loader.loadBatch("run-v2", List.of(v2), new WatermarkCursor(t2, "ORD-100"));

        OrderRecord afterUpdate = loader.findFinalOrder("ORD-100").orElseThrow();
        assertEquals("DELIVERED", afterUpdate.status());
        assertEquals(2, afterUpdate.version());
        assertEquals(t2, afterUpdate.updatedAt());

        // Stale update must NOT overwrite newer version
        OrderRecord stale = new OrderRecord("ORD-100", "u@example.com", "CANCELLED", new BigDecimal("99.00"), "USD", t0, 1);
        loader.loadBatch("run-stale", List.of(stale), new WatermarkCursor(t2, "ORD-100"));

        OrderRecord afterStale = loader.findFinalOrder("ORD-100").orElseThrow();
        assertEquals("DELIVERED", afterStale.status(), "Stale event must not overwrite newer order state");
        assertEquals(2, afterStale.version());
        assertEquals(1, loader.findAllFinalOrders().size());
    }

    @Test
    void failureBeforeCommitRollsBackAndDoesNotAdvanceCheckpointUntilReplay() {
        List<OrderRecord> initial = SyntheticOrderFactory.sampleOrders(2);
        WatermarkCursor cursor1 = new WatermarkCursor(initial.get(1).updatedAt(), initial.get(1).orderId());
        loader.loadBatch("run-initial", initial, cursor1);

        // Next batch adds ORD-00003 and updates ORD-00001, but crashes before commit
        Instant t3 = Instant.parse("2026-01-10T10:10:00Z");
        List<OrderRecord> nextBatch = new ArrayList<>();
        nextBatch.add(new OrderRecord("ORD-00001", "customer001@example.com", "SHIPPED",
                new BigDecimal("22.49"), "USD", t3, 2));
        nextBatch.add(new OrderRecord("ORD-00003", "customer003@example.com", "PAID",
                new BigDecimal("27.49"), "USD", t3, 1));
        WatermarkCursor cursor2 = new WatermarkCursor(t3, "ORD-00003");

        loader.setBeforeCommitHook(() -> {
            throw new RuntimeException("Simulated warehouse crash before commit");
        });

        assertThrows(WarehouseLoadException.class, () -> loader.loadBatch("run-crash", nextBatch, cursor2));

        // Verify rollback: orders_final unchanged AND checkpoint still at cursor1
        assertEquals(2, loader.findAllFinalOrders().size(), "Rolled back insert must not appear in ORDERS_FINAL");
        assertEquals("PENDING", loader.findFinalOrder("ORD-00001").orElseThrow().status());
        assertEquals(cursor1, loader.readCheckpoint().orElseThrow(),
                "Checkpoint must NOT advance when warehouse commit fails");

        // Clear fault and replay cleanly
        loader.setBeforeCommitHook(null);
        LoadResult replayed = loader.loadBatch("run-replay", nextBatch, cursor2);

        assertEquals(2, replayed.rowsAccepted());
        assertEquals(0, replayed.rowsRejected());
        assertEquals(3, loader.findAllFinalOrders().size(), "Replay must converge with zero duplicates");
        assertEquals("SHIPPED", loader.findFinalOrder("ORD-00001").orElseThrow().status());
        assertEquals(cursor2, loader.readCheckpoint().orElseThrow(), "Checkpoint advances only after successful commit");
    }

    @Test
    void persistsAndQueriesRunSummaries() {
        Instant now = Instant.parse("2026-01-10T12:00:00Z");
        RunSummary summary = new RunSummary(
                "run-audit-1",
                RunSummary.STATUS_SUCCEEDED,
                3, 1, 5, 5, 4, 1, 120L, 45L,
                null, null, null,
                new WatermarkCursor(now, "ORD-00005"),
                now.minusSeconds(2),
                now
        );

        loader.saveRunSummary(summary);

        RunSummary fetched = loader.findRunSummary("run-audit-1").orElseThrow();
        assertEquals(summary, fetched);
        assertTrue(loader.findRunSummary("unknown-id").isEmpty());
        assertEquals(1, loader.listRecentRuns(10).size());
    }
}
