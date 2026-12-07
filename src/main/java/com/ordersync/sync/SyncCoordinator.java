package com.ordersync.sync;

import com.ordersync.http.ApiClientException;
import com.ordersync.http.AuthenticationException;
import com.ordersync.http.HttpPageResponse;
import com.ordersync.http.OrdersTransport;
import com.ordersync.http.TransientApiException;
import com.ordersync.model.OrderRecord;
import com.ordersync.model.OrdersPage;
import com.ordersync.model.RunSummary;
import com.ordersync.model.SyncResult;
import com.ordersync.model.WatermarkCursor;
import com.ordersync.parser.OrderParseException;
import com.ordersync.parser.OrderParser;
import com.ordersync.warehouse.LoadResult;
import com.ordersync.warehouse.RunSummaryStore;
import com.ordersync.warehouse.WarehouseLoadException;
import com.ordersync.warehouse.WarehouseLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Coordinates paginated extraction from {@link OrdersTransport}, JSON binding via {@link OrderParser},
 * in-memory deduplication by orderId, idempotent loading via {@link WarehouseLoader},
 * and audit logging of {@link RunSummary} records into {@link RunSummaryStore}.
 */
public class SyncCoordinator {

    private static final Logger log = LoggerFactory.getLogger(SyncCoordinator.class);
    private static final int MAX_CONSECUTIVE_EMPTY_PAGES = 10;

    private final OrdersTransport transport;
    private final OrderParser parser;
    private final WarehouseLoader warehouseLoader;
    private final RunSummaryStore runSummaryStore;
    private final int pageSize;

    public SyncCoordinator(
            OrdersTransport transport,
            OrderParser parser,
            WarehouseLoader warehouseLoader,
            int pageSize
    ) {
        this(
                transport,
                parser,
                warehouseLoader,
                warehouseLoader instanceof RunSummaryStore store ? store : null,
                pageSize
        );
    }

    public SyncCoordinator(
            OrdersTransport transport,
            OrderParser parser,
            WarehouseLoader warehouseLoader,
            RunSummaryStore runSummaryStore,
            int pageSize
    ) {
        this.transport = Objects.requireNonNull(transport, "transport must not be null");
        this.parser = Objects.requireNonNull(parser, "parser must not be null");
        this.warehouseLoader = Objects.requireNonNull(warehouseLoader, "warehouseLoader must not be null");
        this.runSummaryStore = runSummaryStore;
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
        return executeSync(runId, startCursor);
    }

    /**
     * Replays a full sync starting from the beginning (null cursor), useful for verifying
     * end-to-end idempotency on repeat runs.
     */
    public SyncResult runFullSync(String runId) {
        return executeSync(runId, null);
    }

