package com.ordersync.sync;

import com.ordersync.http.HttpPageResponse;
import com.ordersync.http.OrdersTransport;
import com.ordersync.model.OrderRecord;
import com.ordersync.model.OrdersPage;
import com.ordersync.model.SyncResult;
import com.ordersync.model.WatermarkCursor;
import com.ordersync.parser.OrderParser;
import com.ordersync.warehouse.LoadResult;
import com.ordersync.warehouse.WarehouseLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Coordinates paginated extraction from {@link OrdersTransport}, JSON binding via {@link OrderParser},
 * in-memory deduplication by orderId, and idempotent loading via {@link WarehouseLoader}.
 */
public class SyncCoordinator {

    private static final Logger log = LoggerFactory.getLogger(SyncCoordinator.class);

    private final OrdersTransport transport;
    private final OrderParser parser;
    private final WarehouseLoader warehouseLoader;
    private final int pageSize;

    public SyncCoordinator(
            OrdersTransport transport,
            OrderParser parser,
            WarehouseLoader warehouseLoader,
            int pageSize
    ) {
        this.transport = Objects.requireNonNull(transport, "transport must not be null");
        this.parser = Objects.requireNonNull(parser, "parser must not be null");
        this.warehouseLoader = Objects.requireNonNull(warehouseLoader, "warehouseLoader must not be null");
        if (pageSize < 1) {
            throw new IllegalArgumentException("pageSize must be >= 1");
        }
        this.pageSize = pageSize;
    }

    public SyncResult runSync() {
        return runSync("run-" + UUID.randomUUID());
    }

    public SyncResult runSync(String runId) {
        WatermarkCursor startCursor = warehouseLoader.readCheckpoint().orElse(null);
        long extractStartNanos = System.nanoTime();

        int pageNumber = 1;
        int pagesFetched = 0;
        int totalRetries = 0;
        int rawRecordsFetched = 0;

        Map<String, OrderRecord> deduplicatedById = new LinkedHashMap<>();
        List<OrderRecord> missingIdRecords = new ArrayList<>();
        WatermarkCursor highestCursor = startCursor;

        while (true) {
            HttpPageResponse httpResponse = transport.fetchOrdersPage(pageNumber, pageSize, startCursor);
            pagesFetched++;
            totalRetries += httpResponse.retriesUsed();

            OrdersPage parsedPage = parser.parsePage(httpResponse.body());
            List<OrderRecord> pageOrders = parsedPage.orders();
            rawRecordsFetched += pageOrders.size();

            for (OrderRecord order : pageOrders) {
                if (order.orderId() == null || order.orderId().isBlank()) {
                    missingIdRecords.add(order);
                } else {
                    deduplicatedById.merge(
                            order.orderId(),
                            order,
                            (existing, incoming) -> incoming.isNewerThan(existing) ? incoming : existing
                    );
                }

                if (order.updatedAt() != null && order.orderId() != null && !order.orderId().isBlank()) {
                    WatermarkCursor candidate = new WatermarkCursor(order.updatedAt(), order.orderId());
                    if (highestCursor == null || candidate.compareTo(highestCursor) > 0) {
                        highestCursor = candidate;
                    }
                }
            }

            if (!parsedPage.hasMore() || pageOrders.isEmpty()) {
                break;
            }
            pageNumber = parsedPage.nextPage() != null ? parsedPage.nextPage() : pageNumber + 1;
        }

        long extractDurationMs = (System.nanoTime() - extractStartNanos) / 1_000_000L;

        List<OrderRecord> recordsToLoad = new ArrayList<>(deduplicatedById.size() + missingIdRecords.size());
        recordsToLoad.addAll(deduplicatedById.values());
        recordsToLoad.addAll(missingIdRecords);

        LoadResult loadResult = warehouseLoader.loadBatch(runId, recordsToLoad, highestCursor);

        log.info("Sync {} complete: pages={}, retries={}, raw={}, deduped={}, accepted={}, rejected={}, extractMs={}, loadMs={}",
                runId, pagesFetched, totalRetries, rawRecordsFetched, recordsToLoad.size(),
                loadResult.rowsAccepted(), loadResult.rowsRejected(), extractDurationMs, loadResult.loadDurationMs());

        return new SyncResult(
                runId,
                pagesFetched,
                totalRetries,
                rawRecordsFetched,
                recordsToLoad.size(),
                loadResult.rowsAccepted(),
                loadResult.rowsRejected(),
                extractDurationMs,
                loadResult.loadDurationMs(),
                highestCursor
        );
    }
}
