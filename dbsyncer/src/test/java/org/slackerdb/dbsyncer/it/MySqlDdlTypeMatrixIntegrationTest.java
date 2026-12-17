package org.slackerdb.dbsyncer.it;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.TimeZone;

import static org.junit.jupiter.api.Assertions.fail;
import static org.slackerdb.dbsyncer.it.MySqlTypeMatrixIntegrationTest.Column;
import static org.slackerdb.dbsyncer.it.MySqlTypeMatrixIntegrationTest.GROUPS;
import static org.slackerdb.dbsyncer.it.MySqlTypeMatrixIntegrationTest.INSERT_TIME_ZONE;

/**
 * DDL 路径的全类型对比：目标列由 binlog 里的 DDL 建出来（而不是启动时读源库元数据），
 * 类型和值都必须与快照路径一致。
 *
 * <p>每列三张表、一个作业：</p>
 * <ul>
 *   <li>{@code r_}：作业启动前建好，走快照路径，作为目标类型的参照；</li>
 *   <li>{@code c_}：作业 STREAMING 后 {@code CREATE TABLE}（DDL 动态建表）；</li>
 *   <li>{@code a_}：启动前只有 {@code id}，STREAMING 后 {@code ALTER TABLE ... ADD COLUMN}。</li>
 * </ul>
 *
 * <p>c_/a_ 两张表在 DDL 之后分别走增量 INSERT 与增量 UPDATE。列清单与预期值与
 * {@link MySqlTypeMatrixIntegrationTest} 共用；矩阵写到 {@code target/dbsyncer-ddl-type-matrix-<时区>.md}。</p>
 */
@Tag("integration")
class MySqlDdlTypeMatrixIntegrationTest {

    private static final String DATABASE = MySqlIt.DATABASE;

