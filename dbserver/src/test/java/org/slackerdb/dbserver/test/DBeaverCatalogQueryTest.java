package org.slackerdb.dbserver.test;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slackerdb.dbserver.configuration.ServerConfiguration;
import org.slackerdb.dbserver.server.DBInstance;
import org.slackerdb.dbserver.server.PgEmptyRelations;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 回归：DBeaver 浏览对象时发出的系统表查询（{@code dbeaver-catalog-queries.sql}，原文收录）。
 *
 * <p>一条查询报错，DBeaver 对应的面板就打不开。这里保证每一条都能执行、每个值都能取出；
 * SlackerDB 有的对象再核对内容。只覆盖查询本身，不覆盖 DBeaver 界面如何使用结果。</p>
 */
public class DBeaverCatalogQueryTest {

    private static final String DB = "dbvmeta";
    private static final Pattern INLINE_OID = Pattern.compile("\\{(oid:\\w+)}");

    private record Query(String name, String sql, List<String> arguments) {
    }

    private static DBInstance dbInstance;
    private static Map<String, Query> queries;

    @BeforeAll
    static void startInstance() throws Exception {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
        queries = load();
        ServerConfiguration configuration = new ServerConfiguration();
        configuration.setPort(0);
        configuration.setData(DB);
        configuration.setLog_level("INFO");
        configuration.setSqlHistory("OFF");
        dbInstance = new DBInstance(configuration);
        dbInstance.start();
        try (Connection conn = connect(""); Statement stmt = conn.createStatement()) {
            for (String sql : List.of(
                    "create table dept(id int primary key, name varchar unique)",
                    "create table emp(id int primary key, dept_id int references dept(id),"
                            + " sal decimal(10,2) default 1.5, name varchar not null, check (id > 0))",
                    "create unique index emp_u2 on emp(dept_id, name)",
                    "create view v_emp as select id, name from emp",
                    "create type mood as enum ('a', 'b')",
                    "create sequence sq1",
                    "create macro myadd(a, b) as a + b",
                    "comment on table emp is 'emp table'")) {
                stmt.execute(sql);
            }
        }
    }

    @AfterAll
    static void stopInstance() {
        if (dbInstance != null) {
            dbInstance.stop();
        }
    }

    private static Connection connect(String options) throws SQLException {
        return DriverManager.getConnection("jdbc:postgresql://127.0.0.1:"
                + dbInstance.serverConfiguration.getPort() + "/" + DB + options, "main", "");
    }

    private static Map<String, Query> load() throws Exception {
        Map<String, Query> result = new LinkedHashMap<>();
        try (InputStream in = DBeaverCatalogQueryTest.class.getResourceAsStream("/dbeaver-catalog-queries.sql")) {
            assertTrue(in != null, "缺少 dbeaver-catalog-queries.sql");
            // Windows 上 git 可能把文件检出成 CRLF
            String text = new String(in.readAllBytes(), StandardCharsets.UTF_8).replace("\r\n", "\n");
            // 第一段是文件说明
            String[] blocks = text.split("\n\n");
            for (int i = 1; i < blocks.length; i++) {
                String block = blocks[i].strip();
                int newline = block.indexOf('\n');
                String[] header = block.substring(3, newline).split(" \\| ");
                String sql = block.substring(newline + 1, block.length() - 1);
                Query query = new Query(header[0], sql, List.of(header).subList(1, header.length));
                assertTrue(result.put(query.name(), query) == null, "查询重名：" + query.name());
            }
        }
        // 解析不出查询时 everyQueryRuns 会空跑通过，所以在这里就要失败
        assertTrue(result.size() > 50, "只解析出 " + result.size() + " 条查询");
        return result;
    }

    /** {@code oid:emp} 这类参数对应的 oid，按 DBeaver 自己取 oid 的途径（系统表）解析。 */
    private static long oid(Connection conn, String object) throws SQLException {
        String sql = switch (object) {
            case "schema" -> "select oid from pg_catalog.pg_namespace where nspname = 'main'";
            case "myadd" -> "select oid from pg_catalog.pg_proc where proname = 'myadd'";
            case "emp_pk" -> "select oid from pg_catalog.pg_constraint where contype = 'p' and conrelid = "
                    + oid(conn, "emp");
            default -> "select oid from pg_catalog.pg_class where relname = '" + object + "'";
        };
        try (Statement stmt = conn.createStatement(); ResultSet rs = stmt.executeQuery(sql)) {
            assertTrue(rs.next(), "没有找到对象 " + object);
            return rs.getLong(1);
        }
    }

