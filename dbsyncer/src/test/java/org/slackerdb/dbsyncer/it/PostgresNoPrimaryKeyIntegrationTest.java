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
 * 无主键表（{@code REPLICA IDENTITY FULL}）：UPDATE/DELETE 按前镜像定位一行。
 *
 * <ul>
 *   <li>两行完全相同时只动其中一行（源库按 ctid 改一行，目标也只改一行）；</li>
 *   <li>前镜像含 NULL、浮点、numeric、jsonb、timestamptz、bytea；</li>
 *   <li>TOAST 列：UPDATE 别的列时新行里没有它（unchanged toast），旧行里有（FULL 会展开），值保持不变；</li>
 *   <li>快照后与增量期间都比较源与目标的全部行（多重集合）。</li>
 * </ul>
 */
@Tag("integration")
class PostgresNoPrimaryKeyIntegrationTest {

    @Test
    void updatesAndDeletesFindOneRowByTheirBeforeImage() throws Exception {
        String suffix = IntegrationSupport.suffix();
        String schema = "it_nopk_" + suffix;
        String jobName = "itpgnopk" + suffix;
        String t = schema + ".t";
        Connection pg = PgIt.connect();
        IntegrationSupport fixture = null;
        try {
            IntegrationSupport.execute(pg, "CREATE SCHEMA " + schema);
            IntegrationSupport.execute(pg, "CREATE TABLE " + t + " (k INTEGER, v TEXT, n NUMERIC(10,2), f DOUBLE PRECISION,"
                    + " j JSONB, ts TIMESTAMPTZ, b BYTEA, big TEXT)");
            // 不可压缩的大文本，一定会存到 TOAST 表
            String big = "(SELECT string_agg(md5(i::text || %s), '') FROM generate_series(1, 200) i)";
            IntegrationSupport.execute(pg, "INSERT INTO " + t + " VALUES"
                    + " (1, 'dup', 1.50, 0.1, '{\"a\": 1}', '2024-01-01 00:00:00.123456+08', '\\x00ff', NULL),"
                    + " (1, 'dup', 1.50, 0.1, '{\"a\": 1}', '2024-01-01 00:00:00.123456+08', '\\x00ff', NULL),"
                    + " (2, NULL, NULL, NULL, NULL, NULL, NULL, NULL),"
                    + " (3, 'toast', 3.00, -1e300, '[1, 2]', '1999-12-31 23:59:59+00', '\\x', " + big.formatted("'a'") + ")");
            fixture = IntegrationSupport.start(config(schema, jobName));
            IntegrationSupport it = fixture;
            it.startJob(jobName, true);
            it.awaitState(jobName, "STREAMING", 120_000);
            assertSame(pg, it, t, "after snapshot");

            // 两行相同：只改一行 / 只删一行
            IntegrationSupport.execute(pg, "UPDATE " + t + " SET v = 'one of two' WHERE ctid = (SELECT ctid FROM " + t
                    + " WHERE k = 1 LIMIT 1)");
            IntegrationSupport.execute(pg, "INSERT INTO " + t + " SELECT * FROM " + t + " WHERE k = 1 AND v = 'dup'");
            IntegrationSupport.execute(pg, "DELETE FROM " + t + " WHERE ctid = (SELECT ctid FROM " + t
                    + " WHERE k = 1 AND v = 'dup' LIMIT 1)");
            // 全 NULL 的行：按 NULL 定位
            IntegrationSupport.execute(pg, "UPDATE " + t + " SET v = 'was null', n = 2.25, f = 'NaN' WHERE k = 2");
            // TOAST 列不变，只改别的列
            IntegrationSupport.execute(pg, "UPDATE " + t + " SET n = 3.33, j = '{\"b\": [true, null]}' WHERE k = 3");
            // TOAST 列本身改掉，再按含大文本的前镜像删除
            IntegrationSupport.execute(pg, "INSERT INTO " + t + " VALUES (4, 'toast2', 4, 4, NULL, NULL, NULL, "
                    + big.formatted("'b'") + ")");
            IntegrationSupport.execute(pg, "UPDATE " + t + " SET big = " + big.formatted("'c'") + " WHERE k = 4");
            IntegrationSupport.execute(pg, "DELETE FROM " + t + " WHERE k = 4");
            IntegrationSupport.execute(pg, "INSERT INTO " + t + " VALUES (5, 'marker', NULL, NULL, NULL, NULL, NULL, NULL)");
            it.await("marker row replicated", 60_000, () -> IntegrationSupport.queryInt(it.duckDb(),
                    "SELECT count(*) FROM \"memory\".\"sync\".\"t\" WHERE k = 5") == 1);
            assertSame(pg, it, t, "after updates and deletes");
        } finally {
            if (fixture != null) {
                fixture.close();
            }
            PgIt.dropReplication(pg, jobName);
            IntegrationSupport.execute(pg, "DROP SCHEMA IF EXISTS " + schema + " CASCADE");
            pg.close();
        }
    }

