package com.ordersync.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ordersync.fixture.OrdersFixtureServer;
import com.ordersync.fixture.SyntheticOrderFactory;
import com.ordersync.http.OrdersHttpClient;
import com.ordersync.model.OrderRecord;
import com.ordersync.model.SyncResult;
import com.ordersync.parser.OrderParser;
import com.ordersync.sync.SyncCoordinator;
import com.ordersync.warehouse.JdbcWarehouseLoader;
import com.ordersync.warehouse.WarehouseLoadException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class RunStatusServerTest {

    private static final String USER = "ops_sync";
    private static final String PASS = "local_secret";

    private OrdersFixtureServer fixture;
    private JdbcWarehouseLoader warehouse;
    private RunStatusServer statusServer;
    private HttpClient http;
    private ObjectMapper mapper;

    @BeforeEach
    void setUp() throws Exception {
        List<OrderRecord> dataset = new ArrayList<>(SyntheticOrderFactory.sampleOrders(4));
        // Add 1 invalid row to verify rejected count shows up in GET /runs/{runId}
        dataset.add(new OrderRecord(
                "ORD-INVALID", "bad@example.com", "BAD_STATUS",
                new BigDecimal("10.00"), "USD", Instant.parse("2026-01-10T10:05:00Z"), 1
        ));

        fixture = new OrdersFixtureServer(0, USER, PASS, dataset);
        fixture.start();

        warehouse = JdbcWarehouseLoader.forH2InMemory("api_test_" + UUID.randomUUID().toString().replace("-", ""));
        statusServer = new RunStatusServer(0, warehouse);
        statusServer.start();

        http = HttpClient.newHttpClient();
        mapper = new ObjectMapper();
    }

    @AfterEach
    void tearDown() {
        if (statusServer != null) {
            statusServer.close();
        }
        if (fixture != null) {
            fixture.close();
        }
    }

    @Test
    void returnsRunSummaryJsonForValidRunId() throws Exception {
        OrdersHttpClient client = OrdersHttpClient.withDefaults(fixture.getBaseUrl(), USER, PASS);
        SyncCoordinator coordinator = new SyncCoordinator(client, new OrderParser(), warehouse, 2);

        SyncResult result = coordinator.runSync("run-valid-123");
        assertEquals(4, result.rowsAccepted());
        assertEquals(1, result.rowsRejected());

        HttpResponse<String> response = http.send(
                HttpRequest.newBuilder(URI.create(statusServer.getBaseUrl() + "/runs/run-valid-123")).GET().build(),
                HttpResponse.BodyHandlers.ofString()
        );

        assertEquals(200, response.statusCode());
        assertTrue(response.headers().firstValue("Content-Type").orElse("").contains("application/json"));

        JsonNode json = mapper.readTree(response.body());
        assertEquals("run-valid-123", json.get("runId").asText());
        assertEquals("SUCCEEDED", json.get("status").asText());
        assertEquals(3, json.get("pagesFetched").asInt());
        assertEquals(0, json.get("httpRetries").asInt());
        assertEquals(4, json.get("rowsAccepted").asInt());
        assertEquals(1, json.get("rowsRejected").asInt());
        assertTrue(json.get("extractDurationMs").asLong() >= 0);
        assertTrue(json.get("loadDurationMs").asLong() >= 0);
    }

    @Test
    void returns404ForUnknownRunId() throws Exception {
        HttpResponse<String> response = http.send(
                HttpRequest.newBuilder(URI.create(statusServer.getBaseUrl() + "/runs/no-such-run")).GET().build(),
                HttpResponse.BodyHandlers.ofString()
        );

        assertEquals(404, response.statusCode());
        JsonNode json = mapper.readTree(response.body());
        assertEquals("not_found", json.get("error").asText());
        assertTrue(json.get("message").asText().contains("no-such-run"));
    }

    @Test
    void rejectsNonGetRequestsAsReadOnly() throws Exception {
        HttpResponse<String> response = http.send(
                HttpRequest.newBuilder(URI.create(statusServer.getBaseUrl() + "/runs/run-1"))
                        .POST(HttpRequest.BodyPublishers.noBody())
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );

        assertEquals(405, response.statusCode());
    }

    @Test
    void servesReadOnlyOpsDashboardHtmlAtRoot() throws Exception {
        HttpResponse<String> response = http.send(
                HttpRequest.newBuilder(URI.create(statusServer.getBaseUrl() + "/")).GET().build(),
                HttpResponse.BodyHandlers.ofString()
        );

        assertEquals(200, response.statusCode());
        assertTrue(response.headers().firstValue("Content-Type").orElse("").contains("text/html"));
        assertTrue(response.body().contains("Orders Connector Ops"));
        assertTrue(response.body().contains("/runs"));

        HttpResponse<String> postRoot = http.send(
                HttpRequest.newBuilder(URI.create(statusServer.getBaseUrl() + "/"))
                        .POST(HttpRequest.BodyPublishers.noBody())
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(405, postRoot.statusCode());
    }

    @Test
    void endToEndPreCommitFailureAndReplayBothAppearInRunStatusEndpoint() throws Exception {
        OrdersHttpClient client = OrdersHttpClient.withDefaults(fixture.getBaseUrl(), USER, PASS);
        SyncCoordinator coordinator = new SyncCoordinator(client, new OrderParser(), warehouse, 2);

        // Initial run succeeds
        coordinator.runSync("run-e2e-1");
        assertEquals(4, warehouse.findAllFinalOrders().size());

        // Update ORD-00001 and simulate pre-commit failure
        fixture.upsertOrder(new OrderRecord(
                "ORD-00001", "customer001@example.com", "DELIVERED",
                new BigDecimal("22.49"), "USD", Instant.parse("2026-01-10T12:00:00Z"), 2
        ));
        warehouse.setBeforeCommitHook(() -> {
            throw new RuntimeException("Simulated DB timeout before commit");
        });

        assertThrows(WarehouseLoadException.class, () -> coordinator.runSync("run-e2e-crash"));

        // Verify FAILED summary is queryable via REST endpoint
        HttpResponse<String> failedResp = http.send(
                HttpRequest.newBuilder(URI.create(statusServer.getBaseUrl() + "/runs/run-e2e-crash")).GET().build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, failedResp.statusCode());
        JsonNode failedJson = mapper.readTree(failedResp.body());
        assertEquals("FAILED", failedJson.get("status").asText());
        assertEquals("WAREHOUSE_LOAD", failedJson.get("errorStage").asText());
        assertEquals("SQL_COMMIT_ERROR", failedJson.get("errorCode").asText());

        // Clear fault and replay -> succeeds because checkpoint did not advance on crash
        warehouse.setBeforeCommitHook(null);
        SyncResult replayed = coordinator.runSync("run-e2e-replay");
        assertEquals(1, replayed.rowsAccepted());
        assertEquals("DELIVERED", warehouse.findFinalOrder("ORD-00001").orElseThrow().status());
        assertEquals(4, warehouse.findAllFinalOrders().size(), "Zero duplicates after replay");

        HttpResponse<String> replayResp = http.send(
                HttpRequest.newBuilder(URI.create(statusServer.getBaseUrl() + "/runs/run-e2e-replay")).GET().build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, replayResp.statusCode());
        assertEquals("SUCCEEDED", mapper.readTree(replayResp.body()).get("status").asText());
    }
}
