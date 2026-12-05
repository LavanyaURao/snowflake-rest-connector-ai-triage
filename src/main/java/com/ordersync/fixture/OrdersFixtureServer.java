package com.ordersync.fixture;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.ordersync.model.OrderRecord;
import com.ordersync.model.OrdersPage;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Lightweight local HTTP fixture server simulating a paginated e-commerce Orders API
 * protected by HTTP Basic Authentication, with programmable fault injection.
 */
public class OrdersFixtureServer implements AutoCloseable {

    private static final Comparator<OrderRecord> STABLE_ORDER = Comparator
            .comparing(OrderRecord::updatedAt, Comparator.nullsLast(Comparator.naturalOrder()))
            .thenComparing(OrderRecord::orderId, Comparator.nullsLast(Comparator.naturalOrder()));

    private final HttpServer server;
    private final ExecutorService executor;
    private final String expectedUsername;
    private final String expectedPassword;
    private final ObjectMapper objectMapper;
    private final List<OrderRecord> dataset = new ArrayList<>();

    private final Queue<FixtureFault> globalFaultQueue = new ConcurrentLinkedQueue<>();
    private final Map<Integer, Queue<FixtureFault>> pageFaultQueues = new ConcurrentHashMap<>();

    private final AtomicInteger totalRequests = new AtomicInteger(0);
    private final Map<Integer, AtomicInteger> pageRequestCounts = new ConcurrentHashMap<>();

    public OrdersFixtureServer(int port, String expectedUsername, String expectedPassword, List<OrderRecord> initialOrders)
            throws IOException {
        this.expectedUsername = expectedUsername;
        this.expectedPassword = expectedPassword;
        this.objectMapper = new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        setOrders(initialOrders);

        this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        this.server.createContext("/api/v1/orders", this::handleOrdersRequest);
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

    public synchronized void setOrders(List<OrderRecord> orders) {
        dataset.clear();
        if (orders != null) {
            dataset.addAll(orders);
            dataset.sort(STABLE_ORDER);
        }
    }

    public synchronized void upsertOrder(OrderRecord order) {
        dataset.removeIf(existing -> existing.orderId() != null && existing.orderId().equals(order.orderId()));
        dataset.add(order);
        dataset.sort(STABLE_ORDER);
    }

    public void enqueueFault(FixtureFault fault) {
        globalFaultQueue.add(fault);
    }

    public void enqueueFaultForPage(int page, FixtureFault fault) {
        pageFaultQueues.computeIfAbsent(page, k -> new ConcurrentLinkedQueue<>()).add(fault);
    }

    public void clearFaults() {
        globalFaultQueue.clear();
        pageFaultQueues.clear();
    }

    public int getTotalRequests() {
        return totalRequests.get();
    }

    public int getPageRequestCount(int page) {
        AtomicInteger counter = pageRequestCounts.get(page);
        return counter == null ? 0 : counter.get();
    }

    public void resetCounters() {
        totalRequests.set(0);
        pageRequestCounts.clear();
    }

    private void handleOrdersRequest(HttpExchange exchange) throws IOException {
        totalRequests.incrementAndGet();
        try {
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendJson(exchange, 405, "{\"error\":\"method_not_allowed\"}");
                return;
            }

            if (!isAuthorized(exchange)) {
                exchange.getResponseHeaders().add("WWW-Authenticate", "Basic realm=\"OrdersFixture\"");
                sendJson(exchange, 401, "{\"error\":\"unauthorized\",\"message\":\"Invalid or missing Basic credentials\"}");
                return;
            }

            Map<String, String> params = parseQueryParams(exchange.getRequestURI().getRawQuery());
            int page = parseIntOrDefault(params.get("page"), 1);
            int pageSize = parseIntOrDefault(params.get("pageSize"), 10);
            if (page < 1 || pageSize < 1) {
                sendJson(exchange, 400, "{\"error\":\"bad_request\",\"message\":\"page and pageSize must be >= 1\"}");
                return;
            }

            pageRequestCounts.computeIfAbsent(page, k -> new AtomicInteger()).incrementAndGet();

            FixtureFault fault = nextFault(page);
            if (fault != null && applyFault(exchange, fault)) {
                return;
            }

            Instant updatedSince = params.containsKey("updatedSince") && !params.get("updatedSince").isBlank()
                    ? Instant.parse(params.get("updatedSince"))
                    : null;
            String afterOrderId = params.get("afterOrderId");

            List<OrderRecord> filtered = filterOrders(updatedSince, afterOrderId);
            int fromIndex = (page - 1) * pageSize;
            List<OrderRecord> slice;
            boolean hasMore;
            if (fromIndex >= filtered.size()) {
                slice = List.of();
                hasMore = false;
            } else {
                int toIndex = Math.min(fromIndex + pageSize, filtered.size());
                slice = List.copyOf(filtered.subList(fromIndex, toIndex));
                hasMore = toIndex < filtered.size();
            }

            Integer nextPage = hasMore ? page + 1 : null;
            OrdersPage responsePage = new OrdersPage(slice, page, pageSize, nextPage, hasMore);
            sendJson(exchange, 200, objectMapper.writeValueAsString(responsePage));
        } catch (Exception e) {
            sendJson(exchange, 500, "{\"error\":\"internal_error\",\"message\":\"" + e.getMessage() + "\"}");
        }
    }

