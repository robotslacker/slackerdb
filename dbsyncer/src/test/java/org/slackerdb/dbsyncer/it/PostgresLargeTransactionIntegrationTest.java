package org.slackerdb.dbsyncer.it;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * PostgreSQL 大事务：单个事务上百万行，超过 {@code batch.maxBufferedBytes} 后溢出到临时文件，
 * 整体在一个目标事务里提交；内存不随事务大小增长（用 {@code -Xmx} 限制堆时也能跑完）。
 *
 * <p>有主键表 INSERT 一次、UPDATE 一次，再往无主键表（{@code REPLICA IDENTITY FULL}）INSERT 一次。
 * 值覆盖多种类型，抽一行逐列核对。结束后临时文件必须删除。</p>
 */
@Tag("integration")
class PostgresLargeTransactionIntegrationTest {

    private static final int ROWS = IntegrationSupport.intProperty("dbsyncer.it.pg.largeRows", 1_000_000);

    @Test
    void largeTransactionsAreSpilledAndAppliedWhole() throws Exception {
        String suffix = IntegrationSupport.suffix();
        String schema = "it_big_" + suffix;
        String jobName = "itpgbig" + suffix;
        String t = schema + ".big";
        String n = schema + ".nopk";
        List<Path> spillBefore = spillFiles();
        Connection pg = PgIt.connect();
        IntegrationSupport fixture = null;
        try {
            IntegrationSupport.execute(pg, "CREATE SCHEMA " + schema);
            IntegrationSupport.execute(pg, "CREATE TABLE " + t + " (id INTEGER PRIMARY KEY, d DATE, ts TIMESTAMPTZ,"
                    + " num NUMERIC(20,5), j JSONB, b BYTEA, m MONEY, pad TEXT)");
            IntegrationSupport.execute(pg, "CREATE TABLE " + n + " (k INTEGER, v TEXT)");
            fixture = IntegrationSupport.start(config(schema, jobName));
            IntegrationSupport it = fixture;
            it.startJob(jobName, true);
            it.awaitState(jobName, "STREAMING", 120_000);

            long started = System.currentTimeMillis();
            IntegrationSupport.execute(pg, "INSERT INTO " + t + " SELECT g, DATE '2024-01-01' + (g % 3650),"
                    + " TIMESTAMPTZ '2024-01-01 00:00:00.123456+00' + g * INTERVAL '1 second',"
                    + " g + 0.12345, jsonb_build_object('n', g, 's', 'x'), decode(lpad(to_hex(g), 8, '0'), 'hex'),"
                    + " (g / 100.0)::numeric::money, repeat('p', 150) FROM generate_series(1, " + ROWS + ") g");
            awaitCount(it, "big", ROWS, "");
            System.out.println("[IT] insert of " + ROWS + " rows applied in " + (System.currentTimeMillis() - started) + " ms");

            started = System.currentTimeMillis();
            IntegrationSupport.execute(pg, "UPDATE " + t + " SET pad = 'u' || id, num = num * 2");
            awaitCount(it, "big", ROWS, " WHERE pad LIKE 'u%'");
            System.out.println("[IT] update of " + ROWS + " rows applied in " + (System.currentTimeMillis() - started) + " ms");

            // 无主键表
            int small = Math.max(1, ROWS / 10);
            IntegrationSupport.execute(pg, "INSERT INTO " + n + " SELECT g, 'v' || g FROM generate_series(1, " + small + ") g");
            awaitCount(it, "nopk", small, "");

            long spilled = it.module().jobManager().require(jobName).status().getJSONObject("metrics")
                    .getLongValue("spilledTransactions");
            System.out.println("[IT] spilledTransactions = " + spilled);
            assertTrue(spilled >= 3, "all three transactions should have been spilled, got " + spilled);

            String sample = "SELECT concat_ws('|', CAST(d AS VARCHAR), CAST(ts AT TIME ZONE 'UTC' AS VARCHAR),"
                    + " CAST(num AS VARCHAR), CAST(j AS VARCHAR), hex(b), CAST(m AS VARCHAR), pad)"
                    + " FROM \"memory\".\"sync\".\"big\" WHERE id = 123457";
            // 期望值与 PostgreSQL 自己的计算核对过（num 先 +0.12345 再 *2，money 按 lc_monetary 的两位小数）
            assertEquals("2032-03-26|2024-01-02 10:17:37.123456|246914.24690|{\"n\": 123457, \"s\": \"x\"}|0001E241|1234.57|u123457",
                    IntegrationSupport.queryString(it.duckDb(), sample));
            assertEquals(IntegrationSupport.queryString(pg, "SELECT sum(num)::text FROM " + t),
                    IntegrationSupport.queryString(it.duckDb(), "SELECT CAST(sum(num) AS VARCHAR) FROM \"memory\".\"sync\".\"big\""));
        } finally {
            if (fixture != null) {
                fixture.close();
            }
            PgIt.dropReplication(pg, jobName);
            IntegrationSupport.execute(pg, "DROP SCHEMA IF EXISTS " + schema + " CASCADE");
            pg.close();
        }
        List<Path> left = spillFiles();
        left.removeAll(spillBefore);
        assertTrue(left.isEmpty(), "spill files left behind: " + left);
    }

