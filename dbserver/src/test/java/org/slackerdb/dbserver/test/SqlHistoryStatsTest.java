package org.slackerdb.dbserver.test;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.postgresql.core.BaseConnection;
import org.postgresql.copy.CopyManager;
import org.slackerdb.dbserver.configuration.ServerConfiguration;
import org.slackerdb.dbserver.server.DBInstance;

import java.io.StringWriter;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TimeZone;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code sql_history_stats}：SQL 历史里的执行统计列。
 *
 * <ul>
 *   <li>开启时，成功执行的语句（扩展协议、简单查询、带参数的预备语句、COPY TO STDOUT、DML）都带上统计；</li>
 *   <li>读写文件时记录 IO 字节数；</li>
 *   <li>失败的语句不带统计（DuckDB 没有为它产生 profiling，不能把上一条语句的统计记到它头上）；</li>
 *   <li>关闭时（默认）统计列全部为 NULL。</li>
 * </ul>
 */
public class SqlHistoryStatsTest {

    private static DBInstance withStats;
    private static DBInstance withoutStats;
    private static int portWithStats;
    private static int portWithoutStats;

    @TempDir
    static Path tempDir;

    @BeforeAll
    static void initAll() throws Exception {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));

        ServerConfiguration cfg = new ServerConfiguration();
        cfg.setPort(0);
        cfg.setData("histstats");
        cfg.setSqlHistory("ON");
        cfg.setSqlHistoryStats("ON");
        cfg.setLog_level("INFO");
        withStats = new DBInstance(cfg);
        withStats.start();
        portWithStats = cfg.getPort();

        ServerConfiguration off = new ServerConfiguration();
        off.setPort(0);
        off.setData("histnostats");
        off.setSqlHistory("ON");
        off.setLog_level("INFO");
        withoutStats = new DBInstance(off);
        withoutStats.start();
        portWithoutStats = off.getPort();

        for (int port : new int[] {portWithStats, portWithoutStats}) {
            try (Connection c = connect(port, ""); Statement s = c.createStatement()) {
                s.execute("CREATE TABLE t AS SELECT range AS id, range % 10 AS g FROM range(100000)");
            }
        }
    }

    @AfterAll
    static void tearDownAll() {
        withStats.stop();
        withoutStats.stop();
    }

    private static Connection connect(int port, String options) throws SQLException {
        String db = port == portWithStats ? "histstats" : "histnostats";
        return DriverManager.getConnection("jdbc:postgresql://127.0.0.1:" + port + "/" + db + options, "", "");
    }

    /** 历史里第一条含 {@code marker} 的语句收尾后的统计列（列名 → 值）；等到 EndTime 回填为止。 */
    private static Map<String, Object> history(int port, String marker) throws Exception {
        long deadline = System.currentTimeMillis() + 15_000;
        while (System.currentTimeMillis() < deadline) {
            try (Connection c = connect(port, "");
                 PreparedStatement ps = c.prepareStatement(
                         "SELECT SqlCode, ExecTime, CpuTime, RowsScanned, BytesScanned, RowGroupsScanned, RowGroupsTotal, "
                                 + "BytesRead, BytesWritten, MemoryAllocated, PeakBufferMemory, BytesSpilled "
                                 + "FROM sys.main.SQL_HISTORY WHERE SQL LIKE ? AND SQL NOT LIKE '%SQL_HISTORY%' "
                                 + "AND EndTime IS NOT NULL ORDER BY ID LIMIT 1")) {
                ps.setString(1, "%" + marker + "%");
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        Map<String, Object> row = new LinkedHashMap<>();
                        for (int i = 1; i <= rs.getMetaData().getColumnCount(); i++) {
                            row.put(rs.getMetaData().getColumnLabel(i).toLowerCase(), rs.getObject(i));
                        }
                        return row;
                    }
                }
            } catch (SQLException ignored) {
                // 历史表正在写入时重试
            }
            Thread.sleep(200);
        }
        StringBuilder recent = new StringBuilder();
        try (Connection c = connect(port, ""); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT ID, EndTime IS NOT NULL, SQL FROM sys.main.SQL_HISTORY WHERE SQL NOT LIKE '%SQL_HISTORY%' ORDER BY ID DESC LIMIT 15")) {
            while (rs.next()) {
                recent.append("\n  ").append(rs.getLong(1)).append(' ').append(rs.getBoolean(2)).append(' ').append(rs.getString(3));
            }
        }
        throw new AssertionError("no finished history record for " + marker + "; recent:" + recent);
    }

    private static long asLong(Object v) {
        assertNotNull(v);
        return ((Number) v).longValue();
    }

    private static void consume(ResultSet rs) throws SQLException {
        while (rs.next()) {
            rs.getObject(1);
        }
    }

    @Test
    void extendedProtocolQueryHasStats() throws Exception {
        try (Connection c = connect(portWithStats, ""); Statement s = c.createStatement()) {
            consume(s.executeQuery("SELECT g, count(*) AS stats_extended FROM t GROUP BY g"));
        }
        Map<String, Object> h = history(portWithStats, "stats_extended");
        assertEquals(100000L, asLong(h.get("rowsscanned")));
        assertTrue(((Number) h.get("exectime")).doubleValue() > 0);
        assertNotNull(h.get("cputime"));
        assertNotNull(h.get("memoryallocated"));
        assertNotNull(h.get("peakbuffermemory"));
        assertEquals(0L, asLong(h.get("bytesspilled")));
    }

    @Test
    void simpleQueryHasStats() throws Exception {
        try (Connection c = connect(portWithStats, "?preferQueryMode=simple"); Statement s = c.createStatement()) {
            consume(s.executeQuery("SELECT sum(id) AS stats_simple FROM t"));
        }
        assertEquals(100000L, asLong(history(portWithStats, "stats_simple").get("rowsscanned")));
    }

    @Test
    void preparedStatementWithParameterHasStats() throws Exception {
        try (Connection c = connect(portWithStats, "");
             PreparedStatement ps = c.prepareStatement("SELECT count(*) AS stats_param FROM t WHERE id >= ?")) {
            ps.setLong(1, 50000);
            consume(ps.executeQuery());
        }
        assertTrue(asLong(history(portWithStats, "stats_param").get("rowsscanned")) > 0);
    }

    @Test
    void dmlHasStats() throws Exception {
        try (Connection c = connect(portWithStats, ""); Statement s = c.createStatement()) {
            s.execute("CREATE TABLE dml_target (id BIGINT)");
            s.executeUpdate("INSERT INTO dml_target SELECT id AS stats_dml FROM t WHERE g = 3");
        }
        Map<String, Object> h = history(portWithStats, "stats_dml");
        assertNotNull(h.get("exectime"));
        assertEquals(100000L, asLong(h.get("rowsscanned")));
    }

    @Test
    void fileReadAndWriteAreCounted() throws Exception {
        String file = tempDir.resolve("stats.parquet").toAbsolutePath().toString().replace("'", "''");
        try (Connection c = connect(portWithStats, ""); Statement s = c.createStatement()) {
            s.execute("COPY (SELECT id, g, 1 AS stats_write FROM t) TO '" + file + "' (FORMAT parquet)");
            consume(s.executeQuery("SELECT count(*), sum(id) AS stats_read FROM read_parquet('" + file + "')"));
        }
        assertTrue(asLong(history(portWithStats, "stats_write").get("byteswritten")) > 0);
        Map<String, Object> read = history(portWithStats, "stats_read");
        assertTrue(asLong(read.get("bytesread")) > 0);
        assertTrue(asLong(read.get("rowgroupstotal")) > 0);
    }

    @Test
    void copyToStdoutHasStats() throws Exception {
        try (Connection c = connect(portWithStats, "")) {
            StringWriter out = new StringWriter();
            new CopyManager(c.unwrap(BaseConnection.class))
                    .copyOut("COPY (SELECT id AS stats_copy_out FROM t WHERE g = 1) TO STDOUT", out);
            assertEquals(10000, out.toString().lines().count());
        }
        assertEquals(100000L, asLong(history(portWithStats, "stats_copy_out").get("rowsscanned")));
    }

    @Test
    void failedStatementHasNoStats() throws Exception {
        try (Connection c = connect(portWithStats, ""); Statement s = c.createStatement()) {
            consume(s.executeQuery("SELECT count(*) FROM t"));
            assertThrows(SQLException.class, () -> s.executeQuery("SELECT no_such_column AS stats_failed FROM t"));
        }
        Map<String, Object> h = history(portWithStats, "stats_failed");
        // 上一条语句（成功）有统计；这一条失败了，不能把上一条的统计记到它头上
        assertNull(h.get("exectime"));
        assertNull(h.get("rowsscanned"));
    }

    @Test
    void statsAreNullWhenDisabled() throws Exception {
        try (Connection c = connect(portWithoutStats, ""); Statement s = c.createStatement()) {
            consume(s.executeQuery("SELECT g, count(*) AS stats_disabled FROM t GROUP BY g"));
        }
        Map<String, Object> h = history(portWithoutStats, "stats_disabled");
        assertEquals(0, ((Number) h.get("sqlcode")).intValue());
        h.remove("sqlcode");
        h.forEach((column, value) -> assertNull(value, column));
    }
}
