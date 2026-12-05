# Day 2 Deep-Dive Walkthrough: SQL Staging, Quarantine, Replay-Safe MERGE & Run Status API

This guide explains everything built in Day 2 (Requirements 4 & 5) so you can walk an interviewer confidently through every table, SQL query, transaction boundary, and REST endpoint.

---

## 1. The Big Picture: Why ELT Staging Instead of Direct `INSERT`?

On Day 1, we pulled paginated JSON from the Orders API and stored orders in memory (`InMemoryWarehouseLoader`).
On Day 2, we replaced that in-memory stub with a real SQL warehouse pipeline (`JdbcWarehouseLoader`) that works identically against **local H2** (for fast, free JUnit tests) and **Snowflake JDBC** (your 30-day free trial).

Instead of writing orders straight into the final table, production data pipelines use a **3-table ELT staging pattern**:

```mermaid
flowchart LR
    A["Java SyncCoordinator\n(Deduplicated Batch + runId)"] --> B["ORDERS_LANDING\n(Raw rows tagged with run_id)"]
    B --> C{"SQL Validation Rules\n(Required fields + allowed statuses)"}
    C -->|Invalid| D["ORDERS_QUARANTINE\n(Saved with rejection_reason)"]
    C -->|Valid| E["ORDERS_FINAL\n(Replay-safe SQL MERGE)"]
    E --> F["Commit Transaction 1"]
    F -->|Only if commit succeeds| G["SYNC_CHECKPOINTS\n(Update composite cursor)"]
    A --> H["SYNC_RUNS\n(Audit metrics + errors)"]
    H --> I["GET /runs/{runId}\n(Read-only REST JSON)"]
```

### Why keep validation in SQL?
- **Auditability:** Every row received from the API is first captured in `ORDERS_LANDING` tagged with `run_id`.
- **Non-blocking data quality:** One bad order (`status = "BROKEN_STATUS"` or `amount = -5.00`) doesn't crash the entire sync — SQL routes invalid rows into `ORDERS_QUARANTINE` with an explicit `REJECTION_REASON`, while valid rows still merge into `ORDERS_FINAL`.
- **Warehouse rule ownership:** Even when we add AI incident triage on Day 3, **warehouse accept/reject decisions stay strictly under deterministic SQL control**, never decided by an LLM.

---

## 2. The 5 Warehouse Tables (`sql/snowflake_setup.sql`)

| Table | Purpose | Key Columns |
| --- | --- | --- |
| `ORDERS_LANDING` | Raw append-per-run staging | `RUN_ID`, `ORDER_ID`, `STATUS`, `AMOUNT`, `SOURCE_UPDATED_AT`, `SOURCE_VERSION` |
| `ORDERS_QUARANTINE` | Invalid rows rejected by SQL rules | All order columns + `RUN_ID` + `REJECTION_REASON` (`INVALID_STATUS`, `INVALID_AMOUNT`, `MISSING_ORDER_ID`, etc.) |
| `ORDERS_FINAL` | Clean, current order state | `ORDER_ID` (PK), `STATUS`, `AMOUNT`, `SOURCE_UPDATED_AT`, `SOURCE_VERSION`, `LAST_RUN_ID` |
| `SYNC_CHECKPOINTS` | Composite incremental watermark | `PIPELINE_NAME` (PK), `LAST_UPDATED_AT`, `LAST_ORDER_ID`, `LAST_RUN_ID` |
| `SYNC_RUNS` | Run summary audit log | `RUN_ID` (PK), `STATUS`, `PAGES_FETCHED`, `HTTP_RETRIES`, `ROWS_ACCEPTED`, `ROWS_REJECTED`, `EXTRACT_DURATION_MS`, `LOAD_DURATION_MS`, `ERROR_STAGE`, `ERROR_CODE`, `ERROR_MESSAGE` |

---

## 3. How Replay-Safe SQL `MERGE` Works

Inside `JdbcWarehouseLoader.mergeAcceptedRows()`:
1. **Deduplicates in SQL (`ROW_NUMBER() OVER (PARTITION BY ORDER_ID ORDER BY SOURCE_UPDATED_AT DESC, SOURCE_VERSION DESC) = 1`)**: Even if `ORDERS_LANDING` ever contained two rows for the same `ORDER_ID`, `MERGE` won't crash with a duplicate-match error.
2. **`WHEN MATCHED AND (src.SOURCE_UPDATED_AT > target.SOURCE_UPDATED_AT OR (src.SOURCE_UPDATED_AT = target.SOURCE_UPDATED_AT AND src.SOURCE_VERSION > target.SOURCE_VERSION))`**:
   - A **newer update** (e.g., `PAID` v1 → `DELIVERED` v2) updates the existing row in `ORDERS_FINAL`.
   - An **exact repeat run** (same timestamp & version) or a **stale/out-of-order event** (older timestamp) is safely ignored — zero duplicates and zero regressions!
3. **`WHEN NOT MATCHED THEN INSERT`**: Brand-new orders are inserted cleanly.

