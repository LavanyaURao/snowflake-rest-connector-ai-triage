package com.ordersync;

import com.ordersync.api.RunStatusServer;
import com.ordersync.fixture.FixtureFault;
import com.ordersync.fixture.OrdersFixtureServer;
import com.ordersync.fixture.SyntheticOrderFactory;
import com.ordersync.http.AuthenticationException;
import com.ordersync.http.OrdersHttpClient;
import com.ordersync.model.OrderRecord;
import com.ordersync.parser.OrderParser;
import com.ordersync.sync.SyncCoordinator;
import com.ordersync.triage.GeminiTriageClient;
import com.ordersync.triage.IncidentTriageService;
import com.ordersync.warehouse.JdbcWarehouseLoader;
import com.ordersync.warehouse.WarehouseLoadException;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * Launches the read-only Ops &amp; Incident Triage Dashboard at http://127.0.0.1:8080/
 *
 * - If SNOWFLAKE_ACCOUNT is set in your environment, displays your LIVE Snowflake SYNC_RUNS &amp; ORDERS_QUARANTINE!
 * - Otherwise, runs 4 realistic local H2 sample syncs (healthy, quarantined, 401 auth failure, pre-commit crash + replay)
 *   so the dashboard is immediately populated for demos and screenshots.
 * - Uses LIVE Gemini AI triage whenever GEMINI_API_KEY is set (otherwise deterministic rule-based fallback).
 */
public class OpsDashboardMain {

    public static void main(String[] args) throws Exception {
        int port = Integer.parseInt(System.getenv().getOrDefault("DASHBOARD_PORT", "8080"));
        boolean useSnowflake = System.getenv("SNOWFLAKE_ACCOUNT") != null
                && !System.getenv("SNOWFLAKE_ACCOUNT").isBlank();

        JdbcWarehouseLoader warehouse = useSnowflake
                ? JdbcWarehouseLoader.forSnowflakeFromEnv()
                : seedLocalDemoRuns();

        GeminiTriageClient gemini = GeminiTriageClient.fromEnvOrNull(Duration.ofSeconds(15));
        IncidentTriageService triageService = IncidentTriageService.withDefaults(gemini);

        RunStatusServer server = new RunStatusServer(port, warehouse, warehouse, triageService);
        server.start();

        System.out.println("=========================================================================");
        System.out.println(" SNOWFLAKE ORDERS CONNECTOR — OPS & INCIDENT TRIAGE DASHBOARD");
        System.out.println("=========================================================================");
        System.out.println(" Dashboard URL    : " + server.getBaseUrl() + "/");
        System.out.println(" JSON API Endpoint: " + server.getBaseUrl() + "/runs");
        System.out.println(" Warehouse Source : " + warehouse.getDialect());
        System.out.println(" AI Triage Mode   : " + (gemini != null ? "LIVE GEMINI API" : "RULE_BASED_FALLBACK"));
        System.out.println(" Press Ctrl+C to stop.");
        System.out.println("=========================================================================");

        Runtime.getRuntime().addShutdownHook(new Thread(server::close));
        Thread.currentThread().join();
    }

    private static JdbcWarehouseLoader seedLocalDemoRuns() throws Exception {
        JdbcWarehouseLoader h2 = JdbcWarehouseLoader.forH2InMemory("ops_dashboard_" + System.currentTimeMillis());
        Instant base = Instant.parse("2026-02-01T10:00:00Z");
        List<OrderRecord> dataset = new ArrayList<>(SyntheticOrderFactory.sampleOrders(5, base));
        dataset.add(new OrderRecord(
                "ORD-BAD-STATUS", "vip.customer@example.com", "UNEXPECTED_STATE",
                new BigDecimal("49.95"), "USD", base.plusSeconds(360), 1
        ));

        try (OrdersFixtureServer fixture = new OrdersFixtureServer(0, "ops_sync", "local_dev_secret", dataset)) {
            fixture.start();
            OrdersHttpClient client = new OrdersHttpClient(
                    fixture.getBaseUrl(), "ops_sync", "local_dev_secret",
                    Duration.ofSeconds(2), Duration.ofSeconds(2),
                    3, Duration.ofMillis(20), Duration.ofMillis(100),
                    d -> { }
            );
            SyncCoordinator coordinator = new SyncCoordinator(client, new OrderParser(), h2, 2);

            // 1. Quarantined run (5 valid + 1 invalid status)
            coordinator.runSync("ops-run-001-quarantine");

            // 2. Transient 503 + 429 recovery run
            fixture.upsertOrder(new OrderRecord(
                    "ORD-00002", "customer002@example.com", "DELIVERED",
                    new BigDecimal("24.99"), "USD", base.plusSeconds(600), 2
            ));
            fixture.enqueueFaultForPage(1, FixtureFault.transientServerError(503));
            fixture.enqueueFaultForPage(1, FixtureFault.rateLimit(1));
            coordinator.runSync("ops-run-002-recovered");

            // 3. Bad credential 401 failure
            OrdersHttpClient badAuth = OrdersHttpClient.withDefaults(fixture.getBaseUrl(), "ops_sync", "wrong_pass");
            try {
                new SyncCoordinator(badAuth, new OrderParser(), h2, 2).runSync("ops-run-003-auth-401");
            } catch (AuthenticationException ignored) {
            }

            // 4. Pre-commit warehouse crash + clean replay
            fixture.upsertOrder(new OrderRecord(
                    "ORD-00003", "customer003@example.com", "SHIPPED",
                    new BigDecimal("27.49"), "USD", base.plusSeconds(900), 2
            ));
            h2.setBeforeCommitHook(() -> {
                throw new RuntimeException("Simulated warehouse connection drop before commit");
            });
            try {
                coordinator.runSync("ops-run-004-wh-crash");
            } catch (WarehouseLoadException ignored) {
            }
            h2.setBeforeCommitHook(null);
            coordinator.runSync("ops-run-005-replay-ok");
        }
        return h2;
    }
}
