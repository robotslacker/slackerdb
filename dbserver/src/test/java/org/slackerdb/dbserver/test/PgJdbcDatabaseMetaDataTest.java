package org.slackerdb.dbserver.test;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slackerdb.dbserver.configuration.ServerConfiguration;
import org.slackerdb.dbserver.server.DBInstance;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * 回归：用**原生 PostgreSQL 驱动**（{@code org.postgresql}）连接时的 {@code DatabaseMetaData}。
 *
 * <p>与 {@link JdbcDatabaseMetaDataTest} 的区别：那里测的是自带驱动，查询直接打 DuckDB 的表函数；
 * 这里的查询由 pgjdbc 写死，全部是 {@code pg_catalog} 的多表 JOIN，靠 fake catalog
 * （{@code SlackerCatalog} / {@code PgCatalogViews}）和 {@code SQLReplacer} 才能回答。</p>
 *
 * <p>JOIN 对不上的后果是<b>少行而不是报错</b>（例如 TINYINT 列从 getColumns 里消失），
 * 所以断言都针对具体内容，不只是"能跑通"。</p>
 */
public class PgJdbcDatabaseMetaDataTest {

    private static final String DB = "pgmeta";
    private static DBInstance dbInstance;

    @BeforeAll
    static void startInstance() throws Exception {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
        dbInstance = start(new ServerConfiguration());
        try (Connection conn = connect(dbInstance, "")) {
            createObjects(conn);
        }
    }

    @AfterAll
    static void stopInstance() {
        if (dbInstance != null) {
            dbInstance.stop();
        }
    }

    private static DBInstance start(ServerConfiguration configuration) throws Exception {
        configuration.setPort(0);
        configuration.setData(DB);
        configuration.setLog_level("INFO");
        configuration.setSqlHistory("OFF");
        DBInstance instance = new DBInstance(configuration);
        instance.start();
        return instance;
    }

    private static Connection connect(DBInstance instance, String options) throws SQLException {
        Connection conn = DriverManager.getConnection("jdbc:postgresql://127.0.0.1:"
                + instance.serverConfiguration.getPort() + "/" + DB + options, "main", "");
        assertTrue(conn.getClass().getName().startsWith("org.postgresql."), "本用例必须走原生 PG 驱动");
        return conn;
    }

    private static void createObjects(Connection conn) throws SQLException {
        execute(conn,
                "create schema s2",
                "create table dept(id int primary key, name varchar unique)",
                "create table emp(id int primary key, dept_id int references dept(id),"
                        + " sal decimal(10,2) default 1.5, name varchar(20) not null,"
                        + " g int generated always as (id + 1), check (id > 0))",
                "create table comp(v text, b int, a int, primary key(b, a))",
                "create table comp_ref(x int, y int, foreign key(x, y) references comp(b, a))",
                "create index emp_name_ix on emp(name)",
                "create unique index emp_u2 on emp(dept_id, name)",
                "create index emp_expr_ix on emp((id + dept_id))",
                "create table s2.dept(id int, w varchar)",
                "create table \"Mixed Case\"(\"Col A\" int primary key)",
                "create index mixed_ix on \"Mixed Case\"(\"Col A\")",
                "create type mood as enum ('a', 'b')",
                "create table alltypes(" + ALL_TYPES + ", c_enum mood)",
                "create view v_emp as select id, name from emp",
                "comment on table emp is 'emp table'",
                "comment on column emp.sal is 'salary'",
                "create macro myadd(a, b) as a + b",
                "create macro mytab(n) as table select * from range(n)");
    }

    private static final String ALL_TYPES = "c_bool boolean, c_ti tinyint, c_uti utinyint, c_si smallint,"
            + " c_usi usmallint, c_i int, c_ui uinteger, c_bi bigint, c_ubi ubigint, c_hi hugeint,"
            + " c_f float, c_d double, c_dec decimal(18,4), c_vc varchar, c_blob blob, c_date date,"
            + " c_time time, c_ts timestamp, c_tsns timestamp_ns, c_tz timestamptz, c_uuid uuid, c_json json,"
            + " c_iv interval, c_arr int[], c_decarr decimal(9,3)[], c_nested int[][], c_fixed int[3],"
            + " c_st struct(a int, b varchar), c_map map(varchar, int)";

