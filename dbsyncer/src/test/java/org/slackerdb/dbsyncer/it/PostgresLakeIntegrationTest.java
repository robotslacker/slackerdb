package org.slackerdb.dbsyncer.it;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * PostgreSQL 源、目标是 DuckLake（集群模式的实例库，数据内联开启）：没有主键约束时的写入、换主后从检查点续传、
 * 运行期 DDL 的跟随与回填（{@code DBSYNCER-PG-PLAN.md} 第 20 节）。
 *
 * <p>换主在进程内模拟，同 {@link MySqlLakeIntegrationTest}。{@code -Ddbsyncer.it.lake.moraineExt=...} 时
 * 目标改用 moraine 本地 catalog（与集群主节点相同的元数据实现）。</p>
 */
@Tag("integration")
class PostgresLakeIntegrationTest {

    @TempDir
    Path lake;

    /**
     * 源库一直在写（小事务和多语句事务；INSERT/UPDATE/DELETE、改主键、多行 UPDATE；有主键的表和
     * {@code REPLICA IDENTITY FULL} 的无主键表），期间换主；最终目标与源库逐行一致、没有重复行。
     */
    @Test
    void theNewPrimaryResumesFromTheCheckpoint() throws Exception {
        String suffix = IntegrationSupport.suffix();
        String schema = "it_lake_" + suffix;
        String jobName = "itpglake" + suffix;
        Connection pg = PgIt.connect();
        AtomicBoolean running = new AtomicBoolean(true);
        AtomicLong statements = new AtomicLong();
        AtomicReference<Throwable> workloadError = new AtomicReference<>();
        Thread workload = new Thread(() -> runWorkload(schema, running, statements, workloadError), "it-workload");
        try {
            IntegrationSupport.execute(pg, "CREATE SCHEMA " + schema);
            IntegrationSupport.execute(pg, "CREATE TABLE " + schema + ".t (id INT PRIMARY KEY, v TEXT, n INT,"
                    + " big TEXT)");
            // big 超过 TOAST 阈值：只改别的列时 pgoutput 不发它（未变化的 TOAST），目标必须保留原值
            IntegrationSupport.execute(pg, "INSERT INTO " + schema + ".t SELECT g, 's' || g, 0, CASE WHEN g % 3 = 0"
                    + " THEN (SELECT string_agg(md5(g::text || i::text), '') FROM generate_series(1, 300) i) END"
                    + " FROM generate_series(1, 300) g");
            // 无主键、有重复行：UPDATE/DELETE 按前镜像只改一行
            IntegrationSupport.execute(pg, "CREATE TABLE " + schema + ".n (k INT, v TEXT)");
            IntegrationSupport.execute(pg, "INSERT INTO " + schema + ".n SELECT g % 50, 'n' || (g % 7)"
                    + " FROM generate_series(1, 200) g");
            IntegrationSupport first = IntegrationSupport.startOnLake(config(schema, jobName), lake, false);
            try {
                first.startJob(jobName, true);
                first.awaitState(jobName, "STREAMING", 90_000);
                workload.start();
                IntegrationSupport.sleep(4_000);
                first.demote();
            } finally {
                first.close();
            }
            long atDemotion = statements.get();
            IntegrationSupport.sleep(2_000);
            try (IntegrationSupport second = IntegrationSupport.startOnLake(config(schema, jobName), lake, true)) {
                second.awaitState(jobName, "STREAMING", 90_000);
                IntegrationSupport.sleep(4_000);
                running.set(false);
                workload.join(30_000);
                assertNull(workloadError.get(), "workload failed");
                System.out.println("[IT] workload: " + statements.get() + " transactions, " + atDemotion
                        + " before the demotion");
                awaitRows(second, pg, schema + ".t", "\"lake\".\"sync\".\"t\"", "id, v, n, md5(big)", "id");
                assertTrue(IntegrationSupport.queryInt(pg, "SELECT count(*) FROM " + schema + ".t WHERE big IS NOT NULL")
                        > 50, "TOASTed values survived the workload");
                awaitRows(second, pg, schema + ".n", "\"lake\".\"sync\".\"n\"", "k, v", "k, v");
                assertEquals(0, IntegrationSupport.queryInt(second.duckDb(), "SELECT count(*) - count(DISTINCT id)"
                        + " FROM lake.sync.t"), "duplicate keys in the target");
                assertEquals(1, IntegrationSupport.queryInt(second.duckDb(), "SELECT count(*) FROM"
                        + " sysaux.v$dbsync_checkpoint WHERE job_name = '" + jobName + "'"));
                assertEquals("STREAMING", second.module().jobManager().require(jobName).state().name(),
                        String.valueOf(second.module().jobManager().require(jobName).lastError()));
                second.stopJob(jobName);
            }
        } finally {
            running.set(false);
            workload.join(30_000);
            PgIt.dropReplication(pg, jobName);
            IntegrationSupport.execute(pg, "DROP SCHEMA IF EXISTS " + schema + " CASCADE");
            pg.close();
        }
    }

