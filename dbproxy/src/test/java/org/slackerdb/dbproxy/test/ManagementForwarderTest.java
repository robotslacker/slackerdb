package org.slackerdb.dbproxy.test;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slackerdb.common.discovery.Announcement;
import org.slackerdb.dbproxy.configuration.ServerConfiguration;
import org.slackerdb.dbproxy.server.ProxyInstance;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 管理口转发（P0）的端到端测试。
 *
 * <p>用真实的 {@link HttpServer} 冒充实例管理口，不启动 dbserver：这里要锁的是代理的转发语义
 * （query 保留、请求体透传、大响应流式、错误码），与实例本身无关。</p>
 */
class ManagementForwarderTest {

    private static final int BIG_BYTES = 4 * 1024 * 1024;

    @TempDir
    static Path root;

    private static HttpServer backend;
    private static HttpServer backendB;
    private static ProxyInstance proxy;
    private static int proxyPortX;
    private static int backendPort;
    private static int backendPortB;

    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .version(HttpClient.Version.HTTP_1_1)
            .build();

    @BeforeAll
    static void init() throws Exception {
        backend = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        backend.createContext("/health", exchange -> respond(exchange, 200, "{\"status\":\"UP\"}"));
        backend.createContext("/status", exchange -> respond(exchange, 200, "ok"));
        backend.createContext("/echo", exchange -> {
            byte[] body = exchange.getRequestBody().readAllBytes();
            JSONObject json = new JSONObject();
            json.put("method", exchange.getRequestMethod());
            json.put("query", exchange.getRequestURI().getRawQuery());
            json.put("length", body.length);
            respond(exchange, 200, json.toString());
        });
        backend.createContext("/who", exchange -> respond(exchange, 200, "A"));
        backend.createContext("/big", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "application/octet-stream");
            exchange.sendResponseHeaders(200, BIG_BYTES);
            byte[] chunk = new byte[64 * 1024];
            Arrays.fill(chunk, (byte) 'x');
            try (OutputStream out = exchange.getResponseBody()) {
                int remaining = BIG_BYTES;
                while (remaining > 0) {
                    int size = Math.min(chunk.length, remaining);
                    out.write(chunk, 0, size);
                    remaining -= size;
                }
            }
            exchange.close();
        });
        backend.start();
        backendPort = backend.getAddress().getPort();

        backendB = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        backendB.createContext("/who", exchange -> respond(exchange, 200, "B"));
        backendB.start();
        backendPortB = backendB.getAddress().getPort();

        int closedPort = freePort();
        writeInstance("demo", backendPort);
        writeInstance("stopped", closedPort);

        ServerConfiguration configuration = new ServerConfiguration();
        configuration.setPort(0);
        configuration.setPortX(0);
        configuration.setData_Dir(root.toString());
        proxy = new ProxyInstance(configuration);
        proxy.start();
        proxyPortX = configuration.getPortX();

        // 外部别名 rr 注册两台后端，管理 HTTP 应该按请求轮询（排序按 host:port）
        proxy.applyAnnouncement(Announcement.hello("rr", "rr", "127.0.0.1", 5432, backendPort, "", 1),
                InetAddress.getByName("127.0.0.1"));
        proxy.applyAnnouncement(Announcement.hello("rr", "rr", "127.0.0.1", 5433, backendPortB, "", 2),
                InetAddress.getByName("127.0.0.1"));

        // 外部别名 flaky：一台管理口已经关闭（节点刚死、组播通告还没过期），一台正常（B）
        int deadPortX = freePort();
        proxy.applyAnnouncement(Announcement.hello("flaky", "flaky", "127.0.0.1", 5434, deadPortX, "", 3),
                InetAddress.getByName("127.0.0.1"));
        proxy.applyAnnouncement(Announcement.hello("flaky", "flaky", "127.0.0.1", 5435, backendPortB, "", 4),
                InetAddress.getByName("127.0.0.1"));

        awaitReady();
    }

    @AfterAll
    static void tearDown() {
        if (proxy != null) {
            proxy.stop();
        }
        if (backend != null) {
            backend.stop(0);
        }
        if (backendB != null) {
            backendB.stop(0);
        }
    }

    @Test
    @DisplayName("forward: the query string survives the proxy (it used to be dropped)")
    void queryStringIsPreserved() throws Exception {
        HttpResponse<String> response = get("/demo/echo?a=1&b=two");

        assertEquals(200, response.statusCode());
        JSONObject body = JSON.parseObject(response.body());
        assertEquals("a=1&b=two", body.getString("query"));
    }

    @Test
    @DisplayName("forward: POST bodies are streamed through")
    void requestBodyIsForwarded() throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(base() + "/demo/echo?m=post"))
                .timeout(Duration.ofSeconds(10))
                .POST(HttpRequest.BodyPublishers.ofString("payload"))
                .build();
        HttpResponse<String> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());

        assertEquals(200, response.statusCode());
        JSONObject body = JSON.parseObject(response.body());
        assertEquals("POST", body.getString("method"));
        assertEquals(7, body.getIntValue("length"));
    }

    @Test
    @DisplayName("forward: large responses are streamed instead of buffered")
    void largeResponseIsStreamed() throws Exception {
        HttpResponse<byte[]> response = CLIENT.send(
                HttpRequest.newBuilder(URI.create(base() + "/demo/big")).GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());

        assertEquals(200, response.statusCode());
        assertEquals(BIG_BYTES, response.body().length);
    }

    @Test
    @DisplayName("forward: external multi-backend HTTP requests round-robin per request")
    void externalHttpRoundRobinsPerRequest() throws Exception {
        // 排序按 host:port：5432(A) 在 5433(B) 之前，因此 6 次请求应为 A,B,A,B,A,B
        assertEquals("A", get("/rr/who").body());
        assertEquals("B", get("/rr/who").body());
        assertEquals("A", get("/rr/who").body());
        assertEquals("B", get("/rr/who").body());
        assertEquals("A", get("/rr/who").body());
        assertEquals("B", get("/rr/who").body());
    }

    @Test
    @DisplayName("forward: when an endpoint refuses the connection, the request moves on to the next one")
    void connectFailureRetriesTheNextEndpoint() throws Exception {
        // 轮询的起点在死的那台和 B 之间交替；不论从哪台开始，每次都应由 B 应答
        for (int i = 0; i < 6; i++) {
            HttpResponse<String> response = get("/flaky/who");
            assertEquals(200, response.statusCode(), "request " + i + ": " + response.body());
            assertEquals("B", response.body(), "request " + i);
        }
    }

    @Test
    @DisplayName("forward: a request with a body is not resent after a connect failure")
    void requestsWithABodyAreNotRetried() throws Exception {
        java.util.Set<Integer> statuses = new java.util.HashSet<>();
        for (int i = 0; i < 4; i++) {
            HttpRequest request = HttpRequest.newBuilder(URI.create(base() + "/flaky/who"))
                    .timeout(Duration.ofSeconds(10))
                    .POST(HttpRequest.BodyPublishers.ofString("payload"))
                    .build();
            HttpResponse<String> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
            statuses.add(response.statusCode());
            if (response.statusCode() == 502) {
                assertTrue(response.body().contains("cannot connect to"), response.body());
            }
        }
        // 从死的那台开始的请求直接 502，从 B 开始的成功
        assertEquals(java.util.Set.of(200, 502), statuses);
    }

    @Test
    @DisplayName("forward: HEAD is passed through without a body")
    void headIsSupported() throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(base() + "/demo/status"))
                .method("HEAD", HttpRequest.BodyPublishers.noBody())
                .build();
        HttpResponse<String> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());

        assertEquals(200, response.statusCode());
        assertEquals("", response.body());
    }

    @Test
    @DisplayName("forward: an unknown alias is a JSON 404, not an empty page")
    void unknownAliasIsNotFound() throws Exception {
        HttpResponse<String> response = get("/nope/status");

        assertEquals(404, response.statusCode());
        assertEquals(404, JSON.parseObject(response.body()).getIntValue("retCode"));
    }

    @Test
    @DisplayName("web: the proxy is API-only, so /web/** is not served as static content")
    void webPageIsGone() throws Exception {
        HttpResponse<String> response = get("/web/index.html");

        assertEquals(404, response.statusCode());
        assertTrue(response.headers().firstValue("Content-Type").orElse("").contains("application/json"),
                "the management port must not answer with HTML any more");
        JSONObject body = JSON.parseObject(response.body());
        assertEquals(404, body.getIntValue("retCode"));
        assertTrue(body.getString("retMsg").contains("web"), body.toJSONString());
    }

    @Test
    @DisplayName("root: / returns a JSON hint instead of an HTML page")
    void rootIsJsonHint() throws Exception {
        HttpResponse<String> response = get("/");

        assertEquals(404, response.statusCode());
        JSONObject body = JSON.parseObject(response.body());
        assertEquals(404, body.getIntValue("retCode"));
        assertTrue(body.getString("retMsg").contains("/<database>/<path>"), body.toJSONString());
    }

    @Test
    @DisplayName("forward: a stopped instance is a JSON 503 that names its state")
    void stoppedInstanceIsUnavailable() throws Exception {
        HttpResponse<String> response = get("/stopped/status");

        assertEquals(503, response.statusCode());
        JSONObject body = JSON.parseObject(response.body());
        assertEquals(503, body.getIntValue("retCode"));
        assertEquals("STOPPED", body.getString("state"));
    }

    @Test
    @DisplayName("admin: /admin/databases lists observed state without any catalog file")
    void adminListExposesObservedState() throws Exception {
        HttpResponse<String> response = get("/admin/databases");

        assertEquals(200, response.statusCode());
        JSONObject body = JSON.parseObject(response.body());
        assertTrue(body.getBooleanValue("instanceManagementEnabled"));
        assertTrue(body.getJSONArray("databases").size() >= 2);
        assertNotNull(body.getJSONObject("storage").getString("dataDir"));

        boolean demoRunning = body.getJSONArray("databases").stream()
                .map(item -> (JSONObject) item)
                .anyMatch(item -> "demo".equals(item.getString("alias")) && "RUNNING".equals(item.getString("state")));
        boolean stopped = body.getJSONArray("databases").stream()
                .map(item -> (JSONObject) item)
                .anyMatch(item -> "stopped".equals(item.getString("alias")) && "STOPPED".equals(item.getString("state")));
        assertTrue(demoRunning, "demo should be observed as RUNNING through /health");
        assertTrue(stopped, "stopped should be observed as STOPPED");
    }

    @Test
    @DisplayName("capabilities: provisioning is declared so clients can discover create/destroy")
    void capabilitiesDeclareProvisioning() throws Exception {
        HttpResponse<String> response = get("/capabilities");

        assertEquals(200, response.statusCode());
        JSONObject body = JSON.parseObject(response.body());
        assertEquals("alias", body.getJSONObject("managementForwarding").getString("prefixMode"));
        JSONObject provisioning = body.getJSONObject("provisioning");
        assertNotNull(provisioning);
        assertTrue(provisioning.getBooleanValue("enabled"));
        assertEquals("process", provisioning.getString("mode"));
    }

    @Test
    @DisplayName("status: the proxy reports every database alongside its own state")
    void statusIncludesDatabases() throws Exception {
        HttpResponse<String> response = get("/status");

        assertEquals(200, response.statusCode());
        JSONObject body = JSON.parseObject(response.body());
        assertEquals("proxy", body.getString("role"));
        assertTrue(body.getBooleanValue("instanceManagementEnabled"));
        // demo / stopped 是托管实例，rr 和 flaky 是外部别名
        assertEquals(4, body.getJSONArray("databases").size());

        // rr 的两台后端都开了管理口：backends 里应能看到两个管理 URL
        JSONObject rrBackend = body.getJSONArray("backends").stream()
                .map(item -> (JSONObject) item)
                .filter(item -> "rr".equals(item.getString("alias")))
                .findFirst()
                .orElseThrow();
        assertEquals(2, rrBackend.getJSONArray("targets").size());
    }

    // ------------------------------------------------------------------ helpers

    private static String base() {
        return "http://127.0.0.1:" + proxyPortX;
    }

    private static HttpResponse<String> get(String path) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(base() + path))
                .timeout(Duration.ofSeconds(20))
                .GET()
                .build();
        return CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private static void awaitReady() throws Exception {
        long deadline = System.currentTimeMillis() + 15_000;
        while (System.currentTimeMillis() < deadline) {
            try {
                if (get("/status").statusCode() == 200) {
                    // 首次扫描是异步的，等快照里出现两个实例
                    JSONObject body = JSON.parseObject(get("/admin/databases").body());
                    if (body.getJSONArray("databases").size() >= 2) {
                        return;
                    }
                }
            } catch (Exception ignored) {
                // 端口还没起来
            }
            Thread.sleep(100);
        }
        throw new IllegalStateException("proxy management endpoint did not become ready");
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static void writeInstance(String alias, int mgmtPort) throws IOException {
        Path dir = root.resolve(alias);
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("instance.conf"), """
                data=%s
                data_dir=data
                port=1
                port_x=%d
                pid=instance.pid
                log=logs/server.log
                bind=127.0.0.1
                """.formatted(alias, mgmtPort), StandardCharsets.UTF_8);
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
