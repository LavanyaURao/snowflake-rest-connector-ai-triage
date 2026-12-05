package com.ordersync.http;

import com.ordersync.fixture.FixtureFault;
import com.ordersync.fixture.OrdersFixtureServer;
import com.ordersync.fixture.SyntheticOrderFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class OrdersHttpClientTest {

    private static final String USER = "ops_user";
    private static final String PASS = "super_secret_local";

    private OrdersFixtureServer fixture;

    @BeforeEach
    void setUp() throws IOException {
        fixture = new OrdersFixtureServer(0, USER, PASS, SyntheticOrderFactory.sampleOrders(4));
        fixture.start();
    }

    @AfterEach
    void tearDown() {
        if (fixture != null) {
            fixture.close();
        }
    }

    @Test
    void authenticatesAndFetchesPageOnHappyPath() {
        List<Duration> sleeps = new ArrayList<>();
        OrdersHttpClient client = newClient(USER, PASS, 3, Duration.ofSeconds(2), sleeps);

        HttpPageResponse response = client.fetchOrdersPage(1, 2, null);

        assertEquals(200, response.statusCode());
        assertEquals(0, response.retriesUsed());
        assertTrue(response.body().contains("ORD-00001"));
        assertTrue(sleeps.isEmpty());
        assertEquals(1, fixture.getTotalRequests());
    }

    @Test
    void badCredentialsFailImmediatelyWithoutRetrying() {
        List<Duration> sleeps = new ArrayList<>();
        OrdersHttpClient client = newClient(USER, "wrong_password", 3, Duration.ofSeconds(2), sleeps);

        AuthenticationException ex = assertThrows(
                AuthenticationException.class,
                () -> client.fetchOrdersPage(1, 2, null)
        );

        assertEquals(401, ex.getStatusCode());
        assertEquals(1, fixture.getTotalRequests(), "Auth failures must not be retried");
        assertTrue(sleeps.isEmpty(), "No backoff sleep should occur on auth failure");
    }

    @Test
    void respectsRetryAfterHeaderOnRateLimit() {
        fixture.enqueueFault(FixtureFault.rateLimit(3));
        List<Duration> sleeps = new ArrayList<>();
        OrdersHttpClient client = newClient(USER, PASS, 3, Duration.ofSeconds(2), sleeps);

        HttpPageResponse response = client.fetchOrdersPage(1, 2, null);

        assertEquals(200, response.statusCode());
        assertEquals(1, response.retriesUsed());
        assertEquals(List.of(Duration.ofSeconds(3)), sleeps, "Must honor server Retry-After seconds");
        assertEquals(2, fixture.getTotalRequests());
    }

    @Test
    void retriesTransientServerErrorsWithBoundedBackoffAndRecovers() {
        fixture.enqueueFault(FixtureFault.transientServerError(503));
        fixture.enqueueFault(FixtureFault.transientServerError(500));
        List<Duration> sleeps = new ArrayList<>();
        OrdersHttpClient client = newClient(USER, PASS, 3, Duration.ofSeconds(2), sleeps);

        HttpPageResponse response = client.fetchOrdersPage(1, 2, null);

        assertEquals(200, response.statusCode());
        assertEquals(2, response.retriesUsed());
        assertEquals(List.of(Duration.ofMillis(100), Duration.ofMillis(200)), sleeps);
        assertEquals(3, fixture.getTotalRequests());
    }

    @Test
    void throwsTransientApiExceptionWhenMaxRetriesExhausted() {
        fixture.enqueueFault(FixtureFault.transientServerError(503));
        fixture.enqueueFault(FixtureFault.transientServerError(503));
        fixture.enqueueFault(FixtureFault.transientServerError(503));
        List<Duration> sleeps = new ArrayList<>();
        OrdersHttpClient client = newClient(USER, PASS, 2, Duration.ofSeconds(2), sleeps);

        TransientApiException ex = assertThrows(
                TransientApiException.class,
                () -> client.fetchOrdersPage(1, 2, null)
        );

        assertEquals(503, ex.getLastStatusCode());
        assertEquals(3, ex.getAttempts(), "1 initial attempt + 2 retries = 3 total attempts");
        assertEquals(3, fixture.getTotalRequests());
    }

    @Test
    void retriesAfterRequestTimeoutAndRecovers() {
        fixture.enqueueFault(FixtureFault.slowResponse(350));
        List<Duration> sleeps = new ArrayList<>();
        OrdersHttpClient client = newClient(USER, PASS, 2, Duration.ofMillis(120), sleeps);

        HttpPageResponse response = client.fetchOrdersPage(1, 2, null);

        assertEquals(200, response.statusCode());
        assertEquals(1, response.retriesUsed());
        assertEquals(1, sleeps.size());
    }

    private OrdersHttpClient newClient(
            String user,
            String pass,
            int maxRetries,
            Duration requestTimeout,
            List<Duration> recordedSleeps
    ) {
        return new OrdersHttpClient(
                fixture.getBaseUrl(),
                user,
                pass,
                Duration.ofSeconds(2),
                requestTimeout,
                maxRetries,
                Duration.ofMillis(100),
                Duration.ofSeconds(2),
                recordedSleeps::add
        );
    }
}
