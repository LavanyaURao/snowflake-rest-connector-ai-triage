# AI vs. Rule-Based Incident Triage Evaluation (10 Labeled Failures)

**Evaluation Mode:** Live Gemini API (`gemini-2.5-flash`) vs. Deterministic Rule-Based Baseline  
**Reproduce Exact Run:** `GEMINI_MODEL=gemini-2.5-flash mvn compile exec:java -Dexec.mainClass=com.ordersync.eval.TriageEvaluationHarness` (matches `GEMINI_MODEL` in `.env.example` and `GeminiTriageClient.DEFAULT_MODEL`; note that Free Tier keys can hit temporary 503/429 spikes on newer models, which transparently trigger `RULE_BASED_FALLBACK`)

## 1. Summary Scorecard

| ID | Scenario | AI Source | AI: Problem | AI: Evidence | AI: Next Check | Rule: Problem | Rule: Evidence | Rule: Next Check |
| --- | --- | --- | :---: | :---: | :---: | :---: | :---: | :---: |
| F01 | HTTP 401 Bad Credentials | `GEMINI_AI` | PASS | PASS | PASS | PASS | PASS | PASS |
| F02 | HTTP 403 Forbidden Access | `GEMINI_AI` | PASS | PASS | PASS | PASS | PASS | PASS |
| F03 | HTTP 429 Rate Limit Exhausted | `GEMINI_AI` | PASS | PASS | PASS | PASS | PASS | PASS |
| F04 | HTTP 503 Upstream Server Outage | `GEMINI_AI` | PASS | PASS | PASS | PASS | PASS | PASS |
| F05 | HTTP Request Timeout Mid-Sync | `GEMINI_AI` | PASS | PASS | PASS | PASS | PASS | PASS |
| F06 | Malformed Truncated JSON on Page 2 | `GEMINI_AI` | PASS | PASS | PASS | PASS | PASS | PASS |
| F07 | Schema Drift: Non-Numeric Amount Field | `GEMINI_AI` | PASS | PASS | PASS | PASS | PASS | PASS |
| F08 | Snowflake Commit Failure Before Checkpoint | `GEMINI_AI` | PASS | PASS | PASS | PASS | PASS | PASS |
| F09 | SQL Quarantine Spike (INVALID_STATUS) | `GEMINI_AI` | PASS | PASS | PASS | PASS | PASS | PASS |
| F10 | Mixed Quarantine (Negative Amount & Missing ID) + Retries | `GEMINI_AI` | PASS | PASS | PASS | PASS | PASS | PASS |

**Totals across 10 labeled failures:**
- **Gemini AI (validated):** Live responses accepted = `10/10` | Identifies Problem = `10/10` | Cites Real Evidence = `10/10` | Useful Next Check = `10/10`
- **Rule-Based Baseline:** Identifies Problem = `10/10` | Cites Real Evidence = `10/10` | Useful Next Check = `10/10`

## 2. Side-by-Side Output Comparison

### F01 — HTTP 401 Bad Credentials
- **Expected Root Cause:** Orders API authentication failed (HTTP 401) and aborted immediately with 0 retries
- **AI Report (`GEMINI_AI`):**
  - *Failure:* The Orders REST connector failed authentication due to an invalid API key or expired credentials.
  - *Evidence:* Run ID eval-f01-auth-401 failed at errorStage EXTRACT_AUTH with errorCode HTTP_401. | Sanitized error message: Authentication failed with HTTP 401 for /api/v1/orders. | Pages fetched and raw records fetched are both 0.
  - *Next Check:* Verify the API credentials and token configuration stored in the connector's secrets manager.
- **Rule-Based Report (`RULE_BASED`):**
  - *Failure:* Orders API authentication failed (HTTP_401) and aborted immediately without retries.
  - *Evidence:* runId=eval-f01-auth-401 failed at stage=EXTRACT_AUTH with errorCode=HTTP_401 | httpRetries=0 (auth failures fail fast by design), pagesFetched=0 | errorMessage=Authentication failed with HTTP 401 for /api/v1/orders
  - *Next Check:* Verify ORDERS_API_USER and ORDERS_API_PASSWORD environment variables, confirm credentials have not expired or rotated, then re-run the sync.

### F02 — HTTP 403 Forbidden Access
- **Expected Root Cause:** Orders API authorization failed (HTTP 403) without retrying
- **AI Report (`GEMINI_AI`):**
  - *Failure:* The Orders REST connector run failed during the extraction authentication stage due to an HTTP 403 Forbidden response.
  - *Evidence:* RunId eval-f02-auth-403 failed at errorStage EXTRACT_AUTH with errorCode HTTP_403. | Sanitized error message: Authentication failed with HTTP 403 for /api/v1/orders. | Pages fetched, raw records, and load duration were all 0.
  - *Next Check:* Verify that the API credentials and authentication tokens configured for the connector are valid and have sufficient permissions to access the /api/v1/orders endpoint.
