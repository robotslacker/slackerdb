package org.slackerdb.dbsyncer.it;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.TimeZone;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.fail;

/**
 * MySQL 全类型对比：同一组源值分别经过三条路径写进目标，逐列与预期值比较。
 *
 * <ul>
 *   <li>快照：id 1..4，作业启动前插入；</li>
 *   <li>增量 INSERT：id 101..104，作业进入 STREAMING 后插入；</li>
 *   <li>增量 UPDATE：id 201..204，快照时是别的值，STREAMING 后 UPDATE 成同一组值。</li>
 * </ul>
 *
 * <p>第 4 组值全部为 NULL。预期值按目标 DuckDB 的文本形式书写（BLOB 用 {@code hex()}），
 * 依据是 README 第 7 节的类型映射；TIMESTAMP 列的预期是 UTC 墙钟时间
 * （插入时会话时区固定为 {@code +08:00}，因此字面值与 UTC 不同，时区处理有误就会暴露）。</p>
 *
 * <p>测试结束前把完整矩阵写到 {@code target/dbsyncer-type-matrix-<时区>.md}，
 * 有任何不一致就失败，并在消息里列出全部差异（不是只报第一个）。</p>
 */
@Tag("integration")
class MySqlTypeMatrixIntegrationTest {

    private static final String DATABASE = MySqlIt.DATABASE;
    static final String INSERT_TIME_ZONE = "+08:00";
    static final int GROUPS = 4;

    /** 一列：MySQL 类型、三组非空字面值、三组预期文本；第 4 组恒为 NULL。 */
    record Column(String name, String mysqlType, String render, String[] literals, String[] expected) {
    }

    private static Column col(String name, String mysqlType, String[] literals, String[] expected) {
        return new Column(name, mysqlType, "CAST(%s AS VARCHAR)", literals, expected);
    }

    /** TIMESTAMP WITH TIME ZONE：按 UTC 渲染存下的时刻，与 DuckDB 会话时区无关。 */
    private static Column instant(String name, String mysqlType, String[] literals, String[] expectedUtc) {
        return new Column(name, mysqlType, "CAST((%s AT TIME ZONE 'UTC') AS VARCHAR)", literals, expectedUtc);
    }

    private static Column blob(String name, String mysqlType, String[] literals, String[] expectedHex) {
        return new Column(name, mysqlType, "hex(%s)", literals, expectedHex);
    }

    private static String[] v(String... values) {
        return values;
    }

