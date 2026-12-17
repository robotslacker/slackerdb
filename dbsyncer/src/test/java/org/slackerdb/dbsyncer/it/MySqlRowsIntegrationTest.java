package org.slackerdb.dbsyncer.it;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.sql.Connection;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.slackerdb.dbsyncer.it.MySqlIt.DATABASE;
import static org.slackerdb.dbsyncer.it.MySqlIt.PASSWORD;
import static org.slackerdb.dbsyncer.it.MySqlIt.USER;

/** 行级的边界情况：大事务、无主键表。 */
@Tag("integration")
class MySqlRowsIntegrationTest {

    private static final int LARGE_ROWS = IntegrationSupport.intProperty("dbsyncer.it.mysql.largeRows", 200_000);

    /**
     * 单个事务几十万行（INSERT 一次、UPDATE 一次，UPDATE 带前后两份镜像）：超过 batch.maxBufferedBytes
     * 后溢出到临时文件，整体在一个目标事务里提交。值覆盖各种类型，验证溢出前后一致。
     */
    @Test
    void largeTransactionsAreSpilledAndAppliedWhole() throws Exception {
        String suffix = IntegrationSupport.suffix();
        String table = "itb" + suffix + "_big";
        String jobName = "itbig" + suffix;
        String t = DATABASE + "." + table;
        try (Connection mysql = IntegrationSupport.connect(MySqlIt.SERVER_URL, USER, PASSWORD)) {
            IntegrationSupport.execute(mysql, "CREATE TABLE " + t + " (id INT PRIMARY KEY, d DATE, dt DATETIME(6),"
                    + " ts TIMESTAMP(3) NULL, dec65 DECIMAL(65,30), j JSON, b VARBINARY(16), bits BIT(5),"
                    + " e ENUM('x','y'), f FLOAT, u BIGINT UNSIGNED, pad VARCHAR(200))");
            try (IntegrationSupport it = IntegrationSupport.start(config(jobName, table, 1_048_576))) {
                it.startJob(jobName, true);
                it.awaitState(jobName, "STREAMING", 90_000);

                IntegrationSupport.execute(mysql, "SET SESSION cte_max_recursion_depth = " + (LARGE_ROWS + 1));
                IntegrationSupport.execute(mysql, "INSERT INTO " + t + " WITH RECURSIVE s(n) AS (SELECT 1 UNION ALL"
                        + " SELECT n + 1 FROM s WHERE n < " + LARGE_ROWS + ") SELECT n, DATE '2024-01-01' + INTERVAL"
                        + " (n % 3650) DAY, TIMESTAMP '2024-01-01 00:00:00.123456' + INTERVAL n SECOND,"
                        + " FROM_UNIXTIME(1700000000 + n), CONCAT(n, '.', LPAD(n, 30, '0')),"
                        + " JSON_OBJECT('n', n, 's', 'x'), UNHEX(LPAD(HEX(n), 8, '0')), n % 32,"
                        + " IF(n % 2 = 0, 'x', 'y'), n / 8, 18446744073709551615 - n, REPEAT('p', 150) FROM s");
                awaitCount(it, table, LARGE_ROWS, "");
                IntegrationSupport.execute(mysql, "UPDATE " + t + " SET pad = CONCAT('u', id), f = f * 2");
                awaitCount(it, table, LARGE_ROWS, " WHERE pad LIKE 'u%'");

                long spilled = it.module().jobManager().require(jobName).status().getJSONObject("metrics")
                        .getLongValue("spilledTransactions");
                assertTrue(spilled >= 2, "both transactions should have been spilled, got " + spilled);
                String sample = "SELECT concat_ws('|', CAST(d AS VARCHAR), CAST(dt AS VARCHAR),"
                        + " CAST(ts AT TIME ZONE 'UTC' AS VARCHAR), dec65, j, hex(b), bits, e, CAST(f AS VARCHAR),"
                        + " CAST(u AS VARCHAR), pad) FROM sync." + table + " WHERE id = 123457";
                // 期望值与 MySQL 自己的计算核对过（TIMESTAMP 按 UTC，BIT(5) 按规范的 5 位串，FLOAT 先 /8 再 *2）。
                assertEquals("2032-03-26|2024-01-02 10:17:37.123456|2023-11-16 08:30:57|"
                                + "123457.000000000000000000000000123457|{\"n\":123457,\"s\":\"x\"}|0001E241|00001|y|"
                                + "30864.25|18446744073709428158|u123457",
                        IntegrationSupport.queryString(it.duckDb(), sample));
            } finally {
                IntegrationSupport.execute(mysql, "DROP TABLE IF EXISTS " + t);
            }
        }
    }

