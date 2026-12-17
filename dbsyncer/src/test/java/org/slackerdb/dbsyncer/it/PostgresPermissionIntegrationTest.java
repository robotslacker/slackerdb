package org.slackerdb.dbsyncer.it;

import com.alibaba.fastjson2.JSONObject;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 非超级用户（{@code DBSYNCER-PG-PLAN.md} 第 3 节问题 6）：同步账号只有 {@code REPLICATION} 和表的 {@code SELECT}，
 * 不是表的属主，也没有库的 {@code CREATE} 权限（{@code pg_read_all_stats} 在中途才授予，两种情况下的 lag 都测到）。publication 和无主键表的 {@code REPLICA IDENTITY FULL} 由 DBA 事先建好，
 * 作业只比对、不修改；缺什么就报出要 DBA 执行的语句。
 *
 * <p>覆盖：快照（临时槽导出快照）、增量、无主键表、lag（{@code pg_stat_replication}）、运行期 DDL 的标记消息
 * （{@code pg_logical_emit_message}）与回填、重启续传、resync、删除作业时只删派生的槽。</p>
 */
@Tag("integration")
class PostgresPermissionIntegrationTest {

    @Test
    void runsAsReplicationUserWithDbaManagedPublication() throws Exception {
        String suffix = IntegrationSupport.suffix();
        String schema = "it_perm_" + suffix;
        String owner = "it_owner_" + suffix;
        String user = "it_sync_" + suffix;
        String publication = "it_pub_" + suffix;
        String jobName = "itpgperm" + suffix;
        String slot = org.slackerdb.dbsyncer.util.ReplicationNames.slot(jobName);
        Connection pg = PgIt.connect();
        IntegrationSupport fixture = null;
        try {
            IntegrationSupport.execute(pg, "CREATE ROLE " + owner + " NOLOGIN");
            IntegrationSupport.execute(pg, "CREATE ROLE " + user + " LOGIN REPLICATION PASSWORD 'sync'");
            IntegrationSupport.execute(pg, "CREATE SCHEMA " + schema + " AUTHORIZATION " + owner);
            for (String ddl : new String[]{"t (k INT PRIMARY KEY, a INT)", "n (k INT, v TEXT)", "o (k INT)"}) {
                IntegrationSupport.execute(pg, "CREATE TABLE " + schema + "." + ddl);
                IntegrationSupport.execute(pg, "ALTER TABLE " + schema + "." + ddl.substring(0, 1)
                        + " OWNER TO " + owner);
            }
            IntegrationSupport.execute(pg, "INSERT INTO " + schema + ".t SELECT g, g FROM generate_series(1, 100) g");
            IntegrationSupport.execute(pg, "INSERT INTO " + schema + ".n VALUES (1, 'a'), (2, 'b')");
            // 只读授权（README 第 9 节）
            IntegrationSupport.execute(pg, "GRANT USAGE ON SCHEMA " + schema + " TO " + user);
            IntegrationSupport.execute(pg, "GRANT SELECT ON ALL TABLES IN SCHEMA " + schema + " TO " + user);

            // 1. 没有 publication：建不了，报出要 DBA 执行的 CREATE PUBLICATION
            fixture = IntegrationSupport.start(config(schema, jobName, user, null));
            IntegrationSupport it = fixture;
            it.startJob(jobName, true);
            String error = awaitStop(it, jobName);
            assertTrue(error.contains("CREATE PUBLICATION") && error.contains("replication.publication"), error);

            // 2. DBA 建的 publication 缺一张表：只能加表，加不了，报出 ADD TABLE
            IntegrationSupport.execute(pg, "CREATE PUBLICATION " + publication + " FOR TABLE " + schema + ".t");
            it.reload(config(schema, jobName, user, publication));
            it.startJob(jobName, true);
            error = awaitStop(it, jobName);
            assertTrue(error.contains("ADD TABLE \"" + schema + "\".\"n\""), error);

            // 3. 改成整个 schema（多了一张作业之外的表）：覆盖了，不再改；无主键表还不是 FULL
            IntegrationSupport.execute(pg, "ALTER PUBLICATION " + publication + " SET TABLES IN SCHEMA " + schema);
            it.startJob(jobName, true);
            error = awaitStop(it, jobName);
            assertTrue(error.contains("REPLICA IDENTITY FULL"), error);

            // 4. DBA 设好 FULL：快照 + 增量跑起来
            IntegrationSupport.execute(pg, "ALTER TABLE " + schema + ".n REPLICA IDENTITY FULL");
            it.startJob(jobName, true);
            it.awaitState(jobName, "STREAMING", 120_000);
            awaitSame(it, pg, schema, jobName, "snapshot");
            it.await("lag.seconds is 0", 30_000, () -> Long.valueOf(0).equals(lagSeconds(it, jobName)));

            IntegrationSupport.execute(pg, "INSERT INTO " + schema + ".t VALUES (101, 101)");
            IntegrationSupport.execute(pg, "UPDATE " + schema + ".t SET a = -1 WHERE k = 1");
            IntegrationSupport.execute(pg, "DELETE FROM " + schema + ".t WHERE k = 2");
            IntegrationSupport.execute(pg, "UPDATE " + schema + ".n SET v = 'z' WHERE k = 1");
            IntegrationSupport.execute(pg, "DELETE FROM " + schema + ".n WHERE k = 2");
            IntegrationSupport.execute(pg, "INSERT INTO " + schema + ".o VALUES (1)");
            awaitSame(it, pg, schema, jobName, "cdc");

            // 5. 没有 DML 的 ADD COLUMN DEFAULT：标记消息 + 按主键回填，都用同步账号的权限
            IntegrationSupport.execute(pg, "ALTER TABLE " + schema + ".t ADD COLUMN c INT DEFAULT 5");
            it.await("column c backfilled", 60_000, () -> {
                assertEquals("STREAMING", it.module().jobManager().require(jobName).state().name(),
                        it.module().jobManager().require(jobName).lastError());
                return queryText(it.duckDb(), "SELECT count(*) FILTER (WHERE c = 5) FROM \"memory\".\"sync\".\"t\"")
                        .equals("100");
            });
            awaitSame(it, pg, schema, jobName, "after DDL");

            // 6. 停机期间写入，重启续传；再 resync 一次
            it.stopJob(jobName);
            IntegrationSupport.execute(pg, "INSERT INTO " + schema + ".t VALUES (102, 102, 6)");
            it.startJob(jobName, false);
            it.awaitState(jobName, "STREAMING", 60_000);
            awaitSame(it, pg, schema, jobName, "resume");
            // 有 pg_read_all_stats 才看得到 walsender 的 sent_lsn：空闲源库上重连后很快判定追平
            IntegrationSupport.execute(pg, "GRANT pg_read_all_stats TO " + user);
            it.stopJob(jobName);
            it.startJob(jobName, true);
            it.awaitState(jobName, "STREAMING", 120_000);
            awaitSame(it, pg, schema, jobName, "resync");
            it.await("lag.seconds is 0 with pg_read_all_stats", 5_000,
                    () -> Long.valueOf(0).equals(lagSeconds(it, jobName)));

            // 7. 删除作业：派生的槽删掉，DBA 的 publication 留着
            it.stopJob(jobName);
            it.reload(config(schema, "other" + jobName, user, publication).replace("mode: snapshot+cdc",
                    "mode: snapshot"));
            it.await("derived slot dropped", 30_000, () -> queryText(pg,
                    "SELECT count(*) FROM pg_replication_slots WHERE slot_name = '" + slot + "'").equals("0"));
            assertEquals("1", queryText(pg, "SELECT count(*) FROM pg_publication WHERE pubname = '"
                    + publication + "'"));
        } finally {
            if (fixture != null) {
                fixture.close();
            }
            PgIt.dropReplication(pg, jobName);
            IntegrationSupport.execute(pg, "DROP PUBLICATION IF EXISTS " + publication);
            IntegrationSupport.execute(pg, "DROP SCHEMA IF EXISTS " + schema + " CASCADE");
            IntegrationSupport.execute(pg, "DROP ROLE IF EXISTS " + user);
            IntegrationSupport.execute(pg, "DROP ROLE IF EXISTS " + owner);
            pg.close();
        }
    }