    /** 目标缺一行（模拟读不到内联行）时，源库对这一行的 UPDATE 让作业暂停，检查点不前进。 */
    @Test
    void aMissingTargetRowPausesTheJob() throws Exception {
        String suffix = IntegrationSupport.suffix();
        String schema = "it_lakemiss_" + suffix;
        String jobName = "itpglakemiss" + suffix;
        Connection pg = PgIt.connect();
        try {
            IntegrationSupport.execute(pg, "CREATE SCHEMA " + schema);
            IntegrationSupport.execute(pg, "CREATE TABLE " + schema + ".t (id INT PRIMARY KEY, v TEXT, n INT)");
            IntegrationSupport.execute(pg, "CREATE TABLE " + schema + ".n (k INT, v TEXT)");
            IntegrationSupport.execute(pg, "INSERT INTO " + schema + ".t VALUES (1, 'a', 0), (2, 'b', 0)");
            IntegrationSupport.execute(pg, "INSERT INTO " + schema + ".n VALUES (1, 'a'), (2, 'b')");
            try (IntegrationSupport it = IntegrationSupport.startOnLake(config(schema, jobName), lake, false)) {
                it.startJob(jobName, true);
                it.awaitState(jobName, "STREAMING", 90_000);
                IntegrationSupport.execute(pg, "UPDATE " + schema + ".t SET v = 'b2' WHERE id = 2");
                it.await("first update applied", 30_000, () -> "b2".equals(IntegrationSupport.queryString(
                        it.duckDb(), "SELECT v FROM lake.sync.t WHERE id = 2")));
                long checkpoint = lsn(it, jobName);

                IntegrationSupport.execute(it.duckDb(), "DELETE FROM lake.sync.t WHERE id = 1");
                IntegrationSupport.execute(pg, "UPDATE " + schema + ".t SET v = 'a2' WHERE id = 1");
                String error = it.awaitFailure(jobName, "PAUSED", 60_000);
                assertTrue(error.contains("matched no row"), error);
                assertEquals(checkpoint, lsn(it, jobName));

                // 无主键表同样：按前镜像找不到行就暂停
                PostgresRuntimeDdlIntegrationTest.start(it, jobName, true);
                it.awaitState(jobName, "STREAMING", 90_000);
                checkpoint = lsn(it, jobName);
                IntegrationSupport.execute(it.duckDb(), "DELETE FROM lake.sync.n WHERE k = 1");
                IntegrationSupport.execute(pg, "DELETE FROM " + schema + ".n WHERE k = 1");
                error = it.awaitFailure(jobName, "PAUSED", 60_000);
                assertTrue(error.contains("matched no row"), error);
                assertEquals(checkpoint, lsn(it, jobName));
            }
        } finally {
            PgIt.dropReplication(pg, jobName);
            IntegrationSupport.execute(pg, "DROP SCHEMA IF EXISTS " + schema + " CASCADE");
            pg.close();
        }
    }