    /** 无主键表：UPDATE/DELETE 按前镜像定位一行；两行完全相同时只动一行，与源库一致。 */
    @Test
    void tablesWithoutPrimaryKeyFollowUpdatesAndDeletes() throws Exception {
        String suffix = IntegrationSupport.suffix();
        String table = "itn" + suffix + "_nopk";
        String jobName = "itnopk" + suffix;
        String t = DATABASE + "." + table;
        try (Connection mysql = IntegrationSupport.connect(MySqlIt.SERVER_URL, USER, PASSWORD)) {
            IntegrationSupport.execute(mysql, "CREATE TABLE " + t + " (k INT, v VARCHAR(16), f DOUBLE, n INT)");
            IntegrationSupport.execute(mysql, "INSERT INTO " + t + " VALUES (1, 'dup', 0.1, NULL), (1, 'dup', 0.1, NULL),"
                    + " (2, 'b', 1.5, 7), (4, 'gone', 0.2, NULL), (4, 'gone', 0.2, NULL)");
            try (IntegrationSupport it = IntegrationSupport.start(config(jobName, table, 64L * 1024 * 1024))) {
                it.startJob(jobName, true);
                it.awaitState(jobName, "STREAMING", 90_000);
                IntegrationSupport.execute(mysql, "INSERT INTO " + t + " VALUES (3, 'c', 2.5, NULL)");
                IntegrationSupport.execute(mysql, "UPDATE " + t + " SET v = 'u' WHERE k = 2");
                IntegrationSupport.execute(mysql, "DELETE FROM " + t + " WHERE k = 1 LIMIT 1");
                IntegrationSupport.execute(mysql, "UPDATE " + t + " SET n = 9 WHERE k = 3");
                IntegrationSupport.execute(mysql, "DELETE FROM " + t + " WHERE k = 4");
                String expected = IntegrationSupport.queryString(mysql, "SELECT GROUP_CONCAT(CONCAT_WS('|', k, v, f,"
                        + " COALESCE(n, 'null')) ORDER BY k SEPARATOR ';') FROM " + t);
                assertEquals("1|dup|0.1|null;2|u|1.5|7;3|c|2.5|9", expected);
                it.await("target matches the source", 30_000, () -> expected.equals(IntegrationSupport.queryString(
                        it.duckDb(), "SELECT string_agg(concat_ws('|', k, v, f, coalesce(CAST(n AS VARCHAR), 'null')),"
                                + " ';' ORDER BY k) FROM sync." + table)));
            } finally {
                IntegrationSupport.execute(mysql, "DROP TABLE IF EXISTS " + t);
            }
        }
    }

    private static void awaitCount(IntegrationSupport it, String table, int expected, String where) {
        it.await(table + " has " + expected + " rows" + where, 300_000, () ->
                IntegrationSupport.tableExists(it.duckDb(), "memory", "sync", table)
                        && IntegrationSupport.queryInt(it.duckDb(), "SELECT count(*) FROM sync." + table + where)
                        == expected);
    }

    private static String config(String jobName, String table, long maxBufferedBytes) {
        return """
                version: 1
                defaults:
                  batch:
                    flushIntervalMs: 300
                    maxBufferedBytes: %d
                connections:
                  mysql:
                    type: mysql
                    url: %s
                    username: %s
                    password: "%s"
                targets:
                  duck:
                    schema: sync
                jobs:
                  - name: %s
                    source: mysql
                    target: duck
                    mode: snapshot+cdc
                    tables:
                      include:
                        - match: "%s.%s"
                """.formatted(maxBufferedBytes, MySqlIt.JOB_URL, USER, PASSWORD, jobName, DATABASE, table);
    }
}
