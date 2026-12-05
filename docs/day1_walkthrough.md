# Day 1 Deep-Dive Walkthrough: What We Built, Why, and How It Works

This guide explains everything built in Day 1 of the **Java REST Connector for Snowflake** project—plainly, file by file, and connected to the engineering decisions you'll explain in interviews.

---

## 1. The Big Picture: What Happens During a Sync?

Imagine an e-commerce store has an **Orders API** that returns orders in pages (e.g., 2 orders per page). Our connector's job is to safely pull every page, handle flaky networks without duplicating data, and hand clean records to the warehouse.

Here is the exact journey of a single `coordinator.runSync("demo-run-001")` call:

```mermaid
sequenceDiagram
    participant SC as SyncCoordinator
    participant HC as OrdersHttpClient
    participant API as OrdersFixtureServer
    participant P as OrderParser
    participant WL as WarehouseLoader

    SC->>WL: 1. readCheckpoint() (where did we stop last time?)
    loop While hasMore == true
        SC->>HC: 2. fetchOrdersPage(page, pageSize, cursor)
        HC->>API: GET /api/v1/orders?page=1&pageSize=2 (Basic Auth)
        alt 503 or Timeout
            API-->>HC: 503 Service Unavailable
            Note over HC: Sleep exponential backoff & retry (bounded)
            HC->>API: Retry GET /api/v1/orders
        else 429 Rate Limited
            API-->>HC: 429 + Retry-After: 1
            Note over HC: Sleep exact Retry-After seconds & retry
            HC->>API: Retry GET /api/v1/orders
        else 401 Unauthorized
            API-->>HC: 401 Unauthorized
            HC-->>SC: Throw AuthenticationException immediately (0 retries)
        end
        API-->>HC: 200 OK (JSON string)
        HC-->>SC: HttpPageResponse(body, retriesUsed, elapsedMs)
        SC->>P: 3. parsePage(rawJson)
        P-->>SC: OrdersPage(List<OrderRecord>, nextPage, hasMore)
        Note over SC: 4. Deduplicate by orderId in LinkedHashMap<br/>and track highest (updatedAt, orderId) cursor
    end
    SC->>WL: 5. loadBatch(runId, dedupedOrders, highestCursor)
    WL-->>SC: LoadResult(accepted, rejected, loadDurationMs)
```

---

## 2. Why We Split the Code Into 6 Packages

One of the core requirements is:
> *"Separate HTTP transport, response parsing, and warehouse loading so each can be tested in isolation."*

If we had put HTTP calls, JSON parsing, retry loops, and database writes inside one giant 400-line class:
- You couldn't test JSON parsing without spinning up an HTTP server.
- You couldn't test HTTP retries without connecting to Snowflake.
- Swapping the in-memory test store for real Snowflake on Day 2 would require rewriting the sync loop.

Instead, every package has **one clear responsibility**:

| Package | Files | Responsibility | Tested In Isolation By |
| --- | --- | --- | --- |
| `model` | `OrderRecord`, `OrdersPage`, `WatermarkCursor`, `SyncResult` | Immutable data shapes passed between layers | Used everywhere |
| `fixture` | `OrdersFixtureServer`, `FixtureFault`, `SyntheticOrderFactory` | Local fake Orders API with Basic Auth & programmable errors | Used by HTTP & Sync tests + demos |
| `http` | `OrdersTransport`, `OrdersHttpClient`, `HttpPageResponse`, `Sleeper`, exceptions | Talks HTTP, sends Basic Auth, handles timeouts/retries/`Retry-After` | `OrdersHttpClientTest` (no parser or DB!) |
| `parser` | `OrderParser`, `OrderParseException` | Turns raw JSON string into typed Java `record`s | `OrderParserTest` (no HTTP or DB!) |
| `warehouse` | `WarehouseLoader`, `LoadResult`, `InMemoryWarehouseLoader` | Saves records and checkpoints to the target store | Swappable (Day 1: memory; Day 2: H2 & Snowflake) |
| `sync` | `SyncCoordinator` | Loops over pages, deduplicates orders, calls `WarehouseLoader` | `SyncCoordinatorTest` |

