# High-Level Design (HLD): Java REST Connector for Snowflake with AI-Assisted Incident Triage

This document captures the end-to-end architecture, transaction boundaries, and AI safety guardrails of the **Orders REST → Snowflake Connector**.

---

## 1. System High-Level Architecture

![High-Level Architecture](architecture_hld.png)

```mermaid
flowchart LR
    subgraph Source["Source System"]
        API["Orders REST API\n(HTTP Basic Auth, Paginated JSON,\nFault Injection Fixture)"]
    end

    subgraph Connector["Java 17 Connector Core"]
        HTTP["OrdersHttpClient\n(Timeouts, Exponential Backoff,\nRetry-After 429, Fast 401/403 Fail)"]
        PARSE["OrderParser\n(Jackson -> Typed Java Records)"]
        SYNC["SyncCoordinator\n(Pagination Loop, LinkedHashMap Dedup,\nComposite Cursor, Run Metrics)"]
    end

    subgraph Warehouse["Snowflake Cloud Warehouse / Local H2 SQL"]
        LAND["ORDERS_LANDING\n(Batched JDBC Staging + run_id)"]
        SQLVAL{"SQL Validation Rules\n(Required Fields & Allowed Statuses)"}
        QUAR["ORDERS_QUARANTINE\n(Invalid Rows + rejection_reason)"]
        FINAL["ORDERS_FINAL\n(Replay-Safe SQL MERGE by\norder_id, updated_at, version)"]
        CKPT["SYNC_CHECKPOINTS\n(Composite Cursor:\nupdated_at, order_id)"]
        RUNS["SYNC_RUNS\n(Audit Metrics & Error Metadata)"]
    end

    subgraph Triage["Observability & AI Incident Triage"]
        REST["RunStatusServer\n(Read-Only REST: GET /runs/{runId}\n+ Ops Dashboard at GET /)"]
        MASK["TriagePayloadBuilder & PiiMasker\n(Structured Metadata + Max 5 Masked Samples)"]
        GEMINI["GeminiTriageClient\n(Interactions REST API:\ngemini-3.8-flash, Strict JSON)"]
        VALID{"TriageValidator\n(Schema, PII, Grounding,\nContradiction Checks)"}
        RULES["RuleBasedTriageEngine\n(Deterministic Baseline & Fallback)"]
        OPS["Ops Engineer / Browser\n(Light & Dark Ops Console)"]
    end

    API --> HTTP
    HTTP --> PARSE
    PARSE --> SYNC
    SYNC -->|"Batched JDBC (batchSize=250)"| LAND
    SYNC -->|"Audit on Success & Failure"| RUNS

    LAND --> SQLVAL
    SQLVAL -->|"Invalid Rows"| QUAR
    SQLVAL -->|"Valid Rows"| FINAL
    FINAL -->|"Commit Tx 1 -> Then Update Tx 2"| CKPT
    CKPT -.->|"Read Last Cursor on Next Run"| SYNC

    RUNS --> REST
    QUAR --> MASK
    RUNS --> MASK
    MASK --> GEMINI
    GEMINI --> VALID
    VALID -->|"Pass"| REST
    VALID -->|"Fail Validation"| RULES
    GEMINI -.->|"Timeout / Unavailable"| RULES
    RULES --> REST
    REST --> OPS
```

---

## 2. Replay-Safe Extraction & Two-Transaction Commit Flow

