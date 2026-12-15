package org.slackerdb.dbflink.sinker;

import org.apache.flink.api.common.eventtime.WatermarkStrategy;
import org.apache.flink.api.common.typeinfo.Types;
import org.apache.flink.connector.datagen.source.DataGeneratorSource;
import org.apache.flink.streaming.api.environment.StreamExecutionEnvironment;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slackerdb.dbflink.sinker.copy.ColumnEncoder;
import org.slackerdb.dbflink.sinker.copy.ColumnEncoders;
import org.slackerdb.dbflink.sinker.copy.CopyBuffer;
import org.slackerdb.jdbc.PGConnection;
import org.slackerdb.jdbc.copy.CopyIn;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.stream.Stream;

/**
 * Throughput of the sink and of its SQL steps. Not a regular test: run with
 * {@code mvn -pl dbflink-sinker test -Dtest=SinkBenchmark -Dbench=true [-Dbench.rows=2000000]}.
 * Prints one line per measurement, prefixed with {@code BENCH}.
 */
@EnabledIfSystemProperty(named = "bench", matches = "true")
class SinkBenchmark {

    @TempDir
    Path dir;

    static final long ROWS = Long.getLong("bench.rows", 2_000_000L);
    static final String DDL = "(id BIGINT, user_id BIGINT, name VARCHAR, amount DECIMAL(18,2), qty INTEGER, "
            + "ts TIMESTAMP, flag BOOLEAN, note VARCHAR)";
    static final String[] TYPES = {"BIGINT", "BIGINT", "VARCHAR", "DECIMAL(18,2)", "INTEGER", "TIMESTAMP",
            "BOOLEAN", "VARCHAR"};
    static final LocalDateTime T0 = LocalDateTime.of(2026, 12, 1, 0, 0);

    /** One generated row; {@code keys} bounds the id (upsert), 0 means unique ids. */
    static Object[] row(long i, long keys) {
        long id = keys == 0 ? i : i % keys;
        return new Object[]{id, i % 100_000, "user-" + (i % 100_000), BigDecimal.valueOf(i % 1_000_000, 2),
                (int) (i % 1000), T0.plusSeconds(i), (i & 1) == 0, "note for row number " + i + " of the bench"};
    }

    static void report(String mode, String what, long rows, long nanos) {
        double s = nanos / 1e9;
        System.out.printf("BENCH %-8s %-34s %,10d rows %8.2f s %,12.0f rows/s%n", mode, what, rows, s, rows / s);
    }

    static ColumnEncoder[] encoders() {
        ColumnEncoder[] e = new ColumnEncoder[TYPES.length];
        for (int i = 0; i < e.length; i++) {
            e[i] = ColumnEncoders.forType("c" + i, TYPES[i]);
        }
        return e;
    }

    static long copy(Connection c, String table, long from, long rows, long keys) throws Exception {
        ColumnEncoder[] enc = encoders();
        CopyBuffer buf = new CopyBuffer(1 << 20);
        long t = System.nanoTime();
        for (long i = from; i < from + rows; ) {
            buf.reset();
            for (int n = 0; n < 100_000 && i < from + rows; n++, i++) {
                buf.addRow(row(i, keys), enc);
            }
            CopyIn in = c.unwrap(PGConnection.class).getCopyAPI().copyIn("COPY " + table + " FROM STDIN (FORMAT binary)");
            in.writeToCopy(CopyBuffer.HEADER, 0, CopyBuffer.HEADER.length);
            in.writeToCopy(buf.array(), 0, buf.size());
            in.writeToCopy(CopyBuffer.TRAILER, 0, CopyBuffer.TRAILER.length);
            in.endCopy();
        }
        return System.nanoTime() - t;
    }

    static long timed(Statement s, String sql) throws Exception {
        long t = System.nanoTime();
        s.execute(sql);
        return System.nanoTime() - t;
    }

