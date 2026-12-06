# Load Bottleneck Diagnosis & Optimization Report (Requirement 6)

## 1. Bottleneck Diagnosis Using Run Timings

During initial profiling of `SyncCoordinator` run summaries (`extractDurationMs` vs. `loadDurationMs`), **warehouse loading dominated end-to-end runtime** when landing orders one row at a time (`PreparedStatement.executeUpdate()` inside the row loop).

To isolate why, we instrumented `JdbcWarehouseLoader` with:
- `loadDurationMs` (total warehouse transaction time: landing + SQL quarantine + SQL `MERGE` + commit)
- `lastLandingDurationMs` (time spent strictly in `INSERT INTO ORDERS_LANDING`)
- `lastLandingWriteCalls` (exact number of JDBC `executeUpdate()` / `executeBatch()` round-trips)

### Root Cause
Against cloud **Snowflake**, each individual `PreparedStatement.executeUpdate()` incurs a full HTTPS network round-trip + query compilation overhead (~340 ms/row on average). On 25 orders, 25 sequential inserts spent **8,499 ms** strictly in the landing step before SQL validation and `MERGE` even ran.

*(By contrast, on local in-memory H2—where network RTT is 0 ms—5,000 per-row writes vs. 20 batched writes only differ marginally in wall-clock time while reducing JDBC call volume by **250x**. Profiling against live Snowflake exposed the true network-bound bottleneck.)*

---

## 2. The Change

In [`JdbcWarehouseLoader.java`](../src/main/java/com/ordersync/warehouse/JdbcWarehouseLoader.java), we replaced per-row `executeUpdate()` calls with JDBC batching (`addBatch()` / `executeBatch()`), defaulting to `useBatching = true` and `batchSize = 250`:

- **Before (Baseline):** `ps.executeUpdate()` called once per `OrderRecord` ($N$ JDBC round-trips).
- **After (Optimized):** `ps.addBatch()` buffered up to `250` rows and flushed with `ps.executeBatch()` ($\lceil N / 250 \rceil$ JDBC round-trips).

---

## 3. Observed Results (`LoadPerformanceBenchmark`)

### Live Snowflake Trial (25 Synthetic Orders, `COMPUTE_WH` XSMALL)

| Metric | Baseline (`per-row`) | Optimized (`batchSize=250`) | Observed Improvement |
| --- | ---: | ---: | ---: |
| **JDBC Landing Write Calls** | 25 | 1 | **25.0x fewer calls** |
| **Landing Duration (`ORDERS_LANDING`)** | 8,499 ms | 391 ms | **21.74x faster** |
| **Total Load Duration (incl. SQL Quarantine + MERGE + Commit)** | 12,470 ms | 3,353 ms | **3.72x faster** |

### Local H2 SQL Regression Check (1,000 Synthetic Orders)

| Metric | Baseline (`per-row`) | Optimized (`batchSize=250`) | Observed Improvement |
| --- | ---: | ---: | ---: |
| **JDBC Landing Write Calls** | 1,000 | 4 | **250.0x fewer calls** |
| **`ORDERS_FINAL` Row Equality** | 1,000 rows | 1,000 rows (byte-for-byte identical) | Verified |

### Reproducing the Benchmark

```bash
# Local H2 benchmark (5,000 orders, 3 trials)
mvn compile exec:java -Dexec.mainClass=com.ordersync.benchmark.LoadPerformanceBenchmark

# Live Snowflake benchmark (25 orders; requires SNOWFLAKE_* env vars)
set -a && source .env && set +a
mvn compile exec:java -Dexec.mainClass=com.ordersync.benchmark.LoadPerformanceBenchmark -Dexec.args="25 250"
```

---

## 4. Regression Test Protecting the Fix

[`BatchLoadingRegressionTest.java`](../src/test/java/com/ordersync/benchmark/BatchLoadingRegressionTest.java) protects against any future regression back to per-row writes:
1. `defaultLoaderUsesBatchedWritesInsteadOfPerRowInserts`: loads 1,000 synthetic orders with default settings and asserts `getLastLandingWriteCalls() == 4` (not `1,000`).
2. `batchedLoadingMatchesPerRowResultsWithDramaticallyFewerJdbcCalls`: compares per-row vs. batched loading on the exact same 1,000 orders and asserts byte-for-byte identical `ORDERS_FINAL` output with $\ge 100\times$ fewer JDBC write calls.
