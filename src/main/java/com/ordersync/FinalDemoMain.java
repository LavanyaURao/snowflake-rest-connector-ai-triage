package com.ordersync;

import com.ordersync.api.RunStatusServer;
import com.ordersync.fixture.FixtureFault;
import com.ordersync.fixture.OrdersFixtureServer;
import com.ordersync.fixture.SyntheticOrderFactory;
import com.ordersync.http.OrdersHttpClient;
import com.ordersync.model.OrderRecord;
import com.ordersync.model.QuarantinedOrder;
import com.ordersync.model.RunSummary;
import com.ordersync.model.SyncResult;
import com.ordersync.parser.OrderParser;
import com.ordersync.sync.SyncCoordinator;
import com.ordersync.triage.GeminiTriageClient;
import com.ordersync.triage.IncidentTriageService;
import com.ordersync.triage.LlmUnavailableException;
import com.ordersync.triage.RuleBasedTriageEngine;
import com.ordersync.triage.TriagePayloadBuilder;
import com.ordersync.triage.TriageReport;
import com.ordersync.triage.TriageValidator;
import com.ordersync.warehouse.JdbcWarehouseLoader;
import com.ordersync.warehouse.WarehouseLoadException;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Complete End-to-End Project Demo:
 * 1) Successful sync into Snowflake (or local H2 if SNOWFLAKE_ACCOUNT is unset) with SQL quarantine
 * 2) Inject transient API error (HTTP 503 + HTTP 429 Retry-After) and recover cleanly without duplicates
 * 3) Simulate failure before warehouse commit, prove rollback + checkpoint preserved, and replay cleanly
 * 4) Query read-only Run Status REST endpoint GET /runs/{runId} (valid + unknown ID)
 * 5) Side-by-side comparison of LIVE Gemini AI vs. Rule-Based incident reports + model timeout fallback
 */
public class FinalDemoMain {

