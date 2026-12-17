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

import static org.junit.jupiter.api.Assertions.fail;

/**
 * PostgreSQL 全类型对比：同一组源值分别经过三条路径写进目标，逐列与预期值比较。
 *
 * <ul>
 *   <li>快照：id 1..4，作业启动前插入；</li>
 *   <li>增量 INSERT：id 101..104，作业进入 STREAMING 后插入；</li>
 *   <li>增量 UPDATE：id 201..204，快照时是别的值，STREAMING 后 UPDATE 成同一组值。</li>
 * </ul>
 *
 * <p>第 4 组值全部为 NULL。预期值按目标 DuckDB 的文本形式书写（BLOB 用 {@code hex()}），依据是 README 7.1 的类型映射；
 * TIMESTAMPTZ 列的预期是 UTC 墙钟时间（插入会话时区固定为 {@code Asia/Shanghai}，时区处理有误就会暴露）。</p>
 *
 * <p>测试结束前把完整矩阵写到 {@code target/dbsyncer-pg-type-matrix-<时区>.md}，有任何不一致就失败，
 * 并在消息里列出全部差异。</p>
 */
@Tag("integration")
class PostgresTypeMatrixIntegrationTest {

    static final String INSERT_TIME_ZONE = "Asia/Shanghai";
    static final int GROUPS = 4;

    /** 一列：PG 类型、三组非空字面值、三组预期文本；第 4 组恒为 NULL。 */
    record Column(String name, String pgType, String render, String[] literals, String[] expected) {
    }

    private static Column col(String name, String pgType, String[] literals, String[] expected) {
        return new Column(name, pgType, "CAST(%s AS VARCHAR)", literals, expected);
    }

    /** TIMESTAMP WITH TIME ZONE：按 UTC 渲染存下的时刻，与 DuckDB 会话时区无关。 */
    private static Column instant(String name, String pgType, String[] literals, String[] expectedUtc) {
        return new Column(name, pgType, "CAST((%s AT TIME ZONE 'UTC') AS VARCHAR)", literals, expectedUtc);
    }

    private static Column blob(String name, String pgType, String[] literals, String[] expectedHex) {
        return new Column(name, pgType, "hex(%s)", literals, expectedHex);
    }

    private static String[] v(String... values) {
        return values;
    }

