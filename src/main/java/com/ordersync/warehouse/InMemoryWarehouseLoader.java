package com.ordersync.warehouse;

import com.ordersync.model.OrderRecord;
import com.ordersync.model.RunSummary;
import com.ordersync.model.WatermarkCursor;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * In-memory {@link WarehouseLoader} and {@link RunSummaryStore} used for isolated unit tests.
 * Mimics SQL validation, quarantine, idempotent merge, and post-commit checkpoint semantics.
 */
public class InMemoryWarehouseLoader implements WarehouseLoader, RunSummaryStore {

    private static final Set<String> ALLOWED_STATUSES = Set.of(
            "PENDING", "PAID", "SHIPPED", "DELIVERED", "CANCELLED"
    );

    private final Map<String, OrderRecord> finalOrders = new LinkedHashMap<>();
    private final List<OrderRecord> quarantinedOrders = new ArrayList<>();
    private final Map<String, RunSummary> runSummaries = new LinkedHashMap<>();
    private WatermarkCursor checkpoint;
    private int totalLoadCalls = 0;

    @Override
    public synchronized Optional<WatermarkCursor> readCheckpoint() {
        return Optional.ofNullable(checkpoint);
    }

    @Override
    public synchronized LoadResult loadBatch(String runId, List<OrderRecord> orders, WatermarkCursor nextCursor) {
        long startNanos = System.nanoTime();
        totalLoadCalls++;
        int accepted = 0;
        int rejected = 0;

        for (OrderRecord order : orders) {
            if (!isValid(order)) {
                quarantinedOrders.add(order);
                rejected++;
                continue;
            }
            finalOrders.merge(
                    order.orderId(),
                    order,
                    (existing, incoming) -> incoming.isNewerThan(existing) ? incoming : existing
            );
            accepted++;
        }

        if (nextCursor != null) {
            this.checkpoint = nextCursor;
        }
        long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;
        return new LoadResult(accepted, rejected, elapsedMs);
    }

    private boolean isValid(OrderRecord order) {
        return order != null
                && order.orderId() != null && !order.orderId().isBlank()
                && order.updatedAt() != null
                && order.amount() != null && order.amount().compareTo(BigDecimal.ZERO) >= 0
                && order.status() != null && ALLOWED_STATUSES.contains(order.status());
    }

    public synchronized Map<String, OrderRecord> getFinalOrders() {
        return Collections.unmodifiableMap(new LinkedHashMap<>(finalOrders));
    }

    public synchronized List<OrderRecord> getQuarantinedOrders() {
        return Collections.unmodifiableList(new ArrayList<>(quarantinedOrders));
    }

    public synchronized int getTotalLoadCalls() {
        return totalLoadCalls;
    }

    @Override
    public synchronized void saveRunSummary(RunSummary summary) {
        runSummaries.put(summary.runId(), summary);
    }

    @Override
    public synchronized Optional<RunSummary> findRunSummary(String runId) {
        return Optional.ofNullable(runSummaries.get(runId));
    }

    @Override
    public synchronized List<RunSummary> listRecentRuns(int limit) {
        return runSummaries.values().stream()
                .sorted(Comparator.comparing(RunSummary::startedAt).reversed())
                .limit(Math.max(1, limit))
                .toList();
    }
}
