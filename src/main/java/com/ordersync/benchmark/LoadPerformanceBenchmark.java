package com.ordersync.benchmark;

import com.ordersync.fixture.SyntheticOrderFactory;
import com.ordersync.model.OrderRecord;
import com.ordersync.model.WatermarkCursor;
import com.ordersync.warehouse.JdbcWarehouseLoader;
import com.ordersync.warehouse.LoadResult;

import java.util.List;
import java.util.UUID;

/**
 * Repeatable benchmark comparing baseline per-row JDBC inserts against batched JDBC loading
 * on the exact same synthetic orders dataset (supports both local H2 and live Snowflake).
 */
public class LoadPerformanceBenchmark {

    public record BenchmarkResult(
            String targetDialect,
            int datasetSize,
            int batchSize,
            long perRowTotalMs,
            long perRowLandingMs,
            long perRowWriteCalls,
            long batchedTotalMs,
            long batchedLandingMs,
            long batchedWriteCalls,
            double totalSpeedupFactor,
            double landingSpeedupFactor
    ) {
    }

    public static BenchmarkResult runLocalH2Benchmark(int datasetSize, int batchSize, int trials) {
        List<OrderRecord> dataset = SyntheticOrderFactory.sampleOrders(datasetSize);
        OrderRecord last = dataset.get(dataset.size() - 1);
        WatermarkCursor cursor = new WatermarkCursor(last.updatedAt(), last.orderId());

        // Warm-up JVM & H2 planner
        JdbcWarehouseLoader warmup = JdbcWarehouseLoader.forH2InMemory("bench_warmup_" + shortId());
        warmup.setUseBatching(false);
        warmup.loadBatch("warmup-row", SyntheticOrderFactory.sampleOrders(200), cursor);
        warmup.setUseBatching(true);
        warmup.setBatchSize(batchSize);
        warmup.loadBatch("warmup-batch", SyntheticOrderFactory.sampleOrders(200), cursor);

        long perRowTotal = 0;
        long perRowLanding = 0;
        long perRowCalls = 0;
        long batchedTotal = 0;
        long batchedLanding = 0;
        long batchedCalls = 0;

        for (int t = 1; t <= trials; t++) {
            JdbcWarehouseLoader perRowLoader = JdbcWarehouseLoader.forH2InMemory("bench_row_" + shortId());
            perRowLoader.setUseBatching(false);
            LoadResult r1 = perRowLoader.loadBatch("bench-row-" + t, dataset, cursor);
            perRowTotal += r1.loadDurationMs();
            perRowLanding += perRowLoader.getLastLandingDurationMs();
            perRowCalls = perRowLoader.getLastLandingWriteCalls();

            JdbcWarehouseLoader batchedLoader = JdbcWarehouseLoader.forH2InMemory("bench_batch_" + shortId());
            batchedLoader.setUseBatching(true);
            batchedLoader.setBatchSize(batchSize);
            LoadResult r2 = batchedLoader.loadBatch("bench-batch-" + t, dataset, cursor);
            batchedTotal += r2.loadDurationMs();
            batchedLanding += batchedLoader.getLastLandingDurationMs();
            batchedCalls = batchedLoader.getLastLandingWriteCalls();
        }

        long avgPerRowTotal = Math.max(1L, perRowTotal / trials);
        long avgPerRowLanding = Math.max(1L, perRowLanding / trials);
        long avgBatchedTotal = Math.max(1L, batchedTotal / trials);
        long avgBatchedLanding = Math.max(1L, batchedLanding / trials);

        return new BenchmarkResult(
                "H2",
                datasetSize,
                batchSize,
                avgPerRowTotal,
                avgPerRowLanding,
                perRowCalls,
                avgBatchedTotal,
                avgBatchedLanding,
                batchedCalls,
                (double) avgPerRowTotal / avgBatchedTotal,
                (double) avgPerRowLanding / avgBatchedLanding
        );
    }

    public static BenchmarkResult runSnowflakeBenchmark(int datasetSize, int batchSize) {
        List<OrderRecord> dataset = SyntheticOrderFactory.sampleOrders(datasetSize);
        JdbcWarehouseLoader loader = JdbcWarehouseLoader.forSnowflakeFromEnv();

        // Pass null cursor so the benchmark does not alter the pipeline's production watermark
        loader.setUseBatching(false);
        LoadResult perRowRes = loader.loadBatch("bench-sf-per-row-" + shortId(), dataset, null);
        long perRowTotal = Math.max(1L, perRowRes.loadDurationMs());
        long perRowLanding = Math.max(1L, loader.getLastLandingDurationMs());
        long perRowCalls = loader.getLastLandingWriteCalls();

        loader.setUseBatching(true);
        loader.setBatchSize(batchSize);
        LoadResult batchedRes = loader.loadBatch("bench-sf-batched-" + shortId(), dataset, null);
        long batchedTotal = Math.max(1L, batchedRes.loadDurationMs());
        long batchedLanding = Math.max(1L, loader.getLastLandingDurationMs());
        long batchedCalls = loader.getLastLandingWriteCalls();

        return new BenchmarkResult(
                "SNOWFLAKE",
                datasetSize,
                batchSize,
                perRowTotal,
                perRowLanding,
                perRowCalls,
                batchedTotal,
                batchedLanding,
                batchedCalls,
                (double) perRowTotal / batchedTotal,
                (double) perRowLanding / batchedLanding
        );
    }

    private static String shortId() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 10);
    }

    public static void main(String[] args) {
        boolean useSnowflake = System.getenv("SNOWFLAKE_ACCOUNT") != null
                && !System.getenv("SNOWFLAKE_ACCOUNT").isBlank();

        BenchmarkResult result;
        if (useSnowflake) {
            int size = args.length > 0 ? Integer.parseInt(args[0]) : 25;
            int batchSize = args.length > 1 ? Integer.parseInt(args[1]) : 250;
            result = runSnowflakeBenchmark(size, batchSize);
        } else {
            int size = args.length > 0 ? Integer.parseInt(args[0]) : 5000;
            int batchSize = args.length > 1 ? Integer.parseInt(args[1]) : 250;
            int trials = args.length > 2 ? Integer.parseInt(args[2]) : 3;
            result = runLocalH2Benchmark(size, batchSize, trials);
        }

        System.out.println("=== Load Bottleneck Benchmark (" + result.targetDialect() + ") ===");
        System.out.printf("Dataset size         : %,d synthetic orders%n", result.datasetSize());
        System.out.printf("Baseline (per-row)   : total=%d ms (landing=%d ms) | %,d JDBC write calls%n",
                result.perRowTotalMs(), result.perRowLandingMs(), result.perRowWriteCalls());
        System.out.printf("Optimized (batch=%d): total=%d ms (landing=%d ms) | %,d JDBC write calls%n",
                result.batchSize(), result.batchedTotalMs(), result.batchedLandingMs(), result.batchedWriteCalls());
        System.out.printf("Observed speedup     : %.2fx total | %.2fx landing | %.1fx fewer JDBC calls%n",
                result.totalSpeedupFactor(),
                result.landingSpeedupFactor(),
                (double) result.perRowWriteCalls() / Math.max(1L, result.batchedWriteCalls()));
    }
}
