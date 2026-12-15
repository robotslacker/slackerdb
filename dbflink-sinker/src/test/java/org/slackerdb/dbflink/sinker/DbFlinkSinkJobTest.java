package org.slackerdb.dbflink.sinker;

import org.apache.flink.api.common.eventtime.WatermarkStrategy;
import org.apache.flink.api.common.functions.MapFunction;
import org.apache.flink.api.common.typeinfo.Types;
import org.apache.flink.api.connector.source.util.ratelimit.RateLimiterStrategy;
import org.apache.flink.configuration.Configuration;
import org.apache.flink.configuration.RestartStrategyOptions;
import org.apache.flink.connector.datagen.source.DataGeneratorSource;
import org.apache.flink.streaming.api.environment.StreamExecutionEnvironment;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** End-to-end: a real Flink job (local MiniCluster) writing to an in-process dbserver. */
class DbFlinkSinkJobTest {

    @TempDir
    Path dir;

    static StreamExecutionEnvironment env(int parallelism, int restarts) {
        Configuration conf = new Configuration();
        if (restarts > 0) {
            conf.set(RestartStrategyOptions.RESTART_STRATEGY, "fixed-delay");
            conf.set(RestartStrategyOptions.RESTART_STRATEGY_FIXED_DELAY_ATTEMPTS, restarts);
            conf.set(RestartStrategyOptions.RESTART_STRATEGY_FIXED_DELAY_DELAY, Duration.ofMillis(200));
        } else {
            conf.set(RestartStrategyOptions.RESTART_STRATEGY, "none");
        }
        StreamExecutionEnvironment env = StreamExecutionEnvironment.getExecutionEnvironment(conf);
        env.setParallelism(parallelism);
        env.enableCheckpointing(100);
        return env;
    }

    // ------------------------------------------------------------------ every supported type

    static final Instant TZ = Instant.parse("2026-12-14T01:02:03.123456Z");
    static final UUID ID = UUID.fromString("0e4b6c1e-6f43-4f5e-9a51-3f1f0d6b2c7a");
    static final Object[][] TYPED_ROWS = {
            {1L, 2_000_000_000, (short) -300, (byte) -7, 200, 60_000, 4_000_000_000L,
                    new BigInteger("18446744073709551615"), new BigInteger("-170141183460469231731687303715884105728"),
                    true, 1.5f, 2.25d, new BigDecimal("-12345.678"), new BigDecimal("12345678901234567890.0123456789"),
                    "héllo, 世界", "{\"a\":1}", "xyz".getBytes(StandardCharsets.UTF_8), ID,
                    LocalDate.of(1999, 12, 31), LocalTime.of(13, 14, 15, 123_456_000),
                    LocalDateTime.of(2026, 12, 14, 1, 2, 3, 123_456_000), TZ},
            {2L, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null,
                    null, null, null, null, null},
    };

    @ParameterizedTest
    @ValueSource(strings = {EmbeddedSlackerDb.SINGLE, EmbeddedSlackerDb.DUCKLAKE})
    void writesEverySupportedType(String mode) throws Exception {
        try (EmbeddedSlackerDb db = EmbeddedSlackerDb.start(mode, dir)) {
            db.exec("CREATE SCHEMA ods",
                    "CREATE TABLE ods.typed (id BIGINT, i INTEGER, si SMALLINT, ti TINYINT, uti UTINYINT, "
                            + "usi USMALLINT, ui UINTEGER, ub UBIGINT, h HUGEINT, bo BOOLEAN, f FLOAT, d DOUBLE, "
                            + "dec1 DECIMAL(18,3), dec2 DECIMAL(38,10), s VARCHAR, j JSON, b BLOB, u UUID, dt DATE, "
                            + "tm TIME, ts TIMESTAMP, tz TIMESTAMPTZ, extra VARCHAR DEFAULT 'dflt')");
            StreamExecutionEnvironment env = env(1, 0);
            env.fromData(0, 1)
                    .sinkTo(DbFlinkSink.<Integer>builder().url(db.url()).username("main").password("")
                            .table("ods.typed").sinkId("typed")
                            .columns("id", "i", "si", "ti", "uti", "usi", "ui", "ub", "h", "bo", "f", "d", "dec1",
                                    "dec2", "s", "j", "b", "u", "dt", "tm", "ts", "tz")
                            .converter(i -> TYPED_ROWS[i])
                            .build());
            env.execute("typed");

            List<List<Object>> rows = db.rows("SELECT i::VARCHAR, si::VARCHAR, ti::VARCHAR, uti::VARCHAR, "
                    + "usi::VARCHAR, ui::VARCHAR, ub::VARCHAR, h::VARCHAR, bo::VARCHAR, f::VARCHAR, d::VARCHAR, "
                    + "dec1::VARCHAR, dec2::VARCHAR, s, j::VARCHAR, hex(b), u::VARCHAR, dt::VARCHAR, tm::VARCHAR, "
                    + "ts::VARCHAR, epoch_us(tz)::VARCHAR, extra FROM ods.typed ORDER BY id");
            assertEquals(2, rows.size());
            assertEquals(List.of("2000000000", "-300", "-7", "200", "60000", "4000000000", "18446744073709551615",
                    "-170141183460469231731687303715884105728", "true", "1.5", "2.25", "-12345.678",
                    "12345678901234567890.0123456789", "héllo, 世界", "{\"a\":1}", "78797A", ID.toString(),
                    "1999-12-31", "13:14:15.123456", "2026-12-14 01:02:03.123456",
                    String.valueOf(TZ.getEpochSecond() * 1_000_000L + 123_456L), "dflt"), rows.get(0));
            for (int i = 0; i < 21; i++) {
                assertEquals(null, rows.get(1).get(i), "column " + i + " of the NULL row");
            }
            assertEquals("dflt", rows.get(1).get(21));
            assertEquals(0, db.stagingTables());
        }
    }

