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
import com.ordersync.triage.LlmUnavailableException;
import com.ordersync.triage.RuleBasedTriageEngine;
import com.ordersync.triage.TriageReport;
import com.ordersync.triage.TriageValidator;
import com.ordersync.warehouse.JdbcWarehouseLoader;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * Interactive Day 3 demo showcasing:
 * 1) Incident triage attached to GET /runs/{runId} (using live Gemini API if GEMINI_API_KEY is set,
 *    otherwise rule-based fallback)
 * 2) Quarantined order triage with PII masking (customer email masked before LLM sees it)
 * 3) Live simulated model timeout triggering transparent RULE_BASED_FALLBACK
 */
public class Day3DemoMain {

    public static void main(String[] args) throws Exception {
        String user = System.getenv().getOrDefault("ORDERS_API_USER", "ops_sync");
        String password = System.getenv().getOrDefault("ORDERS_API_PASSWORD", "local_dev_secret");

        GeminiTriageClient geminiClient = GeminiTriageClient.fromEnvOrNull(Duration.ofSeconds(15));
        System.out.println("=== Day 3 AI Incident Triage Mode: "
                + (geminiClient != null ? "LIVE GEMINI API" : "RULE_BASED_FALLBACK (GEMINI_API_KEY not set)") + " ===");

        List<OrderRecord> dataset = new ArrayList<>(SyntheticOrderFactory.sampleOrders(4));
        dataset.add(new OrderRecord(
                "ORD-BAD-EMAIL-MASK", "vip.customer@example.com", "UNEXPECTED_STATUS",
                new BigDecimal("49.99"), "USD", Instant.parse("2026-01-10T10:08:00Z"), 1
        ));

        JdbcWarehouseLoader warehouse = JdbcWarehouseLoader.forH2InMemory("day3_demo_" + System.currentTimeMillis());
        IncidentTriageService triageService = IncidentTriageService.withDefaults(geminiClient);

        try (OrdersFixtureServer fixture = new OrdersFixtureServer(0, user, password, dataset);
             RunStatusServer statusServer = new RunStatusServer(0, warehouse, warehouse, triageService)) {
            fixture.start();
            statusServer.start();

            HttpClient http = HttpClient.newHttpClient();
            OrdersHttpClient ordersClient = OrdersHttpClient.withDefaults(fixture.getBaseUrl(), user, password);
            SyncCoordinator coordinator = new SyncCoordinator(ordersClient, new OrderParser(), warehouse, 2);

            // 1. Sync with 1 quarantined invalid status row
            System.out.println("\n[1] Running sync with 4 valid + 1 invalid order (SQL quarantine)...");
            coordinator.runSync("day3-run-quarantine");
            HttpResponse<String> qResp = http.send(
                    HttpRequest.newBuilder(URI.create(statusServer.getBaseUrl() + "/runs/day3-run-quarantine")).GET().build(),
                    HttpResponse.BodyHandlers.ofString()
            );
            System.out.println("    GET /runs/day3-run-quarantine -> HTTP " + qResp.statusCode());
            System.out.println(qResp.body());

            // 2. Failed run due to bad credentials (401)
            System.out.println("\n[2] Running sync with bad credentials (401)...");
            OrdersHttpClient badAuth = OrdersHttpClient.withDefaults(fixture.getBaseUrl(), user, "bad_pass");
            try {
                new SyncCoordinator(badAuth, new OrderParser(), warehouse, 2).runSync("day3-run-auth-fail");
            } catch (AuthenticationException ignored) {
                // Expected failure recorded in SYNC_RUNS
            }
            HttpResponse<String> authResp = http.send(
                    HttpRequest.newBuilder(URI.create(statusServer.getBaseUrl() + "/runs/day3-run-auth-fail")).GET().build(),
                    HttpResponse.BodyHandlers.ofString()
            );
            System.out.println("    GET /runs/day3-run-auth-fail -> HTTP " + authResp.statusCode());
            System.out.println(authResp.body());

            // 3. Simulated model timeout -> guaranteed RULE_BASED_FALLBACK
            System.out.println("\n[3] Demonstrating LLM timeout -> automatic RULE_BASED_FALLBACK...");
            IncidentTriageService timeoutService = new IncidentTriageService(
                    input -> {
                        throw new LlmUnavailableException("Simulated Gemini API request timed out after 50 ms", true);
                    },
                    new RuleBasedTriageEngine(),
                    new TriageValidator()
            );
            TriageReport fallbackReport = timeoutService.triage(
                    warehouse.findRunSummary("day3-run-auth-fail").orElseThrow(),
                    List.of()
            );
            System.out.println("    Source         : " + fallbackReport.source());
            System.out.println("    Fallback reason: " + fallbackReport.fallbackReason());
            System.out.println("    Failure        : " + fallbackReport.failure());
            System.out.println("    Next check     : " + fallbackReport.nextCheck());

            // Unused import guard for optional fault demo
            fixture.enqueueFault(FixtureFault.rateLimit(1));
            fixture.clearFaults();
        }
    }
}
