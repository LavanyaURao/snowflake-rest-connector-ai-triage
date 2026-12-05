package com.ordersync.sync;

import com.ordersync.fixture.FixtureFault;
import com.ordersync.fixture.OrdersFixtureServer;
import com.ordersync.fixture.SyntheticOrderFactory;
import com.ordersync.http.AuthenticationException;
import com.ordersync.http.HttpPageResponse;
import com.ordersync.http.OrdersHttpClient;
import com.ordersync.http.OrdersTransport;
import com.ordersync.model.OrderRecord;
import com.ordersync.model.SyncResult;
import com.ordersync.parser.OrderParseException;
import com.ordersync.parser.OrderParser;
import com.ordersync.warehouse.InMemoryWarehouseLoader;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class SyncCoordinatorTest {

    private static final String USER = "ops_sync";
    private static final String PASS = "fixture_pass";

    private OrdersFixtureServer fixture;

    @BeforeEach
    void setUp() throws IOException {
        fixture = new OrdersFixtureServer(0, USER, PASS, SyntheticOrderFactory.sampleOrders(5));
        fixture.start();
    }

    @AfterEach
    void tearDown() {
        if (fixture != null) {
            fixture.close();
        }
    }

    @Test
    void paginatesAcrossMultiplePagesAndLoadsAllOrders() {
        OrdersHttpClient client = newNoOpSleepClient(USER, PASS);
        InMemoryWarehouseLoader loader = new InMemoryWarehouseLoader();
        SyncCoordinator coordinator = new SyncCoordinator(client, new OrderParser(), loader, 2);

        SyncResult result = coordinator.runSync("run-multi-page");

        assertEquals(3, result.pagesFetched(), "5 orders at pageSize=2 should span 3 pages");
        assertEquals(0, result.httpRetries());
        assertEquals(5, result.rawRecordsFetched());
        assertEquals(5, result.deduplicatedRecords());
        assertEquals(5, result.rowsAccepted());
        assertEquals(0, result.rowsRejected());
        assertEquals(5, loader.getFinalOrders().size());
        assertNotNull(result.lastCursor());
        assertEquals("ORD-00005", result.lastCursor().orderId());
    }

    @Test
    void handlesEmptyPageGracefully() {
        fixture.setOrders(List.of());
        OrdersHttpClient client = newNoOpSleepClient(USER, PASS);
        InMemoryWarehouseLoader loader = new InMemoryWarehouseLoader();
        SyncCoordinator coordinator = new SyncCoordinator(client, new OrderParser(), loader, 5);

        SyncResult result = coordinator.runSync("run-empty");

        assertEquals(1, result.pagesFetched());
        assertEquals(0, result.rawRecordsFetched());
        assertEquals(0, result.rowsAccepted());
        assertTrue(loader.getFinalOrders().isEmpty());
        assertNull(result.lastCursor());
    }

    @Test
    void recoversAfterTransientErrorMidPaginationWithoutLoadingSameOrderTwice() {
        // Inject a transient 503 on page 2 and a 429 rate limit on page 3
        fixture.enqueueFaultForPage(2, FixtureFault.transientServerError(503));
        fixture.enqueueFaultForPage(3, FixtureFault.rateLimit(2));

        OrdersHttpClient client = newNoOpSleepClient(USER, PASS);
        InMemoryWarehouseLoader loader = new InMemoryWarehouseLoader();
        SyncCoordinator coordinator = new SyncCoordinator(client, new OrderParser(), loader, 2);

        SyncResult result = coordinator.runSync("run-transient-recovery");

        assertEquals(3, result.pagesFetched());
        assertEquals(2, result.httpRetries(), "1 retry for 503 on page 2 + 1 retry for 429 on page 3");
        assertEquals(5, result.deduplicatedRecords());
        assertEquals(5, result.rowsAccepted());
        assertEquals(5, loader.getFinalOrders().size(), "Each order must be loaded exactly once");
        assertEquals(1, loader.getTotalLoadCalls());
        assertEquals(2, fixture.getPageRequestCount(2), "Page 2 failed once then succeeded on retry");
        assertEquals(2, fixture.getPageRequestCount(3), "Page 3 rate-limited once then succeeded on retry");
    }

    @Test
    void deduplicatesDuplicateOrderAcrossPagesKeepingLatestVersion() {
        // Simulate an order being updated mid-pagination so ORD-00002 appears on both page 1 (v1) and page 2 (v2)
        OrdersTransport overlappingTransport = (page, pageSize, cursor) -> {
            if (page == 1) {
                return new HttpPageResponse(200, """
                        {
                          "orders": [
                            {
                              "orderId": "ORD-00001",
                              "customerEmail": "a@example.com",
                              "status": "PAID",
                              "amount": 25.00,
                              "currency": "USD",
                              "updatedAt": "2026-01-10T10:01:00Z",
                              "version": 1
                            },
                            {
                              "orderId": "ORD-00002",
                              "customerEmail": "b@example.com",
                              "status": "PENDING",
                              "amount": 40.00,
                              "currency": "USD",
                              "updatedAt": "2026-01-10T10:02:00Z",
                              "version": 1
                            }
                          ],
                          "page": 1,
                          "pageSize": 2,
                          "nextPage": 2,
                          "hasMore": true
                        }
                        """, 0, 5);
            }
            return new HttpPageResponse(200, """
                    {
                      "orders": [
                        {
                          "orderId": "ORD-00002",
                          "customerEmail": "b@example.com",
                          "status": "SHIPPED",
                          "amount": 40.00,
                          "currency": "USD",
                          "updatedAt": "2026-01-10T10:05:00Z",
                          "version": 2
                        }
                      ],
                      "page": 2,
                      "pageSize": 2,
                      "nextPage": null,
                      "hasMore": false
                    }
                    """, 0, 4);
        };

        InMemoryWarehouseLoader loader = new InMemoryWarehouseLoader();
        SyncCoordinator coordinator = new SyncCoordinator(overlappingTransport, new OrderParser(), loader, 2);

        SyncResult result = coordinator.runSync("run-dedup");

        assertEquals(2, result.pagesFetched());
        assertEquals(3, result.rawRecordsFetched());
        assertEquals(2, result.deduplicatedRecords(), "Duplicate ORD-00002 must be collapsed before load");
        assertEquals(2, loader.getFinalOrders().size());
        OrderRecord deduped = loader.getFinalOrders().get("ORD-00002");
        assertEquals("SHIPPED", deduped.status());
        assertEquals(2, deduped.version());
    }

    @Test
    void surfacesMalformedJsonWithoutLoadingWarehouse() {
        fixture.enqueueFaultForPage(2, FixtureFault.malformedJson());
        OrdersHttpClient client = newNoOpSleepClient(USER, PASS);
        InMemoryWarehouseLoader loader = new InMemoryWarehouseLoader();
        SyncCoordinator coordinator = new SyncCoordinator(client, new OrderParser(), loader, 2);

        assertThrows(OrderParseException.class, () -> coordinator.runSync("run-malformed-json"));
        assertEquals(0, loader.getTotalLoadCalls(), "Warehouse must not be loaded when extraction fails");
        assertTrue(loader.readCheckpoint().isEmpty());
    }

    @Test
    void surfacesMalformedRecordWithoutLoadingWarehouse() {
        fixture.enqueueFaultForPage(1, FixtureFault.malformedRecord());
        OrdersHttpClient client = newNoOpSleepClient(USER, PASS);
        InMemoryWarehouseLoader loader = new InMemoryWarehouseLoader();
        SyncCoordinator coordinator = new SyncCoordinator(client, new OrderParser(), loader, 2);

        assertThrows(OrderParseException.class, () -> coordinator.runSync("run-malformed-record"));
        assertEquals(0, loader.getTotalLoadCalls());
    }

    @Test
    void surfacesAuthenticationFailureImmediatelyWithoutTouchingWarehouse() {
        OrdersHttpClient badClient = newNoOpSleepClient(USER, "invalid_pass");
        InMemoryWarehouseLoader loader = new InMemoryWarehouseLoader();
        SyncCoordinator coordinator = new SyncCoordinator(badClient, new OrderParser(), loader, 2);

        assertThrows(AuthenticationException.class, () -> coordinator.runSync("run-bad-auth"));
        assertEquals(1, fixture.getTotalRequests());
        assertEquals(0, loader.getTotalLoadCalls());
    }

    private OrdersHttpClient newNoOpSleepClient(String user, String pass) {
        return new OrdersHttpClient(
                fixture.getBaseUrl(),
                user,
                pass,
                Duration.ofSeconds(2),
                Duration.ofSeconds(2),
                3,
                Duration.ofMillis(10),
                Duration.ofMillis(100),
                delay -> {
                    // Instant sleeper for fast, deterministic tests
                }
        );
    }
}
