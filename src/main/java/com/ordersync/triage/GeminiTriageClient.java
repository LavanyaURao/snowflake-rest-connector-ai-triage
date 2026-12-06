package com.ordersync.triage;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Calls the Gemini Interactions REST API using pure Java 17 HttpClient to generate
 * a structured JSON incident triage report from strictly masked run metadata.
 */
public class GeminiTriageClient implements LlmTriageClient {

    public static final String DEFAULT_ENDPOINT = "https://generativelanguage.googleapis.com/v1beta/interactions";
    public static final String DEFAULT_MODEL = "gemini-3.8-flash";
    private static final String API_REVISION = "2026-05-20";

    private static final String SYSTEM_INSTRUCTION = """
            You are an incident triage assistant for an e-commerce Orders REST -> Snowflake sync connector.
            Analyze ONLY the provided structured run metadata and masked validation examples.
            Never invent metrics, error codes, or root causes that are not supported by the input JSON.
            Never ask to override SQL validation or quarantine rules; warehouse decisions remain under SQL control.
            Return ONLY valid JSON matching the schema with:
            - failure: one concise sentence identifying the primary failure (or confirming no failure on a healthy run).
            - evidence: 1 to 4 concrete bullet strings citing exact runId, errorStage, errorCode, counts, timings, or rejection reasons from the input.
            - nextCheck: one concrete, actionable next operational check for the engineering team.
            """;

    private final HttpClient httpClient;
    private final ObjectMapper objectMapper;
    private final String endpointUrl;
    private final String apiKey;
    private final String model;
    private final Duration requestTimeout;

    public GeminiTriageClient(String endpointUrl, String apiKey, String model, Duration requestTimeout) {
        this.endpointUrl = Objects.requireNonNull(endpointUrl, "endpointUrl must not be null");
        this.apiKey = apiKey;
        this.model = (model == null || model.isBlank()) ? DEFAULT_MODEL : model.trim();
        this.requestTimeout = requestTimeout != null ? requestTimeout : Duration.ofSeconds(10);
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();
        this.objectMapper = new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    }

    /**
     * Creates a GeminiTriageClient from GEMINI_API_KEY and optional GEMINI_MODEL env vars.
     * Returns null if GEMINI_API_KEY is not configured (causing graceful rule-based fallback).
     */
    public static GeminiTriageClient fromEnvOrNull(Duration timeout) {
        String apiKey = System.getenv("GEMINI_API_KEY");
        if (apiKey == null || apiKey.isBlank()) {
            return null;
        }
        String model = System.getenv().getOrDefault("GEMINI_MODEL", DEFAULT_MODEL);
        return new GeminiTriageClient(DEFAULT_ENDPOINT, apiKey.trim(), model, timeout);
    }

    public static GeminiTriageClient fromEnvOrNull() {
        return fromEnvOrNull(Duration.ofSeconds(15));
    }

    @Override
    public TriageReport generateTriage(TriageInput input) {
        if (apiKey == null || apiKey.isBlank()) {
            throw new LlmUnavailableException("GEMINI_API_KEY is not configured", false);
        }

        try {
            String requestBody = buildRequestBody(input);
            HttpRequest request = HttpRequest.newBuilder(URI.create(endpointUrl))
                    .POST(HttpRequest.BodyPublishers.ofString(requestBody))
                    .timeout(requestTimeout)
                    .header("Content-Type", "application/json")
                    .header("x-goog-api-key", apiKey)
                    .header("Api-Revision", API_REVISION)
                    .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            int status = response.statusCode();
            if (status < 200 || status >= 300) {
                throw new LlmUnavailableException(
                        "Gemini API returned HTTP " + status + ": " + truncate(response.body(), 300),
                        false
                );
            }

            String outputJsonText = extractModelOutputText(response.body());
            return parseTriageReport(outputJsonText);
        } catch (HttpTimeoutException e) {
            throw new LlmUnavailableException("Gemini API request timed out after " + requestTimeout.toMillis() + " ms", true, e);
        } catch (IOException e) {
            throw new LlmUnavailableException("Gemini API network I/O failure: " + e.getMessage(), false, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new LlmUnavailableException("Gemini API call interrupted", false, e);
        }
    }

    private String buildRequestBody(TriageInput input) throws IOException {
        String inputJson = objectMapper.writeValueAsString(input);
        String prompt = "Triage the following connector run metadata JSON:\n" + inputJson;

        Map<String, Object> schema = Map.of(
                "type", "object",
                "properties", Map.of(
                        "failure", Map.of("type", "string"),
                        "evidence", Map.of(
                                "type", "array",
                                "items", Map.of("type", "string")
                        ),
                        "nextCheck", Map.of("type", "string")
                ),
                "required", List.of("failure", "evidence", "nextCheck")
        );

        Map<String, Object> responseFormat = new LinkedHashMap<>();
        responseFormat.put("type", "text");
        responseFormat.put("mime_type", "application/json");
        responseFormat.put("schema", schema);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model);
        body.put("system_instruction", SYSTEM_INSTRUCTION);
        body.put("input", prompt);
        body.put("response_format", responseFormat);

        return objectMapper.writeValueAsString(body);
    }