    private static List<Map<String, String>> run(Connection conn, String name) throws SQLException {
        Query query = queries.get(name);
        assertTrue(query != null, "没有这条查询：" + name);
        String sql = query.sql();
        Matcher inline = INLINE_OID.matcher(sql);
        while (inline.find()) {
            sql = sql.replace(inline.group(), String.valueOf(oid(conn, inline.group(1).substring(4))));
        }
        try (PreparedStatement stmt = conn.prepareStatement(sql)) {
            for (int i = 0; i < query.arguments().size(); i++) {
                String argument = query.arguments().get(i);
                if (argument.startsWith("oid:")) {
                    stmt.setLong(i + 1, oid(conn, argument.substring(4)));
                } else if (argument.startsWith("int:")) {
                    stmt.setLong(i + 1, Long.parseLong(argument.substring(4)));
                } else {
                    stmt.setString(i + 1, switch (argument) {
                        case "database" -> DB;
                        case "schema" -> "main";
                        default -> argument;
                    });
                }
            }
            List<Map<String, String>> rows = new ArrayList<>();
            try (ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) {
                    Map<String, String> row = new LinkedHashMap<>();
                    for (int i = 1; i <= rs.getMetaData().getColumnCount(); i++) {
                        row.put(rs.getMetaData().getColumnLabel(i), rs.getString(i));
                    }
                    rows.add(row);
                }
            }
            return rows;
        }
    }

    private static List<String> column(Connection conn, String query, String column) throws SQLException {
        return run(conn, query).stream().map(row -> {
            assertTrue(row.containsKey(column), query + " 的结果里没有列 " + column + "：" + row.keySet());
            return row.get(column);
        }).toList();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "?preferQueryMode=simple"})
    void everyQueryRuns(String options) throws Exception {
        List<String> failures = new ArrayList<>();
        try (Connection conn = connect(options)) {
            for (String name : queries.keySet()) {
                try {
                    run(conn, name);
                } catch (SQLException e) {
                    failures.add(name + " => " + e.getMessage().replaceAll("\\s+", " "));
                }
            }
        }
        assertEquals(List.of(), failures);
    }

    /** SlackerDB 有的对象必须查得到：查询不报错但少行，面板同样是空的。 */
    @Test
    void existingObjectsAreReturned() throws Exception {
        try (Connection conn = connect("")) {
            assertEquals(List.of(DB), column(conn, "databases", "datname"));
            assertEquals(List.of("main"), column(conn, "schemas", "nspname"));
            assertEquals(List.of("dept", "emp", "sq1", "v_emp"),
                    column(conn, "tables", "relname").stream().sorted().toList());
            assertEquals(List.of("id", "dept_id", "sal", "name"), column(conn, "columns", "attname"));
            assertEquals(List.of("p", "f", "c"), column(conn, "constraints", "contype").stream()
                    .sorted((a, b) -> "pfc".indexOf(a) - "pfc".indexOf(b)).toList());
            assertEquals(List.of("emp_id_pkey", "emp_u2"), column(conn, "indexes", "relname"));
            assertEquals(List.of("myadd"), column(conn, "procedures", "proname"));
            assertEquals(List.of("a + b"), column(conn, "procedure source", "prosrc").stream()
                    .map(source -> source.replaceAll("[()]", "")).toList());
            assertEquals(List.of("sql"), column(conn, "languages", "lanname"));
            assertEquals(List.of("system"), column(conn, "roles", "rolname"));
            assertEquals(List.of("pg_default"), column(conn, "tablespaces", "spcname"));
            assertEquals(List.of("sq1"), column(conn, "sequence", "sequencename"));
            assertEquals(List.of("emp table"), column(conn, "table description", "description"));
        }
    }

    /** DBeaver 把 pg_get_functiondef 的结果直接当 DDL 显示，它必须能重新执行。 */
    @Test
    void procedureDdlCanBeExecuted() throws Exception {
        try (Connection conn = connect(""); Statement stmt = conn.createStatement()) {
            String ddl = run(conn, "procedure DDL").getFirst().values().iterator().next();
            stmt.execute(ddl.replace("\"myadd\"", "\"myadd_copy\""));
            try (ResultSet rs = stmt.executeQuery("select myadd_copy(1, 2)")) {
                assertTrue(rs.next());
                assertEquals(3, rs.getInt(1));
            }
            stmt.execute("drop macro myadd_copy");
        }
    }

    /**
     * DBeaver 显示视图时拼 {@code CREATE OR REPLACE VIEW x AS <pg_get_viewdef>}，
     * 所以返回值只能是查询体；视图自带列名列表时列名不能丢。
     */
    @ParameterizedTest
    @ValueSource(strings = {
            "create view vw as select id, name from emp",
            "create view vw(x, \"b )\") as select id, name from emp",
            "create view \"v AS (x\"(a) as select ' AS ' || name as \"q)\" from emp",
            "create view \"q\"\"uote\" as with t as (select 1 as a) select a from t",
            "create temp view vw as select 1 as a;",
            "create view if not exists vw as\nselect 1 as a,\n 'x\ny' as b"})
    void viewDefinitionIsTheQueryBody(String ddl) throws Exception {
        try (Connection conn = connect(""); Statement stmt = conn.createStatement()) {
            stmt.execute(ddl);
            String name;
            long viewOid;
            try (ResultSet rs = stmt.executeQuery("select view_name, view_oid from duckdb_views()"
                    + " where not internal and view_name <> 'v_emp' and schema_name = 'main'")) {
                assertTrue(rs.next());
                name = '"' + rs.getString(1).replace("\"", "\"\"") + '"';
                viewOid = rs.getLong(2);
            }
            try {
                for (String call : List.of("pg_get_viewdef(" + viewOid + ", true)",
                        "pg_get_viewdef(" + viewOid + ")", "pg_catalog.pg_get_viewdef(" + viewOid + ", true)")) {
                    String body;
                    try (ResultSet rs = stmt.executeQuery("select " + call)) {
                        assertTrue(rs.next());
                        body = rs.getString(1);
                    }
                    assertTrue(body.startsWith("SELECT") || body.startsWith("WITH"), body);
                    stmt.execute("create or replace view vw_copy as " + body);
                    assertEquals(columnNames(stmt, name), columnNames(stmt, "vw_copy"), body);
                }
            } finally {
                stmt.execute("drop view if exists vw_copy");
                stmt.execute("drop view " + name);
            }
        }
    }

    private static List<String> columnNames(Statement stmt, String relation) throws SQLException {
        List<String> names = new ArrayList<>();
        try (ResultSet rs = stmt.executeQuery("select * from " + relation)) {
            for (int i = 1; i <= rs.getMetaData().getColumnCount(); i++) {
                names.add(rs.getMetaData().getColumnLabel(i));
            }
        }
        return names;
    }

    /** 空关系带不带 pg_catalog 前缀都能查；同名的字符串、列名、别名和其它 schema 的表不受影响。 */
    @Test
    void onlyCatalogReferencesAreRedirected() throws Exception {
        try (Connection conn = connect(""); Statement stmt = conn.createStatement()) {
            for (String relation : PgEmptyRelations.PG_CATALOG.keySet()) {
                for (String reference : List.of("pg_catalog." + relation, "\"pg_catalog\"." + relation, relation)) {
                    try (ResultSet rs = stmt.executeQuery("select * from " + reference)) {
                        assertTrue(!rs.next(), reference);
                    }
                }
            }
            stmt.execute("create schema other");
            stmt.execute("create table other.pg_locks(pg_trigger int)");
            stmt.execute("insert into other.pg_locks values (7)");
            try (ResultSet rs = stmt.executeQuery("select pg_trigger, 'from pg_locks' as s,"
                    + " 'pg_catalog.pg_locks' as t from other.pg_locks pg_policies")) {
                assertTrue(rs.next());
                assertEquals(7, rs.getInt(1));
                assertEquals("from pg_locks", rs.getString(2));
                assertEquals("pg_catalog.pg_locks", rs.getString(3));
            }
            stmt.execute("drop schema other cascade");
        }
    }

    @Test
    void quoteIdentQuotesOnlyWhenNeeded() throws Exception {
        try (Connection conn = connect(""); Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("select quote_ident('emp'), quote_ident('A b'),"
                     + " quote_ident('a\"b'), quote_ident('select')")) {
            assertTrue(rs.next());
            assertEquals("emp", rs.getString(1));
            assertEquals("\"A b\"", rs.getString(2));
            assertEquals("\"a\"\"b\"", rs.getString(3));
            assertEquals("\"select\"", rs.getString(4));
        }
    }
}
