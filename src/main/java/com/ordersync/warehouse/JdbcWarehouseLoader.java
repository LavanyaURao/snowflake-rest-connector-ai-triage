package com.ordersync.warehouse;

import com.ordersync.model.OrderRecord;
import com.ordersync.model.QuarantinedOrder;
import com.ordersync.model.RunSummary;
import com.ordersync.model.WatermarkCursor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Properties;
import java.util.TimeZone;

/**
 * JDBC implementation of {@link WarehouseLoader} and {@link RunSummaryStore}.
 * Executes the full ELT pipeline in SQL:
 * 1) Land raw rows tagged with run_id into orders_landing (batched or per-row)
 * 2) Validate required fields and allowed statuses in SQL -> route invalid rows to orders_quarantine
 * 3) Replay-safe MERGE of accepted rows into orders_final by order_id + (source_updated_at, source_version)
 * 4) Commit warehouse data transaction first
 * 5) Save composite watermark cursor (updated_at, order_id) to sync_checkpoints ONLY after commit succeeds
 *
 * Works against both real Snowflake JDBC (via environment variables) and in-memory H2 SQL for fast JUnit tests.
 */
public class JdbcWarehouseLoader implements WarehouseLoader, RunSummaryStore, QuarantineReader {

    private static final Logger log = LoggerFactory.getLogger(JdbcWarehouseLoader.class);
    private static final String DEFAULT_PIPELINE_NAME = "orders_sync";

    public enum Dialect {
        H2,
        SNOWFLAKE
    }

    @FunctionalInterface
    public interface ConnectionSupplier {
        Connection get() throws SQLException;
    }

    private final ConnectionSupplier connectionSupplier;
    private final Dialect dialect;
    private final String pipelineName;
    private volatile boolean useBatching;
    private volatile int batchSize;
    private volatile Runnable beforeCommitHook = () -> { };
    private volatile long lastLandingWriteCalls = 0;
    private volatile long lastLandingDurationMs = 0;

    public JdbcWarehouseLoader(ConnectionSupplier connectionSupplier, Dialect dialect) {
        this(connectionSupplier, dialect, DEFAULT_PIPELINE_NAME, true, 250);
    }

    public JdbcWarehouseLoader(
            ConnectionSupplier connectionSupplier,
            Dialect dialect,
            String pipelineName,
            boolean useBatching,
            int batchSize
    ) {
        this.connectionSupplier = Objects.requireNonNull(connectionSupplier, "connectionSupplier must not be null");
        this.dialect = Objects.requireNonNull(dialect, "dialect must not be null");
        this.pipelineName = Objects.requireNonNull(pipelineName, "pipelineName must not be null");
        if (batchSize < 1) {
            throw new IllegalArgumentException("batchSize must be >= 1");
        }
        this.useBatching = useBatching;
        this.batchSize = batchSize;
    }

    /**
     * Creates an H2 in-memory SQL warehouse loader ideal for fast, zero-cost JUnit tests and local demos.
     */
    public static JdbcWarehouseLoader forH2InMemory(String dbName) {
        String url = "jdbc:h2:mem:" + dbName + ";DB_CLOSE_DELAY=-1;DATABASE_TO_UPPER=TRUE";
        JdbcWarehouseLoader loader = new JdbcWarehouseLoader(
                () -> DriverManager.getConnection(url, "sa", ""),
                Dialect.H2
        );
        loader.ensureSchema();
        return loader;
    }

    /**
     * Creates a live Snowflake JDBC warehouse loader configured strictly from environment variables.
     * Automatically bootstraps the warehouse, database, schema, and all 5 tables if they do not exist yet.
     */
    public static JdbcWarehouseLoader forSnowflakeFromEnv() {
        String host = normalizeSnowflakeHost(requireEnv("SNOWFLAKE_ACCOUNT"));
        String user = requireEnv("SNOWFLAKE_USER").trim();
        String password = requireEnv("SNOWFLAKE_PASSWORD");
        String warehouse = sanitizeIdentifier(System.getenv().getOrDefault("SNOWFLAKE_WAREHOUSE", "COMPUTE_WH"));
        String database = sanitizeIdentifier(System.getenv().getOrDefault("SNOWFLAKE_DATABASE", "ORDERS_DB"));
        String schema = sanitizeIdentifier(System.getenv().getOrDefault("SNOWFLAKE_SCHEMA", "RAW"));
        String authenticator = System.getenv("SNOWFLAKE_AUTHENTICATOR");

        String jdbcUrl = "jdbc:snowflake://" + host + "/";

        // Step 1: Bootstrap warehouse, database, and schema on an unscoped connection
        Properties bootstrapProps = new Properties();
        bootstrapProps.put("user", user);
        bootstrapProps.put("password", password);
        if (authenticator != null && !authenticator.isBlank()) {
            bootstrapProps.put("authenticator", authenticator.trim());
        }
        try (Connection conn = DriverManager.getConnection(jdbcUrl, bootstrapProps);
             Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE WAREHOUSE IF NOT EXISTS " + warehouse
                    + " WAREHOUSE_SIZE = 'XSMALL' AUTO_SUSPEND = 60 AUTO_RESUME = TRUE");
            stmt.execute("CREATE DATABASE IF NOT EXISTS " + database);
            stmt.execute("CREATE SCHEMA IF NOT EXISTS " + database + "." + schema);
        } catch (SQLException e) {
            throw new WarehouseLoadException("Failed to bootstrap Snowflake warehouse/database/schema: " + e.getMessage(), e);
        }