    static List<Column> columns() {
        List<Column> c = new ArrayList<>();
        // ---- 布尔 / 整数
        c.add(col("c_bool", "BOOLEAN", v("TRUE", "FALSE", "'yes'"), v("true", "false", "true")));
        c.add(col("c_smallint", "SMALLINT", v("1", "-32768", "32767"), v("1", "-32768", "32767")));
        c.add(col("c_integer", "INTEGER", v("1", "-2147483648", "2147483647"), v("1", "-2147483648", "2147483647")));
        c.add(col("c_bigint", "BIGINT", v("1", "-9223372036854775808", "9223372036854775807"),
                v("1", "-9223372036854775808", "9223372036854775807")));
        c.add(col("c_oid", "OID", v("1", "0", "4294967295"), v("1", "0", "4294967295")));
        c.add(col("c_domain", "it_posint", v("1", "42", "2147483647"), v("1", "42", "2147483647")));
        // ---- 定点 / 浮点
        c.add(col("c_numeric", "NUMERIC(10,2)", v("123.45", "-99999999.99", "0.01"),
                v("123.45", "-99999999.99", "0.01")));
        c.add(col("c_numeric_free", "NUMERIC", v("42", "-0.000000001", "12345678901234567890.123456789"),
                v("42.000000000", "-0.000000001", "12345678901234567890.123456789")));
        c.add(col("c_numeric_wide", "NUMERIC(50,10)", v("1.5", "-1", "1234567890123456789012345678.0123456789"),
                v("1.5000000000", "-1.0000000000", "1234567890123456789012345678.0123456789")));
        c.add(col("c_real", "REAL", v("1.5", "-0.25", "'NaN'"), v("1.5", "-0.25", "nan")));
        c.add(col("c_double", "DOUBLE PRECISION", v("3.141592653589793", "'-Infinity'", "1e-300"),
                v("3.141592653589793", "-inf", "1e-300")));
        c.add(col("c_money", "MONEY", v("1234.56", "-1", "0.01"), v("1234.56", "-1.00", "0.01")));
        // ---- 字符
        c.add(col("c_char", "CHAR(10)", v("'abc'", "''", "'0123456789'"), v("abc       ", "          ", "0123456789")));
        c.add(col("c_varchar", "VARCHAR(64)", v("'hello'", "'中文😀'", "'it''s \"quoted\"'"),
                v("hello", "中文😀", "it's \"quoted\"")));
        c.add(col("c_text", "TEXT", v("'text value'", "''", "repeat('x', 3000)"), v("text value", "", "x".repeat(3000))));
        c.add(col("c_name", "NAME", v("'pg_name'", "'中文'", "'a b'"), v("pg_name", "中文", "a b")));
        c.add(col("c_enum", "it_mood", v("'happy'", "'sad'", "'it''s'"), v("happy", "sad", "it's")));
        // ---- 二进制 / 位串
        c.add(blob("c_bytea", "BYTEA", v("'\\xDEADBEEF'", "'\\x'", "'\\x00'"), v("DEADBEEF", "", "00")));
        c.add(col("c_bit1", "BIT(1)", v("B'1'", "B'0'", "B'1'"), v("true", "false", "true")));
        c.add(col("c_bit10", "BIT(10)", v("B'1010010101'", "B'0000000000'", "B'1111111111'"),
                v("1010010101", "0000000000", "1111111111")));
        c.add(col("c_varbit", "VARBIT(16)", v("B'101'", "B''", "B'1111000011110000'"),
                v("101", "", "1111000011110000")));
        // ---- 日期时间
        c.add(col("c_date", "DATE", v("'2024-06-01'", "'0001-01-01'", "'9999-12-31'"),
                v("2024-06-01", "0001-01-01", "9999-12-31")));
        c.add(col("c_date_special", "DATE", v("'0044-03-15 BC'", "'infinity'", "'-infinity'"),
                v("0044-03-15 (BC)", "infinity", "-infinity")));
        c.add(col("c_time", "TIME", v("'12:34:56'", "'00:00:00'", "'24:00:00'"), v("12:34:56", "00:00:00", "24:00:00")));
        c.add(col("c_time3", "TIME(3)", v("'12:34:56.789'", "'00:00:00.001'", "'23:59:59.999'"),
                v("12:34:56.789", "00:00:00.001", "23:59:59.999")));
        c.add(col("c_timetz", "TIMETZ", v("'12:34:56+08'", "'00:00:00-03:30'", "'23:59:59.5+00'"),
                v("12:34:56+08", "00:00:00-03:30", "23:59:59.5+00")));
        c.add(col("c_timestamp", "TIMESTAMP", v("'2024-06-01 12:34:56.123456'", "'0001-01-01 00:00:00'",
                        "'2024-12-31 23:59:59.999999'"),
                v("2024-06-01 12:34:56.123456", "0001-01-01 00:00:00", "2024-12-31 23:59:59.999999")));
        c.add(col("c_timestamp_special", "TIMESTAMP", v("'infinity'", "'-infinity'", "'1500-01-01 00:00:00 BC'"),
                v("infinity", "-infinity", "1500-01-01 (BC) 00:00:00")));
        // 会话时区 Asia/Shanghai（+08）：UTC 墙钟 = 字面值 - 8h；带偏移的字面值按偏移换算
        c.add(instant("c_timestamptz", "TIMESTAMPTZ", v("'2024-06-01 12:34:56'", "'1970-01-01 08:00:00'",
                        "'2024-06-01 12:34:56.123456-05'"),
                v("2024-06-01 04:34:56", "1970-01-01 00:00:00", "2024-06-01 17:34:56.123456")));
        c.add(instant("c_timestamptz_special", "TIMESTAMPTZ", v("'infinity'", "'-infinity'", "'1900-01-01 00:00:00+00'"),
                v("infinity", "-infinity", "1900-01-01 00:00:00")));
        c.add(col("c_interval", "INTERVAL", v("'1 year 2 months 3 days 04:05:06.789'", "'-1 day'", "'0'"),
                v("1 year 2 mons 3 days 04:05:06.789", "-1 days", "00:00:00")));
        // ---- 其他
        c.add(col("c_uuid", "UUID", v("'a0eebc99-9c0b-4ef8-bb6d-6bb9bd380a11'", "'00000000-0000-0000-0000-000000000000'",
                        "'FFFFFFFF-FFFF-FFFF-FFFF-FFFFFFFFFFFF'"),
                v("a0eebc99-9c0b-4ef8-bb6d-6bb9bd380a11", "00000000-0000-0000-0000-000000000000",
                        "ffffffff-ffff-ffff-ffff-ffffffffffff")));
        c.add(col("c_json", "JSON", v("'{\"a\": 1, \"b\": [1, 2], \"s\": \"中\"}'", "'[]'", "'null'"),
                v("{\"a\": 1, \"b\": [1, 2], \"s\": \"中\"}", "[]", "null")));
        c.add(col("c_jsonb", "JSONB", v("'{\"b\": [1,2],   \"a\": 1}'", "'[]'", "'\"s\"'"),
                v("{\"a\": 1, \"b\": [1, 2]}", "[]", "\"s\"")));
        c.add(col("c_inet", "INET", v("'192.168.0.1'", "'::1'", "'10.0.0.0/8'"), v("192.168.0.1", "::1", "10.0.0.0/8")));
        c.add(col("c_cidr", "CIDR", v("'10.0.0.0/8'", "'192.168.1.0/24'", "'::/0'"),
                v("10.0.0.0/8", "192.168.1.0/24", "::/0")));
        c.add(col("c_macaddr", "MACADDR", v("'08:00:2b:01:02:03'", "'00:00:00:00:00:00'", "'FF-FF-FF-FF-FF-FF'"),
                v("08:00:2b:01:02:03", "00:00:00:00:00:00", "ff:ff:ff:ff:ff:ff")));
        c.add(col("c_xml", "XML", v("'<a>1</a>'", "'<b/>'", "'text'"), v("<a>1</a>", "<b/>", "text")));
        c.add(col("c_int_array", "INTEGER[]", v("'{1,2,3}'", "'{}'", "'{NULL,-1}'"), v("{1,2,3}", "{}", "{NULL,-1}")));
        c.add(col("c_text_array", "TEXT[]", v("'{\"a b\",c}'", "'{}'", "'{中文}'"), v("{\"a b\",c}", "{}", "{中文}")));
        c.add(col("c_range", "INT4RANGE", v("'[1,10)'", "'empty'", "'(,5]'"), v("[1,10)", "empty", "(,6)")));
        c.add(col("c_point", "POINT", v("'(1,2)'", "'(0,0)'", "'(-1.5,2.5)'"), v("(1,2)", "(0,0)", "(-1.5,2.5)")));
        c.add(col("c_composite", "it_pair", v("ROW(1, 'x y')", "ROW(NULL, '')", "ROW(-1, 'z')"),
                v("(1,\"x y\")", "(,\"\")", "(-1,z)")));
        c.add(col("c_tsvector", "TSVECTOR", v("'a fat cat'", "''", "'x'"), v("'a' 'cat' 'fat'", "", "'x'")));
        return c;
    }

