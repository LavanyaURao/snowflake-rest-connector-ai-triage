package com.ordersync.http;

import com.ordersync.model.WatermarkCursor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Objects;
import java.util.Optional;

/**
 * Java HttpClient-based transport for the Orders REST API.
 * Handles HTTP Basic authentication, connect/request timeouts, bounded retries for transient errors,
 * Retry-After compliance for 429 rate limits, and immediate surfacing of 401/403 auth failures.
 */
public class OrdersHttpClient implements OrdersTransport {

    private static final Logger log = LoggerFactory.getLogger(OrdersHttpClient.class);
 
    private final HttpClient httpClient;
    private final String baseUrl;
    private final String basicAuthHeader;
    private final Duration requestTimeout;
    private final int maxRetries;
    private final Duration initialBackoff;
    private final Duration maxBackoff;
    private final Sleeper sleeper;

    public OrdersHttpClient(
            String baseUrl,
            String username,
            String password,
            Duration connectTimeout,
            Duration requestTimeout,
            int maxRetries,
            Duration initialBackoff,
            Duration maxBackoff,
            Sleeper sleeper
    ) {
        Objects.requireNonNull(baseUrl, "baseUrl must not be null");
        Objects.requireNonNull(username, "username must not be null");
        Objects.requireNonNull(password, "password must not be null");
        if (maxRetries < 0) {
            throw new IllegalArgumentException("maxRetries must be >= 0");
        }

        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        String token = Base64.getEncoder()
                .encodeToString((username + ":" + password).getBytes(StandardCharsets.UTF_8));
        this.basicAuthHeader = "Basic " + token;
        this.requestTimeout = requestTimeout;
        this.maxRetries = maxRetries;
        this.initialBackoff = initialBackoff;
        this.maxBackoff = maxBackoff;
        this.sleeper = sleeper != null ? sleeper : Sleeper.system();
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(connectTimeout)
                .build();
    }

    public static OrdersHttpClient withDefaults(String baseUrl, String username, String password) {
        return new OrdersHttpClient(
                baseUrl,
                username,
                password,
                Duration.ofSeconds(5),
                Duration.ofSeconds(10),
                3,
                Duration.ofMillis(200),
                Duration.ofSeconds(5),
                Sleeper.system()
        );
    }

    public static OrdersHttpClient fromEnv() {
        String baseUrl = requireEnv("ORDERS_API_BASE_URL");
        String user = requireEnv("ORDERS_API_USER");
        String password = requireEnv("ORDERS_API_PASSWORD");
        return withDefaults(baseUrl, user, password);
    }

    private static String requireEnv(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("Required environment variable is missing: " + name);
        }
        return value;
    }

    @Override
    public HttpPageResponse fetchOrdersPage(int page, int pageSize, WatermarkCursor cursor) {
        URI uri = buildUri(page, pageSize, cursor);
        HttpRequest request = HttpRequest.newBuilder(uri)
                .GET()
                .timeout(requestTimeout)
                .header("Authorization", basicAuthHeader)
                .header("Accept", "application/json")
                .build();

        long startNanos = System.nanoTime();
        int retriesUsed = 0;

        for (int attempt = 0; attempt <= maxRetries; attempt++) {
            try {
                HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
                int status = response.statusCode();

                if (status >= 200 && status < 300) {
                    long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;
                    return new HttpPageResponse(status, response.body(), retriesUsed, elapsedMs);
                }

                if (status == 401 || status == 403) {
                    throw new AuthenticationException(
                            status,
                            "Authentication failed with HTTP " + status + " for " + uri.getPath()
                    );
                }

                if (status == 429) {
                    if (attempt == maxRetries) {
                        throw new TransientApiException(
                                "Rate limit (HTTP 429) persisted after " + (attempt + 1) + " attempts",
                                status,
                                attempt + 1
                        );
                    }
                    Duration delay = parseRetryAfter(response).orElse(computeBackoff(attempt));
                    log.warn("HTTP 429 rate limited on page {}; sleeping {} ms before retry {}/{}",
                            page, delay.toMillis(), attempt + 1, maxRetries);
                    sleepOrAbort(delay);
                    retriesUsed++;
                    continue;
                }

                if (status >= 500 && status < 600) {
                    if (attempt == maxRetries) {
                        throw new TransientApiException(
                                "Transient server error HTTP " + status + " persisted after " + (attempt + 1) + " attempts",
                                status,
                                attempt + 1
                        );
                    }
                    Duration delay = computeBackoff(attempt);
                    log.warn("HTTP {} transient error on page {}; sleeping {} ms before retry {}/{}",
                            status, page, delay.toMillis(), attempt + 1, maxRetries);
                    sleepOrAbort(delay);
                    retriesUsed++;
                    continue;
                }

                throw new ApiClientException(status, "Unexpected HTTP " + status + " response: " + response.body());

            } catch (HttpTimeoutException e) {
                if (attempt == maxRetries) {
                    throw new TransientApiException(
                            "Request timed out after " + (attempt + 1) + " attempts",
                            0,
                            attempt + 1,
                            e
                    );
                }
                Duration delay = computeBackoff(attempt);
                log.warn("Request timeout on page {}; sleeping {} ms before retry {}/{}",
                        page, delay.toMillis(), attempt + 1, maxRetries);
                sleepOrAbort(delay);
                retriesUsed++;
            } catch (IOException e) {
                if (attempt == maxRetries) {
                    throw new TransientApiException(
                            "Network I/O error persisted after " + (attempt + 1) + " attempts: " + e.getMessage(),
                            0,
                            attempt + 1,
                            e
                    );
                }
                Duration delay = computeBackoff(attempt);
                log.warn("Network I/O error on page {} ({}); sleeping {} ms before retry {}/{}",
                        page, e.getMessage(), delay.toMillis(), attempt + 1, maxRetries);
                sleepOrAbort(delay);
                retriesUsed++;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new TransientApiException("HTTP request interrupted", 0, attempt + 1, e);
            }
        }

        throw new TransientApiException("Exhausted retries fetching page " + page, 0, maxRetries + 1);
    }

    private URI buildUri(int page, int pageSize, WatermarkCursor cursor) {
        StringBuilder sb = new StringBuilder(baseUrl)
                .append("/api/v1/orders?page=").append(page)
                .append("&pageSize=").append(pageSize);

        if (cursor != null) {
            sb.append("&updatedSince=").append(URLEncoder.encode(cursor.updatedAt().toString(), StandardCharsets.UTF_8));
            sb.append("&afterOrderId=").append(URLEncoder.encode(cursor.orderId(), StandardCharsets.UTF_8));
        }
        return URI.create(sb.toString());
    }

    private Optional<Duration> parseRetryAfter(HttpResponse<?> response) {
        Optional<String> header = response.headers().firstValue("Retry-After");
        if (header.isEmpty()) {
            return Optional.empty();
        }
        String raw = header.get().trim();
        try {
            long seconds = Long.parseLong(raw);
            return Optional.of(Duration.ofSeconds(Math.max(0L, seconds)));
        } catch (NumberFormatException ignored) {
            return Optional.empty();
        }
    }

    private Duration computeBackoff(int attempt) {
        long multiplier = 1L << Math.min(attempt, 10);
        long delayMs = initialBackoff.toMillis() * multiplier;
        return Duration.ofMillis(Math.min(delayMs, maxBackoff.toMillis()));
    }

    private void sleepOrAbort(Duration delay) {
        try {
            sleeper.sleep(delay);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new TransientApiException("Interrupted while waiting for retry backoff", 0, 0, e);
        }
    }
}