        // Step 2: Scoped connection properties for all table creation & sync operations
        Properties props = new Properties();
        props.put("user", user);
        props.put("password", password);
        props.put("warehouse", warehouse);
        props.put("db", database);
        props.put("schema", schema);
        // Use JSON result format so Java 17+ works cleanly without requiring Apache Arrow --add-opens JVM flags
        props.put("JDBC_QUERY_RESULT_FORMAT", "JSON");
        // Pin Snowflake session timezone to UTC so TIMESTAMP_NTZ matches Java Instant without UTC-8 drift
        props.put("TIMEZONE", "UTC");
        if (authenticator != null && !authenticator.isBlank()) {
            props.put("authenticator", authenticator.trim());
        }

        JdbcWarehouseLoader loader = new JdbcWarehouseLoader(
                () -> DriverManager.getConnection(jdbcUrl, props),
                Dialect.SNOWFLAKE
        );
        loader.ensureSchema();
        return loader;
    }

    private static String normalizeSnowflakeHost(String rawAccountOrUrl) {
        String value = rawAccountOrUrl.trim();
        if (value.startsWith("https://")) {
            value = value.substring("https://".length());
        } else if (value.startsWith("http://")) {
            value = value.substring("http://".length());
        }
        int slashIdx = value.indexOf('/');
        if (slashIdx >= 0) {
            value = value.substring(0, slashIdx);
        }
        if (value.endsWith(".snowflakecomputing.com")) {
            return value;
        }
        // Convert ORGNAME.ACCOUNTNAME (exactly 1 dot) to ORGNAME-ACCOUNTNAME; preserve locator.region.cloud (2+ dots)
        long dotCount = value.chars().filter(ch -> ch == '.').count();
        if (dotCount == 1) {
            value = value.replace('.', '-');
        }
        return value + ".snowflakecomputing.com";
    }

    private static String sanitizeIdentifier(String identifier) {
        String trimmed = identifier == null ? "" : identifier.trim();
        if (!trimmed.matches("[A-Za-z_][A-Za-z0-9_]*")) {
            throw new IllegalArgumentException("Invalid SQL identifier: " + identifier);
        }
        return trimmed;
    }

    private static String requireEnv(String key) {
        String val = System.getenv(key);
        if (val == null || val.isBlank()) {
            throw new IllegalStateException("Required Snowflake environment variable is missing: " + key);
        }
        return val;
    }

    public void setUseBatching(boolean useBatching) {
        this.useBatching = useBatching;
    }

    public void setBatchSize(int batchSize) {
        if (batchSize < 1) {
            throw new IllegalArgumentException("batchSize must be >= 1");
        }
        this.batchSize = batchSize;
    }

    /**
     * Test/demo hook invoked right before committing the warehouse data transaction.
     * Used to simulate a crash before commit and prove checkpoint replay safety.
     */
    public void setBeforeCommitHook(Runnable beforeCommitHook) {
        this.beforeCommitHook = beforeCommitHook != null ? beforeCommitHook : () -> { };
    }

    public long getLastLandingWriteCalls() {
        return lastLandingWriteCalls;
    }

    public long getLastLandingDurationMs() {
        return lastLandingDurationMs;
    }

    public Dialect getDialect() {
        return dialect;
    }

    /**
     * Ensures all 5 warehouse tables exist (idempotent DDL compatible with both H2 and Snowflake).
     */
    public void ensureSchema() {
        String tsType = dialect == Dialect.SNOWFLAKE ? "TIMESTAMP_NTZ" : "TIMESTAMP";
        String defaultTs = dialect == Dialect.SNOWFLAKE ? "CURRENT_TIMESTAMP()" : "CURRENT_TIMESTAMP";

        List<String> statements = List.of(
                """
                CREATE TABLE IF NOT EXISTS ORDERS_LANDING (
                    RUN_ID            VARCHAR(100)  NOT NULL,
                    ORDER_ID          VARCHAR(100),
                    CUSTOMER_EMAIL    VARCHAR(255),
                    STATUS            VARCHAR(50),
                    AMOUNT            DECIMAL(18, 2),
                    CURRENCY          VARCHAR(16),
                    SOURCE_UPDATED_AT %s,
                    SOURCE_VERSION    INT,
                    LOADED_AT         %s DEFAULT %s
                )
                """.formatted(tsType, tsType, defaultTs),
                """
                CREATE TABLE IF NOT EXISTS ORDERS_QUARANTINE (
                    RUN_ID            VARCHAR(100)  NOT NULL,
                    ORDER_ID          VARCHAR(100),
                    CUSTOMER_EMAIL    VARCHAR(255),
                    STATUS            VARCHAR(50),
                    AMOUNT            DECIMAL(18, 2),
                    CURRENCY          VARCHAR(16),
                    SOURCE_UPDATED_AT %s,
                    SOURCE_VERSION    INT,
                    REJECTION_REASON  VARCHAR(500)  NOT NULL,
                    QUARANTINED_AT    %s DEFAULT %s
                )
                """.formatted(tsType, tsType, defaultTs),
                """
                CREATE TABLE IF NOT EXISTS ORDERS_FINAL (
                    ORDER_ID                VARCHAR(100)  PRIMARY KEY,
                    CUSTOMER_EMAIL          VARCHAR(255),
                    STATUS                  VARCHAR(50)   NOT NULL,
                    AMOUNT                  DECIMAL(18, 2) NOT NULL,
                    CURRENCY                VARCHAR(16)   NOT NULL,
                    SOURCE_UPDATED_AT       %s            NOT NULL,
                    SOURCE_VERSION          INT           NOT NULL,
                    LAST_RUN_ID             VARCHAR(100)  NOT NULL,
                    UPDATED_IN_WAREHOUSE_AT %s DEFAULT %s
                )
                """.formatted(tsType, tsType, defaultTs),
                """
                CREATE TABLE IF NOT EXISTS SYNC_CHECKPOINTS (
                    PIPELINE_NAME   VARCHAR(100)  PRIMARY KEY,
                    LAST_UPDATED_AT %s            NOT NULL,
                    LAST_ORDER_ID   VARCHAR(100)  NOT NULL,
                    LAST_RUN_ID     VARCHAR(100)  NOT NULL,
                    UPDATED_AT      %s DEFAULT %s
                )
                """.formatted(tsType, tsType, defaultTs),
                """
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
                    CURSOR_UPDATED_AT    %s,
                    CURSOR_ORDER_ID      VARCHAR(100),
                    STARTED_AT           %s            NOT NULL,
                    FINISHED_AT          %s            NOT NULL
                )
                """.formatted(tsType, tsType, tsType)
        );

        try (Connection conn = connectionSupplier.get(); Statement stmt = conn.createStatement()) {
            for (String ddl : statements) {
                stmt.execute(ddl);
            }
        } catch (SQLException e) {
            throw new WarehouseLoadException("Failed to initialize warehouse schema (" + dialect + "): " + e.getMessage(), e);
        }
    }

    @Override
    public Optional<WatermarkCursor> readCheckpoint() {
        String sql = "SELECT LAST_UPDATED_AT, LAST_ORDER_ID FROM SYNC_CHECKPOINTS WHERE PIPELINE_NAME = ?";
        try (Connection conn = connectionSupplier.get();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, pipelineName);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    Instant updatedAt = getUtcInstant(rs, "LAST_UPDATED_AT");
                    String orderId = rs.getString("LAST_ORDER_ID");
                    if (updatedAt != null && orderId != null) {
                        return Optional.of(new WatermarkCursor(updatedAt, orderId));
                    }
                }
                return Optional.empty();
            }
        } catch (SQLException e) {
            throw new WarehouseLoadException("Failed to read sync checkpoint: " + e.getMessage(), e);
        }
    }

    @Override
    public LoadResult loadBatch(String runId, List<OrderRecord> orders, WatermarkCursor nextCursor) {
        Objects.requireNonNull(runId, "runId must not be null");
        long startNanos = System.nanoTime();
        lastLandingWriteCalls = 0;

        if (orders == null || orders.isEmpty()) {
            long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;
            return new LoadResult(0, 0, elapsedMs);
        }

        try (Connection conn = connectionSupplier.get()) {
            boolean originalAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);

            int rowsRejected;
            int rowsAccepted;
            try {
                // Transaction 1: Land -> Validate/Quarantine -> Merge -> Commit
                deletePriorRunStaging(conn, runId);
                landOrders(conn, runId, orders);
                rowsRejected = quarantineInvalidRows(conn, runId);
                rowsAccepted = countValidLandingOrders(conn, runId);
                mergeAcceptedRows(conn, runId);

                // Hook allows tests/demos to inject a failure right before commit
                beforeCommitHook.run();

                conn.commit();
            } catch (Exception e) {
                rollbackQuietly(conn);
                if (e instanceof WarehouseLoadException wle) {
                    throw wle;
                }
                throw new WarehouseLoadException("Warehouse load failed before commit for run " + runId + ": " + e.getMessage(), e);
            }

            // Transaction 2: Persist watermark cursor ONLY after warehouse data commit succeeded
            if (nextCursor != null) {
                try {
                    saveCheckpoint(conn, runId, nextCursor);
                    conn.commit();
                } catch (Exception e) {
                    rollbackQuietly(conn);
                    throw new WarehouseLoadException("Data committed, but failed to save checkpoint for run " + runId + ": " + e.getMessage(), e);
                }
            }

            restoreAutoCommitQuietly(conn, originalAutoCommit);
            long loadDurationMs = (System.nanoTime() - startNanos) / 1_000_000L;
            log.info("Warehouse load {} committed ({}): accepted={}, rejected={}, writeCalls={}, loadMs={}",
                    runId, dialect, rowsAccepted, rowsRejected, lastLandingWriteCalls, loadDurationMs);
            return new LoadResult(rowsAccepted, rowsRejected, loadDurationMs);
        } catch (SQLException e) {
            throw new WarehouseLoadException("Database connection error during load for run " + runId + ": " + e.getMessage(), e);
        }
    }

    private void deletePriorRunStaging(Connection conn, String runId) throws SQLException {
        try (PreparedStatement psLanding = conn.prepareStatement("DELETE FROM ORDERS_LANDING WHERE RUN_ID = ?");
             PreparedStatement psQuarantine = conn.prepareStatement("DELETE FROM ORDERS_QUARANTINE WHERE RUN_ID = ?")) {
            psLanding.setString(1, runId);
            psLanding.executeUpdate();
            psQuarantine.setString(1, runId);
            psQuarantine.executeUpdate();
        }
    }

    private void landOrders(Connection conn, String runId, List<OrderRecord> orders) throws SQLException {
        long landingStartNanos = System.nanoTime();
        String sql = """
                INSERT INTO ORDERS_LANDING (
                    RUN_ID, ORDER_ID, CUSTOMER_EMAIL, STATUS, AMOUNT, CURRENCY,
                    SOURCE_UPDATED_AT, SOURCE_VERSION, LOADED_AT
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, CURRENT_TIMESTAMP)
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            int buffered = 0;
            long writeCalls = 0;

            for (OrderRecord order : orders) {
                ps.setString(1, runId);
                ps.setString(2, order.orderId());
                ps.setString(3, order.customerEmail());
                ps.setString(4, order.status());
                if (order.amount() != null) {
                    ps.setBigDecimal(5, order.amount());
                } else {
                    ps.setNull(5, Types.DECIMAL);
                }
                ps.setString(6, order.currency());
                setUtcTimestamp(ps, 7, order.updatedAt());
                ps.setInt(8, order.version());

                if (useBatching) {
                    ps.addBatch();
                    buffered++;
                    if (buffered >= batchSize) {
                        ps.executeBatch();
                        writeCalls++;
                        buffered = 0;
                    }
                } else {
                    ps.executeUpdate();
                    writeCalls++;
                }
            }

            if (useBatching && buffered > 0) {
                ps.executeBatch();
                writeCalls++;
            }
            this.lastLandingWriteCalls = writeCalls;
            this.lastLandingDurationMs = (System.nanoTime() - landingStartNanos) / 1_000_000L;
        }
    }

    private int quarantineInvalidRows(Connection conn, String runId) throws SQLException {
        String sql = """
                INSERT INTO ORDERS_QUARANTINE (
                    RUN_ID, ORDER_ID, CUSTOMER_EMAIL, STATUS, AMOUNT, CURRENCY,
                    SOURCE_UPDATED_AT, SOURCE_VERSION, REJECTION_REASON, QUARANTINED_AT
                )
                SELECT
                    RUN_ID, ORDER_ID, CUSTOMER_EMAIL, STATUS, AMOUNT, CURRENCY,
                    SOURCE_UPDATED_AT, SOURCE_VERSION,
                    CASE
                        WHEN ORDER_ID IS NULL OR TRIM(ORDER_ID) = '' THEN 'MISSING_ORDER_ID'
                        WHEN SOURCE_UPDATED_AT IS NULL THEN 'MISSING_UPDATED_AT'
                        WHEN AMOUNT IS NULL OR AMOUNT < 0 THEN 'INVALID_AMOUNT'
                        WHEN CURRENCY IS NULL OR TRIM(CURRENCY) = '' THEN 'MISSING_CURRENCY'
                        WHEN STATUS IS NULL OR STATUS NOT IN ('PENDING', 'PAID', 'SHIPPED', 'DELIVERED', 'CANCELLED') THEN 'INVALID_STATUS'
                        WHEN SOURCE_VERSION IS NULL OR SOURCE_VERSION < 1 THEN 'INVALID_VERSION'
                        ELSE 'UNKNOWN_VALIDATION_ERROR'
                    END,
                    CURRENT_TIMESTAMP
                FROM ORDERS_LANDING
                WHERE RUN_ID = ?
                  AND (
                      ORDER_ID IS NULL OR TRIM(ORDER_ID) = ''
                      OR SOURCE_UPDATED_AT IS NULL
                      OR AMOUNT IS NULL OR AMOUNT < 0
                      OR CURRENCY IS NULL OR TRIM(CURRENCY) = ''
                      OR STATUS IS NULL OR STATUS NOT IN ('PENDING', 'PAID', 'SHIPPED', 'DELIVERED', 'CANCELLED')
                      OR SOURCE_VERSION IS NULL OR SOURCE_VERSION < 1
                  )
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, runId);
            return ps.executeUpdate();
        }
    }

    private int countValidLandingOrders(Connection conn, String runId) throws SQLException {
        String sql = """
                SELECT COUNT(DISTINCT ORDER_ID)
                FROM ORDERS_LANDING
                WHERE RUN_ID = ?
                  AND ORDER_ID IS NOT NULL AND TRIM(ORDER_ID) <> ''
                  AND SOURCE_UPDATED_AT IS NOT NULL
                  AND AMOUNT IS NOT NULL AND AMOUNT >= 0
                  AND CURRENCY IS NOT NULL AND TRIM(CURRENCY) <> ''
                  AND STATUS IN ('PENDING', 'PAID', 'SHIPPED', 'DELIVERED', 'CANCELLED')
                  AND SOURCE_VERSION IS NOT NULL AND SOURCE_VERSION >= 1
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, runId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        }
    }

    private void mergeAcceptedRows(Connection conn, String runId) throws SQLException {
        String sql = """
                MERGE INTO ORDERS_FINAL target
                USING (
                    SELECT ORDER_ID, CUSTOMER_EMAIL, STATUS, AMOUNT, CURRENCY,
                           SOURCE_UPDATED_AT, SOURCE_VERSION, RUN_ID
                    FROM (
                        SELECT ORDER_ID, CUSTOMER_EMAIL, STATUS, AMOUNT, CURRENCY,
                               SOURCE_UPDATED_AT, SOURCE_VERSION, RUN_ID,
                               ROW_NUMBER() OVER (
                                   PARTITION BY ORDER_ID
                                   ORDER BY SOURCE_UPDATED_AT DESC, SOURCE_VERSION DESC
                               ) AS RN
                        FROM ORDERS_LANDING
                        WHERE RUN_ID = ?
                          AND ORDER_ID IS NOT NULL AND TRIM(ORDER_ID) <> ''
                          AND SOURCE_UPDATED_AT IS NOT NULL
                          AND AMOUNT IS NOT NULL AND AMOUNT >= 0
                          AND CURRENCY IS NOT NULL AND TRIM(CURRENCY) <> ''
                          AND STATUS IN ('PENDING', 'PAID', 'SHIPPED', 'DELIVERED', 'CANCELLED')
                          AND SOURCE_VERSION IS NOT NULL AND SOURCE_VERSION >= 1
                    ) ranked
                    WHERE RN = 1
                ) src
                ON target.ORDER_ID = src.ORDER_ID
                WHEN MATCHED AND (
                    src.SOURCE_UPDATED_AT > target.SOURCE_UPDATED_AT
                    OR (src.SOURCE_UPDATED_AT = target.SOURCE_UPDATED_AT AND src.SOURCE_VERSION > target.SOURCE_VERSION)
                ) THEN
                    UPDATE SET
                        target.CUSTOMER_EMAIL = src.CUSTOMER_EMAIL,
                        target.STATUS = src.STATUS,
                        target.AMOUNT = src.AMOUNT,
                        target.CURRENCY = src.CURRENCY,
                        target.SOURCE_UPDATED_AT = src.SOURCE_UPDATED_AT,
                        target.SOURCE_VERSION = src.SOURCE_VERSION,
                        target.LAST_RUN_ID = src.RUN_ID,
                        target.UPDATED_IN_WAREHOUSE_AT = CURRENT_TIMESTAMP
                WHEN NOT MATCHED THEN
                    INSERT (
                        ORDER_ID, CUSTOMER_EMAIL, STATUS, AMOUNT, CURRENCY,
                        SOURCE_UPDATED_AT, SOURCE_VERSION, LAST_RUN_ID, UPDATED_IN_WAREHOUSE_AT
                    )
                    VALUES (
                        src.ORDER_ID, src.CUSTOMER_EMAIL, src.STATUS, src.AMOUNT, src.CURRENCY,
                        src.SOURCE_UPDATED_AT, src.SOURCE_VERSION, src.RUN_ID, CURRENT_TIMESTAMP
                    )
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, runId);
            ps.executeUpdate();
        }
    }

    private void saveCheckpoint(Connection conn, String runId, WatermarkCursor cursor) throws SQLException {
        String updateSql = """
                UPDATE SYNC_CHECKPOINTS
                SET LAST_UPDATED_AT = ?, LAST_ORDER_ID = ?, LAST_RUN_ID = ?, UPDATED_AT = CURRENT_TIMESTAMP
                WHERE PIPELINE_NAME = ?
                """;
        try (PreparedStatement ps = conn.prepareStatement(updateSql)) {
            setUtcTimestamp(ps, 1, cursor.updatedAt());
            ps.setString(2, cursor.orderId());
            ps.setString(3, runId);
            ps.setString(4, pipelineName);
            int updated = ps.executeUpdate();
            if (updated == 0) {
                String insertSql = """
                        INSERT INTO SYNC_CHECKPOINTS (
                            PIPELINE_NAME, LAST_UPDATED_AT, LAST_ORDER_ID, LAST_RUN_ID, UPDATED_AT
                        ) VALUES (?, ?, ?, ?, CURRENT_TIMESTAMP)
                        """;
                try (PreparedStatement insertPs = conn.prepareStatement(insertSql)) {
                    insertPs.setString(1, pipelineName);
                    setUtcTimestamp(insertPs, 2, cursor.updatedAt());
                    insertPs.setString(3, cursor.orderId());
                    insertPs.setString(4, runId);
                    insertPs.executeUpdate();
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // RunSummaryStore implementation (persists into SYNC_RUNS)
    // -------------------------------------------------------------------------

    @Override
    public void saveRunSummary(RunSummary summary) {
        Objects.requireNonNull(summary, "summary must not be null");
        String updateSql = """
                UPDATE SYNC_RUNS
                SET STATUS = ?, PAGES_FETCHED = ?, HTTP_RETRIES = ?, RAW_RECORDS_FETCHED = ?,
                    DEDUPLICATED_RECORDS = ?, ROWS_ACCEPTED = ?, ROWS_REJECTED = ?,
                    EXTRACT_DURATION_MS = ?, LOAD_DURATION_MS = ?,
                    ERROR_STAGE = ?, ERROR_CODE = ?, ERROR_MESSAGE = ?,
                    CURSOR_UPDATED_AT = ?, CURSOR_ORDER_ID = ?, STARTED_AT = ?, FINISHED_AT = ?
                WHERE RUN_ID = ?
                """;
        try (Connection conn = connectionSupplier.get()) {
            try (PreparedStatement ps = conn.prepareStatement(updateSql)) {
                ps.setString(1, summary.status());
                ps.setInt(2, summary.pagesFetched());
                ps.setInt(3, summary.httpRetries());
                ps.setInt(4, summary.rawRecordsFetched());
                ps.setInt(5, summary.deduplicatedRecords());
                ps.setInt(6, summary.rowsAccepted());
                ps.setInt(7, summary.rowsRejected());
                ps.setLong(8, summary.extractDurationMs());
                ps.setLong(9, summary.loadDurationMs());
                ps.setString(10, summary.errorStage());
                ps.setString(11, summary.errorCode());
                ps.setString(12, truncate(summary.errorMessage(), 1990));
                setUtcTimestamp(ps, 13, summary.cursor() != null ? summary.cursor().updatedAt() : null);
                ps.setString(14, summary.cursor() != null ? summary.cursor().orderId() : null);
                setUtcTimestamp(ps, 15, summary.startedAt());
                setUtcTimestamp(ps, 16, summary.finishedAt());
                ps.setString(17, summary.runId());

                int updated = ps.executeUpdate();
                if (updated == 0) {
                    insertRunSummary(conn, summary);
                }
            }
        } catch (SQLException e) {
            throw new WarehouseLoadException("Failed to save run summary for " + summary.runId() + ": " + e.getMessage(), e);
        }
    }

    private void insertRunSummary(Connection conn, RunSummary summary) throws SQLException {
        String insertSql = """
                INSERT INTO SYNC_RUNS (
                    RUN_ID, STATUS, PAGES_FETCHED, HTTP_RETRIES, RAW_RECORDS_FETCHED,
                    DEDUPLICATED_RECORDS, ROWS_ACCEPTED, ROWS_REJECTED,
                    EXTRACT_DURATION_MS, LOAD_DURATION_MS,
                    ERROR_STAGE, ERROR_CODE, ERROR_MESSAGE,
                    CURSOR_UPDATED_AT, CURSOR_ORDER_ID, STARTED_AT, FINISHED_AT
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """;
        try (PreparedStatement ps = conn.prepareStatement(insertSql)) {
            ps.setString(1, summary.runId());
            ps.setString(2, summary.status());
            ps.setInt(3, summary.pagesFetched());
            ps.setInt(4, summary.httpRetries());
            ps.setInt(5, summary.rawRecordsFetched());
            ps.setInt(6, summary.deduplicatedRecords());
            ps.setInt(7, summary.rowsAccepted());
            ps.setInt(8, summary.rowsRejected());
            ps.setLong(9, summary.extractDurationMs());
            ps.setLong(10, summary.loadDurationMs());
            ps.setString(11, summary.errorStage());
            ps.setString(12, summary.errorCode());
            ps.setString(13, truncate(summary.errorMessage(), 1990));
            setUtcTimestamp(ps, 14, summary.cursor() != null ? summary.cursor().updatedAt() : null);
            ps.setString(15, summary.cursor() != null ? summary.cursor().orderId() : null);
            setUtcTimestamp(ps, 16, summary.startedAt());
            setUtcTimestamp(ps, 17, summary.finishedAt());
            ps.executeUpdate();
        }
    }

    @Override
    public Optional<RunSummary> findRunSummary(String runId) {
        String sql = "SELECT * FROM SYNC_RUNS WHERE RUN_ID = ?";
        try (Connection conn = connectionSupplier.get();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, runId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return Optional.of(mapRunSummary(rs));
                }
                return Optional.empty();
            }
        } catch (SQLException e) {
            throw new WarehouseLoadException("Failed to fetch run summary for " + runId + ": " + e.getMessage(), e);
        }
    }

    @Override
    public List<RunSummary> listRecentRuns(int limit) {
        String sql = "SELECT * FROM SYNC_RUNS ORDER BY STARTED_AT DESC FETCH FIRST ? ROWS ONLY";
        if (dialect == Dialect.SNOWFLAKE) {
            sql = "SELECT * FROM SYNC_RUNS ORDER BY STARTED_AT DESC LIMIT ?";
        }
        List<RunSummary> runs = new ArrayList<>();
        try (Connection conn = connectionSupplier.get();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, Math.max(1, limit));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    runs.add(mapRunSummary(rs));
                }
            }
            return runs;
        } catch (SQLException e) {
            throw new WarehouseLoadException("Failed to list recent runs: " + e.getMessage(), e);
        }
    }

    // -------------------------------------------------------------------------
    // Query helpers for verification, demos, and Day 3 triage masked samples
    // -------------------------------------------------------------------------

    public List<OrderRecord> findAllFinalOrders() {
        String sql = """
                SELECT ORDER_ID, CUSTOMER_EMAIL, STATUS, AMOUNT, CURRENCY, SOURCE_UPDATED_AT, SOURCE_VERSION
                FROM ORDERS_FINAL
                ORDER BY SOURCE_UPDATED_AT ASC, ORDER_ID ASC
                """;
        List<OrderRecord> results = new ArrayList<>();
        try (Connection conn = connectionSupplier.get();
             PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                results.add(mapOrderRecord(rs));
            }
            return results;
        } catch (SQLException e) {
            throw new WarehouseLoadException("Failed to query ORDERS_FINAL: " + e.getMessage(), e);
        }
    }

    public Optional<OrderRecord> findFinalOrder(String orderId) {
        String sql = """
                SELECT ORDER_ID, CUSTOMER_EMAIL, STATUS, AMOUNT, CURRENCY, SOURCE_UPDATED_AT, SOURCE_VERSION
                FROM ORDERS_FINAL
                WHERE ORDER_ID = ?
                """;
        try (Connection conn = connectionSupplier.get();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, orderId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapOrderRecord(rs)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new WarehouseLoadException("Failed to query ORDERS_FINAL for " + orderId + ": " + e.getMessage(), e);
        }
    }

    public List<QuarantinedOrder> findQuarantinedOrders(String runId) {
        String sql = """
                SELECT RUN_ID, ORDER_ID, CUSTOMER_EMAIL, STATUS, AMOUNT, CURRENCY,
                       SOURCE_UPDATED_AT, SOURCE_VERSION, REJECTION_REASON
                FROM ORDERS_QUARANTINE
                WHERE RUN_ID = ?
                ORDER BY ORDER_ID ASC
                """;
        List<QuarantinedOrder> results = new ArrayList<>();
        try (Connection conn = connectionSupplier.get();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, runId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    BigDecimal amount = rs.getBigDecimal("AMOUNT");
                    int versionVal = rs.getInt("SOURCE_VERSION");
                    Integer version = rs.wasNull() ? null : versionVal;
                    results.add(new QuarantinedOrder(
                            rs.getString("RUN_ID"),
                            rs.getString("ORDER_ID"),
                            rs.getString("CUSTOMER_EMAIL"),
                            rs.getString("STATUS"),
                            amount,
                            rs.getString("CURRENCY"),
                            getUtcInstant(rs, "SOURCE_UPDATED_AT"),
                            version,
                            rs.getString("REJECTION_REASON")
                    ));
                }
            }
            return results;
        } catch (SQLException e) {
            throw new WarehouseLoadException("Failed to query ORDERS_QUARANTINE: " + e.getMessage(), e);
        }
    }

    private OrderRecord mapOrderRecord(ResultSet rs) throws SQLException {
        return new OrderRecord(
                rs.getString("ORDER_ID"),
                rs.getString("CUSTOMER_EMAIL"),
                rs.getString("STATUS"),
                rs.getBigDecimal("AMOUNT"),
                rs.getString("CURRENCY"),
                getUtcInstant(rs, "SOURCE_UPDATED_AT"),
                rs.getInt("SOURCE_VERSION")
        );
    }

    private RunSummary mapRunSummary(ResultSet rs) throws SQLException {
        Instant cursorTs = getUtcInstant(rs, "CURSOR_UPDATED_AT");
        String cursorOrderId = rs.getString("CURSOR_ORDER_ID");
        WatermarkCursor cursor = (cursorTs != null && cursorOrderId != null)
                ? new WatermarkCursor(cursorTs, cursorOrderId)
                : null;
        return new RunSummary(
                rs.getString("RUN_ID"),
                rs.getString("STATUS"),
                rs.getInt("PAGES_FETCHED"),
                rs.getInt("HTTP_RETRIES"),
                rs.getInt("RAW_RECORDS_FETCHED"),
                rs.getInt("DEDUPLICATED_RECORDS"),
                rs.getInt("ROWS_ACCEPTED"),
                rs.getInt("ROWS_REJECTED"),
                rs.getLong("EXTRACT_DURATION_MS"),
                rs.getLong("LOAD_DURATION_MS"),
                rs.getString("ERROR_STAGE"),
                rs.getString("ERROR_CODE"),
                rs.getString("ERROR_MESSAGE"),
                cursor,
                getUtcInstant(rs, "STARTED_AT"),
                getUtcInstant(rs, "FINISHED_AT")
        );
    }

    private static void setUtcTimestamp(PreparedStatement ps, int index, Instant instant) throws SQLException {
        if (instant == null) {
            ps.setNull(index, Types.TIMESTAMP);
        } else {
            ps.setTimestamp(index, Timestamp.from(instant), utcCalendar());
        }
    }

    private static Instant getUtcInstant(ResultSet rs, String column) throws SQLException {
        Timestamp ts = rs.getTimestamp(column, utcCalendar());
        return ts != null ? ts.toInstant() : null;
    }

    private static Calendar utcCalendar() {
        return Calendar.getInstance(TimeZone.getTimeZone("UTC"));
    }

    private static String truncate(String value, int maxLen) {
        if (value == null || value.length() <= maxLen) {
            return value;
        }
        return value.substring(0, maxLen);
    }

    private static void rollbackQuietly(Connection conn) {
        try {
            conn.rollback();
        } catch (SQLException ignored) {
            // Best-effort rollback
        }
    }

    private static void restoreAutoCommitQuietly(Connection conn, boolean autoCommit) {
        try {
            conn.setAutoCommit(autoCommit);
        } catch (SQLException ignored) {
            // Best-effort restore
        }
    }
}
