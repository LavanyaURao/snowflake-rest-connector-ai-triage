package com.ordersync.triage;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ordersync.api.RunStatusServer;
import com.ordersync.model.QuarantinedOrder;
import com.ordersync.model.RunSummary;
import com.ordersync.model.WatermarkCursor;
import com.ordersync.warehouse.JdbcWarehouseLoader;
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

class TriagePipelineTest {

    private final TriagePayloadBuilder payloadBuilder = new TriagePayloadBuilder();

    @Test
    void masksCustomerEmailsRedactsSecretsAndCapsValidationExamples() {
        Instant now = Instant.parse("2026-01-10T12:00:00Z");
        RunSummary summary = new RunSummary(
                "run-mask-test", RunSummary.STATUS_FAILED,
                1, 0, 10, 10, 0, 7, 50L, 12L,
                "EXTRACT_AUTH", "HTTP_401",
                "Auth failed for header Basic dXNlcjpzZWNyZXQ= password=my_secret_pw user alice.smith@example.com",
                null, now.minusSeconds(1), now
        );

        List<QuarantinedOrder> quarantined = new ArrayList<>();
        for (int i = 1; i <= 7; i++) {
            quarantined.add(new QuarantinedOrder(
                    "run-mask-test", "ORD-" + i, "customer" + i + "@secretdomain.com",
                    "BAD_STATUS", new BigDecimal("12.00"), "USD", now, 1, "INVALID_STATUS"
            ));
        }

        TriageInput input = payloadBuilder.build(summary, quarantined);

        // Must cap validation samples to 5
        assertEquals(5, input.maskedValidationExamples().size());
        // Must mask every customer email
        for (MaskedValidationExample ex : input.maskedValidationExamples()) {
            assertEquals("c***@secretdomain.com", ex.maskedCustomerEmail());
            assertFalse(PiiMasker.containsUnmaskedEmail(ex.maskedCustomerEmail()));
        }
        // Must redact Basic auth, password, and raw email in error message
        String sanitized = input.sanitizedErrorMessage();
        assertFalse(sanitized.contains("dXNlcjpzZWNyZXQ="));
        assertFalse(sanitized.contains("my_secret_pw"));
        assertFalse(sanitized.contains("alice.smith@example.com"));
        assertTrue(sanitized.contains("Basic [REDACTED]"));
        assertTrue(sanitized.contains("password=[REDACTED]"));
        assertTrue(sanitized.contains("a***@example.com"));
    }

    @Test
    void acceptsValidGroundedAiTriageReport() {
        RunSummary authFail = failedSummary("run-ai-ok", "EXTRACT_AUTH", "HTTP_401", 0, "HTTP 401 unauthorized");

        LlmTriageClient validStub = input -> new TriageReport(
                "Authentication failed against Orders API with HTTP 401.",
                List.of("runId=run-ai-ok failed with errorCode=HTTP_401 at stage=EXTRACT_AUTH", "httpRetries=0 (fail-fast)"),
                "Verify ORDERS_API_USER and ORDERS_API_PASSWORD environment variables and retry.",
                TriageReport.SOURCE_GEMINI_AI,
                null
        );

        IncidentTriageService service = IncidentTriageService.withDefaults(validStub);
        TriageReport report = service.triage(authFail, List.of());

        assertEquals(TriageReport.SOURCE_GEMINI_AI, report.source());
        assertNull(report.fallbackReason());
        assertTrue(report.failure().contains("401"));
    }

    @Test
    void rejectsHallucinatedDiagnosisThatContradictsMetadataAndFallsBackToRules() {
        // Real incident is HTTP 401 authentication failure with 0 retries
        RunSummary authFail = failedSummary("run-hallucination", "EXTRACT_AUTH", "HTTP_401", 0, "HTTP 401 invalid credentials");

        // Hallucinating model blames 429 rate limiting instead
        LlmTriageClient hallucinatingStub = input -> new TriageReport(
                "Orders API rate limit (429) exhausted all retries during pagination.",
                List.of("runId=run-hallucination hit 429 rate limits"),
                "Increase retry backoff and reduce request rate.",
                TriageReport.SOURCE_GEMINI_AI,
                null
        );

        IncidentTriageService service = IncidentTriageService.withDefaults(hallucinatingStub);
        TriageReport report = service.triage(authFail, List.of());

        assertEquals(TriageReport.SOURCE_RULE_BASED_FALLBACK, report.source());
        assertNotNull(report.fallbackReason());
        assertTrue(report.fallbackReason().startsWith("VALIDATION_FAILED:"));
        assertTrue(report.failure().contains("authentication") || report.failure().contains("HTTP_401"));
    }