---

## 3. File-by-File Deep Dive

### A. Project Config (`pom.xml`, `.env.example`, `.gitignore`)
- **`pom.xml`** (Maven configuration):
  - Targets **Java 17** (`<maven.compiler.release>17</maven.compiler.release>`).
  - Pulls in **Jackson** (`jackson-databind` + `jackson-datatype-jsr310` for `Instant` ISO-8601 timestamps), **SLF4J** for clean structured logging, and **JUnit 5** (`junit-jupiter`) for tests.
- **`.env.example` & `.gitignore`**:
  - Credentials (`ORDERS_API_PASSWORD`, future `SNOWFLAKE_PASSWORD`, `GEMINI_API_KEY`) are read from environment variables—never hardcoded into source code.
  - `.gitignore` ensures `.env` and Maven's `target/` build folder are never committed to Git.

---

### B. Data Models (`src/main/java/com/ordersync/model/`)

1. **`OrderRecord.java`** — Java 17 `record`
   - Why a `record`? Java automatically generates immutable fields, constructor, getters (`order.orderId()`), `equals()`, `hashCode()`, and `toString()` with zero boilerplate.
   - **Why `BigDecimal` for `amount`?** Never use `double`/`float` for money—binary floating point turns `0.1 + 0.2` into `0.30000000000000004`. `BigDecimal` preserves exact decimal cents.
   - **Why `Instant` for `updatedAt`?** Always represents an unambiguous UTC timestamp (`2026-01-10T10:01:00Z`), avoiding timezone bugs between your laptop, the API, and Snowflake.
   - **`isNewerThan(OrderRecord other)`**: Compares `updatedAt` first, then `version` as a tie-breaker. Used during deduplication and merges so a stale/out-of-order update never overwrites a newer order state.

2. **`OrdersPage.java`**
   - Represents the JSON wrapper returned by one API call: `orders` list, `page`, `pageSize`, `nextPage`, and `hasMore`.

3. **`WatermarkCursor.java`**
   - Holds `(Instant updatedAt, String orderId)` and implements `Comparable<WatermarkCursor>`.
   - **Why both timestamp AND `orderId`?** Suppose two orders (`ORD-00010` and `ORD-00011`) both have `updatedAt = 10:05:00Z`. If your checkpoint only stored `updatedAt`, asking for `updatedAt > 10:05:00Z` could skip `ORD-00011`, while `updatedAt >= 10:05:00Z` re-fetches ties. Ordering by `(updatedAt, orderId)` makes the cursor deterministic and replay-safe!

4. **`SyncResult.java`**
   - Captures metrics from one sync run (`pagesFetched`, `httpRetries`, `rawRecordsFetched`, `deduplicatedRecords`, `rowsAccepted`, `rowsRejected`, `extractDurationMs`, `loadDurationMs`, `lastCursor`). On Day 2, this becomes the foundation for `GET /runs/{runId}` and Day 3's AI incident triage!

---

### C. Local Orders Fixture Server (`src/main/java/com/ordersync/fixture/`)

Why build a real local HTTP server instead of just mocking Java methods?
Because mocking `HttpClient` hides real HTTP bugs (malformed Basic Auth headers, URL query encoding, `Retry-After` header parsing, real socket timeouts). JDK 17 ships with `com.sun.net.httpserver.HttpServer`, so we get a real HTTP server with zero extra libraries!