---

## 4. Commit-Before-Checkpoint: Why Two Transactions?

Look at `JdbcWarehouseLoader.loadBatch()`:
- **Transaction 1 (Data):** `DELETE` prior staging for `runId` → `INSERT` into `ORDERS_LANDING` → `INSERT` invalid rows into `ORDERS_QUARANTINE` → `MERGE` valid rows into `ORDERS_FINAL` → **`conn.commit()`**.
- **Transaction 2 (Checkpoint):** Update `SYNC_CHECKPOINTS` → **`conn.commit()`** (reached **only** if Transaction 1 succeeded!).

### What happens if the warehouse crashes *before* Transaction 1 commits?
1. The `catch` block calls `conn.rollback()` — `ORDERS_LANDING`, `ORDERS_QUARANTINE`, and `ORDERS_FINAL` are rolled back completely.
2. Transaction 2 never executes — `SYNC_CHECKPOINTS` still holds the **previous** cursor.
3. On **replay**, `SyncCoordinator` reads the unchanged checkpoint, fetches the exact same batch again, commits cleanly, and advances the cursor — ending with zero lost orders and zero duplicates!

### What if a crash happens *between* Transaction 1 commit and Transaction 2 commit?
Because Transaction 1's `MERGE` is **idempotent**, replaying from the old checkpoint re-merges the same rows with zero duplicates and then saves the new checkpoint. This gives us **at-least-once delivery + idempotent sink = effectively-once warehouse state**.

---

## 5. Run Summary & Read-Only REST Endpoint (`GET /runs/{runId}`)

- **`SyncCoordinator`** automatically persists a `RunSummary` into `SYNC_RUNS` on **both** successful runs (`STATUS = SUCCEEDED`) and failed runs (`STATUS = FAILED`, with structured `errorStage`, `errorCode`, and `errorMessage` — e.g., `WAREHOUSE_LOAD` / `SQL_COMMIT_ERROR` or `EXTRACT_AUTH` / `HTTP_401`).
- **`RunStatusServer`** exposes a strictly read-only HTTP API:
  - `GET /runs/{runId}` → `200 OK` with JSON summary, or `404 Not Found` for an unknown ID.
  - `GET /runs` → `200 OK` with the 20 most recent runs.
  - Any `POST`/`PUT`/`DELETE` → `405 Method Not Allowed`.

---

## 6. How to Connect Your Real Snowflake Free Trial

1. Sign up at https://signup.snowflake.com/ (Standard edition, no credit card).
2. Open a Snowsight Worksheet, paste [`sql/snowflake_setup.sql`](../sql/snowflake_setup.sql), and click **Run All**.
3. Export your Snowflake credentials in Terminal (never commit them to Git):
   ```bash
   export SNOWFLAKE_ACCOUNT="your_org-your_account"
   export SNOWFLAKE_USER="your_username"
   export SNOWFLAKE_PASSWORD="your_password"
   export SNOWFLAKE_WAREHOUSE="COMPUTE_WH"
   export SNOWFLAKE_DATABASE="ORDERS_DB"
   export SNOWFLAKE_SCHEMA="RAW"
   ```
4. Run the Day 2 demo — it automatically detects `SNOWFLAKE_ACCOUNT` and loads your live Snowflake trial:
   ```bash
   mvn compile exec:java -Dexec.mainClass=com.ordersync.Day2DemoMain
   ```
5. In Snowsight, run:
   ```sql
   SELECT * FROM ORDERS_DB.RAW.ORDERS_FINAL ORDER BY SOURCE_UPDATED_AT, ORDER_ID;
   SELECT * FROM ORDERS_DB.RAW.ORDERS_QUARANTINE;
   SELECT * FROM ORDERS_DB.RAW.SYNC_CHECKPOINTS;
   SELECT * FROM ORDERS_DB.RAW.SYNC_RUNS ORDER BY STARTED_AT DESC;
   ```

---

## 7. Quick Self-Check Questions (Interview Practice)

1. **Why didn't we save the watermark checkpoint *before* committing `ORDERS_FINAL`?**
   *(Hint: If the commit failed after saving the checkpoint, the next run would skip those orders forever — silent data loss!)*
2. **Why does `JdbcWarehouseLoader` use `Calendar.getInstance(TimeZone.getTimeZone("UTC"))` when reading/writing SQL `TIMESTAMP` values?**
   *(Hint: Prevents local laptop timezone offsets from shifting UTC `Instant` timestamps.)*
3. **Why did we put `ROW_NUMBER() OVER (PARTITION BY ORDER_ID ...)` inside the SQL `MERGE` even though `SyncCoordinator` already deduplicates in Java?**
   *(Hint: Defense in depth — keeps the SQL loader independently replay-safe even if called directly or if streaming pages to staging in the future.)*
4. **Why does `SyncCoordinator` still save a `RunSummary` when an exception is thrown?**
   *(Hint: Operations teams and Day 3's AI incident triage need structured run metadata specifically for **failed** runs!)*