    static List<Column> columns() {
        List<Column> c = new ArrayList<>();
        // ---- 整数
        c.add(col("c_tinyint", "TINYINT", v("1", "-128", "127"), v("1", "-128", "127")));
        c.add(col("c_tinyint1", "TINYINT(1)", v("1", "0", "5"), v("1", "0", "5")));
        c.add(col("c_utinyint", "TINYINT UNSIGNED", v("1", "0", "255"), v("1", "0", "255")));
        c.add(col("c_smallint", "SMALLINT", v("1", "-32768", "32767"), v("1", "-32768", "32767")));
        c.add(col("c_usmallint", "SMALLINT UNSIGNED", v("1", "0", "65535"), v("1", "0", "65535")));
        c.add(col("c_mediumint", "MEDIUMINT", v("1", "-8388608", "8388607"), v("1", "-8388608", "8388607")));
        c.add(col("c_umediumint", "MEDIUMINT UNSIGNED", v("1", "0", "16777215"), v("1", "0", "16777215")));
        c.add(col("c_int", "INT", v("1", "-2147483648", "2147483647"), v("1", "-2147483648", "2147483647")));
        c.add(col("c_uint", "INT UNSIGNED", v("1", "0", "4294967295"), v("1", "0", "4294967295")));
        c.add(col("c_bigint", "BIGINT", v("1", "-9223372036854775808", "9223372036854775807"),
                v("1", "-9223372036854775808", "9223372036854775807")));
        c.add(col("c_ubigint", "BIGINT UNSIGNED", v("1", "0", "18446744073709551615"),
                v("1", "0", "18446744073709551615")));
        // ---- 定点 / 浮点
        c.add(col("c_decimal", "DECIMAL(10,2)", v("123.45", "-99999999.99", "0.01"),
                v("123.45", "-99999999.99", "0.01")));
        c.add(col("c_decimal_default", "DECIMAL", v("42", "-9999999999", "9999999999"),
                v("42", "-9999999999", "9999999999")));
        c.add(col("c_decimal_wide", "DECIMAL(38,10)", v("1234567890123456789012345678.0123456789", "-1", "0"),
                v("1234567890123456789012345678.0123456789", "-1.0000000000", "0.0000000000")));
        // 超过 DuckDB DECIMAL 上限（38 位）：精确值按文本保存，见 README 7.2。
        c.add(col("c_decimal_65", "DECIMAL(65,30)",
                v("12345678901234567890123456789012345.123456789012345678901234567890", "-0.000000000000000000000000000001",
                        "1.5"),
                v("12345678901234567890123456789012345.123456789012345678901234567890",
                        "-0.000000000000000000000000000001", "1.500000000000000000000000000000")));
        c.add(col("c_decimal_40_0", "DECIMAL(40,0)", v("9999999999999999999999999999999999999999", "-1", "0"),
                v("9999999999999999999999999999999999999999", "-1", "0")));
        c.add(col("c_float", "FLOAT", v("1.5", "-0.25", "1024"), v("1.5", "-0.25", "1024.0")));
        c.add(col("c_double", "DOUBLE", v("3.141592653589793", "-1e-300", "1.7976931348623157e308"),
                v("3.141592653589793", "-1e-300", "1.7976931348623157e+308")));
        // ---- 位
        c.add(col("c_bit1", "BIT(1)", v("b'1'", "b'0'", "b'1'"), v("true", "false", "true")));
        c.add(col("c_bit10", "BIT(10)", v("b'1010010101'", "b'0'", "b'1111111111'"),
                v("1010010101", "0000000000", "1111111111")));
        // ---- 日期时间
        c.add(col("c_date", "DATE", v("'2024-06-01'", "'1000-01-01'", "'9999-12-31'"),
                v("2024-06-01", "1000-01-01", "9999-12-31")));
        c.add(col("c_datetime", "DATETIME", v("'2024-06-01 12:34:56'", "'1000-01-01 00:00:00'",
                        "'9999-12-31 23:59:59'"),
                v("2024-06-01 12:34:56", "1000-01-01 00:00:00", "9999-12-31 23:59:59")));
        c.add(col("c_datetime6", "DATETIME(6)", v("'2024-06-01 12:34:56.123456'", "'2024-01-01 00:00:00.000001'",
                        "'2024-12-31 23:59:59.999999'"),
                v("2024-06-01 12:34:56.123456", "2024-01-01 00:00:00.000001", "2024-12-31 23:59:59.999999")));
        // 会话时区 +08:00：UTC 墙钟 = 字面值 - 8h
        c.add(instant("c_timestamp", "TIMESTAMP NULL", v("'2024-06-01 12:34:56'", "'1970-01-02 08:00:00'",
                        "'2038-01-19 11:14:07'"),
                v("2024-06-01 04:34:56", "1970-01-02 00:00:00", "2038-01-19 03:14:07")));
        c.add(instant("c_timestamp3", "TIMESTAMP(3) NULL", v("'2024-06-01 12:34:56.789'", "'2024-03-10 10:30:00.001'",
                        "'2024-11-03 09:30:00.999'"),
                v("2024-06-01 04:34:56.789", "2024-03-10 02:30:00.001", "2024-11-03 01:30:00.999")));
        // 零日期 / 含零的月日：需要宽松 sql_mode 才能写入，统一同步成 NULL。
        c.add(col("c_date_zero", "DATE", v("'0000-00-00'", "'2024-00-10'", "'2024-06-01'"),
                v(null, null, "2024-06-01")));
        c.add(col("c_datetime_zero", "DATETIME", v("'0000-00-00 00:00:00'", "'2024-06-00 12:00:00'",
                        "'2024-06-01 12:00:00'"),
                v(null, null, "2024-06-01 12:00:00")));
        c.add(instant("c_timestamp_zero", "TIMESTAMP NULL", v("'0000-00-00 00:00:00'", "'2024-06-01 08:00:00'",
                        "'2024-06-01 08:00:01'"),
                v(null, "2024-06-01 00:00:00", "2024-06-01 00:00:01")));
        c.add(col("c_time", "TIME", v("'12:34:56'", "'-838:59:59'", "'838:59:59'"),
                v("12:34:56", "-838:59:59", "838:59:59")));
        c.add(col("c_time3", "TIME(3)", v("'12:34:56.789'", "'-00:00:01.500'", "'100:00:00.001'"),
                v("12:34:56.789", "-00:00:01.500", "100:00:00.001")));
        c.add(col("c_year", "YEAR", v("2024", "1901", "2155"), v("2024", "1901", "2155")));
        // ---- 字符
        c.add(col("c_char", "CHAR(10)", v("'abc'", "''", "'0123456789'"), v("abc", "", "0123456789")));
        c.add(col("c_varchar", "VARCHAR(64)", v("'hello'", "'中文😀'", "'it''s \"quoted\"'"),
                v("hello", "中文😀", "it's \"quoted\"")));
        c.add(col("c_latin1", "VARCHAR(32) CHARACTER SET latin1", v("'café'", "'naïve'", "'€uro'"),
                v("café", "naïve", "€uro")));
        c.add(col("c_gbk", "VARCHAR(32) CHARACTER SET gbk", v("'中文'", "'汉字'", "'x'"),
                v("中文", "汉字", "x")));
        c.add(col("c_text", "TEXT", v("'text value'", "''", "REPEAT('x', 1000)"),
                v("text value", "", "x".repeat(1000))));
        c.add(col("c_longtext", "LONGTEXT", v("'long 中文'", "'a'", "'b'"), v("long 中文", "a", "b")));
        c.add(col("c_enum", "ENUM('red','green','it''s')", v("'red'", "'green'", "'it''s'"),
                v("red", "green", "it's")));
        c.add(col("c_set", "SET('a','b','c')", v("'a,c'", "''", "'a,b,c'"), v("a,c", "", "a,b,c")));
        c.add(col("c_json", "JSON", v("'{\"a\": 1, \"b\": [1, 2], \"s\": \"中\"}'", "'[]'", "'null'"),
                v("{\"a\":1,\"b\":[1,2],\"s\":\"中\"}", "[]", "null")));
        c.add(col("c_json_text", "JSON", v("'{\"k\": \"a b\\\\n\\\\\"q\\\\\"\"}'", "'[1, {\"x\": [true, false]}]'", "'\"s\"'"),
                v("{\"k\":\"a b\\n\\\"q\\\"\"}", "[1,{\"x\":[true,false]}]", "\"s\"")));
        // ---- 二进制
        c.add(blob("c_binary", "BINARY(4)", v("x'0102'", "x'00000000'", "x'FFFFFFFF'"),
                v("01020000", "00000000", "FFFFFFFF")));
        c.add(blob("c_varbinary", "VARBINARY(16)", v("x'0102'", "x''", "x'00FF00'"),
                v("0102", "", "00FF00")));
        c.add(blob("c_blob", "BLOB", v("x'DEADBEEF'", "x''", "x'00'"), v("DEADBEEF", "", "00")));
        c.add(blob("c_geometry", "GEOMETRY", v("ST_GeomFromText('POINT(1 2)')",
                        "ST_GeomFromText('POINT(0 0)')", "ST_GeomFromText('POINT(-1 -2)')"),
                v("000000000101000000000000000000F03F0000000000000040",
                        "00000000010100000000000000000000000000000000000000",
                        "000000000101000000000000000000F0BF00000000000000C0")));
        return c;
    }

