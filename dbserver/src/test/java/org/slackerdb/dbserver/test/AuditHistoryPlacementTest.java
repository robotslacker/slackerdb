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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * 审计表（{@code SQL_HISTORY} / {@code API_HISTORY}）的存放位置：系统库（catalog {@code sys}），
 * 与业务实例库分开，业务库里不再出现任何审计表。
 *
 * <ul>
 *   <li>磁盘实例：写进 {@code <data>.sysaux.db}，重启后仍在，ID 接着编号；</li>
 *   <li>纯内存实例：写进内存系统库；</li>
 *   <li>只读实例：业务库只读，系统库可写，审计照常启用；</li>
 *   <li>DuckLake：写进独立的系统 lake（DuckLake 不支持主键和生成列）。</li>
 * </ul>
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

    /** 实例运行期间，通过系统连接看审计表落在哪个 catalog（任意 schema）。 */
    private static long tablesIn(DBInstance instance, String catalog) throws Exception {
        return queryLong(instance.backendSysConnection,
                "SELECT COUNT(*) FROM duckdb_tables() WHERE database_name = '" + catalog + "' "
                        + "AND table_name IN ('SQL_HISTORY', 'API_HISTORY')");
    }

    @Test
    void diskInstanceKeepsAuditAcrossRestart() throws Exception {
        ServerConfiguration cfg = baseConfig("auditdisk", tempDir.toString());
        DBInstance instance = new DBInstance(cfg);
        instance.start();
        try {
            assertEquals(2, tablesIn(instance, DBInstance.SYSTEM_CATALOG), "both audit tables live in the system database");
            assertEquals(0, tablesIn(instance, "auditdisk"), "the business database stays clean");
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

        // 实例停了之后直接打开系统库文件核对
        String file = tempDir.resolve("auditdisk.sysaux.db").toString();
        try (Connection connection = DriverManager.getConnection("jdbc:duckdb:" + file)) {
            assertTrue(queryLong(connection,
                    "SELECT COUNT(*) FROM main.SQL_HISTORY WHERE SQL LIKE '%first_run%'") >= 1,
                    "audit from the first run survives the restart");
            assertTrue(queryLong(connection,
                    "SELECT COUNT(*) FROM main.SQL_HISTORY WHERE SQL LIKE '%second_run%'") >= 1);
            assertTrue(queryLong(connection,
                    "SELECT COUNT(*) FROM main.API_HISTORY WHERE Path = '/status'") >= 2,
                    "API audit from both runs is persisted");
            for (String table : new String[]{"SQL_HISTORY", "API_HISTORY"}) {
                assertEquals(
                        queryLong(connection, "SELECT COUNT(*) FROM main." + table),
                        queryLong(connection, "SELECT COUNT(DISTINCT ID) FROM main." + table),
                        table + " IDs continue after restart instead of starting over");
            }
            assertEquals(0, queryLong(connection,
                    "SELECT COUNT(*) FROM main.SQL_HISTORY WHERE EndTime IS NOT NULL AND Elapsed IS NULL"),
                    "Elapsed is filled once the statement has finished");
        }
    }

    @Test
    void memoryInstanceKeepsAuditInSystemDatabase() throws Exception {
        ServerConfiguration cfg = baseConfig("auditmem", ":memory:");
        DBInstance instance = new DBInstance(cfg);
        instance.start();
        try {
            assertEquals(2, tablesIn(instance, DBInstance.SYSTEM_CATALOG));
            assertEquals(0, tablesIn(instance, "auditmem"));
            assertEquals(0, tablesIn(instance, "memory"));
            runSql(cfg, "select 77 as mem_probe");
            assertTrue(instance.isSqlHistoryThreadAlive());
        } finally {
            instance.stop();
        }
    }

    @Test
    void readOnlyInstanceStillRecordsAudit() throws Exception {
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
            assertTrue(instance.isSqlHistoryThreadAlive(), "sql history works although the business database is read-only");
            assertEquals(2, tablesIn(instance, DBInstance.SYSTEM_CATALOG));
            assertEquals(0, tablesIn(instance, "auditro"));
            runSql(cfg, "select 515 as ro_probe");
            callStatus(cfg);
        } finally {
            instance.stop();
        }

        String file = tempDir.resolve("auditro.sysaux.db").toString();
        try (Connection connection = DriverManager.getConnection("jdbc:duckdb:" + file)) {
            assertTrue(queryLong(connection,
                    "SELECT COUNT(*) FROM main.SQL_HISTORY WHERE SQL LIKE '%ro_probe%'") >= 1);
            assertTrue(queryLong(connection,
                    "SELECT COUNT(*) FROM main.API_HISTORY WHERE Path = '/status'") >= 1);
        }
    }

    /**
     * ducklake 扩展是否已安装在 DuckDB 的默认扩展目录里。实例启动时关闭了自动安装
     * （{@code autoinstall_known_extensions=false}），没装就挂不上 DuckLake，所以这种环境下跳过而不是失败。
     */
    private static boolean ducklakeInstalled() {
        try (Connection connection = DriverManager.getConnection("jdbc:duckdb:");
             Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery(
                     "SELECT installed FROM duckdb_extensions() WHERE extension_name = 'ducklake'")) {
            return rs.next() && rs.getBoolean(1);
        } catch (Exception e) {
            return false;
        }
    }

    @Test
    void ducklakeInstanceCanStoreAudit() throws Exception {
        assumeTrue(ducklakeInstalled(), "the ducklake extension is not installed in DuckDB's extension directory");
        ServerConfiguration cfg = baseConfig("auditlake", ":ducklake:");
        cfg.setDucklakeMeta(tempDir.resolve("lake_meta.ducklake").toString());
        cfg.setDucklakePath(tempDir.resolve("lake_data") + "/");
        DBInstance instance = new DBInstance(cfg);
        instance.start();
        try {
            assertEquals(2, tablesIn(instance, DBInstance.SYSTEM_CATALOG));
            assertEquals(0, tablesIn(instance, "auditlake"));
            assertEquals(0, tablesIn(instance, "memory"));
            runSql(cfg, "select 99 as lake_probe");
            callStatus(cfg);
        } finally {
            instance.stop();   // 停机会把队列写完
        }
        // 重新挂载系统 lake 核对：元数据文件在业务元数据旁边（lake_meta_sys.ducklake），
        // 数据在业务数据目录下的 _sys/；记录在、耗时已计算
        try (Connection connection = DriverManager.getConnection("jdbc:duckdb:");
             Statement statement = connection.createStatement()) {
            statement.execute("ATTACH 'ducklake:" + tempDir.resolve("lake_meta_sys.ducklake")
                    + "' AS lk (DATA_PATH '" + tempDir.resolve("lake_data") + "/_sys/')");
            assertTrue(queryLong(connection,
                    "SELECT COUNT(*) FROM lk.main.SQL_HISTORY "
                            + "WHERE SQL LIKE '%lake_probe%' AND EndTime IS NOT NULL AND Elapsed IS NOT NULL") >= 1);
            assertTrue(queryLong(connection,
                    "SELECT COUNT(*) FROM lk.main.API_HISTORY WHERE Path = '/status' AND EndTime IS NOT NULL") >= 1);
        }
    }
}
