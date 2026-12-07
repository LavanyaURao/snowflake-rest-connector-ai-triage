# Java REST Connector for Snowflake with AI-Assisted Incident Triage

> **Status:** Complete (All 4 phases + read-only Ops Dashboard built, tested, and verified live against Snowflake and Gemini API — **47/47 JUnit 5 tests passing**).

A modular Java 17 REST connector that extracts paginated e-commerce order updates reliably, validates and merges them into Snowflake (or local H2 SQL for fast tests) with replay-safe SQL semantics, exposes run summaries via a read-only REST API, and attaches grounded AI-assisted incident triage reports with deterministic fallback.

---

## Real-World Use Case

### The Scenario
An e-commerce operations and analytics team depends on up-to-date order data in **Snowflake** to power daily revenue dashboards, fulfillment SLA tracking, refund reconciliation, and customer support reporting. Order events originate in an upstream **Orders REST API** (similar to Shopify, Stripe, or an internal Order Management System) exposing paginated JSON endpoints.

### What Goes Wrong in Production
In real-world operations, scheduled API-to-warehouse syncs fail in predictable—and costly—ways:
- **Duplicate revenue rows:** A transient `503` outage or retry mid-pagination loads the same order twice if the pipeline is not replay-safe.
- **Silent data loss:** Advancing a cursor before Snowflake commits, or tracking only `updated_at` when multiple orders share the same timestamp, silently drops orders.
- **Whole-pipeline halts from one bad record:** An upstream release starts sending an unknown order status (e.g., `REFUND_PENDING`) or negative amount, blocking valid orders from reaching analytics tables.
- **Slow 2 AM incident triage:** When a scheduled sync fails, on-call engineers dig through raw logs to tell whether the root cause is an expired credential (`401`), API throttling (`429`), malformed JSON, a data-quality spike, or a Snowflake warehouse issue—while risking PII exposure if raw customer records are pasted into an LLM.

### How This Connector Solves It
| Production Challenge | Engineering Solution in This Project |
| --- | --- |
| **Transient API flakiness & throttling** | Bounded exponential backoff on `5xx`/timeouts, `Retry-After` compliance on `429`, and fail-fast `401`/`403` surfacing (`OrdersHttpClient`). |
| **Zero duplicate revenue rows on retries/replays** | `LinkedHashMap` deduplication by `orderId` + replay-safe Snowflake `MERGE INTO ORDERS_FINAL` keyed on `(order_id, source_updated_at, source_version)`. |
| **Zero silent data loss on crashes** | Composite `(updated_at, order_id)` watermark saved to `SYNC_CHECKPOINTS` **only after** the warehouse data transaction commits. |
| **Non-blocking data quality** | Deterministic SQL validation routes invalid rows to `ORDERS_QUARANTINE` with an explicit `REJECTION_REASON` while valid orders continue loading. |
| **Cloud warehouse write latency** | Batched JDBC landing (`batchSize=250`), delivering a measured **21.74x landing speedup** (**3.72x total**) on live Snowflake. |
| **Fast, safe on-call triage** | Read-only `GET /runs/{runId}` API + Ops Dashboard serving **PII-masked** Gemini AI triage (`failure`, `evidence`, `nextCheck`) guarded by an anti-hallucination validator and deterministic rule-based fallback. |

---

## System Architecture

![High-Level Architecture](docs/architecture_hld.png)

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

### Key Highlights
- **Local Orders Fixture API (`OrdersFixtureServer`)**: HTTP Basic Auth, stable `(updatedAt, orderId)` sorting, cursor/page pagination, and programmable fault injection (`401`, `429` + `Retry-After`, `500`/`503`, slow response/timeout, malformed JSON, malformed record, empty page).
- **Resilient HTTP Transport (`OrdersHttpClient`)**: Connect/request timeouts, bounded exponential backoff on `5xx`/timeouts, `Retry-After` compliance on `429`, and fail-fast `AuthenticationException` (0 retries) on `401`/`403`.
- **Typed JSON Parsing (`OrderParser`)**: Jackson + `JavaTimeModule` binding to Java 17 `record`s (`OrdersPage`, `OrderRecord`, `WatermarkCursor`).
- **Replay-Safe SQL Warehouse Loader (`JdbcWarehouseLoader`)**: Batched JDBC landing (`batchSize=250`) into `ORDERS_LANDING`, SQL validation & quarantine (`ORDERS_QUARANTINE`), replay-safe `MERGE INTO ORDERS_FINAL`, and post-commit composite watermark checkpointing (`SYNC_CHECKPOINTS`).
- **Performance Benchmark & Regression Test**: Verified **21.74x faster landing** (`8,499 ms` → `391 ms`) and **3.72x faster total load** (`12,470 ms` → `3,353 ms`) on live Snowflake (25 orders), protected by `BatchLoadingRegressionTest` ([`docs/performance.md`](docs/performance.md)).
- **AI-Assisted Incident Triage & Evaluation (`RunStatusServer`, `TriageEvaluationHarness`)**: `GET /runs/{runId}` returns run metrics alongside a validated `TriageReport` (`failure`, `evidence`, `nextCheck`, `source`, `fallbackReason`). Evaluated live Gemini (`gemini-2.5-flash`, configurable via `GEMINI_MODEL`) vs. rule-based baseline across **10 labeled failures** (`10/10` pass across problem identification, real evidence citation, and actionable next check) plus unsupported diagnosis guardrail analysis ([`docs/triage_evaluation.md`](docs/triage_evaluation.md)).
- **Test Suite**: **47 JUnit 5 tests** across 9 test classes covering parsing, HTTP resilience, pagination edge cases (empty intermediate pages, repeated/cyclic/missing page tokens), sync deduplication, SQL merge/quarantine/rollback, REST status API & Ops Dashboard, batch loading regression, PII masking, output validation, Gemini client timeouts, and the 10-case evaluation suite.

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

