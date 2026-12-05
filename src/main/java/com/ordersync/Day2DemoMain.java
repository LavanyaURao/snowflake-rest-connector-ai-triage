package com.ordersync;

import com.ordersync.api.RunStatusServer;
import com.ordersync.fixture.OrdersFixtureServer;
import com.ordersync.fixture.SyntheticOrderFactory;
import com.ordersync.http.OrdersHttpClient;
import com.ordersync.model.OrderRecord;
import com.ordersync.model.QuarantinedOrder;
import com.ordersync.model.SyncResult;
import com.ordersync.parser.OrderParser;
import com.ordersync.sync.SyncCoordinator;
import com.ordersync.warehouse.JdbcWarehouseLoader;
import com.ordersync.warehouse.WarehouseLoadException;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * Interactive Day 2 demo showcasing:
 * 1) SQL landing, validation/quarantine, and replay-safe MERGE (H2 locally, or live Snowflake if SNOWFLAKE_ACCOUNT is set)
 * 2) Updated order merge + repeat run idempotency
 * 3) Failure before commit -> rollback -> checkpoint unchanged -> clean replay
 * 4) Read-only REST endpoint GET /runs/{runId} (200 OK for known ID, 404 for unknown ID)
 */
public class Day2DemoMain {

    public static void main(String[] args) throws Exception {
        String user = System.getenv().getOrDefault("ORDERS_API_USER", "ops_sync");
        String password = System.getenv().getOrDefault("ORDERS_API_PASSWORD", "local_dev_secret");

        boolean useSnowflake = System.getenv("SNOWFLAKE_ACCOUNT") != null
                && !System.getenv("SNOWFLAKE_ACCOUNT").isBlank();

        JdbcWarehouseLoader warehouse = useSnowflake
                ? JdbcWarehouseLoader.forSnowflakeFromEnv()
                : JdbcWarehouseLoader.forH2InMemory("day2_demo_" + System.currentTimeMillis());

        System.out.println("=== Day 2 Warehouse Target: " + warehouse.getDialect() + " ===");

        // Build 5 valid orders + 2 invalid orders (bad status & negative amount) to demonstrate SQL quarantine
        List<OrderRecord> initialDataset = new ArrayList<>(SyntheticOrderFactory.sampleOrders(5));
        initialDataset.add(new OrderRecord(
                "ORD-BAD-STATUS", "bad1@example.com", "BROKEN_STATUS",
                new BigDecimal("19.99"), "USD", Instant.parse("2026-01-10T10:06:00Z"), 1
        ));
        initialDataset.add(new OrderRecord(
                "ORD-NEG-AMT", "bad2@example.com", "PAID",
                new BigDecimal("-5.00"), "USD", Instant.parse("2026-01-10T10:07:00Z"), 1
        ));

        try (OrdersFixtureServer fixture = new OrdersFixtureServer(0, user, password, initialDataset);
             RunStatusServer statusServer = new RunStatusServer(0, warehouse)) {

            fixture.start();
            statusServer.start();
            System.out.println("Orders Fixture API : " + fixture.getBaseUrl());
            System.out.println("Run Status REST API: " + statusServer.getBaseUrl() + "/runs/{runId}");

            OrdersHttpClient httpClient = OrdersHttpClient.withDefaults(fixture.getBaseUrl(), user, password);
            SyncCoordinator coordinator = new SyncCoordinator(httpClient, new OrderParser(), warehouse, 3);

            // 1. Initial sync (valid orders merged, invalid rows quarantined in SQL)
            System.out.println("\n[1] Initial SQL sync (5 valid + 2 invalid orders)...");
            SyncResult run1 = coordinator.runSync("day2-run-001");
            System.out.printf("    Run %s: accepted=%d, rejected=%d, finalTableRows=%d, cursor=%s%n",
                    run1.runId(), run1.rowsAccepted(), run1.rowsRejected(),
                    warehouse.findAllFinalOrders().size(), warehouse.readCheckpoint().orElse(null));

            for (QuarantinedOrder q : warehouse.findQuarantinedOrders("day2-run-001")) {
                System.out.printf("    Quarantined in SQL -> orderId=%s, reason=%s%n", q.orderId(), q.rejectionReason());
            }

            // 2. Updated order + failure before commit -> rollback -> replay
            System.out.println("\n[2] Updating ORD-00002 to DELIVERED (v2) and simulating a crash before commit...");
            fixture.upsertOrder(new OrderRecord(
                    "ORD-00002", "customer002@example.com", "DELIVERED",
                    new BigDecimal("24.99"), "USD", Instant.parse("2026-01-10T11:00:00Z"), 2
            ));
            warehouse.setBeforeCommitHook(() -> {
                throw new RuntimeException("Simulated DB crash right before commit!");
            });
            try {
                coordinator.runSync("day2-run-002-crash");
            } catch (WarehouseLoadException ex) {
                System.out.println("    Caught expected pre-commit failure: " + ex.getMessage());
                System.out.println("    Checkpoint remained unchanged: " + warehouse.readCheckpoint().orElse(null));
                System.out.println("    ORD-00002 status still rolled back to: "
                        + warehouse.findFinalOrder("ORD-00002").map(OrderRecord::status).orElse("N/A"));
            }

            // 3. Clear crash hook and replay cleanly
            System.out.println("\n[3] Replaying after crash...");
            warehouse.setBeforeCommitHook(null);
            SyncResult replay = coordinator.runSync("day2-run-003-replay");
            OrderRecord updatedOrder = warehouse.findFinalOrder("ORD-00002").orElseThrow();
            System.out.printf("    Replay %s succeeded! ORD-00002 is now status=%s (v%d), total final rows=%d%n",
                    replay.runId(), updatedOrder.status(), updatedOrder.version(), warehouse.findAllFinalOrders().size());

            // 4. Query GET /runs/{runId} REST endpoint
            System.out.println("\n[4] Querying read-only Run Status REST endpoint...");
            HttpClient restClient = HttpClient.newHttpClient();
            HttpResponse<String> validResp = restClient.send(
                    HttpRequest.newBuilder(URI.create(statusServer.getBaseUrl() + "/runs/day2-run-001")).GET().build(),
                    HttpResponse.BodyHandlers.ofString()
            );
            System.out.println("    GET /runs/day2-run-001 -> HTTP " + validResp.statusCode());
            System.out.println(validResp.body());

            HttpResponse<String> unknownResp = restClient.send(
                    HttpRequest.newBuilder(URI.create(statusServer.getBaseUrl() + "/runs/does-not-exist")).GET().build(),
                    HttpResponse.BodyHandlers.ofString()
            );
            System.out.println("    GET /runs/does-not-exist -> HTTP " + unknownResp.statusCode() + " " + unknownResp.body().trim());
        }
    }
}
