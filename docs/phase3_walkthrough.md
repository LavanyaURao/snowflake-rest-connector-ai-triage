# Phase 3 Deep-Dive Walkthrough: Performance Bottleneck Fix & AI-Assisted Incident Triage

This guide explains everything built in Phase 3 (Requirements 6 & 7) so you can confidently walk through both the **live Snowflake batching speedup** and the **safe, grounded Gemini AI triage pipeline** in interviews.

---

## 1. Bottleneck Diagnosis & Fix (Requirement 6)

### What We Measured
Using `loadDurationMs` and `lastLandingDurationMs` in `JdbcWarehouseLoader`, we compared two modes on the exact same synthetic orders dataset via [`LoadPerformanceBenchmark.java`](../src/main/java/com/ordersync/benchmark/LoadPerformanceBenchmark.java):
- **Baseline (`useBatching = false`)**: Calls `PreparedStatement.executeUpdate()` once per order row.
- **Optimized (`useBatching = true`, `batchSize = 250`)**: Buffers rows with `addBatch()` and flushes with `executeBatch()`.

### Why Real Snowflake Numbers Matter
On **live Snowflake** (25 synthetic orders, `COMPUTE_WH` XSMALL):
- **Baseline (per-row):** `12,470 ms` total (`8,499 ms` in landing, `25` JDBC calls)
- **Optimized (`batchSize=250`):** `3,353 ms` total (`391 ms` in landing, `1` JDBC call)
- **Observed Speedup:** **21.74x faster landing** and **3.72x faster end-to-end load**!

> **Great interview insight:** On local in-memory H2, network latency is `0 ms`, so per-row vs. batched wall-clock time looks small — even though JDBC calls drop by `250x`. Profiling against real cloud Snowflake exposed the true ~340 ms/row HTTPS round-trip bottleneck!

### How the Regression Test Protects It
[`BatchLoadingRegressionTest.java`](../src/test/java/com/ordersync/benchmark/BatchLoadingRegressionTest.java) runs on every `mvn test`:
- Verifies default `JdbcWarehouseLoader` loads 1,000 orders in **4 batch calls** (not `1,000`).
- Verifies per-row and batched modes produce **identical** `ORDERS_FINAL` rows.

Full write-up: [`docs/performance.md`](performance.md).

---

## 2. AI-Assisted Incident Triage Pipeline (Requirement 7)

### Architecture

```mermaid
flowchart LR
    A["RunSummary +\nQuarantinedOrders"] --> B["TriagePayloadBuilder\n& PiiMasker"]
    B -->|"Strictly masked metadata\n(max 5 samples, 0 raw PII)"| C["GeminiTriageClient\n(Interactions REST API)"]
    C --> D{"TriageValidator\n(Schema, PII, Grounding,\nContradiction Checks)"}
    D -->|Valid| E["Return GEMINI_AI\nTriageReport"]
    C -->|Timeout / Error /\nNo API Key| F["RuleBasedTriageEngine\n(Deterministic Fallback)"]
    D -->|Failed Validation| F
    F --> G["Return RULE_BASED_FALLBACK\nwith fallbackReason"]
    E --> H["GET /runs/{runId}\n(RunSummary + triage JSON)"]
    G --> H
```

### Core Guardrails (Why This Design Is Production-Safe)

1. **Warehouse decisions stay 100% under SQL control**
   - The LLM **never** decides whether to accept, reject, merge, or advance checkpoints. Those decisions live exclusively inside `JdbcWarehouseLoader`'s deterministic SQL rules.
2. **Data Minimization & PII Masking (`PiiMasker` + `TriagePayloadBuilder`)**
   - Customer emails are masked (`vip.customer@example.com` → `v***@example.com`).
   - Accidental secrets in error messages (`Basic ...`, `Bearer ...`, `password=...`) are replaced with `[REDACTED]`.
   - Validation examples are capped to at most **5 masked rows**.
3. **Structured JSON Output (`GeminiTriageClient`)**
   - Calls the Gemini Interactions REST API (`POST /v1beta/interactions`, `Api-Revision: 2026-05-20`, default `gemini-2.5-flash`, configurable via `GEMINI_MODEL`) with a strict `response_format` JSON schema (`failure`, `evidence[]`, `nextCheck`) and a bounded `requestTimeout`.
4. **Anti-Hallucination Validation (`TriageValidator`)**
   - Checks required fields and length bounds.
   - Rejects any unmasked email PII accidentally emitted by the model.
   - **Grounding check:** Requires `evidence` to cite at least one real anchor present in `TriageInput` (`runId`, `errorStage`, `errorCode`, counts, or SQL `rejectionReason`).
   - **Contradiction check:** Rejects unsupported diagnoses that contradict real metadata (for example, blaming a `429` rate limit when the run actually failed with `HTTP_401` and `httpRetries = 0`, or claiming rows were quarantined when `rowsRejected = 0`).
5. **Guaranteed Deterministic Fallback (`RuleBasedTriageEngine`)**
   - Whenever Gemini is unconfigured (`MODEL_UNAVAILABLE`), exceeds timeout (`MODEL_TIMEOUT`), returns an HTTP error, or fails `TriageValidator` (`VALIDATION_FAILED`), `IncidentTriageService` seamlessly returns the deterministic rule-based report with `source = "RULE_BASED_FALLBACK"` and an explicit `fallbackReason`.

---

## 3. Backwards-Compatible REST Response (`GET /runs/{runId}`)

`RunStatusServer` uses Jackson's `@JsonUnwrapped` on `RunStatusResponse(RunSummary summary, TriageReport triage)`:
- Every existing Phase 2 top-level field (`runId`, `status`, `pagesFetched`, `rowsAccepted`, `rowsRejected`, `extractDurationMs`, `loadDurationMs`, ...) remains at the root of the JSON.
- The validated `triage` object (`failure`, `evidence`, `nextCheck`, `source`, `fallbackReason`) is returned right alongside it.

---

