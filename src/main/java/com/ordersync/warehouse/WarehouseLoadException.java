package com.ordersync.warehouse;

/**
 * Thrown when loading, validating, merging, or committing a batch into the warehouse fails.
 */
public class WarehouseLoadException extends RuntimeException {

    public WarehouseLoadException(String message) {
        super(message);
    }

    public WarehouseLoadException(String message, Throwable cause) {
        super(message, cause);
    }
}
