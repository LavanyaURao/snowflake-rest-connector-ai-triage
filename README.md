# Java REST Connector for Snowflake with AI-Assisted Incident Triage

> **Status:** Phase 1 complete (Connector core, local fixture API, resilience, and 19 JUnit 5 tests). Snowflake SQL loading, run-status API, and AI-assisted incident triage are being built incrementally in subsequent milestones.

A modular Java 17 REST connector designed to extract paginated e-commerce order updates reliably, with isolated HTTP transport, typed Jackson JSON parsing, deduplication, and a pluggable warehouse loader interface.

---

## Currently Implemented (Phase 1)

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
SyncCoordinator       ── multi-page pagination + orderId deduplication + composite cursor tracking
        │
        ▼
WarehouseLoader       ── isolated persistence interface (currently backed by InMemoryWarehouseLoader)
```

- **Local Orders Fixture API (`OrdersFixtureServer`)**: HTTP Basic Auth, stable `(updatedAt, orderId)` sorting, cursor/page pagination, and programmable fault injection (`401`, `429` + `Retry-After`, `500`/`503`, slow response/timeout, malformed JSON, malformed record, empty page).
- **Resilient HTTP Transport (`OrdersHttpClient`)**: Connect/request timeouts, bounded exponential backoff on `5xx`/timeouts, `Retry-After` compliance on `429`, and fail-fast `AuthenticationException` (0 retries) on `401`/`403`.
- **Typed JSON Parsing (`OrderParser`)**: Jackson + `JavaTimeModule` binding to Java 17 `record`s (`OrdersPage`, `OrderRecord`, `WatermarkCursor`).
- **Deduplicating Sync Orchestrator (`SyncCoordinator`)**: Paginates across pages, collapses duplicate `orderId` updates keeping the latest `(updatedAt, version)`, and tracks extraction/load metrics.
- **Test Suite**: 19 JUnit 5 tests (`OrderParserTest`, `OrdersHttpClientTest`, `SyncCoordinatorTest`) verifying each layer in isolation and end-to-end recovery without duplicate loads.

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

## Running Tests & Demo

Run the full JUnit 5 test suite (19 tests):

```bash
mvn test
```

Run the interactive Phase 1 demo (happy-path pagination, `401` fast-fail, and `503`/`429` retry recovery):

```bash
mvn compile exec:java -Dexec.mainClass=com.ordersync.Day1DemoMain
```

---

## Project Roadmap
- [x] **Phase 1 — Connector Core**: Local fixture API, isolated HTTP transport (`OrdersHttpClient`), Jackson record parser (`OrderParser`), `SyncCoordinator` deduplication, and 19 JUnit 5 tests.
- [ ] **Phase 2 — Snowflake SQL Pipeline & Status API**: SQL landing/quarantine/merge (`H2WarehouseLoader` + `SnowflakeWarehouseLoader`), commit-before-checkpoint replay safety, and read-only `GET /runs/{runId}` endpoint.
- [ ] **Phase 3 — Performance & AI Incident Triage**: Per-row vs. batched write bottleneck benchmark + regression test, Gemini API incident triage on masked metadata, output validation, and rule-based fallback.
- [ ] **Phase 4 — Evaluation & Demo**: 10-labeled-failure AI vs. rule-based evaluation, unsupported diagnosis analysis, end-to-end demo script, and architecture notes.