    @Test
    void snapshotInsertAndUpdatePathsProduceTheSameValues() throws Exception {
        List<Column> columns = columns();
        String suffix = IntegrationSupport.suffix();
        String schema = "it_ty_" + suffix;
        String jobPrefix = "itpgty" + suffix + "_";

        Connection pg = PgIt.connect();
        IntegrationSupport fixture = null;
        try {
            IntegrationSupport.execute(pg, "SET TIME ZONE '" + INSERT_TIME_ZONE + "'");
            IntegrationSupport.execute(pg, "CREATE SCHEMA " + schema);
            // 用户类型都建在测试 schema 里，随 schema 一起删除
            IntegrationSupport.execute(pg, "CREATE DOMAIN " + schema + ".it_posint AS INTEGER CHECK (VALUE > 0)");
            IntegrationSupport.execute(pg, "CREATE TYPE " + schema + ".it_mood AS ENUM ('happy', 'sad', 'it''s')");
            IntegrationSupport.execute(pg, "CREATE TYPE " + schema + ".it_pair AS (a INTEGER, b TEXT)");
            // 每列一张表、一个作业：某一列让作业失败时，不影响其它列的结论。
            for (Column column : columns) {
                String type = column.pgType().startsWith("it_") ? schema + "." + column.pgType() : column.pgType();
                IntegrationSupport.execute(pg, "CREATE TABLE " + schema + "." + column.name()
                        + " (id INTEGER PRIMARY KEY, v " + type + ")");
                for (int g = 0; g < GROUPS; g++) {
                    insert(pg, schema, column, 1 + g, g);
                }
                // UPDATE 路径的初始值：1..3 组先放 NULL，NULL 组先放第 1 组的值。
                for (int g = 0; g < GROUPS; g++) {
                    insert(pg, schema, column, 201 + g, g == GROUPS - 1 ? 0 : GROUPS - 1);
                }
            }

            fixture = IntegrationSupport.start(config(columns, schema, jobPrefix));
            IntegrationSupport started = fixture;
            List<String> mismatches = new ArrayList<>();
            StringBuilder report = new StringBuilder();
            report.append("# PostgreSQL type matrix\n\n")
                    .append("JVM time zone: ").append(TimeZone.getDefault().getID())
                    .append("; insert session TimeZone: ").append(INSERT_TIME_ZONE)
                    .append("; server: ").append(IntegrationSupport.queryString(pg, "SELECT version()"))
                    .append("\n\n")
                    .append("| column | PostgreSQL | DuckDB | group | expected | snapshot | cdc insert | cdc update |\n")
                    .append("|---|---|---|---|---|---|---|---|\n");
            for (Column column : columns) {
                String jobName = jobPrefix + column.name();
                String jobError = runJob(started, pg, schema, jobName, column);
                PgIt.dropReplication(pg, jobName);
                if (jobError != null) {
                    String text = abbreviate(jobError.replace("\n", " "), 160).replace("|", "\\|");
                    report.append("| ").append(column.name()).append(" | ").append(column.pgType())
                            .append(" | - | - | - | **job failed: ").append(text).append("** ✗ | | |\n");
                    mismatches.add(column.name() + " (" + column.pgType() + "): job failed: " + jobError);
                    continue;
                }
                String duckType = duckType(started.duckDb(), column.name());
                for (int g = 0; g < GROUPS; g++) {
                    String expected = g < GROUPS - 1 ? column.expected()[g] : null;
                    String snapshot = render(started.duckDb(), column, 1 + g);
                    String inserted = render(started.duckDb(), column, 101 + g);
                    String updated = render(started.duckDb(), column, 201 + g);
                    report.append("| ").append(column.name()).append(" | ").append(column.pgType())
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
            Path out = Path.of("target", "dbsyncer-pg-type-matrix-"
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
                    PgIt.dropReplication(pg, jobPrefix + column.name());
                }
                IntegrationSupport.execute(pg, "DROP SCHEMA IF EXISTS " + schema + " CASCADE");
            } finally {
                pg.close();
            }
        }
    }

    /** 跑一列的作业：快照 → 增量 INSERT/UPDATE → 哨兵行落地 → 停作业。返回 null 表示作业正常。 */
    private static String runJob(IntegrationSupport fixture, Connection pg, String schema, String jobName,
                                 Column column) throws Exception {
        try {
            fixture.startJob(jobName, true);
            fixture.awaitState(jobName, "STREAMING", 60_000);
            for (int g = 0; g < GROUPS; g++) {
                insert(pg, schema, column, 101 + g, g);
            }
            for (int g = 0; g < GROUPS; g++) {
                update(pg, schema, column, 201 + g, g);
            }
            IntegrationSupport.execute(pg, "INSERT INTO " + schema + "." + column.name() + " (id) VALUES (999)");
            fixture.await(column.name() + " cdc sentinel", 30_000, () -> {
                String state = fixture.module().jobManager().require(jobName).state().name();
                if ("FAILED".equals(state) || "PAUSED".equals(state)) {
                    throw new AssertionError("job " + state + ": "
                            + fixture.module().jobManager().require(jobName).lastError());
                }
                return IntegrationSupport.queryInt(fixture.duckDb(),
                        "SELECT count(*) FROM " + target(column.name()) + " WHERE id = 999") == 1;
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
            mismatches.add(column.name() + " (" + column.pgType() + ") group " + (group + 1) + " " + path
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

    static void insert(Connection pg, String schema, Column column, int id, int group) throws Exception {
        IntegrationSupport.execute(pg, "INSERT INTO " + schema + "." + column.name() + " (id, v) VALUES ("
                + id + ", " + literal(column, group) + ")");
    }

    static void update(Connection pg, String schema, Column column, int id, int group) throws Exception {
        IntegrationSupport.execute(pg, "UPDATE " + schema + "." + column.name() + " SET v = "
                + literal(column, group) + " WHERE id = " + id);
    }

    static String literal(Column column, int group) {
        return group < GROUPS - 1 ? column.literals()[group] : "NULL";
    }

    static String target(String table) {
        return "\"memory\".\"sync\".\"" + table + "\"";
    }

    static String render(Connection duck, Column column, int id) throws Exception {
        String expression = column.render().formatted("\"v\"");
        try (Statement statement = duck.createStatement();
             ResultSet rs = statement.executeQuery("SELECT " + expression + " FROM " + target(column.name())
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

    private static String config(List<Column> columns, String schema, String jobPrefix) {
        StringBuilder jobs = new StringBuilder();
        for (Column column : columns) {
            jobs.append("""
                      - name: %s
                        source: pg
                        target: duck
                        mode: snapshot+cdc
                        tables:
                          include:
                            - match: "%s.%s"
                    """.formatted(jobPrefix + column.name(), schema, column.name()));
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
                  pg:
                    type: postgres
                    url: "%s"
                    username: %s
                    password: "%s"
                targets:
                  duck:
                    schema: sync
                jobs:
                """.formatted(PgIt.URL, PgIt.USER, PgIt.PASSWORD) + jobs;
    }
}