- **Rule-Based Report (`RULE_BASED`):**
  - *Failure:* Orders API authentication failed (HTTP_403) and aborted immediately without retries.
  - *Evidence:* runId=eval-f02-auth-403 failed at stage=EXTRACT_AUTH with errorCode=HTTP_403 | httpRetries=0 (auth failures fail fast by design), pagesFetched=0 | errorMessage=Authentication failed with HTTP 403 for /api/v1/orders
  - *Next Check:* Verify ORDERS_API_USER and ORDERS_API_PASSWORD environment variables, confirm credentials have not expired or rotated, then re-run the sync.

### F03 — HTTP 429 Rate Limit Exhausted
- **Expected Root Cause:** Upstream rate limit (HTTP 429) persisted past bounded retries
- **AI Report (`GEMINI_AI`):**
  - *Failure:* The extraction stage failed due to persistent HTTP 429 rate limit errors from the Orders REST API after exhausting all retry attempts.
  - *Evidence:* Run ID eval-f03-rate-429 failed at errorStage EXTRACT_TRANSIENT with errorCode HTTP_429. | Sanitized error message: Rate limit (HTTP 429) persisted after 4 attempts.
  - *Next Check:* Check the upstream Orders REST API rate limits and verify if connector concurrency or request pacing needs adjustment.
- **Rule-Based Report (`RULE_BASED`):**
  - *Failure:* Orders API rate limit (HTTP_429) persisted past bounded retries during extraction.
  - *Evidence:* runId=eval-f03-rate-429 failed at stage=EXTRACT_TRANSIENT with errorCode=HTTP_429 | pagesFetched=2, httpRetries=3, extractDurationMs=9450 | errorMessage=Rate limit (HTTP 429) persisted after 4 attempts
  - *Next Check:* Inspect API rate-limit quotas and Retry-After headers, reduce sync concurrency or increase pageSize, then replay from the preserved checkpoint.

### F04 — HTTP 503 Upstream Server Outage
- **Expected Root Cause:** Persistent upstream HTTP 503 service unavailable errors exceeded retries
- **AI Report (`GEMINI_AI`):**
  - *Failure:* The Orders REST connector run failed due to a persistent HTTP 503 transient server error after exhausting all retries.
  - *Evidence:* Run ID eval-f04-server-503 failed at errorStage EXTRACT_TRANSIENT with errorCode HTTP_503. | The connector exhausted 3 HTTP retries after encountering a persistent HTTP 503 error. | Extraction processed 10 raw records over 1820ms, but zero rows reached the load stage.
  - *Next Check:* Check the upstream e-commerce API server health and availability logs to diagnose the source of the 503 service unavailable errors.
- **Rule-Based Report (`RULE_BASED`):**
  - *Failure:* Upstream Orders API returned persistent server errors (HTTP_503) exceeding bounded retries.
  - *Evidence:* runId=eval-f04-server-503 failed at stage=EXTRACT_TRANSIENT with errorCode=HTTP_503 | pagesFetched=1, httpRetries=3, extractDurationMs=1820 | errorMessage=Transient server error HTTP 503 persisted after 4 attempts
  - *Next Check:* Check Orders API upstream health/status logs for HTTP_503 errors and replay the sync once upstream recovers (checkpoint was not advanced).

### F05 — HTTP Request Timeout Mid-Sync
- **Expected Root Cause:** Upstream Orders API timed out across all retry attempts
- **AI Report (`GEMINI_AI`):**
  - *Failure:* The connector run failed during the extraction phase due to a network timeout after multiple retries.
  - *Evidence:* Run ID eval-f05-timeout failed during EXTRACT_TRANSIENT with error code NETWORK_OR_TIMEOUT. | The extraction encountered 3 HTTP retries and timed out after 4 attempts. | Zero rows were accepted or loaded with 0 load duration milliseconds.
  - *Next Check:* Verify the external API endpoint responsiveness and network latency from the connector host.
- **Rule-Based Report (`RULE_BASED`):**
  - *Failure:* Orders API extraction failed due to network error or request timeout (NETWORK_OR_TIMEOUT).
  - *Evidence:* runId=eval-f05-timeout failed at stage=EXTRACT_TRANSIENT with errorCode=NETWORK_OR_TIMEOUT | pagesFetched=3, httpRetries=3, extractDurationMs=31200 | errorMessage=Request timed out after 4 attempts
  - *Next Check:* Verify network reachability and upstream endpoint latency; confirm requestTimeout is sufficient and replay safely.