    /**
     * 运行期 DDL 在 DuckLake 上跟随：改目标表、带变化的源事务、按主键 {@code UPDATE ... FROM (VALUES ...)} 回填、
     * 检查点在同一个 DuckLake 事务里提交；之后换主，新主节点用湖里保存的源表结构续传，再跟随一次变化。
     */
    @Test
    void followsSchemaChangesOnTheLake() throws Exception {
        String suffix = IntegrationSupport.suffix();
        String schema = "it_lakeddl_" + suffix;
        String jobName = "itpglakeddl" + suffix;
        String t = schema + ".t";
        Connection pg = PgIt.connect();
        try {
            IntegrationSupport.execute(pg, "CREATE SCHEMA " + schema);
            IntegrationSupport.execute(pg, "CREATE TABLE " + t + " (k INT PRIMARY KEY, a INT)");
            IntegrationSupport.execute(pg, "CREATE TABLE " + schema + ".n (k INT, v TEXT)");
            IntegrationSupport.execute(pg, "INSERT INTO " + t + " SELECT g, g * 10 FROM generate_series(1, 2500) g");
            var tt = new PostgresRuntimeDdlIntegrationTest.Table(t, "\"lake\".\"sync\".\"t\"");
            IntegrationSupport first = IntegrationSupport.startOnLake(config(schema, jobName), lake, false);
            try {
                first.startJob(jobName, true);
                first.awaitState(jobName, "STREAMING", 90_000);

                // 已有行（超过一个回填块）在源库变成 7，没有行事件
                IntegrationSupport.execute(pg, "ALTER TABLE " + t + " ADD COLUMN c INT DEFAULT 7");
                IntegrationSupport.execute(pg, "INSERT INTO " + t + " VALUES (3000, 30)");
                IntegrationSupport.execute(pg, "UPDATE " + t + " SET a = 11, c = 8 WHERE k = 1");
                PostgresRuntimeDdlIntegrationTest.awaitSame(first, jobName, pg, tt, "lake: add column with a default");

                // 同一个事务：旧结构 INSERT/UPDATE/DELETE、加列、新结构写入
                IntegrationSupport.execute(pg, "BEGIN; INSERT INTO " + t + " VALUES (3001, 31); UPDATE " + t
                        + " SET a = 12 WHERE k = 2; DELETE FROM " + t + " WHERE k = 3; ALTER TABLE " + t
                        + " ADD COLUMN f TEXT DEFAULT 'f'; INSERT INTO " + t + " VALUES (3002, 32, 9, 'g'); UPDATE "
                        + t + " SET f = 'h' WHERE k = 4; COMMIT");
                PostgresRuntimeDdlIntegrationTest.awaitSame(first, jobName, pg, tt, "lake: DDL inside a transaction");

                // 改类型并改写值：删列重建再回填
                IntegrationSupport.execute(pg, "ALTER TABLE " + t + " ALTER COLUMN f DROP DEFAULT,"
                        + " ALTER COLUMN f TYPE INT USING length(f) + k");
                IntegrationSupport.execute(pg, "INSERT INTO " + t + " VALUES (3003, 33, 1, 1)");
                PostgresRuntimeDdlIntegrationTest.awaitSame(first, jobName, pg, tt, "lake: type changed with USING");

                // 没有 DML 的整表重写（标记消息路径）
                IntegrationSupport.execute(pg, "ALTER TABLE " + t + " ALTER COLUMN a TYPE BIGINT USING a * 2");
                PostgresRuntimeDdlIntegrationTest.awaitSame(first, jobName, pg, tt, "lake: rewrite without DML");

                // 改列名，并在同一批里写入
                IntegrationSupport.execute(pg, "ALTER TABLE " + t + " RENAME COLUMN c TO c2");
                IntegrationSupport.execute(pg, "UPDATE " + t + " SET c2 = 99 WHERE k BETWEEN 10 AND 20");
                PostgresRuntimeDdlIntegrationTest.awaitSame(first, jobName, pg, tt, "lake: column renamed");
                first.demote();
            } finally {
                first.close();
            }

            // 换主期间再改一次：新主节点按湖里保存的结构比对、跟随
            IntegrationSupport.execute(pg, "ALTER TABLE " + t + " ADD COLUMN d TEXT DEFAULT 'x'");
            IntegrationSupport.execute(pg, "INSERT INTO " + t + " VALUES (3004, 34)");
            try (IntegrationSupport second = IntegrationSupport.startOnLake(config(schema, jobName), lake, true)) {
                second.awaitState(jobName, "STREAMING", 90_000);
                PostgresRuntimeDdlIntegrationTest.awaitSame(second, jobName, pg, tt, "lake: DDL across a primary change");
                IntegrationSupport.execute(pg, "ALTER TABLE " + t + " DROP COLUMN f");
                IntegrationSupport.execute(pg, "DELETE FROM " + t + " WHERE k > 2000");
                PostgresRuntimeDdlIntegrationTest.awaitSame(second, jobName, pg, tt, "lake: after the primary change");
                second.stopJob(jobName);
            }
        } finally {
            PgIt.dropReplication(pg, jobName);
            IntegrationSupport.execute(pg, "DROP SCHEMA IF EXISTS " + schema + " CASCADE");
            pg.close();
        }
    }