    /** DBA 的 publication 只发部分操作、带行过滤或列清单：目标会悄悄少数据，启动失败。 */
    @Test
    void rejectsPublicationsThatWouldLoseChanges() throws Exception {
        String suffix = IntegrationSupport.suffix();
        String schema = "it_permpub_" + suffix;
        String publication = "it_pub2_" + suffix;
        String jobName = "itpgpermpub" + suffix;
        Connection pg = PgIt.connect();
        IntegrationSupport fixture = null;
        try {
            IntegrationSupport.execute(pg, "CREATE SCHEMA " + schema);
            IntegrationSupport.execute(pg, "CREATE TABLE " + schema + ".t (k INT PRIMARY KEY, a INT)");
            IntegrationSupport.execute(pg, "CREATE TABLE " + schema + ".n (k INT, v TEXT)");
            IntegrationSupport.execute(pg, "ALTER TABLE " + schema + ".n REPLICA IDENTITY FULL");
            IntegrationSupport.execute(pg, "CREATE PUBLICATION " + publication + " FOR TABLE " + schema + ".t, "
                    + schema + ".n WITH (publish = 'insert, update')");
            fixture = IntegrationSupport.start(config(schema, jobName, PgIt.USER, publication)
                    .replace("password: \"sync\"", "password: \"" + PgIt.PASSWORD + "\""));
            IntegrationSupport it = fixture;
            it.startJob(jobName, true);
            assertTrue(awaitStop(it, jobName).contains("does not publish all of"));

            IntegrationSupport.execute(pg, "ALTER PUBLICATION " + publication
                    + " SET (publish = 'insert, update, delete, truncate')");
            IntegrationSupport.execute(pg, "ALTER PUBLICATION " + publication + " SET TABLE " + schema
                    + ".t WHERE (k > 0), " + schema + ".n");
            it.startJob(jobName, true);
            assertTrue(awaitStop(it, jobName).contains("row filter on " + schema + ".t"));

            IntegrationSupport.execute(pg, "ALTER PUBLICATION " + publication + " SET TABLE " + schema
                    + ".t (k), " + schema + ".n");
            it.startJob(jobName, true);
            assertTrue(awaitStop(it, jobName).contains("column list on " + schema + ".t"));

            IntegrationSupport.execute(pg, "ALTER PUBLICATION " + publication + " SET TABLE " + schema + ".t, "
                    + schema + ".n");
            it.startJob(jobName, true);
            it.awaitState(jobName, "STREAMING", 120_000);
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

    /** 等作业因启动检查失败而停下（FAILED 或 PAUSED），返回原因。 */
    private static String awaitStop(IntegrationSupport it, String jobName) {
        long deadline = System.currentTimeMillis() + 60_000;
        while (System.currentTimeMillis() < deadline) {
            var job = it.module().jobManager().require(jobName);
            String state = job.state().name();
            if (("FAILED".equals(state) || "PAUSED".equals(state)) && job.lastError() != null) {
                System.out.println("[IT] " + state + ": " + job.lastError());
                return job.lastError();
            }
            IntegrationSupport.sleep(100);
        }
        throw new AssertionError("job did not stop: " + it.module().jobManager().require(jobName).state());
    }

    private static void awaitSame(IntegrationSupport it, Connection pg, String schema, String jobName,
                                  String when) {
        it.await(when, 60_000, () -> {
            assertEquals("STREAMING", it.module().jobManager().require(jobName).state().name(),
                    it.module().jobManager().require(jobName).lastError());
            String t = "SELECT string_agg(k || ':' || a || ':' || coalesce(c::text, '-'), ',' ORDER BY k) FROM ";
            String n = "SELECT string_agg(k || ':' || v, ',' ORDER BY k) FROM ";
            boolean hasC = !queryText(pg, "SELECT count(*) FROM pg_attribute WHERE attrelid = '" + schema
                    + ".t'::regclass AND attname = 'c' AND NOT attisdropped").equals("0");
            String tSql = hasC ? t : t.replace("coalesce(c::text, '-')", "'-'");
            String duckT = hasC ? tSql.replace("c::text", "CAST(c AS VARCHAR)") : tSql;
            return queryText(pg, tSql + schema + ".t").equals(
                    queryText(it.duckDb(), duckT.replace("k || ':' || a", "CAST(k AS VARCHAR) || ':' || CAST(a AS VARCHAR)")
                            + "\"memory\".\"sync\".\"t\""))
                    && queryText(pg, n + schema + ".n").equals(queryText(it.duckDb(),
                    n.replace("k ||", "CAST(k AS VARCHAR) ||") + "\"memory\".\"sync\".\"n\""));
        });
        System.out.println("[IT] " + when + ": same");
    }

    private static Long lagSeconds(IntegrationSupport it, String jobName) {
        JSONObject lag = it.module().jobManager().require(jobName).status().getJSONObject("lag");
        return lag == null ? null : lag.getLong("seconds");
    }

    private static String queryText(Connection connection, String sql) throws Exception {
        try (Statement statement = connection.createStatement(); ResultSet rs = statement.executeQuery(sql)) {
            return rs.next() ? String.valueOf(rs.getString(1)) : null;
        }
    }

    private static String config(String schema, String jobName, String user, String publication) {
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
                    password: "sync"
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
                        - match: "%s.t"
                        - match: "%s.n"
                """.formatted(PgIt.URL, user,
                publication == null ? "" : "\n      publication: " + publication,
                jobName, schema, schema);
    }
}