    private static void execute(Connection conn, String... statements) throws SQLException {
        try (Statement stmt = conn.createStatement()) {
            for (String sql : statements) {
                stmt.execute(sql);
            }
        }
    }

    @FunctionalInterface
    private interface MetaCall {
        ResultSet apply(DatabaseMetaData metaData) throws SQLException;
    }

    private static List<Map<String, String>> rows(Connection conn, MetaCall call) throws SQLException {
        try (ResultSet rs = call.apply(conn.getMetaData())) {
            return rows(rs);
        }
    }

    private static List<Map<String, String>> rows(ResultSet rs) throws SQLException {
        ResultSetMetaData metaData = rs.getMetaData();
        List<Map<String, String>> result = new ArrayList<>();
        while (rs.next()) {
            Map<String, String> row = new LinkedHashMap<>();
            for (int i = 1; i <= metaData.getColumnCount(); i++) {
                row.put(metaData.getColumnLabel(i), rs.getString(i));
            }
            result.add(row);
        }
        return result;
    }

    private static List<Map<String, String>> query(Connection conn, String sql) throws SQLException {
        try (Statement stmt = conn.createStatement(); ResultSet rs = stmt.executeQuery(sql)) {
            return rows(rs);
        }
    }

    /** 每行取指定列，用 {@code |} 连接。 */
    private static List<String> pick(List<Map<String, String>> rows, String... columns) {
        return rows.stream()
                .map(row -> Arrays.stream(columns).map(c -> {
                    assertTrue(row.containsKey(c), "结果里没有列 " + c + "：" + row.keySet());
                    return String.valueOf(row.get(c));
                }).collect(Collectors.joining("|")))
                .toList();
    }

    // ---------------------------------------------------------------- 标量方法

    /** 所有无参的标量方法都不能报错（pgjdbc 自己没实现的除外）。 */
    @ParameterizedTest
    @ValueSource(strings = {"", "?preferQueryMode=simple"})
    void scalarMethodsAnswer(String options) throws Exception {
        List<String> failures = new ArrayList<>();
        try (Connection conn = connect(dbInstance, options)) {
            for (Method method : DatabaseMetaData.class.getMethods()) {
                if (method.getParameterCount() > 0) {
                    continue;
                }
                try {
                    Object value = method.invoke(conn.getMetaData());
                    if (value instanceof ResultSet rs) {
                        rs.close();
                    }
                } catch (InvocationTargetException e) {
                    if (!(e.getCause() instanceof SQLFeatureNotSupportedException)) {
                        failures.add(method.getName() + ": " + e.getCause().getMessage());
                    }
                }
            }
            DatabaseMetaData metaData = conn.getMetaData();
            assertEquals(63, metaData.getMaxTableNameLength());
            assertEquals(32, metaData.getMaxColumnsInIndex());
            assertEquals(Connection.TRANSACTION_READ_COMMITTED, metaData.getDefaultTransactionIsolation());
            List<String> keywords = List.of(metaData.getSQLKeywords().split(","));
            assertTrue(keywords.contains("qualify"), "应包含 DuckDB 特有关键字: " + keywords);
            assertFalse(keywords.contains("select"), "SQL 标准关键字应被排除: " + keywords);
        }
        assertEquals(List.of(), failures);
    }

    // ---------------------------------------------------------------- 库 / schema / 表

    @Test
    void catalogsListInstanceOnce() throws SQLException {
        try (Connection conn = connect(dbInstance, "")) {
            assertEquals(List.of(DB), pick(rows(conn, DatabaseMetaData::getCatalogs), "TABLE_CAT"));
            assertEquals(List.of("main", "s2"), pick(rows(conn, DatabaseMetaData::getSchemas), "TABLE_SCHEM"));
        }
    }