```mermaid
sequenceDiagram
    participant SC as SyncCoordinator
    participant HC as OrdersHttpClient
    participant API as Orders REST API
    participant WH as JdbcWarehouseLoader (Snowflake / H2)

    SC->>WH: Read last WatermarkCursor (updated_at, order_id)
    loop Paginated Extraction (page 1..N)
        SC->>HC: fetchOrdersPage(page, pageSize, cursor)
        HC->>API: GET /api/v1/orders (Basic Auth)
        alt 401 / 403 Unauthorized
            API-->>HC: 401 Unauthorized
            HC-->>SC: Throw AuthenticationException (0 retries)
            SC->>WH: Persist FAILED RunSummary to SYNC_RUNS
        else 429 Rate Limit / 503 Transient
            API-->>HC: 429 (Retry-After) or 503
            Note over HC: Sleep Retry-After or bounded backoff, retry
            HC->>API: Retry GET /api/v1/orders
        end
        API-->>HC: 200 OK (JSON page)
        Note over SC: Parse via Jackson & deduplicate by orderId in LinkedHashMap
    end

    SC->>WH: loadBatch(runId, dedupedOrders, highestCursor)
    rect rgba(240, 245, 255, 0.5)
        Note over WH: Transaction 1 (Warehouse Data)
        WH->>WH: Batched INSERT into ORDERS_LANDING (batchSize=250)
        WH->>WH: SQL Validation -> INSERT invalid rows into ORDERS_QUARANTINE
        WH->>WH: Replay-safe MERGE valid rows into ORDERS_FINAL
        alt Pre-Commit Failure / Crash
            WH->>WH: ROLLBACK Transaction 1 (Checkpoint untouched!)
            WH-->>SC: Throw WarehouseLoadException
            SC->>WH: Persist FAILED RunSummary to SYNC_RUNS
        else Commit Succeeds
            WH->>WH: COMMIT Transaction 1
        end
    end

    rect rgba(236, 253, 243, 0.6)
        Note over WH: Transaction 2 (Checkpoint Commit)
        WH->>WH: Upsert SYNC_CHECKPOINTS with (updated_at, order_id)
        WH->>WH: COMMIT Transaction 2
    end
    SC->>WH: Persist SUCCEEDED RunSummary to SYNC_RUNS
```

---

## 3. AI Incident Triage & Guardrail Pipeline

```mermaid
flowchart TD
    IN["RunSummary + QuarantinedOrders"] --> P["TriagePayloadBuilder & PiiMasker\n(Mask emails -> a***@domain.com,\nRedact tokens/passwords, Cap to 5 samples)"]
    P --> G["GeminiTriageClient\n(POST /v1beta/interactions,\nBounded Timeout, Strict JSON Schema)"]
    G -->|"Timeout / HTTP Error / No Key"| FB["RuleBasedTriageEngine\n(source = RULE_BASED_FALLBACK)"]
    G -->|"Structured JSON Response"| V{"TriageValidator\n1. Schema & Length Bounds\n2. Zero Unmasked Email PII\n3. Cites Real Run Evidence\n4. No Metadata Contradictions"}
    V -->|"Valid"| OK["Return AI TriageReport\n(source = GEMINI_AI)"]
    V -->|"Hallucination / Invalid"| FB
    OK --> OUT["GET /runs/{runId} & Ops Dashboard\n(Returned Side-by-Side with Rule-Based Baseline)"]
    FB --> OUT
```

---

## 4. Component Summary & Architectural Decisions

| Layer | Component | Key Responsibility | Key Design Choice |
| --- | --- | --- | --- |
| **Source** | `OrdersFixtureServer` | Authenticated paginated JSON orders API | Real local HTTP server (`HttpServer`) with programmable fault queues (`401`, `429`, `503`, timeout, bad JSON) |
| **Transport** | `OrdersHttpClient` | HTTP Basic Auth, timeouts, retries | Injectable `Sleeper` for fast deterministic retry tests; fail-fast `401`/`403` (0 retries); honors `Retry-After` |
| **Parsing** | `OrderParser` | JSON → typed Java 17 `record`s | Separates syntax/type corruption (abort before load) from business-rule errors (quarantined in SQL) |
| **Orchestration** | `SyncCoordinator` | Pagination, deduplication, audit summaries | `LinkedHashMap` dedup ($O(N)$ time, $O(U)$ space); persists `RunSummary` on both success and failure |
| **Warehouse** | `JdbcWarehouseLoader` | Batched staging, SQL quarantine, `MERGE`, checkpoints | Dual-target (live Snowflake JDBC + H2 SQL tests); **21.74x** landing speedup via `executeBatch(250)`; commit-before-checkpoint |
| **Triage & API** | `IncidentTriageService`, `RunStatusServer` | Masked Gemini triage, validation, read-only REST + UI | Warehouse decisions stay under SQL control; `TriageValidator` blocks hallucinations; guaranteed rule-based fallback |