    static long dirSize(Path p) throws Exception {
        if (!Files.exists(p)) {
            return 0;
        }
        try (Stream<Path> w = Files.walk(p)) {
            return w.filter(Files::isRegularFile).mapToLong(f -> f.toFile().length()).sum();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"encode"})
    void encode(String ignored) {
        ColumnEncoder[] enc = encoders();
        CopyBuffer buf = new CopyBuffer(1 << 20);
        for (int round = 0; round < 3; round++) {
            long t = System.nanoTime();
            for (long i = 0; i < ROWS; i++) {
                if (buf.size() > 64 << 20) {
                    buf.reset();
                }
                buf.addRow(row(i, 0), enc);
            }
            report("client", "row() + encode, round " + round, ROWS, System.nanoTime() - t);
            buf.reset();
        }
        long t = System.nanoTime();
        long sink = 0;
        for (long i = 0; i < ROWS; i++) {
            sink += row(i, 0).length;
        }
        report("client", "row() only", ROWS + sink * 0, System.nanoTime() - t);
    }

    @ParameterizedTest
    @ValueSource(strings = {EmbeddedSlackerDb.SINGLE, EmbeddedSlackerDb.DUCKLAKE})
    void sqlSteps(String mode) throws Exception {
        try (EmbeddedSlackerDb db = EmbeddedSlackerDb.start(mode, dir); Connection c = db.connect();
             Statement s = c.createStatement()) {
            s.execute("CREATE TABLE direct " + DDL);
            s.execute("CREATE TABLE target " + DDL);
            s.execute("CREATE TABLE stg AS SELECT * FROM target LIMIT 0");
            report(mode, "COPY straight into target", ROWS, copy(c, "direct", 0, ROWS, 0));
            report(mode, "COPY into staging", ROWS, copy(c, "stg", 0, ROWS, 0));
            c.setAutoCommit(false);
            long t = timed(s, "INSERT INTO target BY NAME SELECT * FROM stg") + timed(s, "DROP TABLE stg");
            c.commit();
            t = t + 0;
            report(mode, "commit: INSERT..SELECT + DROP", ROWS, t);
            c.setAutoCommit(true);
            if (mode.equals(EmbeddedSlackerDb.DUCKLAKE)) {
                // three copies of ROWS rows were written: direct, staging (dropped), target
                System.out.printf("BENCH %-8s lake_data after append: %,d bytes%n", mode,
                        dirSize(dir.resolve("lake_data")));
                s.execute("CALL ducklake_expire_snapshots('flink', older_than => now())");
                s.execute("CALL ducklake_cleanup_old_files('flink', cleanup_all => true)");
                System.out.printf("BENCH %-8s lake_data after expire + cleanup: %,d bytes%n", mode,
                        dirSize(dir.resolve("lake_data")));
            }

            // upsert: a change set of ROWS/2 rows over ROWS/4 keys, half of them existing
            long changes = ROWS / 2;
            long keys = ROWS / 4;
            s.execute("CREATE TABLE ut " + DDL);
            copy(c, "ut", 0, keys / 2 * 2, 0); // keys 0..keys-1 exist... (ids 0..keys-1)
            s.execute("CREATE TABLE chg AS SELECT *, 0::BIGINT AS __dbflink_seq, false AS __dbflink_del FROM ut LIMIT 0");
            s.execute("CREATE TABLE chg_raw " + DDL);
            copy(c, "chg_raw", keys / 2, changes, 0);
            // ids keys/2 .. keys/2+changes: map onto keys with repeats
            s.execute("INSERT INTO chg SELECT id % " + keys + " + " + (keys / 2) + ", user_id, name, amount, qty, ts, flag, "
                    + "note, row_number() OVER (), (id % 10 = 0) FROM chg_raw");
            c.setAutoCommit(false);
            long d = timed(s, "DELETE FROM ut USING (SELECT DISTINCT id FROM chg) AS k WHERE ut.id = k.id");
            long ins = timed(s, "INSERT INTO ut BY NAME SELECT * EXCLUDE (__dbflink_seq, __dbflink_del) FROM chg "
                    + "QUALIFY row_number() OVER (PARTITION BY id ORDER BY __dbflink_seq DESC) = 1 AND NOT __dbflink_del");
            long cm = System.nanoTime();
            c.commit();
            cm = System.nanoTime() - cm;
            c.setAutoCommit(true);
            report(mode, "upsert commit: DELETE USING", changes, d);
            report(mode, "upsert commit: INSERT QUALIFY", changes, ins);
            report(mode, "upsert commit: COMMIT", changes, cm);
        }
    }

