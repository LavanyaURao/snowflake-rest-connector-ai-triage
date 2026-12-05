package com.ordersync.http;

import java.time.Duration;

/**
 * Abstraction over Thread.sleep so retry and Retry-After backoff delays can be verified
 * deterministically in unit tests without slow wall-clock sleeps.
 */
@FunctionalInterface
public interface Sleeper {
    void sleep(Duration duration) throws InterruptedException;

    static Sleeper system() {
        return duration -> Thread.sleep(Math.max(0L, duration.toMillis()));
    }
}
