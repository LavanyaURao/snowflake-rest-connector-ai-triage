package com.ordersync.parser;

import com.ordersync.model.OrderRecord;
import com.ordersync.model.OrdersPage;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;

class OrderParserTest {

    private final OrderParser parser = new OrderParser();

    @Test
    void parsesValidPaginatedJsonIntoTypedRecords() {
        String json = """
                {
                  "orders": [
                    {
                      "orderId": "ORD-00001",
                      "customerEmail": "alice@example.com",
                      "status": "PAID",
                      "amount": 49.95,
                      "currency": "USD",
                      "updatedAt": "2026-01-10T10:01:00Z",
                      "version": 2
                    }
                  ],
                  "page": 1,
                  "pageSize": 2,
                  "nextPage": 2,
                  "hasMore": true
                }
                """;

        OrdersPage page = parser.parsePage(json);

        assertEquals(1, page.page());
        assertEquals(2, page.pageSize());
        assertEquals(2, page.nextPage());
        assertTrue(page.hasMore());
        assertEquals(1, page.orders().size());

        OrderRecord order = page.orders().get(0);
        assertEquals("ORD-00001", order.orderId());
        assertEquals("alice@example.com", order.customerEmail());
        assertEquals("PAID", order.status());
        assertEquals(new BigDecimal("49.95"), order.amount());
        assertEquals("USD", order.currency());
        assertEquals(Instant.parse("2026-01-10T10:01:00Z"), order.updatedAt());
        assertEquals(2, order.version());
    }

    @Test
    void parsesEmptyPageCleanly() {
        String json = """
                {
                  "orders": [],
                  "page": 1,
                  "pageSize": 10,
                  "nextPage": null,
                  "hasMore": false
                }
                """;

        OrdersPage page = parser.parsePage(json);

        assertTrue(page.orders().isEmpty());
        assertFalse(page.hasMore());
        assertNull(page.nextPage());
    }

    @Test
    void throwsParseExceptionOnMalformedTruncatedJson() {
        String truncatedJson = "{\"orders\":[{\"orderId\":\"ORD-00001\"";

        assertThrows(OrderParseException.class, () -> parser.parsePage(truncatedJson));
    }

    @Test
    void throwsParseExceptionOnMalformedRecordAmount() {
        String badAmountJson = """
                {
                  "orders": [
                    {
                      "orderId": "ORD-00001",
                      "customerEmail": "alice@example.com",
                      "status": "PAID",
                      "amount": "not-a-decimal",
                      "currency": "USD",
                      "updatedAt": "2026-01-10T10:01:00Z",
                      "version": 1
                    }
                  ],
                  "page": 1,
                  "pageSize": 2,
                  "nextPage": null,
                  "hasMore": false
                }
                """;

        assertThrows(OrderParseException.class, () -> parser.parsePage(badAmountJson));
    }

    @Test
    void throwsParseExceptionOnMalformedRecordTimestamp() {
        String badTimestampJson = """
                {
                  "orders": [
                    {
                      "orderId": "ORD-00001",
                      "customerEmail": "alice@example.com",
                      "status": "PAID",
                      "amount": 10.00,
                      "currency": "USD",
                      "updatedAt": "not-an-iso-timestamp",
                      "version": 1
                    }
                  ],
                  "page": 1,
                  "pageSize": 2,
                  "nextPage": null,
                  "hasMore": false
                }
                """;

        assertThrows(OrderParseException.class, () -> parser.parsePage(badTimestampJson));
    }

    @Test
    void throwsParseExceptionWhenOrdersArrayIsMissing() {
        String missingEnvelope = "{\"page\": 1, \"hasMore\": false}";

        assertThrows(OrderParseException.class, () -> parser.parsePage(missingEnvelope));
    }
}