- **`SyntheticOrderFactory.java`**: Generates deterministic fake orders (`ORD-00001`, `ORD-00002`, ...) with predictable emails, amounts, statuses, and timestamps so tests are 100% repeatable.
- **`FixtureFault.java`**: A `record` with factory methods describing injectable faults:
  - `FixtureFault.rateLimit(3)` → returns HTTP `429` + header `Retry-After: 3`
  - `FixtureFault.transientServerError(503)` → returns HTTP `503`
  - `FixtureFault.malformedJson()` → returns HTTP `200` with truncated broken JSON
  - `FixtureFault.malformedRecord()` → returns valid JSON envelope where `"amount": "not-a-number"`
  - `FixtureFault.slowResponse(350)` → delays 350ms to trigger client read timeout
- **`OrdersFixtureServer.java`**:
  - Listens on `127.0.0.1` (`port = 0` in tests tells macOS to assign any free ephemeral port so tests never collide!).
  - Checks `Authorization: Basic <base64(user:pass)>` on every request; rejects bad/missing creds with `401 Unauthorized`.
  - Sorts orders stably by `(updatedAt, orderId)` and slices them into pages (`page`, `pageSize`).
  - Supports **queued faults** (`enqueueFault(...)` or `enqueueFaultForPage(2, ...)`). Because they live in a FIFO queue, a queued `503` fails the *first* call to page 2 and is popped off the queue—so the retry succeeds!
  - Tracks `totalRequests` and `pageRequestCounts` so tests can prove exact retry counts.
  - **Bug we caught & fixed live**: `Executors.newCachedThreadPool()` creates non-daemon threads that kept the JVM alive for 60 seconds after `Day1DemoMain` finished. Storing the `ExecutorService` and calling `executor.shutdownNow()` inside `close()` made the process exit immediately!

---

### D. HTTP Transport Layer (`src/main/java/com/ordersync/http/`)

- **`OrdersTransport.java`**: A 1-method interface (`fetchOrdersPage(page, pageSize, cursor)`). Because `SyncCoordinator` depends on this *interface* rather than `OrdersHttpClient` directly, we could test cross-page duplicate orders in `SyncCoordinatorTest` with a tiny 2-page lambda stub!
- **`Sleeper.java`**: A 1-method functional interface (`void sleep(Duration)`).
  - **In production**: calls `Thread.sleep(...)`.
  - **In tests**: records the requested `Duration` into a `List<Duration>` without actually sleeping!
  - That's why `OrdersHttpClientTest.respectsRetryAfterHeaderOnRateLimit()` verifies the client waited **exactly 3 seconds** (`Duration.ofSeconds(3)`) while the test itself runs in `< 50 ms`!
- **Typed Exceptions**:
  - `AuthenticationException` (`401`/`403`) — **Fail fast, 0 retries.** Retrying a bad password will never succeed and can trigger account lockouts or alert floods.
  - `ApiClientException` (other `4xx`, like `400`/`404`) — **Fail fast, 0 retries.** Indicates a bug in the request URL/parameters.
  - `TransientApiException` (`429`, `5xx`, `HttpTimeoutException`, `IOException`) — **Retried up to `maxRetries`**, only thrown if all attempts fail.
- **`OrdersHttpClient.java`**:
  - Uses Java 17's built-in `java.net.http.HttpClient` with explicit `connectTimeout` and per-request `requestTimeout`.
  - Encodes `username:password` into Base64 once in the constructor for the `Authorization: Basic ...` header.
  - **Retry loop (`for (int attempt = 0; attempt <= maxRetries; attempt++)`)**:
    - `2xx` → return `HttpPageResponse(status, body, retriesUsed, elapsedMs)`.
    - `401`/`403` → throw `AuthenticationException` immediately.
    - `429` → parse `Retry-After` header (seconds); if missing, fall back to exponential backoff; sleep and retry.
    - `5xx` / timeout / network I/O → compute exponential backoff (`initialBackoff * 2^attempt`, capped at `maxBackoff`), sleep, increment `retriesUsed`, and retry.

---

### E. JSON Parsing Layer (`src/main/java/com/ordersync/parser/`)