    /**
     * 运行期把无主键表的 REPLICA IDENTITY 从 FULL 改成唯一索引：之后的 UPDATE 不再带完整旧行，
     * 目标无法定位行。作业必须暂停并说明原因，不能跳过（跳过会让目标悄悄与源库不一致）。
     */
    @Test
    void replicaIdentityChangedAwayFromFullPausesTheJob() throws Exception {
        String suffix = IntegrationSupport.suffix();
        String schema = "it_nopkri_" + suffix;
        String jobName = "itpgnopkri" + suffix;
        String t = schema + ".t";
        Connection pg = PgIt.connect();
        IntegrationSupport fixture = null;
        try {
            IntegrationSupport.execute(pg, "CREATE SCHEMA " + schema);
            IntegrationSupport.execute(pg, "CREATE TABLE " + t + " (k INTEGER NOT NULL, v TEXT)");
            IntegrationSupport.execute(pg, "CREATE UNIQUE INDEX t_k ON " + t + " (k)");
            IntegrationSupport.execute(pg, "INSERT INTO " + t + " VALUES (1, 'a'), (2, 'b')");
            fixture = IntegrationSupport.start(config(schema, jobName));
            IntegrationSupport it = fixture;
            it.startJob(jobName, true);
            it.awaitState(jobName, "STREAMING", 120_000);
            assertEquals("f", IntegrationSupport.queryString(pg, "SELECT relreplident::text FROM pg_class"
                    + " WHERE oid = '" + t + "'::regclass"), "prepare sets REPLICA IDENTITY FULL");

            IntegrationSupport.execute(pg, "ALTER TABLE " + t + " REPLICA IDENTITY USING INDEX t_k");
            IntegrationSupport.execute(pg, "UPDATE " + t + " SET v = 'changed' WHERE k = 1");
            String error = it.awaitFailure(jobName, "PAUSED", 60_000);
            System.out.println("[IT] paused: " + error);
            assertTrue(error.contains("REPLICA IDENTITY") && error.contains("resync"), error);
            assertEquals(0, IntegrationSupport.queryInt(it.duckDb(),
                    "SELECT count(*) FROM \"memory\".\"sync\".\"t\" WHERE v = 'changed'"));
        } finally {
            if (fixture != null) {
                fixture.close();
            }
            PgIt.dropReplication(pg, jobName);
            IntegrationSupport.execute(pg, "DROP SCHEMA IF EXISTS " + schema + " CASCADE");
            pg.close();
        }
    }

