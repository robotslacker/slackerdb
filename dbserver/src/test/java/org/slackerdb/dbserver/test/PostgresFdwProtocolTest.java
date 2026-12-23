package org.slackerdb.dbserver.test;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.slackerdb.dbserver.configuration.ServerConfiguration;
import org.slackerdb.dbserver.server.DBInstance;

import java.sql.Connection;
import java.sql.Date;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 用真实 PostgreSQL 18 的 postgres_fdw 测出来的问题。语句形状取自 fdw 实际发出的远端 SQL。 */
class PostgresFdwProtocolTest {

    private static DBInstance instance;

    @BeforeAll
    static void start() throws Exception {
        ServerConfiguration cfg = new ServerConfiguration();
        cfg.setPort(0);
        cfg.setData("fdwproto");
        cfg.setLog_level("WARN");
        instance = new DBInstance(cfg);
        instance.start();
        try (Connection connection = connect(""); Statement statement = connection.createStatement()) {
            statement.execute("create table t(id integer, name varchar, b blob, ia integer[], va varchar[], bb blob[])");
            statement.execute("insert into t(id, name) select i, 'c' || i from range(0, 1000) x(i)");
        }
    }

    @AfterAll
    static void stop() {
        instance.stop();
    }

    private static Connection connect(String options) throws SQLException {
        return DriverManager.getConnection("jdbc:postgresql://127.0.0.1:" + instance.serverConfiguration.getPort()
                + "/fdwproto?" + options, "", "");
    }

    private static String one(Connection connection, String sql) throws SQLException {
        try (Statement statement = connection.createStatement(); ResultSet rs = statement.executeQuery(sql)) {
            assertTrue(rs.next());
            return rs.getString(1);
        }
    }

    /** simple 模式：结果一律是文本，与 fdw、psql 走的路径相同。 */
    @Test
    void textResultsKeepMicrosecondsAndInfinity() throws Exception {
        try (Connection connection = connect("preferQueryMode=simple")) {
            String[][] cases = {
                    {"timestamp '2026-12-23 01:02:03.123456'", "2026-12-23 01:02:03.123456"},
                    {"timestamp '2026-12-23 01:02:03.12'", "2026-12-23 01:02:03.120"},
                    {"timestamp '2026-12-23 01:02:03'", "2026-12-23 01:02:03.000"},
                    {"timestamp 'infinity'", "infinity"}, {"timestamp '-infinity'", "-infinity"},
                    {"timestamp '0044-03-15 (BC) 01:02:03'", "0044-03-15 01:02:03.000 BC"},
                    {"timestamp '12026-01-02 00:00:00'", "12026-01-02 00:00:00.000"},
                    {"time '23:59:59.999999'", "23:59:59.999999"}, {"time '01:02:00'", "01:02:00"},
                    {"date 'infinity'", "infinity"}, {"date '-infinity'", "-infinity"},
                    {"date '0001-01-01'", "0001-01-01"}, {"date '1500-02-28'", "1500-02-28"},
                    {"date '0044-03-15 (BC)'", "0044-03-15 BC"},
                    {"timestamptz 'infinity'", "infinity"}, {"timestamptz '-infinity'", "-infinity"},
            };
            for (String[] c : cases) {
                // 转成 bytes 再比：驱动的 getString 会重新格式化日期时间
                try (Statement statement = connection.createStatement();
                     ResultSet rs = statement.executeQuery("select " + c[0])) {
                    assertTrue(rs.next());
                    assertEquals(c[1], new String(rs.getBytes(1)), c[0]);
                }
            }
            try (Statement statement = connection.createStatement()) {
                statement.execute("set timezone='Asia/Kolkata'");
                try (ResultSet rs = statement.executeQuery("select timestamptz '2026-01-01 00:00:00.123456+00'")) {
                    assertTrue(rs.next());
                    assertEquals("2026-01-01 05:30:00.123456+05:30", new String(rs.getBytes(1)));
                }
            }
        }
    }

    @Test
    void binaryDateInfinity() throws Exception {
        try (Connection connection = connect("prepareThreshold=-1");
             PreparedStatement statement = connection.prepareStatement(
                     "select date 'infinity', date '-infinity', date '2026-12-23'");
             ResultSet rs = statement.executeQuery()) {
            assertTrue(rs.next());
            assertEquals(new Date(org.postgresql.PGStatement.DATE_POSITIVE_INFINITY), rs.getDate(1));
            assertEquals(new Date(org.postgresql.PGStatement.DATE_NEGATIVE_INFINITY), rs.getDate(2));
            assertEquals("2026-12-23", rs.getDate(3).toString());
        }
    }

    @Test
    void pushedDownInList() throws Exception {
        try (Connection connection = connect("")) {
            assertEquals("2", one(connection, "SELECT count(*) FROM main.t WHERE ((id = ANY ('{1,2}'::integer[])))"));
            assertEquals("998", one(connection, "SELECT count(*) FROM main.t WHERE ((id <> ALL ('{1,2}'::integer[])))"));
            assertEquals("2", one(connection, "SELECT count(*) FROM main.t WHERE ((name = ANY ('{c1,c2}'::text[])))"));
        }
    }

