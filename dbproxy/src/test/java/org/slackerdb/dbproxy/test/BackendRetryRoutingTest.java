package org.slackerdb.dbproxy.test;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slackerdb.common.discovery.Announcement;
import org.slackerdb.dbproxy.server.ProxyInstance;
import org.slackerdb.dbserver.server.DBInstance;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.TimeZone;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 换下一台重试的端到端验收（集群 PoC M5）：一个别名下的后端连不上、握手前就断开、或第一个回复是
 * {@code 57P03} 时，代理换组内下一台；客户端不应看到这些失败。
 *
 * <p>其他错误（例如认证失败）原样交给客户端、不重试；最后一台的 {@code 57P03} 也原样交给客户端。</p>
 *
 * <p>断言消息用英文：surefire 在中文控制台上会把非 ASCII 打成乱码。</p>
 */
class BackendRetryRoutingTest {
    private static final String DATABASE = "retry";
    private static final int MARKER = 42;

    private static ProxyInstance proxyInstance;
    private static DBInstance backend;
    private static int proxyPort;
    private static final List<FakeBackend> fakes = new ArrayList<>();

    @BeforeAll
    static void initAll() throws Exception {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));

        org.slackerdb.dbproxy.configuration.ServerConfiguration proxyConfiguration =
                new org.slackerdb.dbproxy.configuration.ServerConfiguration();
        proxyConfiguration.setPort(0);
        proxyInstance = new ProxyInstance(proxyConfiguration);
        proxyInstance.start();
        proxyPort = proxyConfiguration.getPort();

        org.slackerdb.dbserver.configuration.ServerConfiguration configuration =
                new org.slackerdb.dbserver.configuration.ServerConfiguration();
        configuration.setPort(0);
        configuration.setData(DATABASE);
        backend = new DBInstance(configuration);
        backend.start();
        try (Connection connection = DriverManager.getConnection(
                "jdbc:postgresql://127.0.0.1:" + configuration.getPort() + "/" + DATABASE, "", "");
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE retry_marker(v INTEGER)");
            statement.execute("INSERT INTO retry_marker VALUES (" + MARKER + ")");
        }

        // 别名 retry：一个真实后端 + 三个坏后端
        register(DATABASE, configuration.getPort());
        register(DATABASE, closedPort());
        register(DATABASE, fake(FakeBackend.Reply.NOT_PRIMARY).port());
        register(DATABASE, fake(FakeBackend.Reply.CLOSE).port());
        assertEquals(4, proxyInstance.proxyTargets.get(DATABASE).size(), "all four backends must register");

        // 别名 auth：认证失败的后端与真实后端——其他错误不重试
        register("auth", fake(FakeBackend.Reply.AUTH_FAILED).port());
        register("auth", configuration.getPort());

        // 别名 lonely：唯一的后端回 57P03——原样交给客户端
        register("lonely", fake(FakeBackend.Reply.NOT_PRIMARY).port());

        // 别名 dead：唯一的后端连不上——回 SLACKERDB-00023
        register("dead", closedPort());
    }

    @AfterAll
    static void tearDownAll() {
        if (proxyInstance != null) {
            proxyInstance.stop();
        }
        if (backend != null) {
            backend.stop();
        }
        fakes.forEach(FakeBackend::close);
    }

    @Test
    @DisplayName("坏后端（连不上、握手前断开、57P03）被跳过：每条新连接都落到真实后端")
    void badBackendsAreSkipped() throws Exception {
        for (int i = 0; i < 12; i++) {
            try (Connection connection = DriverManager.getConnection(url(DATABASE), "", "");
                 Statement statement = connection.createStatement();
                 ResultSet rs = statement.executeQuery("SELECT v FROM retry_marker")) {
                assertTrue(rs.next(), "the marker row must be visible");
                assertEquals(MARKER, rs.getInt(1), "connection " + i + " must reach the real backend");
            }
        }
    }

    @Test
    @DisplayName("其他错误不重试：认证失败的后端被选中时，客户端收到它的错误")
    void otherErrorsAreNotRetried() {
        int failures = 0, successes = 0;
        for (int i = 0; i < 4; i++) {
            try (Connection connection = DriverManager.getConnection(url("auth"), "", "")) {
                successes++;
            } catch (SQLException e) {
                assertEquals("28P01", e.getSQLState(), "the backend's own error must reach the client");
                failures++;
            }
        }
        assertEquals(2, failures, "every other connection starts at the failing backend and must not be retried");
        assertEquals(2, successes, "every other connection starts at the real backend");
    }

    @Test
    @DisplayName("最后一台也回 57P03：原样交给客户端")
    void lastNotPrimaryReachesTheClient() {
        SQLException e = assertThrows(SQLException.class, () -> DriverManager.getConnection(url("lonely"), "", ""));
        assertEquals("57P03", e.getSQLState(), "the last backend's 57P03 must reach the client");
    }

    @Test
    @DisplayName("唯一的后端连不上：回 SLACKERDB-00023")
    void unreachableOnlyBackendFails() {
        SQLException e = assertThrows(SQLException.class, () -> DriverManager.getConnection(url("dead"), "", ""));
        assertTrue(String.valueOf(e.getMessage()).contains("SLACKERDB-00023")
                        || "SLACKERDB-00023".equals(e.getSQLState()),
                "an unreachable backend must be reported: " + e.getMessage());
    }

    // ------------------------------------------------------------------ helpers

    private static String url(String database) {
        return "jdbc:postgresql://127.0.0.1:" + proxyPort + "/" + database + "?loginTimeout=10&socketTimeout=10";
    }

    private static void register(String alias, int port) throws Exception {
        proxyInstance.applyAnnouncement(
                Announcement.hello(DATABASE, alias, "127.0.0.1", port, -1, "", 1),
                InetAddress.getByName("127.0.0.1"));
    }

    /** 一个刚释放、没有进程监听的端口：连接会被拒绝。 */
    private static int closedPort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            return socket.getLocalPort();
        }
    }

    private static FakeBackend fake(FakeBackend.Reply reply) throws IOException {
        FakeBackend fake = new FakeBackend(reply);
        fakes.add(fake);
        return fake;
    }

    /** 读完 StartupMessage 后按设定回复的假后端。 */
    static final class FakeBackend implements AutoCloseable {
        enum Reply { NOT_PRIMARY, AUTH_FAILED, CLOSE }

        private final ServerSocket server;

        FakeBackend(Reply reply) throws IOException {
            server = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
            Thread.ofVirtual().start(() -> {
                while (!server.isClosed()) {
                    try (Socket socket = server.accept()) {
                        DataInputStream in = new DataInputStream(socket.getInputStream());
                        int length = in.readInt();
                        in.readFully(new byte[length - 4]);
                        DataOutputStream out = new DataOutputStream(socket.getOutputStream());
                        switch (reply) {
                            case NOT_PRIMARY -> out.write(error("57P03", "this node is not the primary"));
                            case AUTH_FAILED -> out.write(error("28P01", "password authentication failed"));
                            case CLOSE -> { }
                        }
                        out.flush();
                    } catch (IOException ignored) {
                        // 客户端或代理先断开：继续接下一条
                    }
                }
            });
        }

        int port() {
            return server.getLocalPort();
        }

        static byte[] error(String sqlState, String message) throws IOException {
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            for (String[] field : new String[][]{{"S", "FATAL"}, {"C", sqlState}, {"M", message}}) {
                body.write(field[0].charAt(0));
                body.write(field[1].getBytes(StandardCharsets.UTF_8));
                body.write(0);
            }
            body.write(0);
            ByteArrayOutputStream frame = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(frame);
            out.writeByte('E');
            out.writeInt(body.size() + 4);
            out.write(body.toByteArray());
            return frame.toByteArray();
        }

        @Override
        public void close() {
            try {
                server.close();
            } catch (IOException ignored) {
            }
        }
    }
}
