package org.slackerdb.dbserver.test;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.slackerdb.dbserver.configuration.ServerConfiguration;
import org.slackerdb.dbserver.server.DBInstance;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code mcp_service_tools=NONE} 与配置文件里的 {@code handler: service:}。
 *
 * <p>配置文件在服务注册之前加载：绑定到一个当时还不存在的服务不能让工具丢掉，
 * 服务注册后工具就能用，且 schema 按服务当前的参数生成。</p>
 */
public class McpServiceToolsConfigTest {

    private static final HttpClient client = HttpClient.newHttpClient();
    private static DBInstance instance;
    private static String baseUrl;
    private static Path tempDir;

    @BeforeAll
    static void initAll() throws Exception {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
        tempDir = Files.createTempDirectory("slackerdb-mcp-svc-config");
        Path config = tempDir.resolve("tools.mcp");
        Files.writeString(config, """
                {
                  "tools": [
                    { "name": "stock_level", "description": "Stock level of one item.",
                      "handler": "service:stock" }
                  ]
                }
                """);
        ServerConfiguration configuration = new ServerConfiguration();
        configuration.setPort(0);
        configuration.setPortX(0);
        configuration.setData("mem");
        configuration.setLog_level("INFO");
        configuration.setSqlHistory("OFF");
        configuration.setDataServiceHistory("OFF");
        configuration.setMcpConfig(config.toString());
        configuration.setMcpServiceTools("none");
        configuration.setMcpMaxRows("5");
        instance = new DBInstance(configuration);
        instance.start();
        baseUrl = "http://127.0.0.1:" + configuration.getPortX();

        JSONObject registered = post("/api/registerService", JSON.toJSONString(Map.of(
                "serviceName", "stock",
                "serviceVersion", "2",
                "serviceType", "GET",
                "sql", "SELECT '${item}' AS item, 7 AS level")));
        assertEquals(0, registered.getIntValue("retCode"), registered.toJSONString());
    }

    @AfterAll
    static void tearDownAll() throws Exception {
        if (instance != null) {
            instance.stop();
        }
        if (tempDir != null) {
            try (var paths = Files.walk(tempDir)) {
                paths.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
    }

    @Test
    void none_hides_service_tools_but_call_service_works() throws Exception {
        JSONArray tools = rpc("tools/list", new JSONObject()).getJSONObject("result").getJSONArray("tools");
        List<String> names = tools.stream().map(t -> ((JSONObject) t).getString("name")).toList();
        assertFalse(names.contains("svc_stock_2"), names.toString());
        assertTrue(names.contains("call_service"), names.toString());

        JSONObject result = callTool("call_service", Map.of("name", "stock", "parameters", Map.of("item", "bolt")));
        assertFalse(result.getBooleanValue("isError"), result.toJSONString());
        assertEquals("bolt", result.getJSONObject("structuredContent").getJSONArray("rows").getJSONArray(0).getString(0));

        JSONObject services = callTool("list_services", Map.of()).getJSONObject("structuredContent");
        JSONObject stock = services.getJSONArray("services").getJSONObject(0);
        assertNull(stock.get("tool"), "no per-service tool to name when they are off");
        assertTrue(services.getString("hint").contains("call_service"));
    }

    @Test
    void config_binding_to_a_service_registered_later_works() throws Exception {
        JSONArray tools = rpc("tools/list", new JSONObject()).getJSONObject("result").getJSONArray("tools");
        JSONObject tool = null;
        for (Object item : tools) {
            if ("stock_level".equals(((JSONObject) item).getString("name"))) {
                tool = (JSONObject) item;
            }
        }
        assertNotNull(tool, "the configured tool survives its service not existing yet");
        assertEquals(List.of("item"), tool.getJSONObject("inputSchema").getJSONArray("required").toJavaList(String.class));

        JSONObject result = callTool("stock_level", Map.of("item", "nut"));
        assertFalse(result.getBooleanValue("isError"), result.toJSONString());
        assertEquals(7, result.getJSONObject("structuredContent").getJSONArray("rows").getJSONArray(0).getIntValue(1));
    }

    @Test
    void invalid_setting_is_rejected() throws Exception {
        ServerConfiguration configuration = new ServerConfiguration();
        assertThrows(RuntimeException.class, () -> configuration.setMcpServiceTools("some"));
        assertThrows(RuntimeException.class, () -> configuration.setMcpMaxRows("-1"));
        assertThrows(RuntimeException.class, () -> configuration.setMcpMaxRows("many"));
        assertEquals(1000, configuration.getMcpMaxRows(), "default");
    }

    @Test
    void configured_row_limit_applies_to_run_sql() throws Exception {
        JSONObject result = callTool("run_sql", Map.of("sql", "SELECT * FROM range(10)"))
                .getJSONObject("structuredContent");
        assertEquals(5, result.getIntValue("row_count"));
        assertTrue(result.getBooleanValue("truncated"));
        JSONObject wider = callTool("run_sql", Map.of("sql", "SELECT * FROM range(10)", "max_rows", 8))
                .getJSONObject("structuredContent");
        assertEquals(8, wider.getIntValue("row_count"));
    }

    private static JSONObject post(String path, String body) throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), response.body());
        return JSON.parseObject(response.body());
    }

    private static JSONObject rpc(String method, JSONObject params) throws Exception {
        JSONObject meta = new JSONObject();
        meta.put("io.modelcontextprotocol/protocolVersion", "2026-07-28");
        params.put("_meta", meta);
        JSONObject request = new JSONObject();
        request.put("jsonrpc", "2.0");
        request.put("id", 1);
        request.put("method", method);
        request.put("params", params);
        return post("/mcp", request.toJSONString());
    }

    private static JSONObject callTool(String name, Map<String, ?> arguments) throws Exception {
        JSONObject params = new JSONObject();
        params.put("name", name);
        params.put("arguments", new JSONObject(arguments));
        JSONObject response = rpc("tools/call", params);
        assertNull(response.get("error"), response.toJSONString());
        return response.getJSONObject("result");
    }
}