    /** 关联子查询与通用计划：fdw 用扩展协议发带参数的 DECLARE CURSOR。 */
    @Test
    void declareCursorWithParameters() throws Exception {
        try (Connection connection = connect("stringtype=unspecified")) {
            connection.setAutoCommit(false);
            for (int round = 0; round < 7; round++) {
                try (PreparedStatement declare = connection.prepareStatement(
                        "DECLARE c1 CURSOR FOR SELECT name FROM main.t WHERE ((id = ?::integer)) AND ((id = ANY (?::integer[])))")) {
                    declare.setInt(1, round);
                    declare.setString(2, "{" + round + ",500}");
                    declare.execute();
                }
                assertEquals("c" + round, one(connection, "FETCH 100 FROM c1"));
                try (Statement statement = connection.createStatement()) {
                    statement.execute("CLOSE c1");
                }
            }
            try (PreparedStatement declare = connection.prepareStatement(
                    "DECLARE c1 CURSOR FOR SELECT name FROM main.t WHERE name = ?::text")) {
                declare.setNull(1, java.sql.Types.VARCHAR);
                declare.execute();
            }
            try (Statement statement = connection.createStatement();
                 ResultSet rs = statement.executeQuery("FETCH 100 FROM c1")) {
                assertTrue(!rs.next());
            }
            connection.rollback();
        }
    }

    @Test
    void textParametersForByteaAndArrays() throws Exception {
        try (Connection connection = connect("stringtype=unspecified")) {
            try (PreparedStatement insert = connection.prepareStatement(
                    "INSERT INTO main.t(id, b, ia, va, bb) VALUES (?, ?, ?, ?, ?)")) {
                insert.setInt(1, 5001);
                insert.setString(2, "\\x00ff41");
                insert.setString(3, "{1,NULL,3}");
                insert.setString(4, "{a,\"b,c\",\"q\\\"x\",\"NULL\",NULL,\"\"}");
                insert.setString(5, "{\"\\\\x00ff\"}");
                assertEquals(1, insert.executeUpdate());
            }
            try (Statement statement = connection.createStatement();
                 ResultSet rs = statement.executeQuery("select b, ia, va, hex(bb[1]) from t where id = 5001")) {
                assertTrue(rs.next());
                assertArrayEquals(new byte[]{0, -1, 0x41}, rs.getBytes(1));
                assertArrayEquals(new Integer[]{1, null, 3}, (Object[]) rs.getArray(2).getArray());
                assertArrayEquals(new String[]{"a", "b,c", "q\"x", "NULL", null, ""},
                        (Object[]) rs.getArray(3).getArray());
                assertEquals("00FF", rs.getString(4));
            }
            try (Statement statement = connection.createStatement()) {
                statement.execute("UPDATE main.t SET b = E'\\\\xdeadbeef'::bytea WHERE ((id = 5001))");
                assertEquals("DEADBEEF", one(connection, "select hex(b) from t where id = 5001"));
                statement.execute("delete from t where id = 5001");
            }
        }
    }

    @Test
    void analyzeSamplingImportAndTruncate() throws Exception {
        try (Connection connection = connect("preferQueryMode=simple"); Statement statement = connection.createStatement()) {
            try (ResultSet rs = statement.executeQuery("SELECT id FROM main.t TABLESAMPLE BERNOULLI(50.000000)")) {
                int rows = 0;
                while (rs.next()) {
                    rows++;
                }
                assertTrue(rows > 250 && rows < 750, "about half of the rows, got " + rows);
            }
            // analyze_sampling 'random'
            assertEquals("0", one(connection, "SELECT count(*) FROM main.t WHERE pg_catalog.random() < 0.0"));
            // IMPORT FOREIGN SCHEMA 默认（import_collate=true）发的语句
            try (ResultSet rs = statement.executeQuery("SELECT relname, attname, format_type(atttypid, atttypmod), "
                    + "attnotnull, pg_get_expr(adbin, adrelid), attgenerated, collname, collnsp.nspname "
                    + "FROM pg_class c JOIN pg_namespace n ON relnamespace = n.oid "
                    + "LEFT JOIN pg_attribute a ON attrelid = c.oid AND attnum > 0 AND NOT attisdropped "
                    + "LEFT JOIN pg_attrdef ad ON adrelid = c.oid AND adnum = attnum "
                    + "LEFT JOIN pg_collation coll ON coll.oid = attcollation "
                    + "LEFT JOIN pg_namespace collnsp ON collnsp.oid = collnamespace "
                    + "WHERE c.relkind IN ('r','v','f','m','p') AND n.nspname = 'main' AND NOT c.relispartition "
                    + "ORDER BY c.relname, a.attnum")) {
                assertTrue(rs.next());
            }
            statement.execute("create table tr as select 1 as a");
            statement.execute("create table tr2 as select 1 as a");
            assertThrows(SQLException.class, () -> statement.execute("TRUNCATE main.tr, main.tr2 CONTINUE IDENTITY RESTRICT"));
            assertThrows(SQLException.class, () -> statement.execute("TRUNCATE main.tr RESTART IDENTITY RESTRICT"));
            assertEquals("1", one(connection, "select count(*) from tr"));
            statement.execute("TRUNCATE main.tr CONTINUE IDENTITY RESTRICT");
            assertEquals("0", one(connection, "select count(*) from tr"));
        }
    }
}
