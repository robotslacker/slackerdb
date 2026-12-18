package org.slackerdb.dbsyncer.it;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 分区表（{@code DBSYNCER-PG-PLAN.md} 第 3 节问题 11）：按分区根表同步（{@code publish_via_partition_root}），
 * 匹配到根表时它的分区不再单独同步；运行期 ATTACH/DETACH 分区（行进出根表却没有行事件）暂停并提示 resync。
 */
@Tag("integration")
class PostgresPartitionIntegrationTest {

    private static final String M = "\"memory\".\"sync\".\"m\"";

    @Test
    void syncsThroughThePartitionRoot() throws Exception {
        String suffix = IntegrationSupport.suffix();
        String schema = "it_part_" + suffix;
        String jobName = "itpgpart" + suffix;
        String m = schema + ".m";
        Connection pg = PgIt.connect();
        IntegrationSupport fixture = null;
        try {
            IntegrationSupport.execute(pg, "CREATE SCHEMA " + schema);
            IntegrationSupport.execute(pg, "CREATE TABLE " + m + " (k INT, d DATE, v TEXT, PRIMARY KEY (k, d))"
                    + " PARTITION BY RANGE (d)");
            IntegrationSupport.execute(pg, "CREATE TABLE " + schema + ".m_2025 PARTITION OF " + m
                    + " FOR VALUES FROM ('2025-01-01') TO ('2026-01-01')");
            // 二级分区
            IntegrationSupport.execute(pg, "CREATE TABLE " + schema + ".m_2026 PARTITION OF " + m
                    + " FOR VALUES FROM ('2026-01-01') TO ('2027-01-01') PARTITION BY HASH (k)");
            IntegrationSupport.execute(pg, "CREATE TABLE " + schema + ".m_2026_0 PARTITION OF " + schema
                    + ".m_2026 FOR VALUES WITH (MODULUS 2, REMAINDER 0)");
            IntegrationSupport.execute(pg, "CREATE TABLE " + schema + ".m_2026_1 PARTITION OF " + schema
                    + ".m_2026 FOR VALUES WITH (MODULUS 2, REMAINDER 1)");
            IntegrationSupport.execute(pg, "INSERT INTO " + m + " SELECT g, DATE '2025-06-01' + (g % 400), 'v' || g"
                    + " FROM generate_series(1, 200) g");
            // schema.*：根表、中间层、叶子分区都匹配，只同步根表
            fixture = IntegrationSupport.start(config(schema + ".*", jobName, null));
            IntegrationSupport it = fixture;
            it.startJob(jobName, true);
            it.awaitState(jobName, "STREAMING", 120_000);
            assertEquals(List.of("m"), rows(it.duckDb(), "SELECT table_name FROM information_schema.tables"
                    + " WHERE table_catalog = 'memory' AND table_schema = 'sync' ORDER BY 1"));
            assertEquals("true", text(pg, "SELECT bool_and(pubviaroot)::text FROM pg_publication p"
                    + " JOIN pg_publication_tables t ON t.pubname = p.pubname WHERE t.schemaname = '" + schema
                    + "' AND t.tablename = 'm'"));
            awaitSame(it, pg, m, jobName, "snapshot");

            // 增量：落在不同分区的写入、跨分区的 UPDATE（PG 发成删 + 插）、直接写分区
            IntegrationSupport.execute(pg, "INSERT INTO " + m + " VALUES (1000, '2025-03-01', 'a'), (1001, '2026-03-01', 'b')");
            IntegrationSupport.execute(pg, "UPDATE " + m + " SET v = 'u' WHERE k <= 20");
            IntegrationSupport.execute(pg, "UPDATE " + m + " SET d = DATE '2026-02-02' WHERE k = 1000");
            IntegrationSupport.execute(pg, "DELETE FROM " + m + " WHERE k BETWEEN 50 AND 59");
            IntegrationSupport.execute(pg, "UPDATE " + schema + ".m_2025 SET v = 'leaf' WHERE k = 21");
            IntegrationSupport.execute(pg, "INSERT INTO " + schema + ".m_2026_1 SELECT k, d, 'h' FROM (VALUES"
                    + " (5000, DATE '2026-05-05'), (5001, DATE '2026-05-05'), (5002, DATE '2026-05-05')) x(k, d)"
                    + " WHERE satisfies_hash_partition('" + schema + ".m_2026'::regclass, 2, 1, k)");
            awaitSame(it, pg, m, jobName, "cdc");

            // 新建空分区（CREATE ... PARTITION OF）、VACUUM FULL：照常跟随，不暂停
            IntegrationSupport.execute(pg, "CREATE TABLE " + schema + ".m_2028 PARTITION OF " + m
                    + " FOR VALUES FROM ('2028-01-01') TO ('2029-01-01')");
            IntegrationSupport.execute(pg, "INSERT INTO " + m + " VALUES (3000, '2028-01-05', 'new')");
            IntegrationSupport.execute(pg, "VACUUM FULL " + schema + ".m_2025");
            awaitQuiet(it, jobName);
            awaitSame(it, pg, m, jobName, "new partition, vacuum full");

            // TRUNCATE 单个分区：按根表发布时 PG 根本不发 → 暂停
            IntegrationSupport.execute(pg, "TRUNCATE " + schema + ".m_2028");
            String error = awaitPause(it, jobName, "truncated");
            assertTrue(error.contains("m_2028") && error.contains("resync"), error);
            start(it, jobName, true);
            it.awaitState(jobName, "STREAMING", 120_000);
            awaitSame(it, pg, m, jobName, "after truncate + resync");

            // ATTACH 一个已有数据的表：行进了根表，流里没有 → 暂停
            IntegrationSupport.execute(pg, "CREATE TABLE " + schema + ".m_2027 (k INT, d DATE, v TEXT, PRIMARY KEY (k, d))");
            IntegrationSupport.execute(pg, "INSERT INTO " + schema + ".m_2027 VALUES (2000, '2027-05-01', 'x')");
            IntegrationSupport.execute(pg, "ALTER TABLE " + m + " ATTACH PARTITION " + schema
                    + ".m_2027 FOR VALUES FROM ('2027-01-01') TO ('2028-01-01')");
            error = awaitPause(it, jobName, "attached with rows");
            start(it, jobName, true);
            it.awaitState(jobName, "STREAMING", 120_000);
            awaitSame(it, pg, m, jobName, "after attach + resync");

            // DETACH 有数据的分区：行离开根表，没有删除事件 → 暂停；DETACH 空分区不暂停
            IntegrationSupport.execute(pg, "ALTER TABLE " + m + " DETACH PARTITION " + schema + ".m_2025");
            awaitPause(it, jobName, "detached");
            start(it, jobName, true);
            it.awaitState(jobName, "STREAMING", 120_000);
            awaitSame(it, pg, m, jobName, "after detach + resync");
            IntegrationSupport.execute(pg, "CREATE TABLE " + schema + ".m_2030 PARTITION OF " + m
                    + " FOR VALUES FROM ('2030-01-01') TO ('2031-01-01')");
            awaitQuiet(it, jobName);
            IntegrationSupport.execute(pg, "ALTER TABLE " + m + " DETACH PARTITION " + schema + ".m_2030");
            awaitQuiet(it, jobName);
            assertEquals("STREAMING", it.module().jobManager().require(jobName).state().name());

            // 删分区 → 暂停
            IntegrationSupport.execute(pg, "DROP TABLE " + schema + ".m_2027");
            awaitPause(it, jobName, "dropped");
            start(it, jobName, true);
            it.awaitState(jobName, "STREAMING", 120_000);
            awaitSame(it, pg, m, jobName, "after drop + resync");

            // TRUNCATE 根表：流里有，照常同步
            IntegrationSupport.execute(pg, "TRUNCATE " + m);
            IntegrationSupport.execute(pg, "INSERT INTO " + m + " VALUES (7, '2026-07-07', 'after truncate')");
            awaitSame(it, pg, m, jobName, "truncate root");
            awaitQuiet(it, jobName); // 各分区换了 relfilenode，但这是流里有的 TRUNCATE：不暂停

            // 停机期间 TRUNCATE 根表：续传前和连上时的目录比对都先于流读到这个 TRUNCATE，看到的是分区换了
            // relfilenode。它在流里有，不能当成"TRUNCATE 了单个分区"暂停
            it.module().jobManager().stop(jobName, true, 30_000);
            IntegrationSupport.execute(pg, "TRUNCATE " + m);
            IntegrationSupport.execute(pg, "INSERT INTO " + m + " VALUES (8, '2026-08-08', 'downtime truncate'),"
                    + " (9, '2028-09-09', 'downtime truncate')");
            start(it, jobName, false);
            it.awaitState(jobName, "STREAMING", 120_000);
            awaitSame(it, pg, m, jobName, "downtime truncate root");
            awaitQuiet(it, jobName);
            assertEquals("STREAMING", it.module().jobManager().require(jobName).state().name(),
                    it.module().jobManager().require(jobName).lastError());

            // 停机期间 ATTACH 有数据的表：续传前比对检查点保存的分区 → 暂停
            it.module().jobManager().stop(jobName, true, 30_000);
            IntegrationSupport.execute(pg, "CREATE TABLE " + schema + ".m_2029 (k INT, d DATE, v TEXT, PRIMARY KEY (k, d))");
            IntegrationSupport.execute(pg, "INSERT INTO " + schema + ".m_2029 VALUES (2900, '2029-05-01', 'y')");
            IntegrationSupport.execute(pg, "ALTER TABLE " + m + " ATTACH PARTITION " + schema
                    + ".m_2029 FOR VALUES FROM ('2029-01-01') TO ('2030-01-01')");
            start(it, jobName, false);
            error = awaitPause(it, jobName, "attached with rows");
            assertTrue(error.contains("after the checkpoint") && error.contains("m_2029")
                    && !error.contains("truncated"), error);
            start(it, jobName, true);
            it.awaitState(jobName, "STREAMING", 120_000);
            awaitSame(it, pg, m, jobName, "after downtime attach + resync");
        } finally {
            if (fixture != null) {
                fixture.close();
            }
            PgIt.dropReplication(pg, jobName);
            IntegrationSupport.execute(pg, "DROP SCHEMA IF EXISTS " + schema + " CASCADE");
            pg.close();
        }
    }

