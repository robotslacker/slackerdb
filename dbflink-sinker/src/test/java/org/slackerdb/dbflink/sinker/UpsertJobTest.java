package org.slackerdb.dbflink.sinker;

import org.apache.flink.api.common.eventtime.WatermarkStrategy;
import org.apache.flink.api.common.functions.FlatMapFunction;
import org.apache.flink.api.common.typeinfo.TypeInformation;
import org.apache.flink.api.common.typeinfo.Types;
import org.apache.flink.api.connector.source.util.ratelimit.RateLimiterStrategy;
import org.apache.flink.connector.datagen.source.DataGeneratorSource;
import org.apache.flink.streaming.api.environment.StreamExecutionEnvironment;
import org.apache.flink.types.Row;
import org.apache.flink.types.RowKind;
import org.apache.flink.util.Collector;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Upsert (primary key) end to end: a changelog applied exactly once, in order per key. */
class UpsertJobTest {

    @TempDir
    Path dir;

    static final long N = 6_000;
    static final long KEYS = 500;
    static final AtomicBoolean FAILED_ONCE = new AtomicBoolean();
    static final TypeInformation<Row> ROW = Types.ROW_NAMED(new String[]{"k", "v", "n"}, Types.LONG, Types.STRING,
            Types.LONG);

    /**
     * Record i changes key {@code i % KEYS}: the first round inserts, later rounds update (an
     * UPDATE_BEFORE then an UPDATE_AFTER), and the last round deletes every fifth key. Fails once
     * half way.
     */
    static final class Changelog implements FlatMapFunction<Long, Row> {
        @Override
        public void flatMap(Long i, Collector<Row> out) {
            if (i == N / 2 && FAILED_ONCE.compareAndSet(false, true)) {
                throw new IllegalStateException("injected failure at " + i);
            }
            long k = i % KEYS;
            if (i < KEYS) {
                out.collect(Row.ofKind(RowKind.INSERT, k, "v" + i, i));
            } else if (i >= N - KEYS && k % 5 == 0) {
                out.collect(Row.ofKind(RowKind.DELETE, k, null, null));
            } else {
                out.collect(Row.ofKind(RowKind.UPDATE_BEFORE, k, "v" + (i - KEYS), i - KEYS));
                out.collect(Row.ofKind(RowKind.UPDATE_AFTER, k, "v" + i, i));
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {EmbeddedSlackerDb.SINGLE, EmbeddedSlackerDb.DUCKLAKE})
    void changelogIsAppliedExactlyOnceAcrossFailover(String mode) throws Exception {
        FAILED_ONCE.set(false);
        try (EmbeddedSlackerDb db = EmbeddedSlackerDb.start(mode, dir)) {
            // single node: the target has the same primary key; DuckLake tables have none
            // in a schema other than the current one: the commit's DELETE names the target table
            db.exec("CREATE SCHEMA ods", "CREATE TABLE ods.kv (k BIGINT"
                    + (mode.equals(EmbeddedSlackerDb.SINGLE) ? " PRIMARY KEY" : "")
                    + ", v VARCHAR, n BIGINT, note VARCHAR DEFAULT 'dflt')");
            StreamExecutionEnvironment env = DbFlinkSinkJobTest.env(3, 3);
            DataGeneratorSource<Long> source = new DataGeneratorSource<>(i -> i, N,
                    RateLimiterStrategy.perSecond(3_000), Types.LONG);
            // one source partition keeps the order of each key's changes; the sink then keys them to 3 writers
            env.fromSource(source, WatermarkStrategy.noWatermarks(), "ids").setParallelism(1)
                    .flatMap(new Changelog()).returns(ROW).setParallelism(1)
                    .sinkTo(DbFlinkSink.<Row>builder().url(db.url()).username("main").password("")
                            .table("ods.kv").sinkId("kv").columns("k", "v", "n").primaryKey("k")
                            .bufferFlushMaxRows(150)
                            .converter(RecordConverter.row())
                            .build());
            env.execute("upsert");

            assertTrue(FAILED_ONCE.get(), "the failure was injected");
            long survivors = KEYS - KEYS / 5;
            assertEquals(survivors, db.scalarLong("SELECT count(*) FROM ods.kv"));
            assertEquals(survivors, db.scalarLong("SELECT count(DISTINCT k) FROM ods.kv"));
            assertEquals(0, db.scalarLong("SELECT count(*) FROM ods.kv WHERE k % 5 = 0"), "deleted keys are gone");
            // the last change of key k is record N - KEYS + k
            assertEquals(0, db.scalarLong("SELECT count(*) FROM ods.kv WHERE n <> " + (N - KEYS) + " + k "
                    + "OR v <> 'v' || n OR note <> 'dflt'"), "every key holds its last change");
            assertEquals(0, db.stagingTables(), "no staging table is left behind");
            assertTrue(db.scalarLong("SELECT count(DISTINCT label) FROM \"__dbflink\".ckpt_kv") >= 2,
                    "several checkpoints were committed");
        }
    }

    /** Record i sets key i % 7 to i, or deletes it when i % 11 == 0. */
    static final class HotKeys implements FlatMapFunction<Long, Row> {
        @Override
        public void flatMap(Long i, Collector<Row> out) {
            out.collect(i % 11 == 0 ? Row.ofKind(RowKind.DELETE, i % 7, null, null)
                    : Row.ofKind(RowKind.UPDATE_AFTER, i % 7, "v" + i, i));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {EmbeddedSlackerDb.SINGLE, EmbeddedSlackerDb.DUCKLAKE})
    void foldingKeepsTheLastChangeOfEachKey(String mode) throws Exception {
        long n = 20_000;
        try (EmbeddedSlackerDb db = EmbeddedSlackerDb.start(mode, dir)) {
            db.exec("CREATE TABLE kv (k BIGINT, v VARCHAR, n BIGINT)");
            StreamExecutionEnvironment env = DbFlinkSinkJobTest.env(2, 0);
            DataGeneratorSource<Long> source = new DataGeneratorSource<>(i -> i, n,
                    RateLimiterStrategy.perSecond(10_000), Types.LONG);
            env.fromSource(source, WatermarkStrategy.noWatermarks(), "ids").setParallelism(1)
                    .flatMap(new HotKeys()).returns(ROW).setParallelism(1)
                    .sinkTo(DbFlinkSink.<Row>builder().url(db.url()).username("main").password("")
                            .table("kv").sinkId("hot").columns("k", "v", "n").primaryKey("k")
                            .converter(RecordConverter.row())
                            .build());
            env.execute("hot keys");

            StringBuilder expected = new StringBuilder();
            for (long k = 0; k < 7; k++) {
                long last = n - 1;
                while (last % 7 != k) {
                    last--;
                }
                if (last % 11 != 0) {
                    expected.append(expected.length() == 0 ? "" : ",").append(k).append('=').append(last);
                }
            }
            assertEquals(expected.toString(), db.rows("SELECT string_agg(k || '=' || n, ',' ORDER BY k) FROM kv")
                    .get(0).get(0));
            assertEquals(0, db.scalarLong("SELECT count(*) FROM kv WHERE v <> 'v' || n"));
            long staged = db.scalarLong("SELECT sum(row_count) FROM \"__dbflink\".ckpt_hot");
            assertTrue(staged < n / 10, "changes were folded before staging: " + staged + " rows staged");
        }
    }

    @Test
    void targetPrimaryKeyMustMatch() throws Exception {
        try (EmbeddedSlackerDb db = EmbeddedSlackerDb.start(EmbeddedSlackerDb.SINGLE, dir)) {
            db.exec("CREATE TABLE kv (k BIGINT PRIMARY KEY, v VARCHAR)");
            String chain = failure(db, DbFlinkSink.<Row>builder().columns("k", "v").primaryKey("v"),
                    Row.ofKind(RowKind.INSERT, 1L, "a"));
            assertTrue(chain.contains("differs from the primary key"), chain);
        }
    }

    @Test
    void changelogNeedsPrimaryKey() throws Exception {
        try (EmbeddedSlackerDb db = EmbeddedSlackerDb.start(EmbeddedSlackerDb.SINGLE, dir)) {
            db.exec("CREATE TABLE kv (k BIGINT, v VARCHAR)");
            String chain = failure(db, DbFlinkSink.<Row>builder(), Row.ofKind(RowKind.DELETE, 1L, "a"));
            assertTrue(chain.contains("has no primary key"), chain);
            assertEquals(0, db.scalarLong("SELECT count(*) FROM kv"));
        }
    }

    @Test
    void nullKeyFailsTheJob() throws Exception {
        try (EmbeddedSlackerDb db = EmbeddedSlackerDb.start(EmbeddedSlackerDb.SINGLE, dir)) {
            db.exec("CREATE TABLE kv (k BIGINT, v VARCHAR)");
            String chain = failure(db, DbFlinkSink.<Row>builder().columns("k", "v").primaryKey("k"),
                    Row.ofKind(RowKind.INSERT, null, "a"));
            assertTrue(chain.contains("is NULL"), chain);
        }
    }

    @Test
    void builderChecksTheKey() {
        assertThrows(IllegalArgumentException.class, () -> sink(DbFlinkSink.<Row>builder().primaryKey("k")),
                "columns are required with a key");
        assertThrows(IllegalArgumentException.class,
                () -> sink(DbFlinkSink.<Row>builder().columns("k", "v").primaryKey("x")), "key not a column");
        assertThrows(IllegalArgumentException.class,
                () -> sink(DbFlinkSink.<Row>builder().columns("k", "__dbflink_seq").primaryKey("k")),
                "reserved column name");
        // the key is matched case-insensitively
        sink(DbFlinkSink.<Row>builder().columns("K", "v").primaryKey("k"));
    }

    private static DbFlinkSink<Row> sink(DbFlinkSink.Builder<Row> b) {
        return b.url("jdbc:slackerdb://127.0.0.1:1/x").table("kv").sinkId("kv").converter(RecordConverter.row())
                .build();
    }

    /** Runs a one-record job that must fail; returns the messages of the failure's cause chain. */
    private static String failure(EmbeddedSlackerDb db, DbFlinkSink.Builder<Row> b, Row row) {
        StreamExecutionEnvironment env = DbFlinkSinkJobTest.env(1, 0);
        env.fromData(ROW_2, row)
                .sinkTo(b.url(db.url()).username("main").password("").table("kv").sinkId("kv")
                        .converter(RecordConverter.row()).build());
        Exception e = assertTimeoutPreemptively(Duration.ofSeconds(90),
                () -> assertThrows(Exception.class, () -> env.execute("must fail")));
        StringBuilder chain = new StringBuilder();
        for (Throwable t = e; t != null; t = t.getCause()) {
            chain.append(t.getMessage()).append(" | ");
            for (Throwable s : t.getSuppressed()) {
                chain.append(s.getMessage()).append(" | ");
            }
        }
        return chain.toString();
    }

    static final TypeInformation<Row> ROW_2 = Types.ROW_NAMED(new String[]{"k", "v"}, Types.LONG, Types.STRING);
}
