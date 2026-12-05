# Java REST Connector for Snowflake with AI-Assisted Incident Triage

> **Status:** Phases 1 & 2 complete (Connector core, local fixture API, resilience, SQL staging/quarantine/merge for H2 & Snowflake JDBC, commit-before-checkpoint replay safety, read-only `GET /runs/{runId}` endpoint, and 28 JUnit 5 tests). Performance benchmarking and AI-assisted incident triage follow in Phases 3–4.

A modular Java 17 REST connector that extracts paginated e-commerce order updates reliably, validates and merges them into Snowflake (or local H2 SQL for fast tests) with replay-safe SQL semantics, and exposes run summaries via a read-only REST API.

---

## Currently Implemented (Phases 1 & 2)

```
OrdersFixtureServer (HTTP Basic Auth + Fault Injection)
        │
        ▼
OrdersHttpClient      ── isolated HTTP transport (timeouts, bounded retries, Retry-After, fast 401/403 fail)
        │
        ▼
OrderParser           ── isolated Jackson JSON binding to typed Java 17 records
        │
        ▼
SyncCoordinator       ── multi-page pagination + orderId deduplication + composite cursor + RunSummary audit
        │
        ▼
JdbcWarehouseLoader   ── SQL landing -> validation/quarantine -> replay-safe MERGE -> commit -> checkpoint
        │                (works with both live Snowflake JDBC via env vars and local H2 in-memory SQL)
        ▼
RunStatusServer       ── read-only GET /runs/{runId} JSON endpoint backed by SYNC_RUNS
```

- **Local Orders Fixture API (`OrdersFixtureServer`)**: HTTP Basic Auth, stable `(updatedAt, orderId)` sorting, cursor/page pagination, and programmable fault injection (`401`, `429` + `Retry-After`, `500`/`503`, slow response/timeout, malformed JSON, malformed record, empty page).
- **Resilient HTTP Transport (`OrdersHttpClient`)**: Connect/request timeouts, bounded exponential backoff on `5xx`/timeouts, `Retry-After` compliance on `429`, and fail-fast `AuthenticationException` (0 retries) on `401`/`403`.
- **Typed JSON Parsing (`OrderParser`)**: Jackson + `JavaTimeModule` binding to Java 17 `record`s (`OrdersPage`, `OrderRecord`, `WatermarkCursor`).
- **Replay-Safe SQL Warehouse Loader (`JdbcWarehouseLoader`)**: Lands rows tagged with `run_id` into `ORDERS_LANDING`, validates required fields & allowed statuses in SQL (`ORDERS_QUARANTINE`), executes replay-safe `MERGE INTO ORDERS_FINAL` by `(order_id, source_updated_at, source_version)`, and saves composite watermark `(updated_at, order_id)` to `SYNC_CHECKPOINTS` **only after** commit succeeds.
- **Run Summary & Read-Only REST Endpoint (`RunStatusServer`)**: Persists `RunSummary` records (pages fetched, retries, accepted/rejected rows, extract/load ms, error classification) into `SYNC_RUNS` and exposes `GET /runs/{runId}` (`200 OK` / `404 Not Found` / `405` on writes).
- **Test Suite**: 28 JUnit 5 tests (`OrderParserTest`, `OrdersHttpClientTest`, `SyncCoordinatorTest`, `JdbcWarehouseLoaderTest`, `RunStatusServerTest`).

---

## Prerequisites & Setup

- **Java 17+**
- **Maven 3.9+**

Copy `.env.example` to `.env` (gitignored) and configure credentials via environment variables:

```bash
cp .env.example .env
export ORDERS_API_BASE_URL=http://127.0.0.1:8081
export ORDERS_API_USER=ops_sync
export ORDERS_API_PASSWORD=local_dev_secret
```

> **Security note:** HTTP Basic Authentication is used against the local synthetic fixture (`127.0.0.1`) for local practice. Always use **HTTPS** when deploying or calling any remote service.

---

## Orders Fixture API Contract

### Endpoint
`GET /api/v1/orders`

