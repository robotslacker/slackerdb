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
 * PostgreSQL 运行期 DDL：发现源表结构变化就暂停，检查点停在变化之前，resync 后目标与源库一致
 * （{@code DBSYNCER-PG-PLAN.md} 第 13 节方案 A）。
 *
 * <p>pgoutput 不发 DDL；{@code ADD COLUMN ... DEFAULT}、{@code ALTER TYPE ... USING} 改掉已有行却没有行事件。
 * 以前的代码"放弃该表"后继续推进检查点，照提示"修好目标结构再重启"会永久丢掉那段变更。</p>
 *
 * <p>同一个作业依次走完：加带默认值的列（暂停、不 resync 重启仍暂停、resync 恢复）、只改 varchar 长度、
 * 删一列再加回同名同类型的列（只有列号变）、没有 DML 的整表重写（只能靠周期比对发现）、停机期间的 DDL、改表名。</p>
 */
@Tag("integration")
class PostgresRuntimeDdlIntegrationTest {

    private static final String T = "\"memory\".\"sync\".\"t\"";
    private static final String U = "\"memory\".\"sync\".\"u\"";

    @Test
    void schemaChangesPauseBeforeTheChangeAndResyncRecovers() throws Exception {
        String suffix = IntegrationSupport.suffix();
        String schema = "it_ddl_" + suffix;
        String jobName = "itpgddl" + suffix;
        String t = schema + ".t";
        String u = schema + ".u";
        Connection pg = PgIt.connect();
        IntegrationSupport fixture = null;
        try {
            IntegrationSupport.execute(pg, "CREATE SCHEMA " + schema);
            IntegrationSupport.execute(pg, "CREATE TABLE " + t + " (k INT PRIMARY KEY, a INT)");
            IntegrationSupport.execute(pg, "CREATE TABLE " + u + " (k INT PRIMARY KEY, s VARCHAR(20))");
            IntegrationSupport.execute(pg, "INSERT INTO " + t + " VALUES (1, 10), (2, 20)");
            IntegrationSupport.execute(pg, "INSERT INTO " + u + " VALUES (1, 'a')");
            fixture = IntegrationSupport.start(config(schema, jobName));
            IntegrationSupport it = fixture;
            it.startJob(jobName, true);
            it.awaitState(jobName, "STREAMING", 120_000);

            // 1. ADD COLUMN ... DEFAULT 7：已有行在源库变成 7，没有行事件
            IntegrationSupport.execute(pg, "INSERT INTO " + u + " VALUES (2, 'before ddl')");
            awaitRows(it, U, 2);
            IntegrationSupport.execute(pg, "ALTER TABLE " + t + " ADD COLUMN c INT DEFAULT 7");
            IntegrationSupport.execute(pg, "INSERT INTO " + t + " VALUES (3, 30)");
            IntegrationSupport.execute(pg, "UPDATE " + t + " SET a = 11 WHERE k = 1");
            String error = awaitPause(it, jobName, "column c added");
            assertTrue(error.contains("resync"), error);
            assertEquals("1:10 2:20", targetRows(it, "SELECT k || ':' || a FROM " + T + " ORDER BY k"),
                    "nothing after the DDL is applied");

            // 不 resync 直接重启：启动比对检查点时刻的结构，仍然暂停（以前这样做会永久丢掉上面的 INSERT/UPDATE）
            start(it, jobName, false);
            error = awaitPause(it, jobName, "after the checkpoint");
            assertTrue(error.contains("column c added"), error);

            resync(it, jobName);
            assertSame(pg, it, "SELECT k || ':' || a || ':' || c FROM " + t + " ORDER BY k",
                    "SELECT k || ':' || a || ':' || c FROM " + T + " ORDER BY k");

            // 2. 只改 varchar 长度：类型 OID 不变，只有类型修饰变
            IntegrationSupport.execute(pg, "ALTER TABLE " + u + " ALTER COLUMN s TYPE VARCHAR(50)");
            IntegrationSupport.execute(pg, "INSERT INTO " + u + " VALUES (3, 'after typmod change')");
            awaitPause(it, jobName, "type modifier");
            resync(it, jobName);
            assertSame(pg, it, "SELECT k || ':' || s FROM " + u + " ORDER BY k",
                    "SELECT k || ':' || s FROM " + U + " ORDER BY k");

            // 3. 删一列再加回同名同类型的列：Relation 消息一模一样，已有行的值变成 NULL，只有列号变了
            IntegrationSupport.execute(pg, "ALTER TABLE " + t + " DROP COLUMN c");
            IntegrationSupport.execute(pg, "ALTER TABLE " + t + " ADD COLUMN c INT");
            IntegrationSupport.execute(pg, "INSERT INTO " + t + " VALUES (4, 40)");
            awaitPause(it, jobName, "dropped and added again");
            resync(it, jobName);
            String tRows = "SELECT k || ':' || a || ':' || coalesce(c::text, '-') FROM %s ORDER BY k";
            String tTarget = "SELECT k || ':' || a || ':' || coalesce(CAST(c AS VARCHAR), '-') FROM " + T + " ORDER BY k";
            assertSame(pg, it, tRows.formatted(t), tTarget);

            // 4. 没有 DML 的整表重写：流里没有 Relation 消息，只有周期比对（schemaCheckIntervalMs）能发现
            IntegrationSupport.execute(pg, "ALTER TABLE " + t + " ALTER COLUMN a TYPE BIGINT USING a * 2");
            error = awaitPause(it, jobName, "on the source");
            assertTrue(error.contains("column a type OID"), error);
            resync(it, jobName);
            assertSame(pg, it, tRows.formatted(t), tTarget);

            // 5. 停机期间的 DDL：续传前比对检查点时刻的结构
            it.stopJob(jobName);
            IntegrationSupport.execute(pg, "ALTER TABLE " + t + " ADD COLUMN d TEXT DEFAULT 'x'");
            start(it, jobName, false);
            awaitPause(it, jobName, "after the checkpoint");
            resync(it, jobName);
            assertSame(pg, it, "SELECT k || ':' || d FROM " + t + " ORDER BY k",
                    "SELECT k || ':' || d FROM " + T + " ORDER BY k");

            // 6. 改表名：Relation 里是新名字、表 OID 不变（以前在写入端按"未映射的表"静默跳过）
            IntegrationSupport.execute(pg, "ALTER TABLE " + u + " RENAME TO u2");
            IntegrationSupport.execute(pg, "INSERT INTO " + schema + ".u2 VALUES (4, 'renamed')");
            error = awaitPause(it, jobName, "renamed to");
            assertTrue(error.contains(schema + ".u2"), error);
        } finally {
            if (fixture != null) {
                fixture.close();
            }
            PgIt.dropReplication(pg, jobName);
            IntegrationSupport.execute(pg, "DROP SCHEMA IF EXISTS " + schema + " CASCADE");
            pg.close();
        }
    }

