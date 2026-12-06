# Java REST Connector for Snowflake with AI-Assisted Incident Triage

> **Status:** Phases 1–3 complete (Connector core, local fixture API, resilience, SQL staging/quarantine/merge for H2 & Snowflake JDBC, live Snowflake batching benchmark + regression test, PII-masked Gemini AI incident triage with validation & rule-based fallback, `GET /runs/{runId}`, and 40 JUnit 5 tests). Phase 4 adds the 10-case AI vs. rule-based evaluation harness and final end-to-end demo script.

A modular Java 17 REST connector that extracts paginated e-commerce order updates reliably, validates and merges them into Snowflake (or local H2 SQL for fast tests) with replay-safe SQL semantics, exposes run summaries via a read-only REST API, and attaches grounded AI-assisted incident triage reports with deterministic fallback.

---

## Currently Implemented (Phases 1–3)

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
JdbcWarehouseLoader   ── batched SQL landing -> validation/quarantine -> replay-safe MERGE -> commit -> checkpoint
        │                (live Snowflake JDBC via env vars + local H2 in-memory SQL for fast JUnit tests)
        ▼
RunStatusServer       ── read-only GET /runs/{runId} returning RunSummary + validated Incident Triage JSON
        │
        ▼
IncidentTriageService ── PiiMasker -> GeminiTriageClient (Interactions REST API) -> TriageValidator
                         (automatic fallback to RuleBasedTriageEngine on timeout, error, or failed validation)
```

- **Local Orders Fixture API (`OrdersFixtureServer`)**: HTTP Basic Auth, stable `(updatedAt, orderId)` sorting, cursor/page pagination, and programmable fault injection (`401`, `429` + `Retry-After`, `500`/`503`, slow response/timeout, malformed JSON, malformed record, empty page).
- **Resilient HTTP Transport (`OrdersHttpClient`)**: Connect/request timeouts, bounded exponential backoff on `5xx`/timeouts, `Retry-After` compliance on `429`, and fail-fast `AuthenticationException` (0 retries) on `401`/`403`.
- **Typed JSON Parsing (`OrderParser`)**: Jackson + `JavaTimeModule` binding to Java 17 `record`s (`OrdersPage`, `OrderRecord`, `WatermarkCursor`).
- **Replay-Safe SQL Warehouse Loader (`JdbcWarehouseLoader`)**: Batched JDBC landing (`batchSize=250`) into `ORDERS_LANDING`, SQL validation & quarantine (`ORDERS_QUARANTINE`), replay-safe `MERGE INTO ORDERS_FINAL`, and post-commit composite watermark checkpointing (`SYNC_CHECKPOINTS`).
- **Performance Benchmark & Regression Test**: Verified **21.74x faster landing** (`8,499 ms` → `391 ms`) and **3.72x faster total load** (`12,470 ms` → `3,353 ms`) on live Snowflake (25 orders), protected by `BatchLoadingRegressionTest` ([`docs/performance.md`](docs/performance.md)).
- **AI-Assisted Incident Triage & Read-Only REST Endpoint (`RunStatusServer`)**: `GET /runs/{runId}` returns run metrics alongside a validated `TriageReport` (`failure`, `evidence`, `nextCheck`, `source`, `fallbackReason`). Sends **only** masked metadata and up to 5 masked validation examples to Gemini (`gemini-3.8-flash`); falls back deterministically to `RuleBasedTriageEngine` on timeout, error, or validation failure.
- **Test Suite**: 40 JUnit 5 tests covering parsing, HTTP resilience, sync deduplication, SQL merge/quarantine/rollback, REST status API, batch loading regression, PII masking, output validation, and Gemini client timeouts.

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

## Running Tests, Benchmark & Demos

Run the full JUnit 5 test suite (40 tests):

```bash
mvn test
```

Run the per-row vs. batched load benchmark (local H2, or live Snowflake when `SNOWFLAKE_*` env vars are set):

```bash
mvn compile exec:java -Dexec.mainClass=com.ordersync.benchmark.LoadPerformanceBenchmark
```

Run the interactive demos:

```bash
# Phase 1: connector resilience (auth, 503/429 recovery)
mvn compile exec:java -Dexec.mainClass=com.ordersync.Day1DemoMain

# Phase 2: SQL staging/quarantine/replay + GET /runs/{runId} (H2 or live Snowflake)
mvn compile exec:java -Dexec.mainClass=com.ordersync.Day2DemoMain

# Phase 3: Gemini AI incident triage + PII masking + timeout fallback
set -a && source .env && set +a
mvn compile exec:java -Dexec.mainClass=com.ordersync.Day3DemoMain
```

### Snowflake Setup
Paste [`sql/snowflake_setup.sql`](sql/snowflake_setup.sql) into a Snowsight worksheet (or let `JdbcWarehouseLoader.forSnowflakeFromEnv()` auto-bootstrap `COMPUTE_WH`, `ORDERS_DB.RAW`, and all 5 tables over JDBC).

---

## Project Roadmap
- [x] **Phase 1 — Connector Core**: Local fixture API, isolated HTTP transport (`OrdersHttpClient`), Jackson record parser (`OrderParser`), `SyncCoordinator` deduplication, and 19 JUnit 5 tests.
- [x] **Phase 2 — Snowflake SQL Pipeline & Status API**: SQL landing/quarantine/merge (`JdbcWarehouseLoader` supporting H2 & Snowflake JDBC), commit-before-checkpoint replay safety, read-only `GET /runs/{runId}` endpoint, and 9 JUnit 5 tests.
- [x] **Phase 3 — Performance & AI Incident Triage**: Live Snowflake per-row vs. batched benchmark (`21.74x` landing speedup) + regression test, PII-masked Gemini AI triage with anti-hallucination validator & deterministic fallback, and 12 JUnit 5 tests (40 total).
- [ ] **Phase 4 — Evaluation & Demo**: 10-labeled-failure AI vs. rule-based evaluation, unsupported diagnosis analysis, end-to-end demo script, and interview architecture notes.