    @Test
    void tablesCarryRemarksAndConstraintIndexes() throws SQLException {
        try (Connection conn = connect(dbInstance, "")) {
            assertEquals(List.of("emp|TABLE|emp table"), pick(
                    rows(conn, m -> m.getTables(null, "main", "emp", null)),
                    "TABLE_NAME", "TABLE_TYPE", "REMARKS"));
            assertEquals(List.of("v_emp"), pick(
                    rows(conn, m -> m.getTables(null, null, "%", new String[]{"VIEW"})), "TABLE_NAME"));
            assertEquals(List.of("dept_id_pkey", "dept_name_key"), pick(
                    rows(conn, m -> m.getTables(null, "main", "dept%", new String[]{"INDEX"})), "TABLE_NAME"));
        }
    }

    // ---------------------------------------------------------------- 列

    @ParameterizedTest
    @ValueSource(strings = {"", "?preferQueryMode=simple"})
    void columnsCarryPrecisionDefaultAndGenerated(String options) throws SQLException {
        try (Connection conn = connect(dbInstance, options)) {
            List<Map<String, String>> columns = rows(conn, m -> m.getColumns(null, "main", "emp", "%"));
            assertEquals(List.of(
                    "id|4|10|0|NO|null|null|NO",
                    "dept_id|4|10|0|YES|null|null|NO",
                    "sal|2|10|2|YES|salary|1.5|NO",
                    "name|12|2147483647|0|NO|null|null|NO",
                    "g|4|10|0|YES|null|CAST((id + 1) AS INTEGER)|YES"),
                    pick(columns, "COLUMN_NAME", "DATA_TYPE", "COLUMN_SIZE", "DECIMAL_DIGITS",
                            "IS_NULLABLE", "REMARKS", "COLUMN_DEF", "IS_GENERATEDCOLUMN"));
        }
    }

    /** 任何类型的列都不能从 getColumns 里消失，且类型必须与查询结果声明的一致。 */
    @Test
    void everyColumnTypeIsListedAndMatchesResultSet() throws SQLException {
        try (Connection conn = connect(dbInstance, "")) {
            List<String> expected = new ArrayList<>();
            try (Statement stmt = conn.createStatement();
                 ResultSet rs = stmt.executeQuery("select * from alltypes")) {
                ResultSetMetaData metaData = rs.getMetaData();
                for (int i = 1; i <= metaData.getColumnCount(); i++) {
                    expected.add(metaData.getColumnName(i) + "|" + metaData.getColumnTypeName(i)
                            + "|" + metaData.getColumnType(i));
                }
            }
            assertEquals(30, expected.size());
            assertEquals(expected, pick(rows(conn, m -> m.getColumns(null, "main", "alltypes", null)),
                    "COLUMN_NAME", "TYPE_NAME", "DATA_TYPE"));
        }
    }

    // ---------------------------------------------------------------- 键与索引

    @ParameterizedTest
    @ValueSource(strings = {"", "?preferQueryMode=simple"})
    void primaryKeys(String options) throws SQLException {
        try (Connection conn = connect(dbInstance, options)) {
            // 键顺序是 (b, a)，与列在表里的位置（v, b, a）不同
            assertEquals(List.of("b|1|comp_b_a_pkey", "a|2|comp_b_a_pkey"), pick(
                    rows(conn, m -> m.getPrimaryKeys(null, "main", "comp")),
                    "COLUMN_NAME", "KEY_SEQ", "PK_NAME"));
            assertEquals(List.of("Col A"), pick(
                    rows(conn, m -> m.getPrimaryKeys(null, "main", "Mixed Case")), "COLUMN_NAME"));
            // 同名表在另一个 schema 里没有主键，不能串
            assertEquals(List.of(), rows(conn, m -> m.getPrimaryKeys(null, "s2", "dept")));
            assertEquals(List.of("id|4"), pick(rows(conn, m -> m.getBestRowIdentifier(
                    null, "main", "emp", DatabaseMetaData.bestRowSession, true)), "COLUMN_NAME", "DATA_TYPE"));
        }
    }