    /**
     * Extracts text output from the Interactions API JSON response.
     * Supports the current {@code steps[].content[].text} schema and falls back to {@code outputs[].text}.
     */
    String extractModelOutputText(String responseBody) throws IOException {
        JsonNode root = objectMapper.readTree(responseBody);

        // Current Interactions API schema: steps[...].content[...].text
        JsonNode steps = root.get("steps");
        if (steps != null && steps.isArray()) {
            StringBuilder sb = new StringBuilder();
            for (JsonNode step : steps) {
                JsonNode typeNode = step.get("type");
                if (typeNode != null && !"model_output".equals(typeNode.asText())) {
                    continue;
                }
                JsonNode content = step.get("content");
                if (content != null && content.isArray()) {
                    for (JsonNode part : content) {
                        if (part.has("text") && !part.get("text").isNull()) {
                            sb.append(part.get("text").asText());
                        }
                    }
                }
            }
            if (!sb.isEmpty()) {
                return stripMarkdownFences(sb.toString());
            }
        }

        // Legacy fallback: outputs[...].text
        JsonNode outputs = root.get("outputs");
        if (outputs != null && outputs.isArray()) {
            for (int i = outputs.size() - 1; i >= 0; i--) {
                JsonNode out = outputs.get(i);
                if (out.has("text") && !out.get("text").isNull()) {
                    return stripMarkdownFences(out.get("text").asText());
                }
            }
        }

        throw new LlmUnavailableException("Gemini response contained no model text output", false);
    }

    private TriageReport parseTriageReport(String jsonText) {
        try {
            JsonNode node = objectMapper.readTree(jsonText);
            String failure = node.has("failure") && !node.get("failure").isNull() ? node.get("failure").asText() : null;
            String nextCheck = node.has("nextCheck") && !node.get("nextCheck").isNull() ? node.get("nextCheck").asText() : null;
            List<String> evidence = new ArrayList<>();
            JsonNode evNode = node.get("evidence");
            if (evNode != null && evNode.isArray()) {
                for (JsonNode item : evNode) {
                    if (!item.isNull()) {
                        evidence.add(item.asText());
                    }
                }
            }
            return new TriageReport(failure, List.copyOf(evidence), nextCheck, TriageReport.SOURCE_GEMINI_AI, null);
        } catch (IOException e) {
            throw new LlmUnavailableException("Gemini output was not valid JSON: " + e.getMessage(), false, e);
        }
    }

    private static String stripMarkdownFences(String raw) {
        String trimmed = raw.trim();
        if (trimmed.startsWith("```")) {
            int firstNewline = trimmed.indexOf('\n');
            if (firstNewline > 0) {
                trimmed = trimmed.substring(firstNewline + 1);
            }
            if (trimmed.endsWith("```")) {
                trimmed = trimmed.substring(0, trimmed.length() - 3);
            }
        }
        return trimmed.trim();
    }

    private static String truncate(String s, int maxLen) {
        if (s == null || s.length() <= maxLen) {
            return s;
        }
        return s.substring(0, maxLen) + "...";
    }
}