    private FixtureFault nextFault(int page) {
        FixtureFault global = globalFaultQueue.poll();
        if (global != null) {
            return global;
        }
        Queue<FixtureFault> pageQueue = pageFaultQueues.get(page);
        return pageQueue == null ? null : pageQueue.poll();
    }

    private boolean applyFault(HttpExchange exchange, FixtureFault fault) throws IOException {
        switch (fault.type()) {
            case RATE_LIMIT -> {
                exchange.getResponseHeaders().add("Retry-After", String.valueOf(fault.retryAfterSeconds()));
                sendJson(exchange, fault.statusCode(), fault.customBody());
                return true;
            }
            case TRANSIENT_SERVER_ERROR, MALFORMED_JSON, MALFORMED_RECORD -> {
                sendJson(exchange, fault.statusCode(), fault.customBody());
                return true;
            }
            case SLOW_RESPONSE -> {
                try {
                    Thread.sleep(fault.delayMs());
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
                return false;
            }
        }
        return false;
    }

    private synchronized List<OrderRecord> filterOrders(Instant updatedSince, String afterOrderId) {
        if (updatedSince == null) {
            return new ArrayList<>(dataset);
        }
        List<OrderRecord> result = new ArrayList<>();
        for (OrderRecord order : dataset) {
            if (order.updatedAt() == null) {
                continue;
            }
            int cmp = order.updatedAt().compareTo(updatedSince);
            if (cmp > 0) {
                result.add(order);
            } else if (cmp == 0 && afterOrderId != null && !afterOrderId.isBlank()
                    && order.orderId() != null && order.orderId().compareTo(afterOrderId) > 0) {
                result.add(order);
            } else if (cmp == 0 && (afterOrderId == null || afterOrderId.isBlank())) {
                result.add(order);
            }
        }
        return result;
    }

    private boolean isAuthorized(HttpExchange exchange) {
        String authHeader = exchange.getRequestHeaders().getFirst("Authorization");
        if (authHeader == null || !authHeader.startsWith("Basic ")) {
            return false;
        }
        try {
            String encoded = authHeader.substring("Basic ".length()).trim();
            String decoded = new String(Base64.getDecoder().decode(encoded), StandardCharsets.UTF_8);
            int colonIndex = decoded.indexOf(':');
            if (colonIndex < 0) {
                return false;
            }
            String user = decoded.substring(0, colonIndex);
            String pass = decoded.substring(colonIndex + 1);
            return expectedUsername.equals(user) && expectedPassword.equals(pass);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static Map<String, String> parseQueryParams(String rawQuery) {
        Map<String, String> map = new HashMap<>();
        if (rawQuery == null || rawQuery.isBlank()) {
            return map;
        }
        for (String pair : rawQuery.split("&")) {
            int idx = pair.indexOf('=');
            if (idx > 0) {
                String key = URLDecoder.decode(pair.substring(0, idx), StandardCharsets.UTF_8);
                String val = URLDecoder.decode(pair.substring(idx + 1), StandardCharsets.UTF_8);
                map.put(key, val);
            }
        }
        return map;
    }

    private static int parseIntOrDefault(String value, int defaultVal) {
        if (value == null || value.isBlank()) {
            return defaultVal;
        }
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            return -1;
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

    public static void main(String[] args) throws IOException {
        int port = Integer.parseInt(System.getenv().getOrDefault("FIXTURE_PORT", "8081"));
        String user = System.getenv().getOrDefault("ORDERS_API_USER", "ops_sync");
        String password = System.getenv().getOrDefault("ORDERS_API_PASSWORD", "local_dev_secret");

        OrdersFixtureServer fixture = new OrdersFixtureServer(
                port, user, password, SyntheticOrderFactory.sampleOrders(25));
        fixture.start();
        System.out.printf("OrdersFixtureServer listening on %s/api/v1/orders (Basic Auth user=%s)%n",
                fixture.getBaseUrl(), user);
    }
}