    // ------------------------------------------------------------------ exactly-once across a failover

    static final AtomicBoolean FAILED_ONCE = new AtomicBoolean();

    static final class FailOnce implements MapFunction<Long, Long> {
        private final long at;

        FailOnce(long at) {
            this.at = at;
        }

        @Override
        public Long map(Long v) {
            if (v == at && FAILED_ONCE.compareAndSet(false, true)) {
                throw new IllegalStateException("injected failure at " + v);
            }
            return v;
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {EmbeddedSlackerDb.SINGLE, EmbeddedSlackerDb.DUCKLAKE})
    void exactlyOnceAcrossFailover(String mode) throws Exception {
        long n = 6_000;
        FAILED_ONCE.set(false);
        try (EmbeddedSlackerDb db = EmbeddedSlackerDb.start(mode, dir)) {
            db.exec("CREATE TABLE events (id BIGINT, name VARCHAR)");
            StreamExecutionEnvironment env = env(3, 3);
            DataGeneratorSource<Long> source = new DataGeneratorSource<>(i -> i, n,
                    RateLimiterStrategy.perSecond(3_000), Types.LONG);
            env.fromSource(source, WatermarkStrategy.noWatermarks(), "ids")
                    .map(new FailOnce(n / 2)).returns(Types.LONG)
                    .sinkTo(DbFlinkSink.<Long>builder().url(db.url()).username("main").password("")
                            .table("events").sinkId("events")
                            .bufferFlushMaxRows(200)
                            .converter(v -> new Object[]{v, "e" + v})
                            .build());
            env.execute("failover");

            assertTrue(FAILED_ONCE.get(), "the failure was injected");
            assertEquals(n, db.scalarLong("SELECT count(*) FROM events"));
            assertEquals(n, db.scalarLong("SELECT count(DISTINCT id) FROM events"));
            assertEquals(0, db.stagingTables(), "no staging table is left behind");
            assertTrue(db.scalarLong("SELECT count(DISTINCT label) FROM \"__dbflink\".ckpt_events") >= 2,
                    "several checkpoints were committed");
        }
    }

    // ------------------------------------------------------------------ a COPY rejected by the server

    @ParameterizedTest
    @ValueSource(strings = {EmbeddedSlackerDb.SINGLE, EmbeddedSlackerDb.DUCKLAKE})
    void serverRejectedCopyFailsTheJob(String mode) throws Exception {
        try (EmbeddedSlackerDb db = EmbeddedSlackerDb.start(mode, dir)) {
            db.exec("CREATE TABLE u (id BIGINT, ub UBIGINT)");
            StreamExecutionEnvironment env = env(1, 0);
            env.fromData(1L, 2L)
                    .sinkTo(DbFlinkSink.<Long>builder().url(db.url()).username("main").password("")
                            .table("u").sinkId("u")
                            // the server range-checks UBIGINT, so a negative value fails inside COPY
                            .converter(v -> new Object[]{v, BigInteger.valueOf(-v)})
                            .build());
            Exception e = assertTimeoutPreemptively(Duration.ofSeconds(90),
                    () -> assertThrows(Exception.class, () -> env.execute("rejected")));
            Throwable root = e;
            StringBuilder chain = new StringBuilder();
            for (Throwable t = e; t != null; t = t.getCause()) {
                chain.append(t.getMessage()).append(" | ");
                root = t;
            }
            assertTrue(chain.toString().contains("failed to write staging table"), chain.toString());
            assertEquals(0, db.scalarLong("SELECT count(*) FROM u"));
            assertEquals(0, db.stagingTables(), "the unfinished staging table is dropped on close");
            assertTrue(root != null);
        }
    }
}
