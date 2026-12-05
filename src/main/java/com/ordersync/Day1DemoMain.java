package com.ordersync;

import com.ordersync.fixture.FixtureFault;
import com.ordersync.fixture.OrdersFixtureServer;
import com.ordersync.fixture.SyntheticOrderFactory;
import com.ordersync.http.AuthenticationException;
import com.ordersync.http.OrdersHttpClient;
import com.ordersync.model.SyncResult;
import com.ordersync.parser.OrderParser;
import com.ordersync.sync.SyncCoordinator;
import com.ordersync.warehouse.InMemoryWarehouseLoader;

import java.time.Duration;

/**
 * Interactive Day 1 runnable demo showcasing:
 * 1) Authenticated multi-page happy-path sync
 * 2) Immediate fail-fast on bad credentials (HTTP 401, 0 retries)
 * 3) Automatic recovery from transient HTTP 503 + HTTP 429 Retry-After without duplicate loads
 */
public class Day1DemoMain {

    public static void main(String[] args) throws Exception {
        String user = System.getenv().getOrDefault("ORDERS_API_USER", "ops_sync");
        String password = System.getenv().getOrDefault("ORDERS_API_PASSWORD", "local_dev_secret");

        try (OrdersFixtureServer fixture = new OrdersFixtureServer(
                0, user, password, SyntheticOrderFactory.sampleOrders(5))) {
            fixture.start();
            System.out.println("=== Local Orders Fixture started at " + fixture.getBaseUrl() + " ===");

            OrderParser parser = new OrderParser();
            InMemoryWarehouseLoader loader = new InMemoryWarehouseLoader();

            // 1. Happy path multi-page sync
            OrdersHttpClient client = new OrdersHttpClient(
                    fixture.getBaseUrl(), user, password,
                    Duration.ofSeconds(2), Duration.ofSeconds(2),
                    3, Duration.ofMillis(100), Duration.ofSeconds(2),
                    delay -> System.out.println("  [Backoff] Sleeping " + delay.toMillis() + " ms before retry...")
            );
            SyncCoordinator coordinator = new SyncCoordinator(client, parser, loader, 2);

            System.out.println("\n[1] Running authenticated multi-page sync (5 orders, pageSize=2)...");
            SyncResult happy = coordinator.runSync("demo-run-001");
            System.out.printf("    Result: pages=%d, retries=%d, loaded=%d, cursor=%s%n",
                    happy.pagesFetched(), happy.httpRetries(), happy.rowsAccepted(), happy.lastCursor());

            // 2. Bad credential immediate failure
            System.out.println("\n[2] Testing bad credentials (must fail fast with 0 retries)...");
            int requestsBefore = fixture.getTotalRequests();
            OrdersHttpClient badAuthClient = OrdersHttpClient.withDefaults(fixture.getBaseUrl(), user, "wrong_pass");
            try {
                new SyncCoordinator(badAuthClient, parser, loader, 2).runSync("demo-run-bad-auth");
            } catch (AuthenticationException ex) {
                int attempts = fixture.getTotalRequests() - requestsBefore;
                System.out.printf("    Caught %s (HTTP %d) after %d request(s) -> 0 retries!%n",
                        ex.getClass().getSimpleName(), ex.getStatusCode(), attempts);
            }

            // 3. Transient 503 + 429 rate-limit recovery without duplicates
            System.out.println("\n[3] Injecting HTTP 503 on page 2 and HTTP 429 (Retry-After: 1s) on page 3...");
            InMemoryWarehouseLoader recoveryLoader = new InMemoryWarehouseLoader();
            fixture.enqueueFaultForPage(2, FixtureFault.transientServerError(503));
            fixture.enqueueFaultForPage(3, FixtureFault.rateLimit(1));

            SyncResult recovered = new SyncCoordinator(client, parser, recoveryLoader, 2)
                    .runSync("demo-run-recovery");
            System.out.printf("    Recovered! pages=%d, retries=%d, uniqueOrdersInWarehouse=%d%n",
                    recovered.pagesFetched(), recovered.httpRetries(), recoveryLoader.getFinalOrders().size());
        }
    }
}