    /**
     * 作业级 primaryKey 不是源库的行标识：DELETE 只带行标识列，目标按覆盖的主键找不到行。启动前拒绝；
     * DBA 设 REPLICA IDENTITY FULL 后正常同步（含只改覆盖主键列的 UPDATE）。
     */
    @Test
    void primaryKeyOverrideOutsideTheReplicaIdentity() throws Exception {
        String suffix = IntegrationSupport.suffix();
        String schema = "it_pkov_" + suffix;
        String jobName = "itpgpkov" + suffix;
        String t = schema + ".t";
        Connection pg = PgIt.connect();
        IntegrationSupport fixture = null;
        try {
            IntegrationSupport.execute(pg, "CREATE SCHEMA " + schema);
            IntegrationSupport.execute(pg, "CREATE TABLE " + t + " (id INT PRIMARY KEY, k INT NOT NULL UNIQUE, v TEXT)");
            IntegrationSupport.execute(pg, "INSERT INTO " + t + " VALUES (1, 10, 'a'), (2, 20, 'b'), (3, 30, 'c')");
            String config = config(schema, jobName).replace("- match: \"" + t + "\"",
                    "- match: \"" + t + "\"\n          primaryKey: [k]");
            assertTrue(config.contains("primaryKey: [k]"), config);
            fixture = IntegrationSupport.start(config);
            IntegrationSupport it = fixture;
            it.startJob(jobName, true);
            String error = it.awaitFailure(jobName, "FAILED", 60_000);
            System.out.println("[IT] " + error);
            assertTrue(error.contains("primary key [k]") && error.contains("replica identity columns [id]")
                    && error.contains("Nothing was changed"), error);
            assertEquals("d", IntegrationSupport.queryString(pg, "SELECT relreplident::text FROM pg_class"
                    + " WHERE oid = '" + t + "'::regclass"));

            IntegrationSupport.execute(pg, "ALTER TABLE " + t + " REPLICA IDENTITY FULL");
            it.startJob(jobName, true);
            it.awaitState(jobName, "STREAMING", 120_000);
            IntegrationSupport.execute(pg, "DELETE FROM " + t + " WHERE id = 2");
            IntegrationSupport.execute(pg, "UPDATE " + t + " SET k = 31 WHERE id = 3");
            IntegrationSupport.execute(pg, "UPDATE " + t + " SET v = 'aa' WHERE id = 1");
            it.await("override key synced", 60_000, () -> String.join(" ", rows(it.duckDb(),
                    "SELECT k || '|' || v FROM \"memory\".\"sync\".\"t\" ORDER BY k")).equals("10|aa 31|c"));
        } finally {
            if (fixture != null) {
                fixture.close();
            }
            PgIt.dropReplication(pg, jobName);
            IntegrationSupport.execute(pg, "DROP SCHEMA IF EXISTS " + schema + " CASCADE");
            pg.close();
        }
    }

    /** 源与目标的全部行（多重集合，排好序）逐行比较；各列转成两边一致的文本。 */
    private static void assertSame(Connection pg, IntegrationSupport it, String t, String when) throws Exception {
        List<String> source = rows(pg, "SELECT concat_ws('|', k, coalesce(v, '∅'), coalesce(n::text, '∅'),"
                + " coalesce(f::text, '∅'), coalesce(j::text, '∅'),"
                + " coalesce(((extract(epoch FROM ts) * 1000000)::bigint)::text, '∅'),"
                + " coalesce(encode(b, 'hex'), '∅'), coalesce(md5(big), '∅')) AS r FROM " + t + " ORDER BY r");
        List<String> target = rows(it.duckDb(), "SELECT concat_ws('|', k, coalesce(v, '∅'), coalesce(CAST(n AS VARCHAR), '∅'),"
                + " coalesce(CASE WHEN isnan(f) THEN 'NaN' ELSE CAST(f AS VARCHAR) END, '∅'), coalesce(CAST(j AS VARCHAR), '∅'),"
                + " coalesce(CAST(epoch_us(ts) AS VARCHAR), '∅'),"
                + " coalesce(lower(hex(b)), '∅'), coalesce(md5(big), '∅')) AS r FROM \"memory\".\"sync\".\"t\" ORDER BY r");
        System.out.println("[IT] " + when + ": source " + source.size() + " rows, target " + target.size() + " rows");
        assertEquals(String.join("\n", source), String.join("\n", target), when);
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
                """.formatted(PgIt.URL, PgIt.USER, PgIt.PASSWORD, jobName, schema);
    }
}