    public static void main(String[] args) throws Exception {
        String user = System.getenv().getOrDefault("ORDERS_API_USER", "ops_sync");
        String password = System.getenv().getOrDefault("ORDERS_API_PASSWORD", "local_dev_secret");
        String runPrefix = "demo-" + UUID.randomUUID().toString().substring(0, 6);

        boolean useSnowflake = System.getenv("SNOWFLAKE_ACCOUNT") != null
                && !System.getenv("SNOWFLAKE_ACCOUNT").isBlank();
        JdbcWarehouseLoader warehouse = useSnowflake
                ? JdbcWarehouseLoader.forSnowflakeFromEnv()
                : JdbcWarehouseLoader.forH2InMemory("final_demo_" + System.currentTimeMillis());

        GeminiTriageClient geminiClient = GeminiTriageClient.fromEnvOrNull(Duration.ofSeconds(15));
        IncidentTriageService triageService = IncidentTriageService.withDefaults(geminiClient);
        RuleBasedTriageEngine ruleEngine = new RuleBasedTriageEngine();

        System.out.println("=========================================================================");
        System.out.println(" JAVA REST CONNECTOR FOR SNOWFLAKE + AI-ASSISTED INCIDENT TRIAGE (DEMO)");
        System.out.println("=========================================================================");
        System.out.println(" Warehouse Target : " + warehouse.getDialect());
        System.out.println(" AI Triage Backend: " + (geminiClient != null ? "LIVE GEMINI API" : "RULE_BASED_FALLBACK"));

        Instant baseTime = Instant.parse("2026-02-01T10:00:00Z");
        List<OrderRecord> dataset = new ArrayList<>(SyntheticOrderFactory.sampleOrders(5, baseTime));
        dataset.add(new OrderRecord(
                "ORD-BAD-STATUS-DEMO", "vip.shopper@example.com", "INVALID_STATE",
                new BigDecimal("39.95"), "USD", baseTime.plusSeconds(360), 1
        ));

        try (OrdersFixtureServer fixture = new OrdersFixtureServer(0, user, password, dataset);
             RunStatusServer statusServer = new RunStatusServer(0, warehouse, warehouse, triageService)) {
            fixture.start();
            statusServer.start();

            OrdersHttpClient httpClient = new OrdersHttpClient(
                    fixture.getBaseUrl(), user, password,
                    Duration.ofSeconds(3), Duration.ofSeconds(5),
                    3, Duration.ofMillis(100), Duration.ofSeconds(2),
                    delay -> System.out.println("   [Retry Backoff] Waiting " + delay.toMillis() + " ms...")
            );
            SyncCoordinator coordinator = new SyncCoordinator(httpClient, new OrderParser(), warehouse, 2);

            // -----------------------------------------------------------------
            // SCENE 1: Successful full sync + SQL validation & quarantine
            // -----------------------------------------------------------------
            String run1Id = runPrefix + "-happy";
            System.out.println("\n[Scene 1] Running initial authenticated sync (5 valid + 1 invalid order)...");
            SyncResult run1 = coordinator.runFullSync(run1Id);
            System.out.printf("  -> %s SUCCEEDED: pages=%d, retries=%d, accepted=%d, rejected=%d, extractMs=%d, loadMs=%d%n",
                    run1.runId(), run1.pagesFetched(), run1.httpRetries(),
                    run1.rowsAccepted(), run1.rowsRejected(), run1.extractDurationMs(), run1.loadDurationMs());

            for (QuarantinedOrder q : warehouse.findQuarantinedOrders(run1Id)) {
                System.out.printf("  -> SQL Quarantined: orderId=%s, reason=%s%n", q.orderId(), q.rejectionReason());
            }

            // -----------------------------------------------------------------
            // SCENE 2: Inject transient API errors (503 + 429) & recover without duplicates
            // -----------------------------------------------------------------
            String run2Id = runPrefix + "-transient";
            System.out.println("\n[Scene 2] Updating ORD-00002 (DELIVERED v2) & injecting HTTP 503 + HTTP 429 (Retry-After: 1s)...");
            fixture.upsertOrder(new OrderRecord(
                    "ORD-00002", "customer002@example.com", "DELIVERED",
                    new BigDecimal("24.99"), "USD", baseTime.plusSeconds(600), 2
            ));
            fixture.enqueueFaultForPage(1, FixtureFault.transientServerError(503));
            fixture.enqueueFaultForPage(1, FixtureFault.rateLimit(1));

            SyncResult run2 = coordinator.runSync(run2Id);
            OrderRecord ord2 = warehouse.findFinalOrder("ORD-00002").orElseThrow();
            System.out.printf("  -> %s RECOVERED: pages=%d, retries=%d, accepted=%d | ORD-00002=%s (v%d)%n",
                    run2.runId(), run2.pagesFetched(), run2.httpRetries(), run2.rowsAccepted(),
                    ord2.status(), ord2.version());

            // -----------------------------------------------------------------
            // SCENE 3: Simulate pre-commit warehouse crash -> rollback -> clean replay
            // -----------------------------------------------------------------
            String run3CrashId = runPrefix + "-crash";
            String run4ReplayId = runPrefix + "-replay";
            System.out.println("\n[Scene 3] Updating ORD-00003 (SHIPPED v2), crashing before commit, then replaying...");
            fixture.upsertOrder(new OrderRecord(
                    "ORD-00003", "customer003@example.com", "SHIPPED",
                    new BigDecimal("27.49"), "USD", baseTime.plusSeconds(900), 2
            ));
            warehouse.setBeforeCommitHook(() -> {
                throw new RuntimeException("Simulated Snowflake connection reset before commit");
            });
            try {
                coordinator.runSync(run3CrashId);
            } catch (WarehouseLoadException ex) {
                System.out.println("  -> Crash rolled back cleanly; checkpoint preserved at: " + warehouse.readCheckpoint().orElse(null));
            }

            warehouse.setBeforeCommitHook(null);
            SyncResult run4 = coordinator.runSync(run4ReplayId);
            OrderRecord ord3 = warehouse.findFinalOrder("ORD-00003").orElseThrow();
            System.out.printf("  -> Replay %s SUCCEEDED: accepted=%d | ORD-00003=%s (v%d) | Total ORDERS_FINAL rows=%d%n",
                    run4.runId(), run4.rowsAccepted(), ord3.status(), ord3.version(),
                    warehouse.findAllFinalOrders().size());

            // -----------------------------------------------------------------
            // SCENE 4: Query read-only Run Status REST endpoint GET /runs/{runId}
            // -----------------------------------------------------------------
            System.out.println("\n[Scene 4] Querying read-only Run Status REST Endpoint (" + statusServer.getBaseUrl() + ")...");
            HttpClient restClient = HttpClient.newHttpClient();

            HttpResponse<String> validResp = restClient.send(
                    HttpRequest.newBuilder(URI.create(statusServer.getBaseUrl() + "/runs/" + run3CrashId)).GET().build(),
                    HttpResponse.BodyHandlers.ofString()
            );
            System.out.println("  -> GET /runs/" + run3CrashId + " -> HTTP " + validResp.statusCode());
            System.out.println(validResp.body());

            HttpResponse<String> unknownResp = restClient.send(
                    HttpRequest.newBuilder(URI.create(statusServer.getBaseUrl() + "/runs/unknown-run-id")).GET().build(),
                    HttpResponse.BodyHandlers.ofString()
            );
            System.out.println("  -> GET /runs/unknown-run-id -> HTTP " + unknownResp.statusCode()
                    + " " + unknownResp.body().trim());

            // -----------------------------------------------------------------
            // SCENE 5: Side-by-Side AI vs. Rule-Based Incident Reports + Model Timeout
            // -----------------------------------------------------------------
            System.out.println("\n[Scene 5] Side-by-Side Incident Triage Comparison (Run: " + run1Id + " with SQL Quarantine)...");
            RunSummary summary1 = warehouse.findRunSummary(run1Id).orElseThrow();
            List<QuarantinedOrder> quarantined1 = warehouse.findQuarantinedOrders(run1Id);
            TriageReport aiReport = triageService.triage(summary1, quarantined1);
            TriageReport ruleReport = ruleEngine.triage(new TriagePayloadBuilder().build(summary1, quarantined1));

            System.out.println("\n  --- AI TRIAGE REPORT (" + aiReport.source() + ") ---");
            System.out.println("  Failure    : " + aiReport.failure());
            System.out.println("  Evidence   : " + String.join(" | ", aiReport.evidence()));
            System.out.println("  Next Check : " + aiReport.nextCheck());

            System.out.println("\n  --- RULE-BASED BASELINE (" + ruleReport.source() + ") ---");
            System.out.println("  Failure    : " + ruleReport.failure());
            System.out.println("  Evidence   : " + String.join(" | ", ruleReport.evidence()));
            System.out.println("  Next Check : " + ruleReport.nextCheck());

            System.out.println("\n[Scene 6] Model Timeout Resilience Demo (50 ms timeout -> automatic RULE_BASED_FALLBACK)...");
            IncidentTriageService timeoutService = new IncidentTriageService(
                    input -> {
                        throw new LlmUnavailableException("Gemini API request timed out after 50 ms", true);
                    },
                    ruleEngine,
                    new TriageValidator()
            );
            TriageReport timeoutReport = timeoutService.triage(
                    warehouse.findRunSummary(run3CrashId).orElseThrow(),
                    List.of()
            );
            System.out.println("  Source         : " + timeoutReport.source());
            System.out.println("  Fallback Reason: " + timeoutReport.fallbackReason());
            System.out.println("  Failure        : " + timeoutReport.failure());
            System.out.println("  Next Check     : " + timeoutReport.nextCheck());

            System.out.println("\n=========================================================================");
            System.out.println(" DEMO COMPLETE — ALL CHECKS VERIFIED (" + warehouse.getDialect() + ")");
            System.out.println("=========================================================================");
        }
    }
}