    @Test
    void foreignKeys() throws SQLException {
        String[] columns = {"PKTABLE_NAME", "PKCOLUMN_NAME", "FKTABLE_NAME", "FKCOLUMN_NAME", "KEY_SEQ",
                "PK_NAME", "UPDATE_RULE", "DELETE_RULE"};
        String noAction = "|" + DatabaseMetaData.importedKeyNoAction + "|" + DatabaseMetaData.importedKeyNoAction;
        List<String> single = List.of("dept|id|emp|dept_id|1|dept_id_pkey" + noAction);
        try (Connection conn = connect(dbInstance, "")) {
            assertEquals(single, pick(rows(conn, m -> m.getImportedKeys(null, "main", "emp")), columns));
            assertEquals(single, pick(rows(conn, m -> m.getExportedKeys(null, "main", "dept")), columns));
            assertEquals(single, pick(rows(conn, m -> m.getCrossReference(
                    null, "main", "dept", null, "main", "emp")), columns));
            assertEquals(List.of("comp|b|comp_ref|x|1|comp_b_a_pkey" + noAction,
                    "comp|a|comp_ref|y|2|comp_b_a_pkey" + noAction),
                    pick(rows(conn, m -> m.getImportedKeys(null, "main", "comp_ref")), columns));
        }
    }

    @Test
    void indexes() throws SQLException {
        String[] columns = {"INDEX_NAME", "NON_UNIQUE", "ORDINAL_POSITION", "COLUMN_NAME"};
        try (Connection conn = connect(dbInstance, "")) {
            List<String> all = pick(rows(conn, m -> m.getIndexInfo(null, "main", "emp", false, true)), columns);
            assertEquals(5, all.size(), all.toString());
            assertEquals(List.of("emp_id_pkey|f|1|id", "emp_u2|f|1|dept_id", "emp_u2|f|2|name"), all.subList(0, 3));
            assertTrue(all.get(3).startsWith("emp_expr_ix|t|1|") && all.get(3).contains("dept_id"), all.toString());
            assertEquals("emp_name_ix|t|1|name", all.get(4));
            assertEquals(all.subList(0, 3), pick(
                    rows(conn, m -> m.getIndexInfo(null, "main", "emp", true, true)), columns));
            assertEquals(List.of("Col A", "Col A"), pick(
                    rows(conn, m -> m.getIndexInfo(null, "main", "Mixed Case", false, true)), "COLUMN_NAME"));
        }
    }

    // ---------------------------------------------------------------- 类型 / 函数 / 权限

    @Test
    void typesFunctionsAndPrivileges() throws SQLException {
        try (Connection conn = connect(dbInstance, "")) {
            List<String> types = pick(rows(conn, DatabaseMetaData::getTypeInfo), "TYPE_NAME", "DATA_TYPE");
            assertTrue(types.containsAll(List.of("int4|" + Types.INTEGER, "varchar|" + Types.VARCHAR,
                    "numeric|" + Types.NUMERIC, "_int4|" + Types.ARRAY)), types.toString());
            assertFalse(types.stream().anyMatch(t -> t.startsWith("null")), types.toString());

            List<Map<String, String>> functions = rows(conn, m -> m.getFunctions(null, null, "%"));
            assertEquals(List.of("main|myadd", "main|mytab"), pick(functions, "FUNCTION_SCHEM", "FUNCTION_NAME"));
            assertEquals(String.valueOf(DatabaseMetaData.functionReturnsTable),
                    functions.get(1).get("FUNCTION_TYPE"));
            assertEquals(List.of("a", "b"), pick(rows(conn, m -> m.getFunctionColumns(
                    null, "main", "myadd", "%")), "COLUMN_NAME").stream()
                    .filter(c -> !c.equals("returnValue")).toList());

            assertTrue(pick(rows(conn, m -> m.getTablePrivileges(null, "main", "emp")),
                    "GRANTEE", "PRIVILEGE").contains("system|SELECT"));
        }
    }

    // ---------------------------------------------------------------- 其它客户端的写法