    /** Aggregate COPY throughput of 1, 2, 4, 8 connections, each into its own table. */
    @ParameterizedTest
    @ValueSource(strings = {EmbeddedSlackerDb.SINGLE, EmbeddedSlackerDb.DUCKLAKE})
    void parallelCopy(String mode) throws Exception {
        try (EmbeddedSlackerDb db = EmbeddedSlackerDb.start(mode, dir)) {
            for (int n : new int[]{1, 2, 4, 8}) {
                long per = ROWS / n;
                java.util.List<Thread> threads = new java.util.ArrayList<>();
                java.util.concurrent.atomic.AtomicReference<Throwable> err = new java.util.concurrent.atomic.AtomicReference<>();
                for (int k = 0; k < n; k++) {
                    String table = "pc_" + n + "_" + k;
                    db.exec("CREATE TABLE " + table + " " + DDL);
                    long from = k * per;
                    threads.add(new Thread(() -> {
                        try (Connection c = db.connect()) {
                            copy(c, table, from, per, 0);
                        } catch (Throwable e) {
                            err.set(e);
                        }
                    }));
                }
                long t = System.nanoTime();
                threads.forEach(Thread::start);
                for (Thread th : threads) {
                    th.join();
                }
                long nanos = System.nanoTime() - t;
                if (err.get() != null) {
                    throw new AssertionError(err.get());
                }
                report(mode, "parallel COPY x" + n, per * n, nanos);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {EmbeddedSlackerDb.SINGLE, EmbeddedSlackerDb.DUCKLAKE})
    void sinkJobs(String mode) throws Exception {
        String ps = System.getProperty("bench.parallelism", "1,4,8");
        for (int parallelism : java.util.Arrays.stream(ps.split(",")).mapToInt(Integer::parseInt).toArray()) {
            for (boolean upsert : new boolean[]{false, true}) {
                if (Boolean.getBoolean("bench.appendOnly") && upsert) {
                    continue;
                }
                Path sub = Files.createDirectories(dir.resolve("p" + parallelism + upsert));
                try (EmbeddedSlackerDb db = EmbeddedSlackerDb.start(mode, sub)) {
                    db.exec("CREATE TABLE t " + DDL);
                    long keys = upsert ? Long.getLong("bench.keys", ROWS / 4) : 0;
                    StreamExecutionEnvironment env = DbFlinkSinkJobTest.env(parallelism, 0);
                    env.enableCheckpointing(Long.getLong("bench.checkpoint", 2_000L));
                    DataGeneratorSource<Long> source = new DataGeneratorSource<>(i -> i, ROWS, Types.LONG);
                    DbFlinkSink.Builder<Long> b = DbFlinkSink.<Long>builder().url(db.url()).username("main").password("")
                            .table("t").sinkId("bench")
                            .bufferFlushMaxRows(Long.getLong("bench.maxRows", DbFlinkSinkOptions.DEFAULT_MAX_ROWS))
                            .columns("id", "user_id", "name", "amount", "qty", "ts", "flag", "note")
                            .converter(i -> row(i, keys));
                    if (upsert) {
                        b.primaryKey("id");
                    }
                    var src = env.fromSource(source, WatermarkStrategy.noWatermarks(), "gen");
                    if (upsert) {
                        src = src.setParallelism(1);  // one partition keeps each key's order
                    }
                    src.sinkTo(b.build());
                    long t = System.nanoTime();
                    env.execute("bench");
                    long nanos = System.nanoTime() - t;
                    report(mode, (upsert ? "job upsert" : "job append") + " p=" + parallelism + " rows="
                            + Long.getLong("bench.maxRows", DbFlinkSinkOptions.DEFAULT_MAX_ROWS) + " ckpt="
                            + Long.getLong("bench.checkpoint", 2_000L), ROWS, nanos);
                    long expect = upsert ? keys : ROWS;
                    long got = db.scalarLong("SELECT count(*) FROM t");
                    if (got != expect) {
                        throw new AssertionError("expected " + expect + " rows, got " + got);
                    }
                    System.out.printf("BENCH %-8s   staging rows written: %,d, commits: %,d%n", mode,
                            db.scalarLong("SELECT sum(row_count) FROM \"__dbflink\".ckpt_bench"),
                            db.scalarLong("SELECT count(DISTINCT label) FROM \"__dbflink\".ckpt_bench"));
                }
            }
        }
    }
}
