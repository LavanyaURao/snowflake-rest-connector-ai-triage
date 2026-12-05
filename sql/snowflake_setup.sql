-- ============================================================================
-- Snowflake Setup Script for Java REST Connector (Orders Sync)
-- Paste this into a Snowsight Worksheet in your Snowflake 30-day free trial
-- and click "Run All".
-- ============================================================================

CREATE WAREHOUSE IF NOT EXISTS COMPUTE_WH
    WAREHOUSE_SIZE = 'XSMALL'
    AUTO_SUSPEND = 60
    AUTO_RESUME = TRUE;

CREATE DATABASE IF NOT EXISTS ORDERS_DB;
CREATE SCHEMA IF NOT EXISTS ORDERS_DB.RAW;

USE WAREHOUSE COMPUTE_WH;
USE DATABASE ORDERS_DB;
USE SCHEMA RAW;

-- 1. Raw landing table (append-per-run staging tagged with run_id)
CREATE TABLE IF NOT EXISTS ORDERS_LANDING (
    RUN_ID            VARCHAR(100)  NOT NULL,
    ORDER_ID          VARCHAR(100),
    CUSTOMER_EMAIL    VARCHAR(255),
    STATUS            VARCHAR(50),
    AMOUNT            DECIMAL(18, 2),
    CURRENCY          VARCHAR(16),
    SOURCE_UPDATED_AT TIMESTAMP_NTZ,
    SOURCE_VERSION    INT,
    LOADED_AT         TIMESTAMP_NTZ DEFAULT CURRENT_TIMESTAMP()
);

-- 2. Quarantine table for rows failing SQL validation rules
CREATE TABLE IF NOT EXISTS ORDERS_QUARANTINE (
    RUN_ID            VARCHAR(100)  NOT NULL,
    ORDER_ID          VARCHAR(100),
    CUSTOMER_EMAIL    VARCHAR(255),
    STATUS            VARCHAR(50),
    AMOUNT            DECIMAL(18, 2),
    CURRENCY          VARCHAR(16),
    SOURCE_UPDATED_AT TIMESTAMP_NTZ,
    SOURCE_VERSION    INT,
    REJECTION_REASON  VARCHAR(500)  NOT NULL,
    QUARANTINED_AT    TIMESTAMP_NTZ DEFAULT CURRENT_TIMESTAMP()
);

-- 3. Final deduplicated orders table (populated via replay-safe SQL MERGE)
CREATE TABLE IF NOT EXISTS ORDERS_FINAL (
    ORDER_ID                VARCHAR(100)  PRIMARY KEY,
    CUSTOMER_EMAIL          VARCHAR(255),
    STATUS                  VARCHAR(50)   NOT NULL,
    AMOUNT                  DECIMAL(18, 2) NOT NULL,
    CURRENCY                VARCHAR(16)   NOT NULL,
    SOURCE_UPDATED_AT       TIMESTAMP_NTZ NOT NULL,
    SOURCE_VERSION          INT           NOT NULL,
    LAST_RUN_ID             VARCHAR(100)  NOT NULL,
    UPDATED_IN_WAREHOUSE_AT TIMESTAMP_NTZ DEFAULT CURRENT_TIMESTAMP()
);

-- 4. Watermark checkpoint table (updated ONLY after successful warehouse commit)
CREATE TABLE IF NOT EXISTS SYNC_CHECKPOINTS (
    PIPELINE_NAME   VARCHAR(100)  PRIMARY KEY,
    LAST_UPDATED_AT TIMESTAMP_NTZ NOT NULL,
    LAST_ORDER_ID   VARCHAR(100)  NOT NULL,
    LAST_RUN_ID     VARCHAR(100)  NOT NULL,
    UPDATED_AT      TIMESTAMP_NTZ DEFAULT CURRENT_TIMESTAMP()
);

-- 5. Run summary audit table (backs GET /runs/{runId} and AI incident triage)
CREATE TABLE IF NOT EXISTS SYNC_RUNS (
    RUN_ID               VARCHAR(100)  PRIMARY KEY,
    STATUS               VARCHAR(32)   NOT NULL,
    PAGES_FETCHED        INT           NOT NULL,
    HTTP_RETRIES         INT           NOT NULL,
    RAW_RECORDS_FETCHED  INT           NOT NULL,
    DEDUPLICATED_RECORDS INT           NOT NULL,
    ROWS_ACCEPTED        INT           NOT NULL,
    ROWS_REJECTED        INT           NOT NULL,
    EXTRACT_DURATION_MS  BIGINT        NOT NULL,
    LOAD_DURATION_MS     BIGINT        NOT NULL,
    ERROR_STAGE          VARCHAR(64),
    ERROR_CODE           VARCHAR(64),
    ERROR_MESSAGE        VARCHAR(2000),
    CURSOR_UPDATED_AT    TIMESTAMP_NTZ,
    CURSOR_ORDER_ID      VARCHAR(100),
    STARTED_AT           TIMESTAMP_NTZ NOT NULL,
    FINISHED_AT          TIMESTAMP_NTZ NOT NULL
);

-- Quick verification queries to run after executing a sync:
-- SELECT * FROM ORDERS_FINAL ORDER BY SOURCE_UPDATED_AT, ORDER_ID;
-- SELECT * FROM ORDERS_QUARANTINE ORDER BY QUARANTINED_AT DESC;
-- SELECT * FROM SYNC_CHECKPOINTS;
-- SELECT * FROM SYNC_RUNS ORDER BY STARTED_AT DESC;