    /** DBA 建的 publication 不按根表发布：拒绝启动、不改它；无主键分区表：拒绝。 */
    @Test
    void refusesWhatCannotBeSyncedThroughTheRoot() throws Exception {
        String suffix = IntegrationSupport.suffix();
        String schema = "it_partno_" + suffix;
        String jobName = "itpgpartno" + suffix;
        String publication = "it_partpub_" + suffix;
        Connection pg = PgIt.connect();
        IntegrationSupport fixture = null;
        try {
            IntegrationSupport.execute(pg, "CREATE SCHEMA " + schema);
            IntegrationSupport.execute(pg, "CREATE TABLE " + schema + ".m (k INT PRIMARY KEY, v TEXT)"
                    + " PARTITION BY RANGE (k)");
            IntegrationSupport.execute(pg, "CREATE TABLE " + schema + ".m_1 PARTITION OF " + schema
                    + ".m FOR VALUES FROM (0) TO (100)");
            IntegrationSupport.execute(pg, "CREATE PUBLICATION " + publication + " FOR TABLE " + schema + ".m");
            fixture = IntegrationSupport.start(config(schema + ".m", jobName, publication));
            IntegrationSupport it = fixture;
            it.startJob(jobName, true);
            String error = it.awaitFailure(jobName, "FAILED", 60_000);
            System.out.println("[IT] " + error);
            assertTrue(error.contains("publish_via_partition_root = true"), error);
            assertEquals("false", text(pg, "SELECT pubviaroot::text FROM pg_publication WHERE pubname = '"
                    + publication + "'"));

            IntegrationSupport.execute(pg, "CREATE TABLE " + schema + ".n (k INT, v TEXT) PARTITION BY RANGE (k)");
            IntegrationSupport.execute(pg, "CREATE TABLE " + schema + ".n_1 PARTITION OF " + schema
                    + ".n FOR VALUES FROM (0) TO (100)");
            it.reload(config(schema + ".n", jobName, null));
            it.startJob(jobName, true);
            error = it.awaitFailure(jobName, "FAILED", 60_000);
            System.out.println("[IT] " + error);
            assertTrue(error.contains("has no primary key") && error.contains("Nothing was changed"), error);
            assertEquals(0, IntegrationSupport.queryInt(pg, "SELECT count(*) FROM pg_publication_tables"
                    + " WHERE schemaname = '" + schema + "' AND tablename = 'n'"));
        } finally {
            if (fixture != null) {
                fixture.close();
            }
            PgIt.dropReplication(pg, jobName);
            IntegrationSupport.execute(pg, "DROP PUBLICATION IF EXISTS " + publication);
            IntegrationSupport.execute(pg, "DROP SCHEMA IF EXISTS " + schema + " CASCADE");
            pg.close();
        }
    }