**Query Parameters**
| Parameter | Type | Default | Description |
| --- | --- | --- | --- |
| `page` | integer (≥ 1) | `1` | 1-based page number |
| `pageSize` | integer (≥ 1) | `10` | Maximum orders per page |
| `updatedSince` | ISO-8601 UTC | *(none)* | Optional lower bound for incremental watermark sync |
| `afterOrderId` | string | *(none)* | Optional tie-breaker for orders sharing the exact `updatedSince` timestamp |

### Example Request

```bash
curl -i -u "${ORDERS_API_USER}:${ORDERS_API_PASSWORD}" \
  "http://127.0.0.1:8081/api/v1/orders?page=1&pageSize=2"
```

### Example Paginated JSON Response (`200 OK`)

```json
{
  "orders": [
    {
      "orderId": "ORD-00001",
      "customerEmail": "customer001@example.com",
      "status": "PENDING",
      "amount": 22.49,
      "currency": "USD",
      "updatedAt": "2026-01-10T10:01:00Z",
      "version": 1
    },
    {
      "orderId": "ORD-00002",
      "customerEmail": "customer002@example.com",
      "status": "PAID",
      "amount": 24.99,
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
```

### Supported Fault Fixtures
`OrdersFixtureServer` supports injecting realistic failure scenarios for tests and demos:
- **Bad Credentials (`401 Unauthorized`)**: Missing or incorrect HTTP Basic Auth header -> surfaced immediately by `OrdersHttpClient` with **0 retries**.
- **Rate Limit (`429 Too Many Requests` + `Retry-After`)**: Client honors the server's `Retry-After` delay before retrying.
- **Transient Server Failure (`500` / `503`)**: Client retries with bounded exponential backoff and recovers without duplicating orders.
- **Slow Response / Timeout**: Client aborts slow requests past `requestTimeout` and retries within bounds.
- **Malformed JSON (`200 OK` truncated JSON)** & **Malformed Record (invalid field type)**: Caught in `OrderParser` (`OrderParseException`) before any warehouse load occurs.
- **Empty Page (`"orders": [], "hasMore": false`)**: Handled cleanly as a zero-row sync.

---

## Running Tests & Demos

Run the full JUnit 5 test suite (28 tests):

```bash
mvn test
```

Run the Phase 1 connector resilience demo:

```bash
mvn compile exec:java -Dexec.mainClass=com.ordersync.Day1DemoMain
```

Run the Phase 2 SQL staging/quarantine/replay & `GET /runs/{runId}` demo (uses local H2 by default, or live Snowflake automatically when `SNOWFLAKE_ACCOUNT`, `SNOWFLAKE_USER`, and `SNOWFLAKE_PASSWORD` are exported):

```bash
mvn compile exec:java -Dexec.mainClass=com.ordersync.Day2DemoMain
```

### Snowflake Setup
Paste [`sql/snowflake_setup.sql`](sql/snowflake_setup.sql) into a Snowsight worksheet and run it once to create `COMPUTE_WH`, `ORDERS_DB.RAW`, and all 5 tables (`ORDERS_LANDING`, `ORDERS_QUARANTINE`, `ORDERS_FINAL`, `SYNC_CHECKPOINTS`, `SYNC_RUNS`).

---

## Project Roadmap
- [x] **Phase 1 — Connector Core**: Local fixture API, isolated HTTP transport (`OrdersHttpClient`), Jackson record parser (`OrderParser`), `SyncCoordinator` deduplication, and 19 JUnit 5 tests.
- [x] **Phase 2 — Snowflake SQL Pipeline & Status API**: SQL landing/quarantine/merge (`JdbcWarehouseLoader` supporting H2 & Snowflake JDBC), commit-before-checkpoint replay safety, read-only `GET /runs/{runId}` endpoint, and 9 additional JUnit 5 tests (28 total).
- [ ] **Phase 3 — Performance & AI Incident Triage**: Per-row vs. batched write bottleneck benchmark + regression test, Gemini API incident triage on masked metadata, output validation, and rule-based fallback.
- [ ] **Phase 4 — Evaluation & Demo**: 10-labeled-failure AI vs. rule-based evaluation, unsupported diagnosis analysis, end-to-end demo script, and architecture notes.