    private static long lsn(IntegrationSupport it, String jobName) throws Exception {
        return Long.parseLong(IntegrationSupport.queryString(it.duckDb(), "SELECT lsn FROM"
                + " sysaux.v$dbsync_checkpoint WHERE job_name = '" + jobName + "'"));
    }

    /** 等目标与源表的全部行一致（按 {@code order} 排序拼成文本）；不一致时列出两边各自多出的行。 */
    private static void awaitRows(IntegrationSupport it, Connection pg, String source, String target,
                                  String columns, String order) throws Exception {
        String select = "SELECT concat_ws('|', " + columns + ") FROM %s ORDER BY " + order;
        List<String> expected = PostgresRuntimeDdlIntegrationTest.rows(pg, select.formatted(source));
        try {
            it.await("target " + target + " matches the source", 60_000, () ->
                    expected.equals(PostgresRuntimeDdlIntegrationTest.rows(it.duckDb(), select.formatted(target))));
        } catch (AssertionError e) {
            List<String> actual = PostgresRuntimeDdlIntegrationTest.rows(it.duckDb(), select.formatted(target));
            Set<String> missing = new TreeSet<>(expected);
            missing.removeAll(actual);
            Set<String> extra = new TreeSet<>(actual);
            extra.removeAll(expected);
            throw new AssertionError(target + ": " + expected.size() + " source rows, " + actual.size()
                    + " target rows; only in the source " + missing + "; only in the target " + extra, e);
        }
    }

    private static void runWorkload(String schema, AtomicBoolean running, AtomicLong statements,
                                    AtomicReference<Throwable> error) {
        String t = schema + ".t";
        String n = schema + ".n";
        try (Connection pg = PgIt.connect()) {
            ThreadLocalRandom random = ThreadLocalRandom.current();
            while (running.get()) {
                int id = random.nextInt(1, 600);
                int k = random.nextInt(0, 60);
                String sql = switch (random.nextInt(10)) {
                    case 0 -> "INSERT INTO " + t + " VALUES (" + id + ", 'i" + id + "', 1)"
                            + " ON CONFLICT (id) DO UPDATE SET n = " + t + ".n + 1";
                    case 1 -> "UPDATE " + t + " SET n = n + 1, v = 'u' || n WHERE id = " + id;
                    case 9 -> "UPDATE " + t + " SET big = (SELECT string_agg(md5(random()::text), '')"
                            + " FROM generate_series(1, 300)) WHERE id = " + id;
                    case 2 -> "DELETE FROM " + t + " WHERE id = " + id;
                    case 3 -> "UPDATE " + t + " SET id = id + 1000 WHERE id = " + id
                            + " AND NOT EXISTS (SELECT 1 FROM " + t + " WHERE id = " + (id + 1000) + ")";
                    case 4 -> "UPDATE " + t + " SET n = n + 1 WHERE id BETWEEN " + id + " AND " + (id + 20);
                    case 5 -> "BEGIN; INSERT INTO " + t + " VALUES (" + (id + 5000) + ", 'x', 0) ON CONFLICT DO NOTHING;"
                            + " UPDATE " + t + " SET v = 'y' WHERE id = " + (id + 5000) + "; DELETE FROM " + t
                            + " WHERE id = " + id + "; INSERT INTO " + n + " VALUES (" + k + ", 'tx'); COMMIT";
                    case 6 -> "INSERT INTO " + n + " VALUES (" + k + ", 'n" + (k % 7) + "')";
                    case 7 -> "UPDATE " + n + " SET v = v || '+' WHERE ctid = (SELECT ctid FROM " + n
                            + " WHERE k = " + k + " LIMIT 1)";
                    default -> "DELETE FROM " + n + " WHERE ctid = (SELECT ctid FROM " + n + " WHERE k = " + k
                            + " LIMIT 1)";
                };
                IntegrationSupport.execute(pg, sql);
                statements.incrementAndGet();
                IntegrationSupport.sleep(5);
            }
        } catch (Throwable e) {
            error.set(e);
        }
    }

    private static String config(String schema, String jobName) {
        return """
                version: 1
                defaults:
                  batch:
                    flushIntervalMs: 300
                connections:
                  pg:
                    type: postgres
                    url: "%s"
                    username: %s
                    password: "%s"
                    replication:
                      statusIntervalMs: 300
                      schemaCheckIntervalMs: 500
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
                        - match: "%s.t"
                        - match: "%s.n"
                """.formatted(PgIt.URL, PgIt.USER, PgIt.PASSWORD, jobName, schema, schema);
    }
}
