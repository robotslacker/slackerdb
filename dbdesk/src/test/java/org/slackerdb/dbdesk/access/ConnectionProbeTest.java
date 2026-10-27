package org.slackerdb.dbdesk.access;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * {@link ConnectionProbe#detectManagementPath} 的单元测试。
 *
 * <p>这是连接对话框"经代理时自动补 /别名"的依据，必须只读、失败即返回 null。</p>
 */
class ConnectionProbeTest {

    private static HttpServer proxy;
    private static HttpServer plain;
    private static int proxyPort;
    private static int plainPort;

    @BeforeAll
    static void startServers() throws IOException {
        proxy = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        proxy.createContext("/capabilities", exchange -> respond(exchange, 200,
                "{\"apiVersion\":1,\"role\":\"proxy\",\"provisioning\":{\"enabled\":true}}"));
        proxy.createContext("/sales/capabilities", exchange -> respond(exchange, 200,
                "{\"apiVersion\":1,\"server\":{\"name\":\"sales\"}}"));
        proxy.start();
        proxyPort = proxy.getAddress().getPort();

        // 普通 dbserver：没有 role=proxy
        plain = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        plain.createContext("/capabilities", exchange -> respond(exchange, 200,
                "{\"apiVersion\":1,\"server\":{\"name\":\"local\"}}"));
        plain.start();
        plainPort = plain.getAddress().getPort();
    }

    @AfterAll
    static void stopServers() {
        if (proxy != null) {
            proxy.stop(0);
        }
        if (plain != null) {
            plain.stop(0);
        }
    }

    @Test
    @DisplayName("detect: proxy 上存在的库返回 /<database>")
    void detectsPathOnProxy() {
        assertEquals("/sales", ConnectionProbe.detectManagementPath("127.0.0.1", proxyPort, "sales"));
    }

    @Test
    @DisplayName("detect: proxy 上不存在的库返回 null（按直连处理，不阻断连接）")
    void unknownDatabaseReturnsNull() {
        assertNull(ConnectionProbe.detectManagementPath("127.0.0.1", proxyPort, "missing"));
    }

    @Test
    @DisplayName("detect: 不是 proxy 时返回 null")
    void plainServerReturnsNull() {
        assertNull(ConnectionProbe.detectManagementPath("127.0.0.1", plainPort, "local"));
    }

    @Test
    @DisplayName("detect: 没有管理端口时直接返回 null，不发请求")
    void noManagementPortReturnsNull() {
        assertNull(ConnectionProbe.detectManagementPath("127.0.0.1", null, "sales"));
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
        exchange.close();
    }
}
