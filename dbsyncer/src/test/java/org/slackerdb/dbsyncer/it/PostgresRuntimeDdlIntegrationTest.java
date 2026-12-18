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
 * PostgreSQL 运行期 DDL（{@code DBSYNCER-PG-PLAN.md} 第 13 节）：能跟随的结构变化自动改目标表并按主键回填，
 * 跟随不了的暂停、检查点停在变化之前，resync 后恢复。
 *
 * <p>pgoutput 不发 DDL；{@code ADD COLUMN ... DEFAULT}、{@code ALTER TYPE ... USING} 改掉已有行却没有行事件，
 * 所以每一步都比较源与目标的全部行，而不只是 DDL 之后写入的行。</p>
 */
@Tag("integration")
class PostgresRuntimeDdlIntegrationTest {

    private static final String T = "\"memory\".\"sync\".\"t\"";
    private static final String U = "\"memory\".\"sync\".\"u\"";
    private static final String N = "\"memory\".\"sync\".\"n\"";

    @Test
    void followsSchemaChangesAndBackfillsRewrittenValues() throws Exception {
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
            IntegrationSupport.execute(pg, "INSERT INTO " + t + " SELECT g, g * 10 FROM generate_series(1, 2500) g");
            IntegrationSupport.execute(pg, "INSERT INTO " + u + " VALUES (1, 'a'), (2, 'bb')");
            fixture = IntegrationSupport.start(config(schema, jobName, ""));
            IntegrationSupport it = fixture;
            it.startJob(jobName, true);
            it.awaitState(jobName, "STREAMING", 120_000);
            Table tt = new Table(t, T);
            Table uu = new Table(u, U);

            // 1. ADD COLUMN ... DEFAULT 7：已有行（超过一个回填块）在源库变成 7，没有行事件；之后的 INSERT/UPDATE 照常
            IntegrationSupport.execute(pg, "ALTER TABLE " + t + " ADD COLUMN c INT DEFAULT 7");
            IntegrationSupport.execute(pg, "INSERT INTO " + t + " VALUES (3000, 30)");
            IntegrationSupport.execute(pg, "UPDATE " + t + " SET a = 11, c = 8 WHERE k = 1");
            awaitSame(it, pg, tt, "add column with a default");

            // 2. 同一个事务里：旧结构 INSERT、加列、新结构 INSERT
            IntegrationSupport.execute(pg, "BEGIN; INSERT INTO " + t + " VALUES (3001, 31); ALTER TABLE " + t
                    + " ADD COLUMN f TEXT DEFAULT 'f'; INSERT INTO " + t + " VALUES (3002, 32, 9, 'g'); COMMIT");
            awaitSame(it, pg, tt, "DDL inside a transaction");

            // 3. 只放宽 varchar 长度：类型修饰变了，值不变，不回填
            IntegrationSupport.execute(pg, "ALTER TABLE " + u + " ALTER COLUMN s TYPE VARCHAR(50)");
            IntegrationSupport.execute(pg, "INSERT INTO " + u + " VALUES (3, 'after typmod change')");
            awaitSame(it, pg, uu, "varchar widened");

            // 4. 改类型并改写值（DuckDB 自己转不了 'bb' -> int）：删列重建再回填
            IntegrationSupport.execute(pg, "ALTER TABLE " + u + " ALTER COLUMN s TYPE INT USING length(s)");
            IntegrationSupport.execute(pg, "INSERT INTO " + u + " VALUES (4, 4)");
            awaitSame(it, pg, uu, "type changed with USING");

            // 5. 删一列再加回同名同类型的列：Relation 消息一模一样，已有行的值变成 NULL，只有列号变了
            IntegrationSupport.execute(pg, "ALTER TABLE " + t + " DROP COLUMN c");
            IntegrationSupport.execute(pg, "ALTER TABLE " + t + " ADD COLUMN c INT");
            IntegrationSupport.execute(pg, "INSERT INTO " + t + " VALUES (3003, 33)");
            awaitSame(it, pg, tt, "column dropped and added again");

            // 6. 改列名：消息里看起来是删一列再加一列，按删列、加列、回填处理
            IntegrationSupport.execute(pg, "ALTER TABLE " + t + " RENAME COLUMN f TO f2");
            IntegrationSupport.execute(pg, "UPDATE " + t + " SET a = 12 WHERE k = 2");
            awaitSame(it, pg, tt, "column renamed");

            // 7. 没有 DML 的整表重写：流里没有 Relation 消息，周期比对后写标记消息，流读到它时跟随
            IntegrationSupport.execute(pg, "ALTER TABLE " + t + " ALTER COLUMN a TYPE BIGINT USING a * 2");
            awaitSame(it, pg, tt, "rewrite without DML");

            // 8. 停机期间：加列并写入（Relation 路径），再加一列不写（标记路径），再删一列
            it.stopJob(jobName);
            IntegrationSupport.execute(pg, "ALTER TABLE " + t + " ADD COLUMN d TEXT DEFAULT 'x'");
            IntegrationSupport.execute(pg, "INSERT INTO " + t + " VALUES (3004, 34)");
            IntegrationSupport.execute(pg, "ALTER TABLE " + t + " ADD COLUMN e NUMERIC(8,2) DEFAULT 1.5");
            IntegrationSupport.execute(pg, "ALTER TABLE " + t + " DROP COLUMN f2");
            start(it, jobName, false);
            it.awaitState(jobName, "STREAMING", 60_000);
            awaitSame(it, pg, tt, "DDL while stopped");
            assertEquals("STREAMING", it.module().jobManager().require(jobName).state().name());

            // 9. 跟随不了：改表名（目标表名按模板生成，不自动改）
            IntegrationSupport.execute(pg, "ALTER TABLE " + u + " RENAME TO u2");
            IntegrationSupport.execute(pg, "INSERT INTO " + schema + ".u2 VALUES (5, 5)");
            String error = awaitPause(it, jobName, "renamed to");
            assertTrue(error.contains(schema + ".u2") && error.contains("Run resync"), error);
            assertEquals(0, IntegrationSupport.queryInt(it.duckDb(), "SELECT count(*) FROM " + U + " WHERE k = 5"),
                    "nothing after the rename is applied");
            // 不 resync 直接重启：启动时比对检查点时刻的结构，仍然暂停
            start(it, jobName, false);
            awaitPause(it, jobName, "after the checkpoint");
        } finally {
            if (fixture != null) {
                fixture.close();
            }
            PgIt.dropReplication(pg, jobName);
            IntegrationSupport.execute(pg, "DROP SCHEMA IF EXISTS " + schema + " CASCADE");
            pg.close();
        }
    }

    /** 无主键表加带默认值的列：已有行没法按行回填，暂停；主键列被改写也暂停；resync 后恢复。 */
    @Test
    void pausesWhenRowsCannotBeBackfilled() throws Exception {
        String suffix = IntegrationSupport.suffix();
        String schema = "it_ddlpk_" + suffix;
        String jobName = "itpgddlpk" + suffix;
        String n = schema + ".n";
        String t = schema + ".t";
        Connection pg = PgIt.connect();
        IntegrationSupport fixture = null;
        try {
            IntegrationSupport.execute(pg, "CREATE SCHEMA " + schema);
            IntegrationSupport.execute(pg, "CREATE TABLE " + n + " (k INT, v TEXT)");
            IntegrationSupport.execute(pg, "CREATE TABLE " + t + " (k INT PRIMARY KEY, a INT)");
            IntegrationSupport.execute(pg, "INSERT INTO " + n + " VALUES (1, 'a'), (2, 'b')");
            IntegrationSupport.execute(pg, "INSERT INTO " + t + " VALUES (1, 10), (2, 20)");
            fixture = IntegrationSupport.start(config(schema, jobName, "\n        - match: \""
                    + schema + ".n\""));
            IntegrationSupport it = fixture;
            it.startJob(jobName, true);
            it.awaitState(jobName, "STREAMING", 120_000);

            // 无主键表加一列、没有默认值：源库里这一列全是 NULL，不用回填，照常跟随
            IntegrationSupport.execute(pg, "ALTER TABLE " + n + " ADD COLUMN w INT");
            IntegrationSupport.execute(pg, "INSERT INTO " + n + " VALUES (3, 'c', 3)");
            Table nn = new Table(n, N);
            awaitSame(it, pg, nn, "no primary key, column without a default");

            IntegrationSupport.execute(pg, "ALTER TABLE " + n + " ADD COLUMN z INT DEFAULT 7");
            IntegrationSupport.execute(pg, "INSERT INTO " + n + " VALUES (4, 'd', 4, 4)");
            String error = awaitPause(it, jobName, "no primary key");
            assertTrue(error.contains("Run resync"), error);
            resync(it, jobName);
            awaitSame(it, pg, nn, "after resync");

            IntegrationSupport.execute(pg, "ALTER TABLE " + t + " ALTER COLUMN k TYPE BIGINT USING k + 100");
            IntegrationSupport.execute(pg, "INSERT INTO " + t + " VALUES (3, 30)");
            awaitPause(it, jobName, "primary key column");
            resync(it, jobName);
            awaitSame(it, pg, new Table(t, "\"memory\".\"sync\".\"t\""), "after resync");
        } finally {
            if (fixture != null) {
                fixture.close();
            }
            PgIt.dropReplication(pg, jobName);
            IntegrationSupport.execute(pg, "DROP SCHEMA IF EXISTS " + schema + " CASCADE");
            pg.close();
        }
    }

    /** 源表与目标表（{@code "catalog"."schema"."table"}）：比较时取源库的列（按列号顺序），每行拼成文本。 */
    record Table(String source, String target) {
        private String part(int index) {
            return target.split("\\.")[index].replace("\"", "");
        }
    }

    private static void awaitSame(IntegrationSupport it, Connection pg, Table table, String when) throws Exception {
        awaitSame(it, currentJob, pg, table, when);
    }

    /** 等目标与源库完全一致（列名、列值、行数），期间作业不能暂停。 */
    static void awaitSame(IntegrationSupport it, String jobName, Connection pg, Table table, String when)
            throws Exception {
        long deadline = System.currentTimeMillis() + 60_000;
        String source = null;
        String target = null;
        while (System.currentTimeMillis() < deadline) {
            String state = it.module().jobManager().require(jobName).state().name();
            if (!"STREAMING".equals(state)) {
                throw new AssertionError(when + ": job is " + state + ": "
                        + it.module().jobManager().require(jobName).lastError());
            }
            List<String> sourceColumns = rows(pg, "SELECT attname FROM pg_attribute WHERE attrelid = '"
                    + table.source() + "'::regclass AND attnum > 0 AND NOT attisdropped ORDER BY attnum");
            List<String> targetColumns = rows(it.duckDb(), "SELECT column_name FROM information_schema.columns"
                    + " WHERE table_catalog = '" + table.part(0) + "' AND table_schema = '" + table.part(1)
                    + "' AND table_name = '" + table.part(2) + "' ORDER BY column_name");
            List<String> sorted = new ArrayList<>(sourceColumns);
            sorted.sort(String::compareTo);
            if (sorted.equals(targetColumns)) {
                source = String.join(" ", rows(pg, rowSql(sourceColumns, table.source(), "::text")));
                target = String.join(" ", rows(it.duckDb(), rowSql(sourceColumns, table.target(), "")));
                if (source.equals(target)) {
                    System.out.println("[IT] " + when + ": same (" + sourceColumns + ")");
                    return;
                }
            } else {
                source = sorted.toString();
                target = targetColumns.toString();
            }
            IntegrationSupport.sleep(200);
        }
        assertEquals(source, target, when);
    }

    private static String rowSql(List<String> columns, String table, String cast) {
        List<String> parts = new ArrayList<>();
        for (String column : columns) {
            String value = cast.isEmpty() ? "CAST(\"" + column + "\" AS VARCHAR)" : "\"" + column + "\"" + cast;
            parts.add("coalesce(" + value + ", '-')");
        }
        return "SELECT concat_ws('|', " + String.join(", ", parts) + ") AS r FROM " + table + " ORDER BY \"k\"";
    }

    private static String currentJob;

    /** 等作业暂停且原因里有 {@code expected}（重启时状态可能还停在上一次的 PAUSED）。 */
    static String awaitPause(IntegrationSupport it, String jobName, String expected) {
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
    static void start(IntegrationSupport it, String jobName, boolean resync) {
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

    static List<String> rows(Connection connection, String sql) throws Exception {
        List<String> result = new ArrayList<>();
        try (Statement statement = connection.createStatement(); ResultSet rs = statement.executeQuery(sql)) {
            while (rs.next()) {
                result.add(rs.getString(1));
            }
        }
        return result;
    }

    private static String config(String schema, String jobName, String extraTables) {
        currentJob = jobName;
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
                        - match: "%s.u"%s
                """.formatted(PgIt.URL, PgIt.USER, PgIt.PASSWORD, jobName, schema, schema, extraTables);
    }
}