    @Test
    void rejectsUngroundedAiReportWithoutRealEvidenceAndFallsBack() {
        RunSummary outage = failedSummary("run-ungrounded", "EXTRACT_TRANSIENT", "HTTP_503", 3, "HTTP 503 service unavailable");

        LlmTriageClient vagueStub = input -> new TriageReport(
                "Something went wrong during the sync pipeline.",
                List.of("The system seemed slow today"),
                "Try running it again later.",
                TriageReport.SOURCE_GEMINI_AI,
                null
        );

        IncidentTriageService service = IncidentTriageService.withDefaults(vagueStub);
        TriageReport report = service.triage(outage, List.of());

        assertEquals(TriageReport.SOURCE_RULE_BASED_FALLBACK, report.source());
        assertTrue(report.fallbackReason().contains("VALIDATION_FAILED"));
        assertTrue(report.failure().contains("HTTP_503"));
    }

    @Test
    void rejectsAiReportIfItLeaksUnmaskedEmailPii() {
        RunSummary summary = failedSummary("run-pii-leak", "PARSE", "MALFORMED_PAYLOAD", 0, "Invalid JSON");

        LlmTriageClient leakyStub = input -> new TriageReport(
                "JSON parse error occurred for customer jane.doe@example.com.",
                List.of("runId=run-pii-leak failed at stage=PARSE"),
                "Check raw JSON payload on page 1.",
                TriageReport.SOURCE_GEMINI_AI,
                null
        );

        IncidentTriageService service = IncidentTriageService.withDefaults(leakyStub);
        TriageReport report = service.triage(summary, List.of());

        assertEquals(TriageReport.SOURCE_RULE_BASED_FALLBACK, report.source());
        assertTrue(report.fallbackReason().contains("unmasked email PII"));
    }

    @Test
    void fallsBackToRuleBasedReportOnModelTimeout() {
        RunSummary whCrash = failedSummary("run-timeout-demo", "WAREHOUSE_LOAD", "SQL_COMMIT_ERROR", 0, "Connection reset before commit");

        LlmTriageClient timeoutStub = input -> {
            throw new LlmUnavailableException("Gemini API request timed out after 50 ms", true);
        };

        IncidentTriageService service = IncidentTriageService.withDefaults(timeoutStub);
        TriageReport report = service.triage(whCrash, List.of());

        assertEquals(TriageReport.SOURCE_RULE_BASED_FALLBACK, report.source());
        assertTrue(report.fallbackReason().startsWith("MODEL_TIMEOUT:"));
        assertTrue(report.failure().toLowerCase().contains("warehouse"));
        assertTrue(report.nextCheck().contains("Snowflake"));
    }

    @Test
    void runStatusEndpointReturnsValidatedTriageReportAlongsideRunSummary() throws Exception {
        JdbcWarehouseLoader warehouse = JdbcWarehouseLoader.forH2InMemory(
                "triage_api_" + UUID.randomUUID().toString().replace("-", ""));
        Instant now = Instant.parse("2026-01-10T12:00:00Z");
        RunSummary summary = new RunSummary(
                "run-rest-triage", RunSummary.STATUS_SUCCEEDED,
                2, 1, 5, 5, 4, 1, 80L, 20L,
                null, null, null,
                new WatermarkCursor(now, "ORD-00005"), now.minusSeconds(1), now
        );
        warehouse.saveRunSummary(summary);

        LlmTriageClient stubAi = input -> new TriageReport(
                "Sync succeeded with 1 invalid row quarantined by SQL rules.",
                List.of("runId=run-rest-triage rowsAccepted=4 rowsRejected=1 httpRetries=1"),
                "Inspect ORDERS_QUARANTINE for run-rest-triage.",
                TriageReport.SOURCE_GEMINI_AI,
                null
        );

        try (RunStatusServer server = new RunStatusServer(0, warehouse, warehouse, IncidentTriageService.withDefaults(stubAi))) {
            server.start();
            HttpResponse<String> resp = HttpClient.newHttpClient().send(
                    HttpRequest.newBuilder(URI.create(server.getBaseUrl() + "/runs/run-rest-triage")).GET().build(),
                    HttpResponse.BodyHandlers.ofString()
            );

            assertEquals(200, resp.statusCode());
            JsonNode json = new ObjectMapper().readTree(resp.body());
            assertEquals("run-rest-triage", json.get("runId").asText());
            assertEquals(4, json.get("rowsAccepted").asInt());
            assertEquals(1, json.get("rowsRejected").asInt());
            assertNotNull(json.get("triage"));
            assertEquals("GEMINI_AI", json.get("triage").get("source").asText());
            assertTrue(json.get("triage").get("failure").asText().contains("quarantined"));
            assertFalse(json.get("triage").get("evidence").isEmpty());
        }
    }

    private static RunSummary failedSummary(String runId, String stage, String code, int retries, String msg) {
        Instant now = Instant.parse("2026-01-10T12:00:00Z");
        return new RunSummary(
                runId, RunSummary.STATUS_FAILED,
                1, retries, 0, 0, 0, 0, 45L, 0L,
                stage, code, msg, null, now.minusSeconds(1), now
        );
    }
}
