package org.slackerdb.dbserver.test;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slackerdb.dbserver.configuration.ServerConfiguration;
import org.slackerdb.dbserver.server.DBInstance;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 审计表（{@code SQL_HISTORY} / {@code API_HISTORY}）的存放位置：随 {@code data} 放在实例库的 sysaux 下。
 *
 * <ul>
 *   <li>磁盘实例：写进 {@code <data>.db}，重启后仍在，ID 接着编号；</li>
 *   <li>纯内存实例：写进那个内存实例库，而不是 DuckDB 自带的 {@code memory} 目录；</li>
 *   <li>只读实例：两个功能都不启用，实例照常启动；</li>
 *   <li>DuckLake：照样能建表、能写（DuckLake 不支持主键和生成列，原 DDL 会让实例启动失败）。</li>
 * </ul>
 *
 * <p>改造前两张表都在 {@code memory} 目录里，进程一重启审计全部清空。</p>
 */
public class AuditHistoryPlacementTest {

    @TempDir
    Path tempDir;

    private ServerConfiguration baseConfig(String data, String dataDir) throws Exception {
        ServerConfiguration cfg = new ServerConfiguration();
        cfg.setPort(0);
        cfg.setPortX(0);
        cfg.setData(data);
        cfg.setData_dir(dataDir);
        cfg.setLog_level("INFO");
        cfg.setSqlHistory("ON");
        cfg.setDataServiceHistory("ON");
        return cfg;
    }

    private static void runSql(ServerConfiguration cfg, String sql) throws Exception {
        try (Connection connection = DriverManager.getConnection(
                "jdbc:postgresql://127.0.0.1:" + cfg.getPort() + "/" + cfg.getData(), "", "");
             Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static void callStatus(ServerConfiguration cfg) throws Exception {
        HttpClient client = HttpClient.newHttpClient();
        HttpResponse<String> response = client.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + cfg.getPortX() + "/status")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode());
    }

    private static long queryLong(Connection connection, String sql) throws Exception {
        try (Statement statement = connection.createStatement(); ResultSet rs = statement.executeQuery(sql)) {
            assertTrue(rs.next());
            return rs.getLong(1);
        }
    }

    /** 实例运行期间，通过系统连接看审计表落在哪个 catalog。 */
    private static long tablesIn(DBInstance instance, String catalog) throws Exception {
        return queryLong(instance.backendSysConnection,
                "SELECT COUNT(*) FROM duckdb_tables() WHERE database_name = '" + catalog + "' "
                        + "AND schema_name = 'sysaux' AND table_name IN ('SQL_HISTORY', 'API_HISTORY')");
    }

    @Test
    void diskInstanceKeepsAuditAcrossRestart() throws Exception {
        ServerConfiguration cfg = baseConfig("auditdisk", tempDir.toString());
        DBInstance instance = new DBInstance(cfg);
        instance.start();
        try {
            assertEquals(2, tablesIn(instance, "auditdisk"), "both audit tables live in the instance database");
            assertEquals(0, tablesIn(instance, "memory"), "nothing goes to DuckDB's memory catalog");
            runSql(cfg, "select 4242 as first_run");
            callStatus(cfg);
        } finally {
            instance.stop();   // 停机会把队列写完
        }

        // 第二次启动：上一轮的审计还在，新记录接着编号
        cfg = baseConfig("auditdisk", tempDir.toString());
        instance = new DBInstance(cfg);
        instance.start();
        try {
            runSql(cfg, "select 4343 as second_run");
            callStatus(cfg);
        } finally {
            instance.stop();
        }

        // 实例停了之后直接打开数据文件核对
        String file = tempDir.resolve("auditdisk.db").toString();
        try (Connection connection = DriverManager.getConnection("jdbc:duckdb:" + file)) {
            assertTrue(queryLong(connection,
                    "SELECT COUNT(*) FROM sysaux.SQL_HISTORY WHERE SQL LIKE '%first_run%'") >= 1,
                    "audit from the first run survives the restart");
            assertTrue(queryLong(connection,
                    "SELECT COUNT(*) FROM sysaux.SQL_HISTORY WHERE SQL LIKE '%second_run%'") >= 1);
            assertTrue(queryLong(connection,
                    "SELECT COUNT(*) FROM sysaux.API_HISTORY WHERE Path = '/status'") >= 2,
                    "API audit from both runs is persisted");
            for (String table : new String[]{"SQL_HISTORY", "API_HISTORY"}) {
                assertEquals(
                        queryLong(connection, "SELECT COUNT(*) FROM sysaux." + table),
                        queryLong(connection, "SELECT COUNT(DISTINCT ID) FROM sysaux." + table),
                        table + " IDs continue after restart instead of starting over");
            }
            assertEquals(0, queryLong(connection,
                    "SELECT COUNT(*) FROM sysaux.SQL_HISTORY WHERE EndTime IS NOT NULL AND Elapsed IS NULL"),
                    "Elapsed is filled once the statement has finished");
        }
    }