- **`OrderParser.java`**:
  - Configures Jackson's `ObjectMapper` with `JavaTimeModule` (so ISO-8601 strings bind to `Instant`) and `FAIL_ON_UNKNOWN_PROPERTIES = false` (so if the Orders API adds a new optional field tomorrow, our connector doesn't crash!).
  - Checks for empty body, missing `"orders"` array, null elements inside `"orders"`, or Jackson `JsonProcessingException` (broken JSON syntax, `"amount": "not-a-number"`, invalid timestamp) and throws `OrderParseException`.
- **Important Design Distinction (Day 1 vs. Day 2)**:
  - **Malformed JSON / wrong data type** (e.g., `"amount": "abc"` or truncated JSON) → **caught here in `OrderParser`**. The API response itself is corrupt, so we abort *before* touching the warehouse.
  - **Valid JSON that breaks a business rule** (e.g., `"status": "UNKNOWN"` or `"amount": -10.00`) → **parses cleanly into `OrderRecord`** so Day 2's SQL pipeline can land it in `orders_landing` and route it into `orders_quarantine` with a rejection reason!

---

### F. Sync Orchestration & Deduplication (`src/main/java/com/ordersync/sync/SyncCoordinator.java`)

`SyncCoordinator` ties the layers together without knowing any HTTP or SQL details:
1. Reads the previous `WatermarkCursor` from `WarehouseLoader.readCheckpoint()`.
2. Loops starting at `page = 1`:
   - Calls `transport.fetchOrdersPage(...)`, adds `retriesUsed` to `totalRetries`.
   - Calls `parser.parsePage(response.body())`.
   - Inserts each record into `Map<String, OrderRecord> deduplicatedById = new LinkedHashMap<>()`:
     ```java
     deduplicatedById.merge(
         order.orderId(),
         order,
         (existing, incoming) -> incoming.isNewerThan(existing) ? incoming : existing
     );
     ```
     - **Why?** During pagination (or retries), an order might be updated between page 1 and page 2 and show up twice. `merge()` keeps only the latest `(updatedAt, version)` for each `orderId`.
     - **Why `LinkedHashMap`?** Preserves insertion order while giving $O(1)$ average lookup/insert → **$O(N)$ time** and **$O(U)$ memory** ($N$ = total records fetched, $U$ = unique order IDs).
     - **What if `orderId` is null/blank?** Stored in `missingIdRecords` instead of being dropped, so Day 2's SQL quarantine still records and flags the bad row!
   - Tracks `highestCursor` (`max(updatedAt, orderId)`).
   - Stops when `!parsedPage.hasMore() || pageOrders.isEmpty()` (the `pageOrders.isEmpty()` guard prevents an infinite loop if a buggy API ever sends an empty page with `hasMore: true`).
3. Passes the deduplicated list and `highestCursor` to `warehouseLoader.loadBatch(...)`.
4. Returns `SyncResult` with full counts and `extractDurationMs` / `loadDurationMs` timings.

---

### G. Warehouse Boundary (`src/main/java/com/ordersync/warehouse/`)

- **`WarehouseLoader.java`**: Interface with just two methods:
  - `readCheckpoint()`
  - `loadBatch(runId, orders, nextCursor)`
- **`InMemoryWarehouseLoader.java`**: Our Day 1 stand-in so we can run and test everything today. On Day 2, we will implement `H2WarehouseLoader` and `SnowflakeWarehouseLoader` against this **exact same interface**—zero changes needed in `OrdersHttpClient`, `OrderParser`, or `SyncCoordinator`!

---

## 4. Decoding the Tests & Live Demo Output

### All 19 JUnit 5 Tests
1. **`OrderParserTest` (6 tests — pure unit tests, no HTTP/DB)**
   - Valid paginated JSON → typed `OrderRecord`s
   - Empty page (`"orders": []`)
   - Truncated JSON → `OrderParseException`
   - Non-numeric `amount` → `OrderParseException`
   - Invalid `updatedAt` timestamp → `OrderParseException`
   - Missing `"orders"` array → `OrderParseException`
