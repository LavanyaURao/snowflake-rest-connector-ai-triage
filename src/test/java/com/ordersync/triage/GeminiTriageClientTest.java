package com.ordersync.triage;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class GeminiTriageClientTest {

    private HttpServer stubServer;

    @AfterEach
    void tearDown() {
        if (stubServer != null) {
            stubServer.stop(0);
        }
    }

    @Test
    void callsInteractionsRestEndpointAndParsesStructuredJsonStepsResponse() throws Exception {
        AtomicReference<String> capturedApiKey = new AtomicReference<>();
        AtomicReference<String> capturedRevision = new AtomicReference<>();
        AtomicReference<String> capturedBody = new AtomicReference<>();

        stubServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stubServer.createContext("/v1beta/interactions", exchange -> {
            capturedApiKey.set(exchange.getRequestHeaders().getFirst("x-goog-api-key"));
            capturedRevision.set(exchange.getRequestHeaders().getFirst("Api-Revision"));
            capturedBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));

            String responseJson = """
                    {
                      "id": "int_test_1",
                      "steps": [
                        {
                          "type": "model_output",
                          "content": [
                            {
                              "type": "text",
                              "text": "{\\"failure\\":\\"Orders API returned persistent HTTP 503 errors.\\",\\"evidence\\":[\\"runId=run-503 failed with HTTP_503 after 3 retries\\"],\\"nextCheck\\":\\"Check Orders API upstream status and replay once healthy.\\"}"
                            }
                          ]
                        }
                      ]
                    }
                    """;
            byte[] bytes = responseJson.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        stubServer.start();

        String url = "http://127.0.0.1:" + stubServer.getAddress().getPort() + "/v1beta/interactions";
        GeminiTriageClient client = new GeminiTriageClient(url, "fake-test-key", GeminiTriageClient.DEFAULT_MODEL, Duration.ofSeconds(3));

        TriageInput input = new TriageInput(
                "run-503", "FAILED", 2, 3, 4, 4, 0, 0, 350L, 0L,
                "EXTRACT_TRANSIENT", "HTTP_503", "Upstream 503 error", List.of()
        );

        TriageReport report = client.generateTriage(input);

        assertEquals("fake-test-key", capturedApiKey.get());
        assertEquals("2026-05-20", capturedRevision.get());
        assertTrue(capturedBody.get().contains("\"model\":\"" + GeminiTriageClient.DEFAULT_MODEL + "\""));
        assertTrue(capturedBody.get().contains("\"response_format\""));
        assertTrue(report.failure().contains("503"));
        assertEquals(1, report.evidence().size());
        assertEquals(TriageReport.SOURCE_GEMINI_AI, report.source());
    }

    @Test
    void surfacesTimedOutLlmUnavailableExceptionWhenEndpointExceedsTimeout() throws Exception {
        stubServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stubServer.createContext("/v1beta/interactions", exchange -> {
            try {
                Thread.sleep(400);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            byte[] bytes = "{}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        stubServer.start();

        String url = "http://127.0.0.1:" + stubServer.getAddress().getPort() + "/v1beta/interactions";
        GeminiTriageClient client = new GeminiTriageClient(url, "fake-test-key", GeminiTriageClient.DEFAULT_MODEL, Duration.ofMillis(100));

        TriageInput input = new TriageInput(
                "run-slow-llm", "FAILED", 1, 0, 0, 0, 0, 0, 50L, 0L,
                "EXTRACT_AUTH", "HTTP_401", "Unauthorized", List.of()
        );

        LlmUnavailableException ex = assertThrows(LlmUnavailableException.class, () -> client.generateTriage(input));
        assertTrue(ex.isTimedOut(), "Timeout must be flagged so fallbackReason distinguishes MODEL_TIMEOUT");
    }

    @Test
    void surfacesUnavailableExceptionOnGeminiHttp500() throws Exception {
        stubServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stubServer.createContext("/v1beta/interactions", exchange -> {
            byte[] bytes = "{\"error\":\"overloaded\"}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(503, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        stubServer.start();

        String url = "http://127.0.0.1:" + stubServer.getAddress().getPort() + "/v1beta/interactions";
        GeminiTriageClient client = new GeminiTriageClient(url, "fake-test-key", GeminiTriageClient.DEFAULT_MODEL, Duration.ofSeconds(2));

        TriageInput input = new TriageInput(
                "run-500-llm", "FAILED", 1, 0, 0, 0, 0, 0, 50L, 0L,
                "EXTRACT_AUTH", "HTTP_401", "Unauthorized", List.of()
        );

        LlmUnavailableException ex = assertThrows(LlmUnavailableException.class, () -> client.generateTriage(input));
        assertFalse(ex.isTimedOut());
        assertTrue(ex.getMessage().contains("HTTP 503"));
    }
}
