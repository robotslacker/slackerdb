package org.slackerdb.dbdesk.access.http;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * dbserver 管理口的客户端（契约 S-1 / S-2 / S-3 / S-4）。
 *
 * <p><b>这一层不认识 Vaadin，也不认识 JDBC</b>：只发 HTTP、只回 record。视图拿到的是
 * {@link Capabilities}/{@link Health}/{@link SessionInfo}，不是 JSON。M1 起用 ArchUnit 守这条边界。</p>
 *
 * <p><b>为什么用 {@link HttpClient}</b>：JDK 自带、无额外依赖（不让控制台为了几个 GET 引入
 * OkHttp/Feign）。HTTP/1.1 足够，管理口是本机/内网短连接。</p>
 *
 * <p><b>字段容忍</b>：严格按契约"字段只增不减"解析 —— 缺字段给默认值、未知字段直接忽略
 * （不绑定 POJO 就是为了这个）。</p>
 */
public final class ManagementClient implements AutoCloseable {

    private static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(5);

    private final String baseUrl;
    private final Duration timeout;
    private final HttpClient httpClient;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public ManagementClient(String baseUrl) {
        this(baseUrl, DEFAULT_TIMEOUT);
    }

    public ManagementClient(String baseUrl, Duration timeout) {
        this.baseUrl = stripTrailingSlash(baseUrl);
        this.timeout = timeout;
        this.httpClient = HttpClient.newBuilder().connectTimeout(timeout).build();
    }

    public String baseUrl() {
        return baseUrl;
    }

    // ------------------------------------------------------------- 契约端点

    /** S-1：能力声明。启动时**只调一次**，之后菜单/按钮都由它决定。 */
    public Capabilities capabilities() throws ManagementException {
        JsonNode root = getJson("/capabilities");
        JsonNode server = root.path("server");
        JsonNode ports = root.path("ports");
        JsonNode features = root.path("features");

        Capabilities.Features featureSet = new Capabilities.Features(
                bool(features, "dataService"),
                bool(features, "mcp"),
                bool(features, "plugins"),
                bool(features, "sqlRepl"),
                bool(features, "copyOut"),
                bool(features, "sqlHistory"),
                bool(features, "apiHistory"),
                bool(features, "definitions"));

        List<Capabilities.Plugin> plugins = new ArrayList<>();
        JsonNode pluginArray = root.path("plugins");
        if (pluginArray.isArray()) {
            for (JsonNode plugin : pluginArray) {
                JsonNode contributes = plugin.path("contributes");
                boolean etl = bool(contributes.path("capabilities"), "etl") || bool(contributes, "etl");
                plugins.add(new Capabilities.Plugin(text(plugin, "id"), text(plugin, "state"), etl));
            }
        }

        Map<String, String> contracts = new LinkedHashMap<>();
        JsonNode contractNode = root.path("contracts");
        if (contractNode.isObject()) {
            contractNode.properties().forEach(entry ->
                    contracts.put(entry.getKey(), entry.getValue().asText()));
        }

        return new Capabilities(
                integer(root, "apiVersion", 0),
                text(server, "name"),
                text(server, "version"),
                longValue(server, "pid"),
                integer(ports, "pg", 0),
                integer(ports, "management", 0),
                bool(ports, "managementEnabled"),
                text(root, "accessMode"),
                featureSet,
                List.copyOf(plugins),
                Map.copyOf(contracts));
    }

    /** S-3：轻量存活（状态栏 2 s 轮询用）。 */
    public Health health() throws ManagementException {
        JsonNode root = getJson("/health");
        return new Health(
                text(root, "status"),
                text(root, "database"),
                text(root, "management"),
                text(root, "instanceState"),
                longValue(root, "ts"));
    }

    /** S-2：会话列表（只含 pgwire；WS/REPL 尚未纳入）。 */
    public List<SessionInfo> sessions() throws ManagementException {
        JsonNode root = getJson("/status");
        JsonNode array = root.path("sessions");
        if (!array.isArray()) {
            return List.of();
        }
        List<SessionInfo> sessions = new ArrayList<>(array.size());
        for (JsonNode item : array) {
            sessions.add(new SessionInfo(
                    longValue(item, "id"),
                    text(item, "type"),
                    text(item, "connectedTime"),
                    text(item, "clientIp"),
                    text(item, "applicationName"),
                    text(item, "database"),
                    text(item, "status"),
                    text(item, "executingFunction"),
                    text(item, "executingSql")));
        }
        return List.copyOf(sessions);
    }

    /**
     * S-4：终止会话。
     *
     * @return {@code true} 表示服务端确认终止；{@code false} 表示它说没杀成
     * @throws ManagementException 404（会话不存在）/ 连不上 / 5xx
     */
    public boolean killSession(long sessionId) throws ManagementException {
        HttpRequest request = HttpRequest.newBuilder(uri("/sessions/" + sessionId + "/kill"))
                .timeout(timeout)
                .POST(HttpRequest.BodyPublishers.noBody())
                .build();
        JsonNode root = send(request);
        return bool(root, "killed");
    }

    // ---------------------------------------------------------------- 传输

    private JsonNode getJson(String path) throws ManagementException {
        HttpRequest request = HttpRequest.newBuilder(uri(path)).timeout(timeout).GET().build();
        return send(request);
    }

    private JsonNode send(HttpRequest request) throws ManagementException {
        HttpResponse<String> response;
        try {
            response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new ManagementException("调用管理口失败：" + request.uri(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ManagementException("调用管理口被中断：" + request.uri(), e);
        }

        String body = response.body() == null ? "" : response.body();
        if (response.statusCode() / 100 != 2) {
            throw errorFrom(response.statusCode(), body);
        }
        try {
            return objectMapper.readTree(body);
        } catch (RuntimeException e) {
            throw new ManagementException("管理口返回的不是合法 JSON（" + response.statusCode() + "）："
                    + abbreviate(body), e);
        }
    }

    private ManagementException errorFrom(int status, String body) {
        int retCode = status;
        String retMsg = null;
        try {
            JsonNode root = objectMapper.readTree(body);
            retCode = integer(root, "retCode", status);
            retMsg = text(root, "retMsg");
        } catch (RuntimeException ignored) {
            // 错误体不是 JSON（例如代理返回 HTML）——保留 HTTP 状态码就够定位了
        }
        return new ManagementException("管理口返回 " + status, status, retCode, retMsg);
    }

    private URI uri(String path) {
        return URI.create(baseUrl + path);
    }

    private static String stripTrailingSlash(String value) {
        String trimmed = value == null ? "" : value.strip();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    private static String abbreviate(String body) {
        String singleLine = body.replaceAll("\\s+", " ");
        return singleLine.length() <= 200 ? singleLine : singleLine.substring(0, 200) + "…";
    }

    // ----------------------------------------------------------- JSON 小工具

    private static String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isMissingNode() || value.isNull() ? null : value.asText();
    }

    private static int integer(JsonNode node, String field, int fallback) {
        JsonNode value = node.path(field);
        return value.isNumber() ? value.asInt() : fallback;
    }

    private static long longValue(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isNumber() ? value.asLong() : 0L;
    }

    private static boolean bool(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isBoolean() && value.asBoolean();
    }

    @Override
    public void close() {
        httpClient.close();
    }
}
