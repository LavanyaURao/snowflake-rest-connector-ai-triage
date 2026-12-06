package com.ordersync.api;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.ordersync.model.QuarantinedOrder;
import com.ordersync.model.RunSummary;
import com.ordersync.triage.IncidentTriageService;
import com.ordersync.triage.TriageReport;
import com.ordersync.warehouse.QuarantineReader;
import com.ordersync.warehouse.RunSummaryStore;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Lightweight read-only REST server exposing sync run summaries and validated incident triage reports as JSON.
 *
 * Supported routes:
 * - GET /runs/{runId} -> 200 OK with RunSummary + TriageReport JSON, or 404 Not Found if unknown
 * - GET /runs         -> 200 OK with list of recent run summaries
 */
public class RunStatusServer implements AutoCloseable {

    /**
     * Wire format combining all RunSummary fields at the top level alongside the validated triage report.
     */
    public record RunStatusResponse(
            @JsonUnwrapped RunSummary summary,
            TriageReport triage
    ) {
    }

    private final HttpServer server;
    private final ExecutorService executor;
    private final RunSummaryStore runSummaryStore;
    private final QuarantineReader quarantineReader;
    private final IncidentTriageService triageService;
    private final ObjectMapper objectMapper;

    public RunStatusServer(int port, RunSummaryStore runSummaryStore) throws IOException {
        this(
                port,
                runSummaryStore,
                runSummaryStore instanceof QuarantineReader qr ? qr : runId -> List.of(),
                IncidentTriageService.withDefaults(null)
        );
    }

    public RunStatusServer(
            int port,
            RunSummaryStore runSummaryStore,
            QuarantineReader quarantineReader,
            IncidentTriageService triageService
    ) throws IOException {
        this.runSummaryStore = Objects.requireNonNull(runSummaryStore, "runSummaryStore must not be null");
        this.quarantineReader = quarantineReader != null ? quarantineReader : runId -> List.of();
        this.triageService = triageService;
        this.objectMapper = new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                .enable(SerializationFeature.INDENT_OUTPUT);

        this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        this.server.createContext("/runs", this::handleRunsRequest);
        this.executor = Executors.newCachedThreadPool();
        this.server.setExecutor(this.executor);
    }

    public void start() {
        server.start();
    }

    public String getBaseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    public int getPort() {
        return server.getAddress().getPort();
    }

    private void handleRunsRequest(HttpExchange exchange) throws IOException {
        try {
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendJson(exchange, 405, objectMapper.writeValueAsString(Map.of(
                        "error", "method_not_allowed",
                        "message", "Read-only endpoint: only GET is supported"
                )));
                return;
            }

            String rawPath = exchange.getRequestURI().getRawPath();
            if ("/runs".equals(rawPath) || "/runs/".equals(rawPath)) {
                List<RunSummary> recent = runSummaryStore.listRecentRuns(20);
                sendJson(exchange, 200, objectMapper.writeValueAsString(Map.of("runs", recent)));
                return;
            }

            if (!rawPath.startsWith("/runs/")) {
                sendJson(exchange, 404, objectMapper.writeValueAsString(Map.of(
                        "error", "not_found",
                        "message", "Endpoint not found"
                )));
                return;
            }

            String remainder = rawPath.substring("/runs/".length());
            if (remainder.isBlank() || remainder.contains("/")) {
                sendJson(exchange, 404, objectMapper.writeValueAsString(Map.of(
                        "error", "not_found",
                        "message", "Invalid run path: " + rawPath
                )));
                return;
            }

            String runId = URLDecoder.decode(remainder, StandardCharsets.UTF_8);
            Optional<RunSummary> summaryOpt = runSummaryStore.findRunSummary(runId);
            if (summaryOpt.isEmpty()) {
                sendJson(exchange, 404, objectMapper.writeValueAsString(Map.of(
                        "error", "not_found",
                        "message", "Run not found: " + runId
                )));
                return;
            }

            RunSummary summary = summaryOpt.get();
            if (triageService == null) {
                sendJson(exchange, 200, objectMapper.writeValueAsString(summary));
                return;
            }

            List<QuarantinedOrder> quarantined = summary.rowsRejected() > 0
                    ? quarantineReader.findQuarantinedOrders(runId)
                    : List.of();
            TriageReport triage = triageService.triage(summary, quarantined);
            sendJson(exchange, 200, objectMapper.writeValueAsString(new RunStatusResponse(summary, triage)));
        } catch (Exception e) {
            sendJson(exchange, 500, "{\"error\":\"internal_error\",\"message\":\"Failed to read run summary\"}");
        }
    }

    private static void sendJson(HttpExchange exchange, int statusCode, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(statusCode, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    @Override
    public void close() {
        server.stop(0);
        executor.shutdownNow();
    }
}