### F06 — Malformed Truncated JSON on Page 2
- **Expected Root Cause:** JSON parsing failed on page 2 due to truncated/malformed JSON
- **AI Report (`GEMINI_AI`):**
  - *Failure:* The Orders API connector run failed during the payload parsing stage due to a malformed JSON payload and unexpected end-of-input.
  - *Evidence:* Run ID eval-f06-bad-json failed during the PARSE error stage with error code MALFORMED_PAYLOAD. | Extracted 10 raw records with 0 HTTP retries, resulting in 0 rows accepted and 0 rows rejected.
  - *Next Check:* Inspect the raw payload source from the Orders API for truncation or corruption issues in run eval-f06-bad-json.
- **Rule-Based Report (`RULE_BASED`):**
  - *Failure:* Response parsing failed due to malformed JSON or unexpected field types in the Orders API payload.
  - *Evidence:* runId=eval-f06-bad-json failed at stage=PARSE with errorCode=MALFORMED_PAYLOAD | pagesFetched=2, rowsAccepted=0 (aborted before warehouse load) | errorMessage=Failed to parse Orders API JSON payload: Unexpected end-of-input in field value
  - *Next Check:* Inspect the raw Orders API JSON payload for page 2 and check for upstream schema changes or truncated responses.

### F07 — Schema Drift: Non-Numeric Amount Field
- **Expected Root Cause:** Response parser failed binding a malformed order record field type
- **AI Report (`GEMINI_AI`):**
  - *Failure:* The connector run failed during the PARSE stage due to a malformed payload where a string could not be deserialized into a BigDecimal.
  - *Evidence:* Run ID: eval-f07-bad-type | Error Stage: PARSE | Error Code: MALFORMED_PAYLOAD | Error Message: Failed to parse Orders API JSON payload: Cannot deserialize value of type BigDecimal from String "not-a-number"
  - *Next Check:* Inspect the raw Orders API payload source for runId eval-f07-bad-type to identify why invalid non-numeric string data was passed into the BigDecimal field.
- **Rule-Based Report (`RULE_BASED`):**
  - *Failure:* Response parsing failed due to malformed JSON or unexpected field types in the Orders API payload.
  - *Evidence:* runId=eval-f07-bad-type failed at stage=PARSE with errorCode=MALFORMED_PAYLOAD | pagesFetched=1, rowsAccepted=0 (aborted before warehouse load) | errorMessage=Failed to parse Orders API JSON payload: Cannot deserialize value of type BigDecimal from String "not-a-number"
  - *Next Check:* Inspect the raw Orders API JSON payload for page 1 and check for upstream schema changes or truncated responses.

### F08 — Snowflake Commit Failure Before Checkpoint
- **Expected Root Cause:** Warehouse SQL load failed before commit; transaction rolled back and checkpoint preserved
- **AI Report (`GEMINI_AI`):**
  - *Failure:* The connector run failed during the warehouse load stage due to a Snowflake SQL commit error caused by a suspended warehouse or connection reset.
  - *Evidence:* Run ID eval-f08-wh-commit failed at errorStage WAREHOUSE_LOAD with errorCode SQL_COMMIT_ERROR. | The sanitized error message indicates the Snowflake warehouse COMPUTE_WH was suspended or the connection reset before commit.
  - *Next Check:* Verify the operational status and sizing of the Snowflake warehouse COMPUTE_WH to ensure it is active and able to accept incoming transactions.
- **Rule-Based Report (`RULE_BASED`):**
  - *Failure:* Warehouse SQL load failed before commit; transaction was rolled back and the checkpoint was preserved.
  - *Evidence:* runId=eval-f08-wh-commit failed at stage=WAREHOUSE_LOAD with errorCode=SQL_COMMIT_ERROR | pagesFetched=5, deduplicatedRecords=120, loadDurationMs=2850 | errorMessage=Warehouse load failed before commit for run eval-f08-wh-commit: Snowflake warehouse COMPUTE_WH suspended or connection reset
  - *Next Check:* Check Snowflake warehouse status (COMPUTE_WH), role privileges, and JDBC connectivity, then replay the run (checkpoint did not advance).

