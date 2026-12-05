package org.slackerdb.dbserver.test;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.slackerdb.dbserver.configuration.ServerConfiguration;
import org.slackerdb.dbserver.server.DBInstance;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 启动包长度上限与 PostgreSQL 对齐（{@code MAX_STARTUP_PACKET_LENGTH = 10000}）。
 *
 * <p>改造前上限是 1024 字节，超出直接断连且不回任何错误：连接参数稍长的客户端
 * （长 {@code ApplicationName}、{@code options=-c search_path=...}）会表现为"莫名其妙连不上"。</p>
 */
public class StartupPacketLimitTest {
    private static DBInstance dbInstance;
    private static int dbPort;

    @BeforeAll
    static void initAll() throws Exception {
        ServerConfiguration cfg = new ServerConfiguration();
        cfg.setPort(0);
        cfg.setData("startuplimit");
        cfg.setSqlHistory("OFF");
        cfg.setLog_level("INFO");
        dbInstance = new DBInstance(cfg);
        dbInstance.start();
        dbPort = cfg.getPort();
    }

    @AfterAll
    static void tearDownAll() {
        if (dbInstance != null) {
            dbInstance.stop();
        }
    }

    @Test
    void startupPacketLongerThan1024BytesIsAccepted() throws Exception {
        Properties properties = new Properties();
        properties.setProperty("user", "test");
        // options 一定随 StartupMessage 发送（ApplicationName 在 pgjdbc 默认配置下是握手后用 SET 发的）
        properties.setProperty("options", "-c x_slackerdb_padding=" + "x".repeat(1500));
        try (Connection connection = DriverManager.getConnection(
                "jdbc:postgresql://127.0.0.1:" + dbPort + "/startuplimit", properties);
             Statement statement = connection.createStatement();
             ResultSet resultSet = statement.executeQuery("select 42")) {
            assertTrue(resultSet.next());
            assertEquals(42, resultSet.getInt(1));
        }
    }
}