    @Test
    void snapshotInsertAndUpdatePathsProduceTheSameValues() throws Exception {
        List<Column> columns = columns();
        String suffix = IntegrationSupport.suffix();
        String prefix = "it" + suffix + "_t_";
        String jobPrefix = "itty" + suffix + "_";

        Connection mysql = IntegrationSupport.connect(MySqlIt.SERVER_URL, MySqlIt.USER, MySqlIt.PASSWORD);
        IntegrationSupport fixture = null;
        try {
            IntegrationSupport.execute(mysql, "SET time_zone = '" + INSERT_TIME_ZONE + "'");
            // 允许零日期（保留严格模式，其它非法字面值仍然报错）。
            IntegrationSupport.execute(mysql, "SET sql_mode = 'STRICT_TRANS_TABLES'");
            // 每列一张表、一个作业：某一列让作业失败时，不影响其它列的结论。
            for (Column column : columns) {
                String table = prefix + column.name();
                IntegrationSupport.execute(mysql, "CREATE TABLE " + DATABASE + "." + table
                        + " (id INT PRIMARY KEY, v " + column.mysqlType() + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
                for (int g = 0; g < GROUPS; g++) {
                    insert(mysql, table, column, 1 + g, g);
                }
                // UPDATE 路径的初始值：1..3 组先放 NULL，NULL 组先放第 1 组的值。
                for (int g = 0; g < GROUPS; g++) {
                    insert(mysql, table, column, 201 + g, g == GROUPS - 1 ? 0 : GROUPS - 1);
                }
            }

            fixture = IntegrationSupport.start(config(columns, prefix, jobPrefix));
            IntegrationSupport started = fixture;
            List<String> mismatches = new ArrayList<>();
            StringBuilder report = new StringBuilder();
            report.append("# MySQL type matrix\n\n")
                    .append("JVM time zone: ").append(TimeZone.getDefault().getID())
                    .append("; insert session time_zone: ").append(INSERT_TIME_ZONE)
                    .append("; job URL: `").append(MySqlIt.JOB_URL).append("`\n\n")
                    .append("| column | MySQL | DuckDB | group | expected | snapshot | cdc insert | cdc update |\n")
                    .append("|---|---|---|---|---|---|---|---|\n");
            for (Column column : columns) {
                String table = prefix + column.name();
                String jobName = jobPrefix + column.name();
                String jobError = runJob(started, mysql, table, jobName, column);
                if (jobError != null) {
                    String text = abbreviate(jobError.replace("\n", " "), 160).replace("|", "\\|");
                    report.append("| ").append(column.name()).append(" | ").append(column.mysqlType())
                            .append(" | - | - | - | **job failed: ").append(text).append("** ✗ | | |\n");
                    mismatches.add(column.name() + " (" + column.mysqlType() + "): job failed: " + jobError);
                    continue;
                }
                String duckType = duckType(started.duckDb(), table);
                for (int g = 0; g < GROUPS; g++) {
                    String expected = g < GROUPS - 1 ? column.expected()[g] : null;
                    String snapshot = render(started.duckDb(), table, column, 1 + g);
                    String inserted = render(started.duckDb(), table, column, 101 + g);
                    String updated = render(started.duckDb(), table, column, 201 + g);
                    report.append("| ").append(column.name()).append(" | ").append(column.mysqlType())
                            .append(" | ").append(duckType).append(" | ").append(g + 1)
                            .append(" | ").append(cell(expected, expected)).append(" | ")
                            .append(cell(snapshot, expected)).append(" | ")
                            .append(cell(inserted, expected)).append(" | ")
                            .append(cell(updated, expected)).append(" |\n");
                    check(mismatches, column, g, "snapshot", expected, snapshot);
                    check(mismatches, column, g, "cdc insert", expected, inserted);
                    check(mismatches, column, g, "cdc update", expected, updated);
                }
            }
            Path out = Path.of("target", "dbsyncer-type-matrix-"
                    + TimeZone.getDefault().getID().replace('/', '_') + ".md");
            Files.createDirectories(out.getParent());
            Files.writeString(out, report, StandardCharsets.UTF_8);
            System.out.println("[IT] type matrix written to " + out.toAbsolutePath());
            if (!mismatches.isEmpty()) {
                fail(mismatches.size() + " value mismatches (full matrix in " + out + "):\n"
                        + String.join("\n", mismatches));
            }
        } finally {
            if (fixture != null) {
                fixture.close();
            }
            try {
                for (Column column : columns) {
                    IntegrationSupport.execute(mysql, "DROP TABLE IF EXISTS " + DATABASE + "." + prefix + column.name());
                }
            } finally {
                mysql.close();
            }
        }
    }

    /** 跑一列的作业：快照 → 增量 INSERT/UPDATE → 哨兵行落地 → 停作业。返回 null 表示作业正常。 */
    private static String runJob(IntegrationSupport fixture, Connection mysql, String table, String jobName,
                                 Column column) throws Exception {
        try {
            fixture.startJob(jobName, true);
            fixture.awaitState(jobName, "STREAMING", 60_000);
            for (int g = 0; g < GROUPS; g++) {
                insert(mysql, table, column, 101 + g, g);
            }
            for (int g = 0; g < GROUPS; g++) {
                update(mysql, table, column, 201 + g, g);
            }
            IntegrationSupport.execute(mysql, "INSERT INTO " + DATABASE + "." + table + " (id) VALUES (999)");
            fixture.await(column.name() + " cdc sentinel", 30_000, () -> {
                String state = fixture.module().jobManager().require(jobName).state().name();
                if ("FAILED".equals(state) || "PAUSED".equals(state)) {
                    throw new AssertionError("job " + state + ": "
                            + fixture.module().jobManager().require(jobName).lastError());
                }
                return IntegrationSupport.queryInt(fixture.duckDb(),
                        "SELECT count(*) FROM " + target(table) + " WHERE id = 999") == 1;
            });
            return null;
        } catch (AssertionError e) {
            Throwable cause = e.getCause() instanceof AssertionError inner ? inner : e;
            return cause.getMessage();
        } finally {
            fixture.module().jobManager().stop(jobName, true, 10_000);
        }
    }

    static void check(List<String> mismatches, Column column, int group, String path,
                              String expected, String actual) {
        boolean same = expected == null ? actual == null : expected.equals(actual);
        if (!same) {
            mismatches.add(column.name() + " (" + column.mysqlType() + ") group " + (group + 1) + " " + path
                    + ": expected [" + expected + "] got [" + actual + "]");
        }
    }

    static String cell(String value, String expected) {
        String text = value == null ? "NULL" : value.isEmpty() ? "''" : abbreviate(value);
        text = text.replace("|", "\\|");
        boolean same = expected == null ? value == null : expected.equals(value);
        return same ? text : "**" + text + "** ✗";
    }

    static String abbreviate(String value) {
        return value.length() > 40 ? value.substring(0, 20) + "…(" + value.length() + ")" : value;
    }

    static String abbreviate(String value, int max) {
        return value.length() > max ? value.substring(0, max) + "…" : value;
    }

    static void insert(Connection mysql, String table, Column column, int id, int group)
            throws Exception {
        IntegrationSupport.execute(mysql, "INSERT INTO " + DATABASE + "." + table + " (id, v) VALUES ("
                + id + ", " + literal(column, group) + ")");
    }

    static void update(Connection mysql, String table, Column column, int id, int group)
            throws Exception {
        IntegrationSupport.execute(mysql, "UPDATE " + DATABASE + "." + table + " SET v = "
                + literal(column, group) + " WHERE id = " + id);
    }

    static String literal(Column column, int group) {
        return group < GROUPS - 1 ? column.literals()[group] : "NULL";
    }

    static String target(String table) {
        return "\"memory\".\"sync\".\"" + table + "\"";
    }

    static String render(Connection duck, String table, Column column, int id) throws Exception {
        String expression = column.render().formatted("\"v\"");
        try (Statement statement = duck.createStatement();
             ResultSet rs = statement.executeQuery("SELECT " + expression + " FROM " + target(table)
                     + " WHERE id = " + id)) {
            if (!rs.next()) {
                return "<row missing>";
            }
            return rs.getString(1);
        }
    }

    static String duckType(Connection duck, String table) throws Exception {
        return IntegrationSupport.queryString(duck, "SELECT data_type FROM information_schema.columns"
                + " WHERE table_schema = 'sync' AND table_name = '" + table + "' AND column_name = 'v'");
    }

    private static String config(List<Column> columns, String prefix, String jobPrefix) {
        StringBuilder jobs = new StringBuilder();
        for (Column column : columns) {
            jobs.append("""
                      - name: %s
                        source: mysql
                        target: duck
                        mode: snapshot+cdc
                        tables:
                          include:
                            - match: "%s.%s"
                    """.formatted(jobPrefix + column.name(), DATABASE, prefix + column.name()));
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
