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
 * 生成列（{@code DBSYNCER-PG-PLAN.md} 第 3 节问题 10）：PG 18 的 STORED 与 VIRTUAL（默认）生成列都不进目标表
 * （与 MySQL 一致），快照与增量一致；DBA 的 publication 发布了 STORED 生成列（{@code publish_generated_columns}）时照常同步；
 * 运行期加生成列、{@code DROP EXPRESSION}（生成列变成普通列）能跟随。
 */
@Tag("integration")
class PostgresGeneratedColumnIntegrationTest {

    private static final String G = "\"memory\".\"sync\".\"g\"";

    @Test
    void generatedColumnsStayOutOfTheTarget() throws Exception {
        runScenario(null);
    }

    @Test
    void publicationThatPublishesStoredGeneratedColumns() throws Exception {
        runScenario("stored");
    }

    /**
     * 行标识里有生成列：主键是 STORED 生成列、无主键表（FULL）带生成列。PG 18 在这样的表进了 publication 后
     * 拒绝它的 UPDATE/DELETE，所以作业在改动源库之前拒绝启动，源库照常可写；publication 发布 STORED 生成列时可以同步。
     */
    @Test
    void generatedColumnsInTheReplicaIdentity() throws Exception {
        String suffix = IntegrationSupport.suffix();
        String schema = "it_genpk_" + suffix;
        String jobName = "itpggenpk" + suffix;
        String publication = "it_genpkpub_" + suffix;
        String g = schema + ".g";
        Connection pg = PgIt.connect();
        IntegrationSupport fixture = null;
        try {
            IntegrationSupport.execute(pg, "CREATE SCHEMA " + schema);
            IntegrationSupport.execute(pg, "CREATE TABLE " + g + " (a INT UNIQUE NOT NULL,"
                    + " k INT GENERATED ALWAYS AS (a * 2) STORED PRIMARY KEY, b TEXT)");
            IntegrationSupport.execute(pg, "INSERT INTO " + g + " (a, b) VALUES (1, 'x'), (2, 'y')");
            fixture = IntegrationSupport.start(config(schema, jobName, null));
            IntegrationSupport it = fixture;
            // 1. 主键是生成列：目标没有这一列，建映射时就失败
            it.startJob(jobName, true);
            String error = it.awaitFailure(jobName, "FAILED", 60_000);
            assertTrue(error.contains("generated column") && error.contains("primaryKey"), error);

            // 2. 改用作业级主键：源库的行标识仍是生成列 k，加进 publication 会让源库的 UPDATE 失败，拒绝启动
            String overridden = config(schema, jobName, null).replace("- match: \"" + g + "\"",
                    "- match: \"" + g + "\"\n          primaryKey: [a]");
            it.reload(overridden);
            it.startJob(jobName, true);
            error = it.awaitFailure(jobName, "FAILED", 60_000);
            System.out.println("[IT] " + error);
            assertTrue(error.contains("cannot be replicated") && error.contains("k (stored)"), error);
            assertEquals(0, IntegrationSupport.queryInt(pg, "SELECT count(*) FROM pg_publication_tables"
                    + " WHERE schemaname = '" + schema + "'"), "nothing was published");
            IntegrationSupport.execute(pg, "UPDATE " + g + " SET b = 'z' WHERE a = 1");

            // 3. 无主键表带 VIRTUAL 生成列：FULL 行标识包含它，VIRTUAL 不能发布，同样拒绝，也不设 FULL
            IntegrationSupport.execute(pg, "CREATE TABLE " + schema + ".n (a INT, v INT GENERATED ALWAYS AS (a * 3))");
            it.reload(config(schema, jobName, null).replace(".g\"", ".n\""));
            it.startJob(jobName, true);
            error = it.awaitFailure(jobName, "FAILED", 60_000);
            assertTrue(error.contains("v (virtual)") && error.contains("no primary key"), error);
            assertEquals("d", text(pg, "SELECT relreplident FROM pg_class WHERE oid = '" + schema + ".n'::regclass"));

            // 4. DBA 的 publication 发布 STORED 生成列：源库可写了；但作业级主键 a 不在行标识（k）里，
            //    DELETE 只带 k，目标按 a 找不到行 → 仍拒绝启动
            IntegrationSupport.execute(pg, "CREATE PUBLICATION " + publication + " FOR TABLE " + g
                    + " WITH (publish_generated_columns = stored)");
            String withPublication = overridden.replace("      schemaCheckIntervalMs: 500",
                    "      schemaCheckIntervalMs: 500\n      publication: " + publication);
            assertTrue(withPublication.contains("publication: " + publication), withPublication);
            it.reload(withPublication);
            it.startJob(jobName, true);
            error = it.awaitFailure(jobName, "FAILED", 60_000);
            System.out.println("[IT] " + error);
            assertTrue(error.contains("replica identity columns [k]") && error.contains("primary key [a]"), error);

            // 5. DBA 把行标识换成 a 上的唯一索引：DELETE 带 a，作业按 a 同步
            IntegrationSupport.execute(pg, "ALTER TABLE " + g + " REPLICA IDENTITY USING INDEX g_a_key");
            it.startJob(jobName, true);
            it.awaitState(jobName, "STREAMING", 120_000);
            IntegrationSupport.execute(pg, "UPDATE " + g + " SET b = 'zz' WHERE a = 1");
            IntegrationSupport.execute(pg, "DELETE FROM " + g + " WHERE a = 2");
            IntegrationSupport.execute(pg, "INSERT INTO " + g + " (a, b) VALUES (3, 'w')");
            IntegrationSupport.execute(pg, "UPDATE " + g + " SET a = 4 WHERE a = 3");
            it.await("primary key override", 60_000, () -> String.join(" ",
                    rows(it.duckDb(), "SELECT a || '|' || b FROM " + G + " ORDER BY a")).equals("1|zz 4|w"));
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

    private static String text(Connection connection, String sql) throws Exception {
        List<String> result = rows(connection, sql);
        return result.isEmpty() ? null : result.get(0);
    }

    private void runScenario(String publishGenerated) throws Exception {
        String suffix = IntegrationSupport.suffix();
        String schema = "it_gen_" + suffix;
        String jobName = "itpggen" + suffix;
        String publication = "it_genpub_" + suffix;
        String g = schema + ".g";
        Connection pg = PgIt.connect();
        IntegrationSupport fixture = null;
        try {
            IntegrationSupport.execute(pg, "CREATE SCHEMA " + schema);
            IntegrationSupport.execute(pg, "CREATE TABLE " + g + " (k INT PRIMARY KEY, a INT,"
                    + " s INT GENERATED ALWAYS AS (a * 2) STORED, v INT GENERATED ALWAYS AS (a * 3), b TEXT)");
            IntegrationSupport.execute(pg, "INSERT INTO " + g + " (k, a, b) SELECT i, i, 'b' || i FROM generate_series(1, 5) i");
            if (publishGenerated != null) {
                IntegrationSupport.execute(pg, "CREATE PUBLICATION " + publication + " FOR TABLE " + g
                        + " WITH (publish_generated_columns = " + publishGenerated + ")");
            }
            fixture = IntegrationSupport.start(config(schema, jobName, publishGenerated == null ? null : publication));
            IntegrationSupport it = fixture;
            it.startJob(jobName, true);
            it.awaitState(jobName, "STREAMING", 120_000);
            assertEquals(List.of("a", "b", "k"), targetColumns(it));
            awaitSame(it, pg, g, jobName, "snapshot");

            IntegrationSupport.execute(pg, "INSERT INTO " + g + " (k, a, b) VALUES (6, 6, 'b6')");
            IntegrationSupport.execute(pg, "UPDATE " + g + " SET a = a + 100 WHERE k <= 2");
            IntegrationSupport.execute(pg, "DELETE FROM " + g + " WHERE k = 3");
            awaitSame(it, pg, g, jobName, "cdc");

            // 运行期加一个 STORED 生成列（整表重写）和一个 VIRTUAL 生成列：目标不变，作业不暂停
            IntegrationSupport.execute(pg, "ALTER TABLE " + g + " ADD COLUMN s2 INT GENERATED ALWAYS AS (a + 1) STORED");
            IntegrationSupport.execute(pg, "ALTER TABLE " + g + " ADD COLUMN v2 INT GENERATED ALWAYS AS (a + 2) VIRTUAL");
            IntegrationSupport.execute(pg, "INSERT INTO " + g + " (k, a, b) VALUES (7, 7, 'b7')");
            awaitSame(it, pg, g, jobName, "generated columns added");
            assertEquals(List.of("a", "b", "k"), targetColumns(it));

            // DROP EXPRESSION：s 变成普通列，已有行保留算好的值 → 目标加列并按主键回填
            IntegrationSupport.execute(pg, "ALTER TABLE " + g + " ALTER COLUMN s DROP EXPRESSION");
            IntegrationSupport.execute(pg, "UPDATE " + g + " SET s = -1 WHERE k = 1");
            awaitSame(it, pg, g, jobName, "drop expression");
            assertEquals(List.of("a", "b", "k", "s"), targetColumns(it));
            assertEquals("STREAMING", it.module().jobManager().require(jobName).state().name());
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

    private static List<String> targetColumns(IntegrationSupport it) throws Exception {
        return rows(it.duckDb(), "SELECT column_name FROM information_schema.columns WHERE table_catalog = 'memory'"
                + " AND table_schema = 'sync' AND table_name = 'g' ORDER BY column_name");
    }

    /** 比较目标表现有的列（源库同名列）。 */
    private static void awaitSame(IntegrationSupport it, Connection pg, String table, String jobName, String when) {
        it.await(when, 60_000, () -> {
            assertEquals("STREAMING", it.module().jobManager().require(jobName).state().name(),
                    it.module().jobManager().require(jobName).lastError());
            List<String> columns = targetColumns(it);
            // 目标列 = 源库的非生成列
            if (!columns.equals(rows(pg, "SELECT attname FROM pg_attribute WHERE attrelid = '" + table
                    + "'::regclass AND attnum > 0 AND NOT attisdropped AND attgenerated = '' ORDER BY attname"))) {
                return false;
            }
            List<String> source = new ArrayList<>();
            List<String> target = new ArrayList<>();
            for (String column : columns) {
                source.add("coalesce(" + column + "::text, '-')");
                target.add("coalesce(CAST(" + column + " AS VARCHAR), '-')");
            }
            String s = String.join(" ", rows(pg, "SELECT concat_ws('|', " + String.join(", ", source) + ") FROM "
                    + table + " ORDER BY k"));
            String t = String.join(" ", rows(it.duckDb(), "SELECT concat_ws('|', " + String.join(", ", target)
                    + ") FROM " + G + " ORDER BY k"));
            return s.equals(t);
        });
        System.out.println("[IT] " + when + ": same " + rowsQuietly(it));
    }

    private static List<String> rowsQuietly(IntegrationSupport it) {
        try {
            return targetColumns(it);
        } catch (Exception e) {
            return List.of();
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

    private static String config(String schema, String jobName, String publication) {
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
                        - match: "%s.g"
                """.formatted(PgIt.URL, PgIt.USER, PgIt.PASSWORD,
                publication == null ? "" : "\n      publication: " + publication, jobName, schema);
    }
}