    /** 分区变化跟随完（几个周期比对 + 标记）后作业仍在跑；跟随是否保存了新分区由之后的 TRUNCATE 检测验证。 */
    private static void awaitQuiet(IntegrationSupport it, String jobName) {
        IntegrationSupport.sleep(2000);
        assertEquals("STREAMING", it.module().jobManager().require(jobName).state().name(),
                it.module().jobManager().require(jobName).lastError());
    }

    private static String text(Connection connection, String sql) throws Exception {
        List<String> values = rows(connection, sql);
        return values.isEmpty() ? "" : values.get(0);
    }

    private static void awaitSame(IntegrationSupport it, Connection pg, String table, String jobName, String when) {
        String sql = "SELECT string_agg(k || ':' || d || ':' || v, ',' ORDER BY k, d) FROM ";
        it.await(when, 60_000, () -> {
            assertEquals("STREAMING", it.module().jobManager().require(jobName).state().name(),
                    it.module().jobManager().require(jobName).lastError());
            return String.valueOf(rows(pg, sql + table)).equals(String.valueOf(rows(it.duckDb(),
                    sql.replace("k || ':' || d || ':' || v", "CAST(k AS VARCHAR) || ':' || CAST(d AS VARCHAR) || ':' || v")
                            + M)));
        });
    }