    private SyncResult executeSync(String runId, WatermarkCursor startCursor) {
        Instant startedAt = Instant.now();
        long extractStartNanos = System.nanoTime();

        int pageNumber = 1;
        int pagesFetched = 0;
        int totalRetries = 0;
        int rawRecordsFetched = 0;
        long extractDurationMs = 0;
        long loadDurationMs = 0;

        Map<String, OrderRecord> deduplicatedById = new LinkedHashMap<>();
        List<OrderRecord> missingIdRecords = new ArrayList<>();
        Set<Integer> visitedPages = new HashSet<>();
        int consecutiveEmptyPages = 0;
        WatermarkCursor highestCursor = startCursor;

        try {
            while (true) {
                visitedPages.add(pageNumber);
                HttpPageResponse httpResponse = transport.fetchOrdersPage(pageNumber, pageSize, startCursor);
                pagesFetched++;
                totalRetries += httpResponse.retriesUsed();

                OrdersPage parsedPage = parser.parsePage(httpResponse.body());
                List<OrderRecord> pageOrders = parsedPage.orders();
                rawRecordsFetched += pageOrders.size();

                if (pageOrders.isEmpty()) {
                    consecutiveEmptyPages++;
                } else {
                    consecutiveEmptyPages = 0;
                }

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

                if (!parsedPage.hasMore()) {
                    break;
                }

                Integer nextPage = parsedPage.nextPage();
                if (nextPage == null || nextPage < 1) {
                    throw new PaginationException(
                            "Invalid pagination continuation on page " + pageNumber
                                    + ": hasMore=true but nextPage=" + nextPage
                    );
                }
                if (visitedPages.contains(nextPage)) {
                    throw new PaginationException(
                            "Repeated pagination token detected: page " + pageNumber
                                    + " returned already-visited nextPage=" + nextPage
                    );
                }
                if (consecutiveEmptyPages >= MAX_CONSECUTIVE_EMPTY_PAGES) {
                    throw new PaginationException(
                            "Pagination aborted after " + consecutiveEmptyPages
                                    + " consecutive empty pages (last page=" + pageNumber + ")"
                    );
                }
                pageNumber = nextPage;
            }

            extractDurationMs = (System.nanoTime() - extractStartNanos) / 1_000_000L;

            List<OrderRecord> recordsToLoad = new ArrayList<>(deduplicatedById.size() + missingIdRecords.size());
            recordsToLoad.addAll(deduplicatedById.values());
            recordsToLoad.addAll(missingIdRecords);

            LoadResult loadResult = warehouseLoader.loadBatch(runId, recordsToLoad, highestCursor);
            loadDurationMs = loadResult.loadDurationMs();

            Instant finishedAt = Instant.now();
            persistRunSummaryQuietly(new RunSummary(
                    runId,
                    RunSummary.STATUS_SUCCEEDED,
                    pagesFetched,
                    totalRetries,
                    rawRecordsFetched,
                    recordsToLoad.size(),
                    loadResult.rowsAccepted(),
                    loadResult.rowsRejected(),
                    extractDurationMs,
                    loadDurationMs,
                    null,
                    null,
                    null,
                    highestCursor,
                    startedAt,
                    finishedAt
            ));

            log.info("Sync {} complete: pages={}, retries={}, raw={}, deduped={}, accepted={}, rejected={}, extractMs={}, loadMs={}",
                    runId, pagesFetched, totalRetries, rawRecordsFetched, recordsToLoad.size(),
                    loadResult.rowsAccepted(), loadResult.rowsRejected(), extractDurationMs, loadDurationMs);

            return new SyncResult(
                    runId,
                    pagesFetched,
                    totalRetries,
                    rawRecordsFetched,
                    recordsToLoad.size(),
                    loadResult.rowsAccepted(),
                    loadResult.rowsRejected(),
                    extractDurationMs,
                    loadDurationMs,
                    highestCursor
            );
        } catch (RuntimeException ex) {
            if (extractDurationMs == 0) {
                extractDurationMs = (System.nanoTime() - extractStartNanos) / 1_000_000L;
            }
            int dedupCount = deduplicatedById.size() + missingIdRecords.size();
            ErrorClassification classification = classifyError(ex);
            int retriesOnFailure = totalRetries + (ex instanceof TransientApiException tae ? Math.max(0, tae.getAttempts() - 1) : 0);

            persistRunSummaryQuietly(new RunSummary(
                    runId,
                    RunSummary.STATUS_FAILED,
                    pagesFetched,
                    retriesOnFailure,
                    rawRecordsFetched,
                    dedupCount,
                    0,
                    0,
                    extractDurationMs,
                    loadDurationMs,
                    classification.stage(),
                    classification.code(),
                    ex.getMessage(),
                    startCursor,
                    startedAt,
                    Instant.now()
            ));
            throw ex;
        }
    }

    private void persistRunSummaryQuietly(RunSummary summary) {
        if (runSummaryStore == null) {
            return;
        }
        try {
            runSummaryStore.saveRunSummary(summary);
        } catch (Exception e) {
            log.error("Failed to persist RunSummary for {}: {}", summary.runId(), e.getMessage());
        }
    }

    private record ErrorClassification(String stage, String code) { }

    private static ErrorClassification classifyError(Throwable ex) {
        if (ex instanceof AuthenticationException auth) {
            return new ErrorClassification("EXTRACT_AUTH", "HTTP_" + auth.getStatusCode());
        }
        if (ex instanceof TransientApiException transientEx) {
            String code = transientEx.getLastStatusCode() > 0
                    ? "HTTP_" + transientEx.getLastStatusCode()
                    : "NETWORK_OR_TIMEOUT";
            return new ErrorClassification("EXTRACT_TRANSIENT", code);
        }
        if (ex instanceof ApiClientException clientEx) {
            return new ErrorClassification("EXTRACT_CLIENT", "HTTP_" + clientEx.getStatusCode());
        }
        if (ex instanceof OrderParseException) {
            return new ErrorClassification("PARSE", "MALFORMED_PAYLOAD");
        }
        if (ex instanceof PaginationException) {
            return new ErrorClassification("EXTRACT_PAGINATION", "INVALID_PAGINATION_TOKEN");
        }
        if (ex instanceof WarehouseLoadException) {
            return new ErrorClassification("WAREHOUSE_LOAD", "SQL_COMMIT_ERROR");
        }
        return new ErrorClassification("UNEXPECTED", ex.getClass().getSimpleName());
    }
}