    @Test
    void columnsCreatedByBinlogDdlMatchTheSnapshotPath() throws Exception {
        List<Column> columns = MySqlTypeMatrixIntegrationTest.columns();
        String suffix = IntegrationSupport.suffix();
        String prefix = "it" + suffix;
        String jobPrefix = "itdd" + suffix + "_";

        Connection mysql = IntegrationSupport.connect(MySqlIt.SERVER_URL, MySqlIt.USER, MySqlIt.PASSWORD);
        IntegrationSupport fixture = null;
        try {
            IntegrationSupport.execute(mysql, "SET time_zone = '" + INSERT_TIME_ZONE + "'");
            IntegrationSupport.execute(mysql, "SET sql_mode = 'STRICT_TRANS_TABLES'");
            for (Column column : columns) {
                IntegrationSupport.execute(mysql, "CREATE TABLE " + DATABASE + "." + table(prefix, "r", column)
                        + " (id INT PRIMARY KEY, v " + column.mysqlType() + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
                IntegrationSupport.execute(mysql, "CREATE TABLE " + DATABASE + "." + table(prefix, "a", column)
                        + " (id INT PRIMARY KEY) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
            }

            fixture = IntegrationSupport.start(config(columns, prefix, jobPrefix));
            IntegrationSupport started = fixture;
            List<String> mismatches = new ArrayList<>();
            StringBuilder report = new StringBuilder();
            report.append("# MySQL DDL-path type matrix\n\n")
                    .append("JVM time zone: ").append(TimeZone.getDefault().getID())
                    .append("; insert session time_zone: ").append(INSERT_TIME_ZONE)
                    .append("; job URL: `").append(MySqlIt.JOB_URL).append("`\n\n")
                    .append("| column | MySQL | snapshot type | CREATE type | ALTER type | group | expected"
                            + " | create+insert | create+update | alter+insert | alter+update |\n")
                    .append("|---|---|---|---|---|---|---|---|---|---|---|\n");
            for (Column column : columns) {
                String jobName = jobPrefix + column.name();
                String jobError = runJob(started, mysql, prefix, jobName, column);
                if (jobError != null) {
                    String text = MySqlTypeMatrixIntegrationTest.abbreviate(jobError.replace("\n", " "), 160)
                            .replace("|", "\\|");
                    report.append("| ").append(column.name()).append(" | ").append(column.mysqlType())
                            .append(" | | | | | | **job failed: ").append(text).append("** ✗ | | | |\n");
                    mismatches.add(column.name() + " (" + column.mysqlType() + "): job failed: " + jobError);
                    continue;
                }
                String created = table(prefix, "c", column);
                String altered = table(prefix, "a", column);
                String snapshotType = MySqlTypeMatrixIntegrationTest.duckType(started.duckDb(),
                        table(prefix, "r", column));
                String createType = MySqlTypeMatrixIntegrationTest.duckType(started.duckDb(), created);
                String alterType = MySqlTypeMatrixIntegrationTest.duckType(started.duckDb(), altered);
                if (!Objects.equals(snapshotType, createType)) {
                    mismatches.add(column.name() + " (" + column.mysqlType() + "): CREATE TABLE type ["
                            + createType + "] differs from snapshot type [" + snapshotType + "]");
                }
                if (!Objects.equals(snapshotType, alterType)) {
                    mismatches.add(column.name() + " (" + column.mysqlType() + "): ADD COLUMN type ["
                            + alterType + "] differs from snapshot type [" + snapshotType + "]");
                }
                for (int g = 0; g < GROUPS; g++) {
                    String expected = g < GROUPS - 1 ? column.expected()[g] : null;
                    String[] actual = {
                            MySqlTypeMatrixIntegrationTest.render(started.duckDb(), created, column, 101 + g),
                            MySqlTypeMatrixIntegrationTest.render(started.duckDb(), created, column, 201 + g),
                            MySqlTypeMatrixIntegrationTest.render(started.duckDb(), altered, column, 101 + g),
                            MySqlTypeMatrixIntegrationTest.render(started.duckDb(), altered, column, 201 + g)};
                    String[] paths = {"create+insert", "create+update", "alter+insert", "alter+update"};
                    report.append("| ").append(column.name()).append(" | ").append(column.mysqlType())
                            .append(" | ").append(snapshotType)
                            .append(" | ").append(typeCell(createType, snapshotType))
                            .append(" | ").append(typeCell(alterType, snapshotType))
                            .append(" | ").append(g + 1)
                            .append(" | ").append(MySqlTypeMatrixIntegrationTest.cell(expected, expected));
                    for (int i = 0; i < actual.length; i++) {
                        report.append(" | ").append(MySqlTypeMatrixIntegrationTest.cell(actual[i], expected));
                        MySqlTypeMatrixIntegrationTest.check(mismatches, column, g, paths[i], expected, actual[i]);
                    }
                    report.append(" |\n");
                }
            }
            Path out = Path.of("target", "dbsyncer-ddl-type-matrix-"
                    + TimeZone.getDefault().getID().replace('/', '_') + ".md");
            Files.createDirectories(out.getParent());
            Files.writeString(out, report, StandardCharsets.UTF_8);
            System.out.println("[IT] DDL type matrix written to " + out.toAbsolutePath());
            if (!mismatches.isEmpty()) {
                fail(mismatches.size() + " mismatches (full matrix in " + out + "):\n"
                        + String.join("\n", mismatches));
            }
        } finally {
            if (fixture != null) {
                fixture.close();
            }
            try {
                for (Column column : columns) {
                    for (String kind : List.of("r", "c", "a")) {
                        IntegrationSupport.execute(mysql, "DROP TABLE IF EXISTS " + DATABASE + "."
                                + table(prefix, kind, column));
                    }
                }
            } finally {
                mysql.close();
            }
        }
    }

    /**
     * 表级字符集 DDL：{@code CONVERT TO} 改写已有字符列，{@code CHARSET=} 只影响之后新增的列。
     * 两者以前都没有跟踪（后者还会让作业 PAUSED），之后的增量按旧字符集解码成乱码。
     */
    @Test
    void tableCharsetDdlChangesHowLaterRowsDecode() throws Exception {
        String suffix = IntegrationSupport.suffix();
        String table = "it" + suffix + "_charset";
        String jobName = "itcs" + suffix;
        Connection mysql = IntegrationSupport.connect(MySqlIt.SERVER_URL, MySqlIt.USER, MySqlIt.PASSWORD);
        IntegrationSupport fixture = null;
        try {
            IntegrationSupport.execute(mysql, "CREATE TABLE " + DATABASE + "." + table
                    + " (id INT PRIMARY KEY, name VARCHAR(32)) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
            fixture = IntegrationSupport.start(config(List.of(), "", "")
                    + """
                      - name: %s
                        source: mysql
                        target: duck
                        mode: snapshot+cdc
                        tables:
                          include:
                            - match: "%s.%s"
                    """.formatted(jobName, DATABASE, table));
            IntegrationSupport started = fixture;
            started.startJob(jobName, true);
            started.awaitState(jobName, "STREAMING", 60_000);

            IntegrationSupport.execute(mysql, "ALTER TABLE " + DATABASE + "." + table
                    + " CONVERT TO CHARACTER SET gbk COLLATE gbk_chinese_ci");
            IntegrationSupport.execute(mysql, "INSERT INTO " + DATABASE + "." + table
                    + " (id, name) VALUES (1, '中文')");
            IntegrationSupport.execute(mysql, "ALTER TABLE " + DATABASE + "." + table + " CHARSET=latin1");
            IntegrationSupport.execute(mysql, "ALTER TABLE " + DATABASE + "." + table + " ADD COLUMN note VARCHAR(32)");
            IntegrationSupport.execute(mysql, "INSERT INTO " + DATABASE + "." + table
                    + " (id, name, note) VALUES (2, '汉字', '€ café')");
            started.await("charset rows", 30_000, () -> {
                String state = started.module().jobManager().require(jobName).state().name();
                if ("FAILED".equals(state) || "PAUSED".equals(state)) {
                    throw new AssertionError("job " + state + ": "
                            + started.module().jobManager().require(jobName).lastError());
                }
                return IntegrationSupport.queryInt(started.duckDb(), "SELECT count(*) FROM "
                        + MySqlTypeMatrixIntegrationTest.target(table)) == 2;
            });
            org.junit.jupiter.api.Assertions.assertEquals("中文", IntegrationSupport.queryString(started.duckDb(),
                    "SELECT name FROM " + MySqlTypeMatrixIntegrationTest.target(table) + " WHERE id = 1"));
            org.junit.jupiter.api.Assertions.assertEquals("汉字", IntegrationSupport.queryString(started.duckDb(),
                    "SELECT name FROM " + MySqlTypeMatrixIntegrationTest.target(table) + " WHERE id = 2"));
            org.junit.jupiter.api.Assertions.assertEquals("€ café", IntegrationSupport.queryString(started.duckDb(),
                    "SELECT note FROM " + MySqlTypeMatrixIntegrationTest.target(table) + " WHERE id = 2"));
        } finally {
            if (fixture != null) {
                fixture.close();
            }
            try {
                IntegrationSupport.execute(mysql, "DROP TABLE IF EXISTS " + DATABASE + "." + table);
            } finally {
                mysql.close();
            }
        }
    }

    private static String typeCell(String type, String reference) {
        return Objects.equals(type, reference) ? String.valueOf(type) : "**" + type + "** ✗";
    }

    private static String table(String prefix, String kind, Column column) {
        return prefix + kind + "_" + column.name();
    }

    /** 作业 STREAMING 后：CREATE c_ 并写数据，ALTER a_ ADD COLUMN 并写数据，等两张表的哨兵行落地。 */
    private static String runJob(IntegrationSupport fixture, Connection mysql, String prefix, String jobName,
                                 Column column) throws Exception {
        String created = table(prefix, "c", column);
        String altered = table(prefix, "a", column);
        try {
            fixture.startJob(jobName, true);
            fixture.awaitState(jobName, "STREAMING", 60_000);
            IntegrationSupport.execute(mysql, "CREATE TABLE " + DATABASE + "." + created
                    + " (id INT PRIMARY KEY, v " + column.mysqlType() + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
            IntegrationSupport.execute(mysql, "ALTER TABLE " + DATABASE + "." + altered
                    + " ADD COLUMN v " + column.mysqlType());
            for (String table : List.of(created, altered)) {
                for (int g = 0; g < GROUPS; g++) {
                    MySqlTypeMatrixIntegrationTest.insert(mysql, table, column, 101 + g, g);
                    // UPDATE 路径的初始值：1..3 组先放 NULL，NULL 组先放第 1 组的值。
                    MySqlTypeMatrixIntegrationTest.insert(mysql, table, column, 201 + g,
                            g == GROUPS - 1 ? 0 : GROUPS - 1);
                }
                for (int g = 0; g < GROUPS; g++) {
                    MySqlTypeMatrixIntegrationTest.update(mysql, table, column, 201 + g, g);
                }
                IntegrationSupport.execute(mysql, "INSERT INTO " + DATABASE + "." + table + " (id) VALUES (999)");
            }
            fixture.await(column.name() + " ddl sentinels", 30_000, () -> {
                String state = fixture.module().jobManager().require(jobName).state().name();
                if ("FAILED".equals(state) || "PAUSED".equals(state)) {
                    throw new AssertionError("job " + state + ": "
                            + fixture.module().jobManager().require(jobName).lastError());
                }
                return sentinel(fixture, created) && sentinel(fixture, altered);
            });
            return null;
        } catch (AssertionError e) {
            Throwable cause = e.getCause() instanceof AssertionError inner ? inner : e;
            return cause.getMessage();
        } finally {
            fixture.module().jobManager().stop(jobName, true, 10_000);
        }
    }

    private static boolean sentinel(IntegrationSupport fixture, String table) {
        try {
            return IntegrationSupport.queryInt(fixture.duckDb(), "SELECT count(*) FROM "
                    + MySqlTypeMatrixIntegrationTest.target(table) + " WHERE id = 999") == 1;
        } catch (Exception e) {
            return false; // 目标表还没建出来
        }
    }

    private static String config(List<Column> columns, String prefix, String jobPrefix) {
        StringBuilder jobs = new StringBuilder();
        for (Column column : columns) {
            // ? 匹配 r/c/a 一个字符：同一列的三张表归同一个作业，且不会误命中别的列（c_date 与 c_date_zero）。
            jobs.append("""
                      - name: %s
                        source: mysql
                        target: duck
                        mode: snapshot+cdc
                        tables:
                          include:
                            - match: "%s.%s?_%s"
                    """.formatted(jobPrefix + column.name(), DATABASE, prefix, column.name()));
        }
        return """
                version: 1
                defaults:
                  batch:
                    flushIntervalMs: 300
                    maxAttempts: 1
                  reconnect:
                    maxAttempts: 2
                    intervalMs: 500
                connections:
                  mysql:
                    type: mysql
                    url: "%s"
                    username: %s
                    password: "%s"
                targets:
                  duck:
                    schema: sync
                jobs:
                """.formatted(MySqlIt.JOB_URL, MySqlIt.USER, MySqlIt.PASSWORD) + jobs;
    }
}