    @Test
    void memoryInstanceKeepsAuditInItsOwnDatabase() throws Exception {
        ServerConfiguration cfg = baseConfig("auditmem", ":memory:");
        DBInstance instance = new DBInstance(cfg);
        instance.start();
        try {
            assertEquals(2, tablesIn(instance, "auditmem"));
            assertEquals(0, tablesIn(instance, "memory"));
            runSql(cfg, "select 77 as mem_probe");
            assertTrue(instance.isSqlHistoryThreadAlive());
        } finally {
            instance.stop();
        }
    }

    @Test
    void readOnlyInstanceDisablesAudit() throws Exception {
        // 先建出数据文件（只读实例要求文件已存在）
        ServerConfiguration create = baseConfig("auditro", tempDir.toString());
        create.setSqlHistory("OFF");
        create.setDataServiceHistory("OFF");
        DBInstance creator = new DBInstance(create);
        creator.start();
        creator.stop();

        ServerConfiguration cfg = baseConfig("auditro", tempDir.toString());
        cfg.setAccess_mode("READ_ONLY");
        DBInstance instance = new DBInstance(cfg);
        instance.start();
        try {
            assertEquals("RUNNING", instance.instanceState);
            assertFalse(instance.isSqlHistoryThreadAlive(), "sql history is not enabled on a read-only instance");
            assertEquals(0, tablesIn(instance, "auditro"));
            assertEquals(0, tablesIn(instance, "memory"));
            runSql(cfg, "select 1");
            callStatus(cfg);
        } finally {
            instance.stop();
        }
    }

    @Test
    void ducklakeInstanceCanStoreAudit() throws Exception {
        ServerConfiguration cfg = baseConfig("auditlake", ":ducklake:");
        cfg.setDucklakeMeta(tempDir.resolve("lake_meta.ducklake").toString());
        cfg.setDucklakePath(tempDir.resolve("lake_data") + "/");
        DBInstance instance = new DBInstance(cfg);
        instance.start();
        try {
            assertEquals(2, tablesIn(instance, "auditlake"));
            assertEquals(0, tablesIn(instance, "memory"));
            runSql(cfg, "select 99 as lake_probe");
            callStatus(cfg);
        } finally {
            instance.stop();   // 停机会把队列写完
        }
        // 重新挂载数据湖核对：记录在、耗时已计算
        try (Connection connection = DriverManager.getConnection("jdbc:duckdb:");
             Statement statement = connection.createStatement()) {
            statement.execute("ATTACH 'ducklake:" + tempDir.resolve("lake_meta.ducklake")
                    + "' AS lk (DATA_PATH '" + tempDir.resolve("lake_data") + "/')");
            assertTrue(queryLong(connection,
                    "SELECT COUNT(*) FROM lk.sysaux.SQL_HISTORY "
                            + "WHERE SQL LIKE '%lake_probe%' AND EndTime IS NOT NULL AND Elapsed IS NOT NULL") >= 1);
            assertTrue(queryLong(connection,
                    "SELECT COUNT(*) FROM lk.sysaux.API_HISTORY WHERE Path = '/status' AND EndTime IS NOT NULL") >= 1);
        }
    }
}
