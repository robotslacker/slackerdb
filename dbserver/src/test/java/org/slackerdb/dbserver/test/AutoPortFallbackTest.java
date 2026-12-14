package org.slackerdb.dbserver.test;

import org.junit.jupiter.api.Test;
import org.slackerdb.dbserver.configuration.ServerConfiguration;
import org.slackerdb.dbserver.server.DBInstance;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 配置为 0 的端口是提前挑好的，挑好到绑定之间可能被别人占走（测试里偶发的 "Port already in use"）。
 * 这时 PG 监听器与管理口都改用系统分配的端口并写回配置；手工指定的端口被占用仍然启动失败。
 */
class AutoPortFallbackTest {

    @Test
    void auto_picked_ports_taken_before_start_fall_back_to_system_ports() throws Exception {
        ServerConfiguration cfg = new ServerConfiguration();
        cfg.setBindHost("127.0.0.1");
        cfg.setPort(0);
        cfg.setPortX(0);
        cfg.setData("autoport");
        cfg.setSqlHistory("OFF");
        cfg.setDataServiceHistory("OFF");
        int pickedPort = cfg.getPort();
        int pickedPortX = cfg.getPortX();

        // 模拟竞态：挑好的两个端口在实例绑定之前被别人占住
        try (ServerSocket pg = new ServerSocket(pickedPort, 50, InetAddress.getByName("127.0.0.1"));
             ServerSocket mgmt = new ServerSocket(pickedPortX, 50, InetAddress.getByName("127.0.0.1"))) {
            DBInstance instance = new DBInstance(cfg);
            instance.start();
            try {
                assertEquals("RUNNING", instance.instanceState.toUpperCase());
                assertNotEquals(pickedPort, cfg.getPort(), "the PG port must have moved off the taken one");
                assertNotEquals(pickedPortX, cfg.getPortX(), "the management port must have moved off the taken one");
                assertTrue(cfg.isPortAuto() && cfg.isPortXAuto(), "the ports are still auto-picked");

                try (Connection c = DriverManager.getConnection(
                        "jdbc:postgresql://127.0.0.1:" + cfg.getPort() + "/autoport", "", "");
                     Statement s = c.createStatement();
                     ResultSet rs = s.executeQuery("select 41 + 1")) {
                    assertTrue(rs.next());
                    assertEquals(42, rs.getInt(1));
                }
                HttpResponse<String> health = HttpClient.newHttpClient().send(
                        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + cfg.getPortX() + "/health")).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(200, health.statusCode(), health.body());
            } finally {
                instance.stop();
            }
        }
    }

    @Test
    void a_fixed_port_that_is_taken_still_fails_the_start() throws Exception {
        try (ServerSocket taken = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))) {
            ServerConfiguration cfg = new ServerConfiguration();
            cfg.setBindHost("127.0.0.1");
            cfg.setPort(taken.getLocalPort());
            cfg.setPortX(-1);
            cfg.setData("fixedport");
            cfg.setSqlHistory("OFF");
            cfg.setDataServiceHistory("OFF");
            DBInstance instance = new DBInstance(cfg);
            Exception e = assertThrows(Exception.class, instance::start);
            assertTrue(String.valueOf(e.getMessage()).contains("already in use"), String.valueOf(e.getMessage()));
            assertEquals(taken.getLocalPort(), cfg.getPort());
        }
    }
}
