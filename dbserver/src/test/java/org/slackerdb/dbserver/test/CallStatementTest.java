package org.slackerdb.dbserver.test;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.slackerdb.dbserver.configuration.ServerConfiguration;
import org.slackerdb.dbserver.server.DBInstance;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Properties;
import java.util.TimeZone;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code CALL} 返回结果集。
 *
 * <p><b>被测缺陷</b>：Describe 阶段把 {@code CALL} 归为"不返回结果集"、回 NoData，
 * 而 DuckDB 的 {@code CALL} 调用的是表函数，Execute 阶段照发 DataRow。
 * pgjdbc 在扩展协议下收到没有行描述的 DataRow，报
 * "Received resultset tuples, but no field structure for them"，连接随之不可用。</p>
 *
 * <p>用官方 pgjdbc，扩展协议与简单查询协议各测一遍。</p>
 */
public class CallStatementTest {

    private static DBInstance dbInstance;
    private static int dbPort;

    @BeforeAll
    static void initAll() throws Exception {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
        ServerConfiguration cfg = new ServerConfiguration();
        cfg.setPort(0);
        cfg.setData("callstmt");
        cfg.setSqlHistory("OFF");
        dbInstance = new DBInstance(cfg);
        dbInstance.start();
        dbPort = cfg.getPort();
    }

    @AfterAll
    static void tearDownAll() {
        dbInstance.stop();
    }

    private static Connection connect(String queryMode) throws SQLException {
        Properties properties = new Properties();
        properties.setProperty("user", "");
        properties.setProperty("password", "");
        properties.setProperty("preferQueryMode", queryMode);
        return new org.postgresql.Driver().connect("jdbc:postgresql://127.0.0.1:" + dbPort + "/callstmt", properties);
    }

    private static void callReturnsRows(String queryMode) throws SQLException {
        try (Connection c = connect(queryMode); Statement s = c.createStatement()) {
            s.execute("CREATE OR REPLACE TABLE call_t(id INTEGER, name VARCHAR)");

            assertTrue(s.execute("CALL pragma_version()"), queryMode + ": CALL must return a result set");
            try (ResultSet rs = s.getResultSet()) {
                assertEquals("library_version", rs.getMetaData().getColumnName(1));
                assertTrue(rs.next());
                assertTrue(rs.getString(1).startsWith("v"));
            }

            try (ResultSet rs = s.executeQuery("CALL pragma_table_info('call_t')")) {
                int rows = 0;
                while (rs.next()) {
                    rows++;
                }
                assertEquals(2, rows);
            }

            // 结果集为空的 CALL 也是结果集（0 行），不是命令
            try (ResultSet rs = s.executeQuery("CALL range(0)")) {
                assertEquals("range", rs.getMetaData().getColumnName(1));
                assertFalse(rs.next());
            }

            // 连接仍然可用
            try (ResultSet rs = s.executeQuery("SELECT count(*) FROM call_t")) {
                assertTrue(rs.next());
                assertEquals(0, rs.getInt(1));
            }
        }
    }

    @Test
    void callReturnsRowsOverTheExtendedProtocol() throws SQLException {
        callReturnsRows("extended");
    }

    @Test
    void callReturnsRowsOverTheSimpleProtocol() throws SQLException {
        callReturnsRows("simple");
    }

    @Test
    void aPreparedCallIsDescribedWithItsColumns() throws SQLException {
        try (Connection c = connect("extended");
             PreparedStatement ps = c.prepareStatement("CALL pragma_version()")) {
            assertEquals("library_version", ps.getMetaData().getColumnName(1));
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                assertFalse(rs.next());
            }
        }
    }
}
