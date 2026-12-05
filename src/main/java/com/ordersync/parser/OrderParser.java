package com.ordersync.parser;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.ordersync.model.OrderRecord;
import com.ordersync.model.OrdersPage;

/**
 * Isolated JSON response parser mapping raw Orders API responses to typed Java records.
 */
public class OrderParser {

    private final ObjectMapper objectMapper;

    public OrderParser() {
        this.objectMapper = new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    }

    public OrdersPage parsePage(String json) {
        if (json == null || json.isBlank()) {
            throw new OrderParseException("Orders API returned an empty response body");
        }
        try {
            OrdersPage page = objectMapper.readValue(json, OrdersPage.class);
            if (page.orders() == null) {
                throw new OrderParseException("Malformed page envelope: missing required 'orders' array");
            }
            for (int i = 0; i < page.orders().size(); i++) {
                OrderRecord record = page.orders().get(i);
                if (record == null) {
                    throw new OrderParseException("Malformed record at index " + i + ": null element in orders array");
                }
            }
            return page;
        } catch (JsonProcessingException e) {
            throw new OrderParseException("Failed to parse Orders API JSON payload: " + e.getOriginalMessage(), e);
        }
    }
}