## Running Tests, Benchmark, Evaluation & Full Demo

Run the complete one-command demo (47 JUnit tests + live Snowflake & Gemini end-to-end showcase):

```bash
./scripts/run_demo.sh
```

Or run individual components:

```bash
# 1. Full JUnit 5 test suite (47 tests)
mvn test

# 2. Per-row vs. batched JDBC load benchmark (H2 locally, or live Snowflake with .env sourced)
mvn compile exec:java -Dexec.mainClass=com.ordersync.benchmark.LoadPerformanceBenchmark

# 3. 10-labeled-failure AI vs. Rule-Based evaluation (reproduces docs/triage_evaluation.md with gemini-2.5-flash)
set -a && source .env && set +a
GEMINI_MODEL=gemini-2.5-flash mvn compile exec:java -Dexec.mainClass=com.ordersync.eval.TriageEvaluationHarness

# 4. Complete end-to-end demo (sync -> 503/429 recovery -> pre-commit crash replay -> /runs/{id} -> AI vs Rule + timeout)
mvn compile exec:java -Dexec.mainClass=com.ordersync.FinalDemoMain

# 5. Launch the read-only Ops & Incident Triage Dashboard in your browser (http://127.0.0.1:8080/)
set -a && source .env && set +a
mvn compile exec:java -Dexec.mainClass=com.ordersync.OpsDashboardMain
```

### Documentation & Reports
- [`docs/architecture_hld.md`](docs/architecture_hld.md) — High-Level Design (HLD) diagrams (system architecture, replay-safe two-transaction flow, AI triage guardrails)
- [`sql/snowflake_setup.sql`](sql/snowflake_setup.sql) — Snowflake DDL for `COMPUTE_WH`, `ORDERS_DB.RAW`, and all 5 tables
- [`docs/performance.md`](docs/performance.md) — Live Snowflake per-row vs. batched benchmark (`21.74x` landing speedup) and regression test
- [`docs/triage_evaluation.md`](docs/triage_evaluation.md) — 10-labeled-failure Gemini AI vs. Rule-Based scorecard + unsupported diagnosis case study
- [`docs/interview_notes.md`](docs/interview_notes.md) — Buffering vs. streaming tradeoffs, `LinkedHashMap` dedup complexity (>RAM strategies), and verified résumé bullets
- Architecture Walkthroughs: [`docs/phase1_walkthrough.md`](docs/phase1_walkthrough.md), [`docs/phase2_walkthrough.md`](docs/phase2_walkthrough.md), [`docs/phase3_walkthrough.md`](docs/phase3_walkthrough.md)

---

## Project Milestones (All Complete)
- [x] **Phase 1 — Connector Core**: Local fixture API, isolated HTTP transport (`OrdersHttpClient`), Jackson record parser (`OrderParser`), `SyncCoordinator` deduplication, and 19 JUnit 5 tests.
- [x] **Phase 2 — Snowflake SQL Pipeline & Status API**: SQL landing/quarantine/merge (`JdbcWarehouseLoader` supporting H2 & Snowflake JDBC), commit-before-checkpoint replay safety, read-only `GET /runs/{runId}` endpoint, and 9 JUnit 5 tests.
- [x] **Phase 3 — Performance & AI Incident Triage**: Live Snowflake per-row vs. batched benchmark (`21.74x` landing speedup) + regression test, PII-masked Gemini AI triage with anti-hallucination validator & deterministic fallback, and 12 JUnit 5 tests.
- [x] **Phase 4 — Evaluation, Ops Dashboard & Architecture Notes**: 10-labeled-failure live Gemini (`gemini-2.5-flash`) vs. rule-based evaluation (`10/10`), unsupported diagnosis case study, read-only Ops Dashboard (`GET /`), one-command end-to-end demo (`scripts/run_demo.sh`), HLD diagrams, interview prep notes, and pagination edge-case coverage (47 tests total).