### F09 — SQL Quarantine Spike (INVALID_STATUS)
- **Expected Root Cause:** Sync succeeded partially while SQL validation quarantined 60 rows with INVALID_STATUS
- **AI Report (`GEMINI_AI`):**
  - *Failure:* The connector run succeeded technically, but rejected 60 out of 100 records because their status was INVALID_STATUS (REFUND_PENDING).
  - *Evidence:* Run ID eval-f09-bad-status processed 100 deduplicated records with 60 rows rejected due to INVALID_STATUS. | Masked validation examples show orders with status REFUND_PENDING failing ingestion.
  - *Next Check:* Review upstream e-commerce order status values against the supported Snowflake schema constraints to determine if REFUND_PENDING should be added to the allowed statuses.
- **Rule-Based Report (`RULE_BASED`):**
  - *Failure:* Sync succeeded with 60 invalid order row(s) quarantined by SQL validation rules.
  - *Evidence:* runId=eval-f09-bad-status status=SUCCEEDED with rowsAccepted=40 and rowsRejected=60 | SQL quarantine reasons observed: INVALID_STATUS (sample orderId=ORD-09001, status=REFUND_PENDING)
  - *Next Check:* Query SELECT * FROM ORDERS_QUARANTINE WHERE RUN_ID = 'eval-f09-bad-status' and notify the upstream Orders API team about INVALID_STATUS.

### F10 — Mixed Quarantine (Negative Amount & Missing ID) + Retries
- **Expected Root Cause:** Sync recovered from 2 HTTP retries while SQL validation quarantined 8 invalid rows
- **AI Report (`GEMINI_AI`):**
  - *Failure:* The connector run succeeded, but 8 out of 20 records were rejected due to upstream data validation errors.
  - *Evidence:* Run eval-f10-mixed processed 20 deduplicated records with 12 rows accepted and 8 rows rejected. | Validation examples show specific rejection reasons including INVALID_AMOUNT, MISSING_ORDER_ID, and MISSING_CURRENCY.
  - *Next Check:* Inspect upstream source order payloads for negative amounts, empty order IDs, and missing currency fields.
- **Rule-Based Report (`RULE_BASED`):**
  - *Failure:* Sync succeeded with 8 invalid order row(s) quarantined by SQL validation rules.
  - *Evidence:* runId=eval-f10-mixed status=SUCCEEDED with rowsAccepted=12 and rowsRejected=8 | SQL quarantine reasons observed: INVALID_AMOUNT, MISSING_ORDER_ID, MISSING_CURRENCY (sample orderId=ORD-10001, status=PAID) | Recovered from 2 transient HTTP retry(s) during extraction
  - *Next Check:* Query SELECT * FROM ORDERS_QUARANTINE WHERE RUN_ID = 'eval-f10-mixed' and notify the upstream Orders API team about INVALID_AMOUNT, MISSING_ORDER_ID, MISSING_CURRENCY.

## 3. Unsupported Diagnosis Case Study & How We Catch It

### The Unsupported Diagnosis
Consider incident **F01 (`eval-f01-auth-401`)**, where the run failed immediately with `errorStage=EXTRACT_AUTH`, `errorCode=HTTP_401`, and `httpRetries=0`. An unguarded LLM can produce a plausible-sounding but **unsupported diagnosis** such as:

> *Failure:* "Orders API rate limit (HTTP 429) exhausted retries during sync extraction."  
> *Next Check:* "Lower sync concurrency and increase Retry-After backoff."

This diagnosis is dangerous in production because it sends an on-call engineer tuning retry backoffs instead of rotating expired API credentials.

### How Our Guardrail Catches It
`TriageValidator.validate(report, input)` runs deterministic cross-checks against the ground-truth `TriageInput` before any AI report is returned:
1. **Contradiction check:** Rejects any report whose `failure` blames rate limiting (`429` / `throttl`) when `errorStage=EXTRACT_AUTH` (`HTTP_401`/`HTTP_403`) or `httpRetries=0`.
2. **Evidence grounding check:** Requires `evidence` to cite at least one concrete anchor present in `TriageInput` (`runId`, `errorStage`, `errorCode`, non-zero counts, or SQL `rejectionReason`).
3. **PII check:** Rejects any output containing an unmasked email address.
4. **Verified Result on Case F01:** `valid=false`, reason = `Contradicts EXTRACT_AUTH metadata by blaming rate limit or warehouse SQL failure` → `IncidentTriageService` automatically substitutes `RULE_BASED_FALLBACK`.

*(Also note a subtle practical insight observed in live evaluation: Gemini excels at summarizing combined/nuanced signals like F09/F10 in natural language, whereas the rule-based engine names exact connector environment variables like `ORDERS_API_USER`/`ORDERS_API_PASSWORD` and exact Snowflake table queries like `SELECT * FROM ORDERS_QUARANTINE WHERE RUN_ID = '...'`.)*
