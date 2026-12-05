package com.ordersync.warehouse;

import com.ordersync.model.RunSummary;

import java.util.List;
import java.util.Optional;

/**
 * Persistence boundary for sync run summaries backing the read-only GET /runs/{runId} endpoint.
 */
public interface RunSummaryStore {

    void saveRunSummary(RunSummary summary);

    Optional<RunSummary> findRunSummary(String runId);

    List<RunSummary> listRecentRuns(int limit);
}