    /** 等作业暂停且原因里有 {@code expected}（重启时状态可能还停在上一次的 PAUSED）。 */
    private static String awaitPause(IntegrationSupport it, String jobName, String expected) {
        long deadline = System.currentTimeMillis() + 60_000;
        String state = null;
        String error = null;
        while (System.currentTimeMillis() < deadline) {
            var job = it.module().jobManager().require(jobName);
            state = job.state().name();
            error = job.lastError();
            if ("PAUSED".equals(state) && error != null && error.contains(expected)) {
                System.out.println("[IT] paused: " + error);
                return error;
            }
            if ("FAILED".equals(state)) {
                break;
            }
            IntegrationSupport.sleep(100);
        }
        throw new AssertionError("job did not pause with [" + expected + "]: state=" + state + ", lastError=" + error);
    }

    private static void resync(IntegrationSupport it, String jobName) {
        start(it, jobName, true);
        it.awaitState(jobName, "STREAMING", 120_000);
    }

    /** 作业刚进入 PAUSED 时上一轮的线程可能还在收尾（"still finishing the previous run"），稍后重试。 */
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

    private static void awaitRows(IntegrationSupport it, String table, int rows) {
        it.await(table + " has " + rows + " rows", 60_000,
                () -> IntegrationSupport.queryInt(it.duckDb(), "SELECT count(*) FROM " + table) == rows);
    }

    private static void assertSame(Connection pg, IntegrationSupport it, String sourceSql, String targetSql)
            throws Exception {
        String source = String.join(" ", rows(pg, sourceSql));
        String target = targetRows(it, targetSql);
        System.out.println("[IT] source=" + source + " target=" + target);
        assertEquals(source, target);
    }

    private static String targetRows(IntegrationSupport it, String sql) throws Exception {
        return String.join(" ", rows(it.duckDb(), sql));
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
                        - match: "%s.u"
                """.formatted(PgIt.URL, PgIt.USER, PgIt.PASSWORD, jobName, schema, schema);
    }
}