    /** psql {@code \d}、DBeaver 用的函数形态：换了 typmod 编码与 pg_index 之后必须一起正确。 */
    @Test
    void psqlStyleHelperFunctions() throws SQLException {
        try (Connection conn = connect(dbInstance, "")) {
            assertEquals(List.of("id|integer|null", "sal|numeric(10,2)|1.5", "name|character varying|null"), pick(
                    query(conn, "SELECT a.attname, pg_catalog.format_type(a.atttypid, a.atttypmod) AS t,"
                            + " (SELECT pg_catalog.pg_get_expr(d.adbin, d.adrelid, true) FROM pg_catalog.pg_attrdef d"
                            + "  WHERE d.adrelid = a.attrelid AND d.adnum = a.attnum) AS d"
                            + " FROM pg_catalog.pg_attribute a WHERE a.attrelid = 'main.emp'::pg_catalog.regclass"
                            + " AND a.attname IN ('id', 'sal', 'name') ORDER BY a.attnum"),
                    "attname", "t", "d"));
            assertEquals(List.of("integer[]"), pick(query(conn,
                    "SELECT pg_catalog.format_type(1007, NULL) AS t"), "t"));
            // 未限定名（原生 pg_attribute）带的是 DuckDB 编码的 typmod
            assertEquals(List.of("numeric(10,2)"), pick(query(conn,
                    "SELECT format_type(1700, 10002) AS t"), "t"));

            List<String> definitions = pick(query(conn,
                    "SELECT pg_catalog.pg_get_indexdef(i.indexrelid) AS d, pg_catalog.pg_get_indexdef("
                            + "i.indexrelid, 0, true) AS e FROM pg_catalog.pg_index i"
                            + " WHERE i.indrelid = 'main.dept'::pg_catalog.regclass AND i.indisprimary"), "d", "e");
            String definition = "CREATE UNIQUE INDEX \"dept_id_pkey\" ON \"main\".\"dept\" USING art (\"id\")";
            assertEquals(List.of(definition + "|" + definition), definitions);

            assertEquals(List.of("c|CHECK((id > 0))", "f|FOREIGN KEY (dept_id) REFERENCES dept(id)",
                    "p|PRIMARY KEY(id)"), pick(query(conn,
                    "SELECT contype, pg_catalog.pg_get_constraintdef(oid, true) AS d FROM pg_catalog.pg_constraint"
                            + " WHERE conrelid = 'main.emp'::pg_catalog.regclass ORDER BY contype"), "contype", "d"));
        }
    }

    /** 改写不能动字符串字面量，也不能误伤名字更长的对象。 */
    @Test
    void rewriteKeepsLiteralsAndLongerNames() throws SQLException {
        try (Connection conn = connect(dbInstance, "")) {
            assertEquals(List.of("see pg_catalog.pg_class, it's pg_catalog.pg_index"),
                    pick(query(conn, "select 'see pg_catalog.pg_class, it''s pg_catalog.pg_index' as v"), "v"));
            assertEquals(List.of("emp_name_ix"), pick(query(conn,
                    "select indexname from pg_catalog.pg_indexes where indexname = 'emp_name_ix'"), "indexname"));
        }
    }

    /** 元数据查询在手动提交的事务里报错会中止整个事务，业务语句跟着失败。 */
    @Test
    void metadataCallsDoNotAbortTransaction() throws SQLException {
        try (Connection conn = connect(dbInstance, "")) {
            conn.setAutoCommit(false);
            rows(conn, m -> m.getPrimaryKeys(null, "main", "emp"));
            rows(conn, m -> m.getImportedKeys(null, "main", "emp"));
            rows(conn, m -> m.getIndexInfo(null, "main", "emp", false, true));
            assertEquals(List.of("1"), pick(query(conn, "select 1 as v"), "v"));
            conn.rollback();
        }
    }

    // ---------------------------------------------------------------- 其它存储模式

