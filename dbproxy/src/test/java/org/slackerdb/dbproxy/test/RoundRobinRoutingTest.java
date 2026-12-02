package org.slackerdb.dbproxy.test;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.slackerdb.common.discovery.Announcement;
import org.slackerdb.common.utils.Sleeper;
import org.slackerdb.dbproxy.server.ProxyInstance;
import org.slackerdb.dbserver.server.DBInstance;

import java.net.InetAddress;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.HashMap;
import java.util.Map;
import java.util.TimeZone;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 多后端轮询的端到端验收：两个真实的 dbserver 用同一个库名注册到代理，数据面必须按连接交替，
 * 选定后整条连接钉住，BYE 只影响自己那一台。
 *
 * <p>用两张内容不同的 marker 表区分后端——这正是代理不校验、也校验不了的部署前提；
 * 用例关心的是"连接被分到哪一台"，不是数据一致性。</p>
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class RoundRobinRoutingTest {
    private static final String DATABASE = "shared";
    private static final int MARKER_A = 11;
    private static final int MARKER_B = 22;

    private static ProxyInstance proxyInstance;
    private static DBInstance backendA;
    private static DBInstance backendB;
    private static int proxyPort;
    private static int backendPortB;

    @BeforeAll
    static void initAll() throws Exception {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));

        org.slackerdb.dbproxy.configuration.ServerConfiguration proxyConfiguration =
                new org.slackerdb.dbproxy.configuration.ServerConfiguration();
        proxyConfiguration.setPort(0);
        proxyInstance = new ProxyInstance(proxyConfiguration);
        proxyInstance.start();
        proxyPort = proxyConfiguration.getPort();

        backendA = startBackend(MARKER_A);
        backendB = startBackend(MARKER_B);
        backendPortB = backendB.serverConfiguration.getPort();

        // 两个实例同名（data=shared）→ 注册到代理的同一个别名，数据面应轮询
        LocalBackendRegistration.register(proxyInstance, backendA);
        LocalBackendRegistration.register(proxyInstance, backendB);

        assertEquals(2, proxyInstance.proxyTargets.get(DATABASE).size(),
                "both backends must register under the same alias");
    }

    @AfterAll
    static void tearDownAll() {
        if (proxyInstance != null) {
            proxyInstance.stop();
        }
        if (backendA != null) {
            backendA.stop();
        }
        if (backendB != null) {
            backendB.stop();
        }
    }

    @Test
    @Order(1)
    @DisplayName("新建连接在两个后端之间交替：8 条连接各 4 条")
    void newConnectionsAreRoundRobined() throws Exception {
        Map<Integer, Integer> hits = new HashMap<>();
        for (int i = 0; i < 8; i++) {
            int marker = queryMarkerThroughProxy();
            hits.merge(marker, 1, Integer::sum);
        }

        assertEquals(2, hits.size(), "both backends must serve connections: " + hits);
        assertEquals(4, hits.get(MARKER_A), "round-robin must be even: " + hits);
        assertEquals(4, hits.get(MARKER_B), "round-robin must be even: " + hits);
    }

    @Test
    @Order(2)
    @DisplayName("连接级 Pin：同一条连接上的多次查询始终落在同一后端")
    void connectionStaysPinned() throws Exception {
        try (Connection connection = openProxyConnection();
             Statement statement = connection.createStatement()) {
            int first = readMarker(statement);
            for (int i = 0; i < 5; i++) {
                assertEquals(first, readMarker(statement),
                        "a connection must stay on the backend it was routed to");
            }
        }
    }

    @Test
    @Order(3)
    @DisplayName("BYE 只摘除自己那一台：剩下的后端继续承接全部新连接")
    void byeRemovesOnlyItsOwnEndpoint() throws Exception {
        proxyInstance.applyBye(
                Announcement.bye(DATABASE, DATABASE, "127.0.0.1", backendPortB, 2),
                InetAddress.getByName("127.0.0.1"));

        assertEquals(1, proxyInstance.proxyTargets.get(DATABASE).size(),
                "BYE must remove exactly one endpoint");

        for (int i = 0; i < 6; i++) {
            assertEquals(MARKER_A, queryMarkerThroughProxy(),
                    "all traffic must go to the surviving backend after BYE");
        }
    }

    // ------------------------------------------------------------------ helpers

    private static DBInstance startBackend(int marker) throws Exception {
        org.slackerdb.dbserver.configuration.ServerConfiguration configuration =
                new org.slackerdb.dbserver.configuration.ServerConfiguration();
        configuration.setPort(0);
        configuration.setData(DATABASE);

        DBInstance backend = new DBInstance(configuration);
        backend.start();

        // marker 表通过"直连后端"建立，不经过代理，避免把建表流量算进轮询
        try (Connection connection = DriverManager.getConnection(
                "jdbc:postgresql://127.0.0.1:" + configuration.getPort() + "/" + DATABASE, "", "");
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE rr_marker(v INTEGER)");
            statement.execute("INSERT INTO rr_marker VALUES (" + marker + ")");
        }
        return backend;
    }

    private static Connection openProxyConnection() throws Exception {
        return DriverManager.getConnection(
                "jdbc:postgresql://127.0.0.1:" + proxyPort + "/" + DATABASE, "", "");
    }

    private static int queryMarkerThroughProxy() throws Exception {
        try (Connection connection = openProxyConnection();
             Statement statement = connection.createStatement()) {
            return readMarker(statement);
        }
    }

    private static int readMarker(Statement statement) throws Exception {
        try (ResultSet rs = statement.executeQuery("SELECT v FROM rr_marker")) {
            assertTrue(rs.next(), "rr_marker must contain exactly one row");
            return rs.getInt(1);
        }
    }
}