    /**
     * 大事务读到一半或写到一半时停作业：临时文件要删掉；重启后从检查点重放，整个事务一行不少。
     */
    @Test
    void stoppingDuringASpilledTransactionDeletesItsFileAndReplaysIt() throws Exception {
        String suffix = IntegrationSupport.suffix();
        String schema = "it_bigstop_" + suffix;
        String jobName = "itpgbigstop" + suffix;
        String t = schema + ".big";
        List<Path> spillBefore = spillFiles();
        Connection pg = PgIt.connect();
        IntegrationSupport fixture = null;
        try {
            IntegrationSupport.execute(pg, "CREATE SCHEMA " + schema);
            IntegrationSupport.execute(pg, "CREATE TABLE " + t + " (id INTEGER PRIMARY KEY, pad TEXT)");
            fixture = IntegrationSupport.start(config(schema, jobName));
            IntegrationSupport it = fixture;
            it.startJob(jobName, true);
            it.awaitState(jobName, "STREAMING", 120_000);

            IntegrationSupport.execute(pg, "INSERT INTO " + t + " SELECT g, repeat('p', 150) FROM generate_series(1, "
                    + ROWS + ") g");
            it.await("a spill file appears", 120_000, () -> {
                List<Path> now = spillFiles();
                now.removeAll(spillBefore);
                return !now.isEmpty();
            });
            it.stopJob(jobName);
            long partial = IntegrationSupport.queryInt(it.duckDb(), "SELECT count(*) FROM \"memory\".\"sync\".\"big\"");
            List<Path> left = spillFiles();
            left.removeAll(spillBefore);
            System.out.println("[IT] stopped during the spilled transaction: target rows " + partial
                    + ", spill files left " + left);
            assertTrue(left.isEmpty(), "spill files left after stop: " + left);
            assertTrue(partial == 0 || partial == ROWS, "a transaction must be applied whole, target has " + partial);

            it.startJob(jobName, false);
            it.awaitState(jobName, "STREAMING", 120_000);
            awaitCount(it, "big", ROWS, "");
        } finally {
            if (fixture != null) {
                fixture.close();
            }
            PgIt.dropReplication(pg, jobName);
            IntegrationSupport.execute(pg, "DROP SCHEMA IF EXISTS " + schema + " CASCADE");
            pg.close();
        }
        List<Path> left = spillFiles();
        left.removeAll(spillBefore);
        assertTrue(left.isEmpty(), "spill files left behind: " + left);
    }

    private static void awaitCount(IntegrationSupport it, String table, long expected, String where) {
        it.await(table + " has " + expected + " rows" + where, 600_000, () -> IntegrationSupport.queryInt(it.duckDb(),
                "SELECT count(*) FROM \"memory\".\"sync\".\"" + table + "\"" + where) == expected);
    }

    private static List<Path> spillFiles() throws IOException {
        try (Stream<Path> files = Files.list(Path.of(System.getProperty("java.io.tmpdir")))) {
            return new java.util.ArrayList<>(files.filter(p -> p.getFileName().toString().startsWith("dbsyncer-tx-")).toList());
        }
    }

    private static String config(String schema, String jobName) {
        return """
                version: 1
                defaults:
                  batch:
                    flushIntervalMs: 300
                    maxBufferedBytes: 1048576
                connections:
                  pg:
                    type: postgres
                    url: "%s"
                    username: %s
                    password: "%s"
                targets:
                  duck:
                    schema: sync
                jobs:
                  - name: %s
                    source: pg
                    target: duck
                    mode: snapshot+cdc
                    tables:
                      include:
                        - match: "%s.*"
                """.formatted(PgIt.URL, PgIt.USER, PgIt.PASSWORD, jobName, schema);
    }
}