    @Test
    void diskInstance(@TempDir Path dir) throws Exception {
        ServerConfiguration configuration = new ServerConfiguration();
        configuration.setData_dir(dir.toString());
        DBInstance instance = start(configuration);
        try (Connection conn = connect(instance, "")) {
            createObjects(conn);
            assertEquals(List.of(DB), pick(rows(conn, DatabaseMetaData::getCatalogs), "TABLE_CAT"));
            assertEquals(30, rows(conn, m -> m.getColumns(null, "main", "alltypes", null)).size());
            assertEquals(List.of("b", "a"), pick(
                    rows(conn, m -> m.getPrimaryKeys(null, "main", "comp")), "COLUMN_NAME"));
            assertEquals(1, rows(conn, m -> m.getImportedKeys(null, "main", "emp")).size());
        } finally {
            instance.stop();
        }
    }

    /**
     * DuckDB 的 postgres 扩展也读这套 catalog，而且按列的位置取数：
     * 有一列没列出来，后面各列的值就会错位（u 不可见时，h 读到的是 u 的 2）。
     */
    @Test
    void duckdbPostgresExtensionReadsColumnsInPlace() throws SQLException {
        assumeTrue(extensionInstalled("postgres_scanner"),
                "the postgres extension is not installed in DuckDB's extension directory");
        try (Connection conn = connect(dbInstance, "")) {
            execute(conn, "create table s2.ext(id int, u uinteger, t utinyint, h hugeint, m main.mood, v varchar)",
                    "insert into s2.ext values (1, 2, 3, 4, 'a', 'tail')");
        }
        try (Connection duck = DriverManager.getConnection("jdbc:duckdb:")) {
            execute(duck, "load postgres_scanner", "attach 'host=127.0.0.1 port="
                    + dbInstance.serverConfiguration.getPort() + " dbname=" + DB + " user=main' as pg (type postgres)");
            assertEquals(List.of("1|2|3|4.0|a|tail"),
                    pick(query(duck, "select * from pg.s2.ext"), "id", "u", "t", "h", "m", "v"));
        }
    }

    private static boolean extensionInstalled(String name) throws SQLException {
        try (Connection conn = DriverManager.getConnection("jdbc:duckdb:");
             Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery(
                     "SELECT installed FROM duckdb_extensions() WHERE extension_name = '" + name + "'")) {
            return rs.next() && rs.getBoolean(1);
        }
    }

    /** DuckLake 没有主键/外键/索引：这些方法返回空结果，而不是报错；列信息照常完整。 */
    @Test
    void ducklakeInstance(@TempDir Path dir) throws Exception {
        assumeTrue(extensionInstalled("ducklake"), "the ducklake extension is not installed in DuckDB's extension directory");
        ServerConfiguration configuration = new ServerConfiguration();
        configuration.setData_dir(":ducklake:");
        configuration.setDucklakeMeta(dir.resolve("meta.ducklake").toString());
        configuration.setDucklakePath(dir.resolve("data") + "/");
        DBInstance instance = start(configuration);
        try (Connection conn = connect(instance, "")) {
            execute(conn, "create table t(id int not null, sal decimal(10,2), n tinyint, arr int[])",
                    "comment on table t is 'lake table'");
            assertEquals(List.of("t|lake table"), pick(
                    rows(conn, m -> m.getTables(null, "main", "t", null)), "TABLE_NAME", "REMARKS"));
            assertEquals(List.of("id|int4|10|0", "sal|numeric|10|2", "n|int2|5|0", "arr|_int4|10|0"), pick(
                    rows(conn, m -> m.getColumns(null, "main", "t", "%")),
                    "COLUMN_NAME", "TYPE_NAME", "COLUMN_SIZE", "DECIMAL_DIGITS"));
            assertEquals(List.of(), rows(conn, m -> m.getPrimaryKeys(null, "main", "t")));
            assertEquals(List.of(), rows(conn, m -> m.getImportedKeys(null, "main", "t")));
            assertEquals(List.of(), rows(conn, m -> m.getIndexInfo(null, "main", "t", false, true)));
        } finally {
            instance.stop();
        }
    }
}