    private static String awaitPause(IntegrationSupport it, String jobName, String expected) {
        long deadline = System.currentTimeMillis() + 60_000;
        while (System.currentTimeMillis() < deadline) {
            var job = it.module().jobManager().require(jobName);
            if ("PAUSED".equals(job.state().name()) && job.lastError() != null && job.lastError().contains(expected)) {
                System.out.println("[IT] paused: " + job.lastError());
                return job.lastError();
            }
            IntegrationSupport.sleep(100);
        }
        var job = it.module().jobManager().require(jobName);
        throw new AssertionError("job did not pause: " + job.state() + " " + job.lastError());
    }

    private static void start(IntegrationSupport it, String jobName, boolean resync) {
        long deadline = System.currentTimeMillis() + 30_000;
        while (true) {
            try {
                it.startJob(jobName, resync);
                return;
            } catch (IllegalStateException e) {
                if (System.currentTimeMillis() > deadline) {
                    throw e;
                }
                IntegrationSupport.sleep(100);
            }
        }
    }

    private static List<String> rows(Connection connection, String sql) throws Exception {
        List<String> result = new ArrayList<>();
        try (Statement statement = connection.createStatement(); ResultSet rs = statement.executeQuery(sql)) {
            while (rs.next()) {
                result.add(rs.getString(1));
            }
        }
        return result;
    }

    private static String config(String match, String jobName, String publication) {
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
                      schemaCheckIntervalMs: 500%s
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
                        - match: "%s"
                """.formatted(PgIt.URL, PgIt.USER, PgIt.PASSWORD,
                publication == null ? "" : "\n      publication: " + publication, jobName, match);
    }
}