2. **`OrdersHttpClientTest` (6 tests — transport + fixture server only)**
   - Valid Basic Auth happy path (`200`, 0 retries)
   - Bad password → `AuthenticationException` (`401`), **exact 1 request, 0 sleeps**
   - `429` with `Retry-After: 3` → sleeps exact `3000 ms` and succeeds on retry
   - `503` followed by `500` → sleeps `100 ms`, then `200 ms` (exponential backoff), then succeeds
   - Persistent `503` beyond `maxRetries = 2` → throws `TransientApiException` after exact `3` attempts
   - Slow response (`350 ms`) exceeding `requestTimeout = 120 ms` → retries and recovers
3. **`SyncCoordinatorTest` (7 tests — full Day 1 pipeline)**
   - 5 orders with `pageSize = 2` → fetches 3 pages, loads 5 orders, advances cursor to `ORD-00005`
   - Empty dataset → fetches 1 page, loads 0 orders, cursor stays null
   - Injected `503` on page 2 + `429` on page 3 → recovers cleanly with `retries = 2` and **5 unique orders loaded once** (no duplicates!)
   - Overlapping `ORD-00002` on page 1 (`PENDING`, v1) and page 2 (`SHIPPED`, v2) → collapses 3 raw records into 2 unique orders, keeping `SHIPPED` v2
   - Malformed JSON on page 2 → throws `OrderParseException`, **warehouse untouched (`loadCalls == 0`)**
   - Malformed record on page 1 → throws `OrderParseException`, **warehouse untouched**
   - Bad credentials → throws `AuthenticationException` after 1 request, **warehouse untouched**

### What `Day1DemoMain` Demonstrated Live
```text
[1] Running authenticated multi-page sync (5 orders, pageSize=2)...
    Result: pages=3, retries=0, loaded=5, cursor=WatermarkCursor[updatedAt=2026-01-10T10:05:00Z, orderId=ORD-00005]
```
→ Authenticated cleanly, paginated 3 pages (2 + 2 + 1 orders), and recorded the watermark at the last order.

```text
[2] Testing bad credentials (must fail fast with 0 retries)...
    Caught AuthenticationException (HTTP 401) after 1 request(s) -> 0 retries!
```
→ Wrong password failed immediately on request #1 without burning retries or sleeping.

```text
[3] Injecting HTTP 503 on page 2 and HTTP 429 (Retry-After: 1s) on page 3...
  [Backoff] Sleeping 100 ms before retry...
  [Backoff] Sleeping 1000 ms before retry...
    Recovered! pages=3, retries=2, uniqueOrdersInWarehouse=5
```
→ Hit a simulated `503` on page 2 (backed off `100 ms`), then hit a `429` on page 3 (obeyed `Retry-After: 1` = `1000 ms`), finished all 3 pages, and ended with **exactly 5 unique orders** in the warehouse.

---

## 5. Quick Self-Check Before Day 2 (Interview Practice)

Try answering these 5 questions in your own words:
1. **Why do we retry `503` and `429`, but NOT `401`?**
   *(Hint: transient vs. permanent failure; account lockouts / fast feedback.)*
2. **How did we test a 3-second `Retry-After` delay without making our unit tests take 3+ seconds?**
   *(Hint: `Sleeper` dependency injection.)*
3. **Why does `WatermarkCursor` store `(updatedAt, orderId)` instead of just `updatedAt`?**
   *(Hint: two orders updated in the same second.)*
4. **What is the difference between an error caught by `OrderParser` vs. an error quarantined in SQL on Day 2?**
   *(Hint: corrupt JSON/types vs. structurally valid JSON violating business rules like invalid status.)*
5. **What is the time and space complexity of `deduplicatedById` in `SyncCoordinator`, and what breaks if a sync has 50 million orders?**
   *(Hint: $O(N)$ time, $O(U)$ memory — if $U$ exceeds RAM, we'd stream pages directly into Snowflake `orders_landing` and deduplicate in SQL instead of buffering all pages in Java!)*
