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
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 数据服务经 MCP 调用（docs/MCP-PLAN.md 第一步）。
 *
 * <ul>
 *   <li>每个数据服务一个工具 {@code svc_<名字>_<版本>}，inputSchema 由 SQL 占位符生成，没默认值的必填；</li>
 *   <li>{@code call_service} 按名字调用，不给版本取最高版本；</li>
 *   <li>{@code handler: service:<名字>[@<版本>]} 把自定义工具绑到服务上，注册时服务必须存在，保存时写回；</li>
 *   <li>工具执行出错（SQL 错、缺参数、服务不存在）是 {@code isError} 结果，不是 JSON-RPC 错误；</li>
 *   <li>通知回 202 无正文；旧协议版本的 {@code ping} 回 {@code {}}；</li>
 *   <li>数据服务历史里记一行，客户端为 {@code mcp}。</li>
 * </ul>
 */
public class McpServiceToolsTest {

    private static final HttpClient client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    private static DBInstance instance;
    private static String baseUrl;

    @BeforeAll
    static void initAll() throws Exception {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
        ServerConfiguration configuration = new ServerConfiguration();
        configuration.setPort(0);
        configuration.setPortX(0);
        configuration.setData("mem");
        configuration.setLog_level("INFO");
        configuration.setSqlHistory("OFF");
        configuration.setDataServiceHistory("ON");
        instance = new DBInstance(configuration);
        instance.start();
        assertEquals("RUNNING", instance.instanceState.toUpperCase());
        baseUrl = "http://127.0.0.1:" + configuration.getPortX();

        registerService(Map.of(
                "serviceName", "orders",
                "serviceVersion", "1.0",
                "serviceType", "GET",
                "description", "Orders of one customer.",
                "snapshotLimit", "1 hour",
                "sql", "SELECT '${customer}' AS customer, CAST('${limit}' AS INTEGER) AS row_limit",
                "parameters", List.of(Map.of("name", "limit", "defaultValue", "10"))));
        registerService(Map.of(
                "serviceName", "orders",
                "serviceVersion", "1.10",
                "serviceType", "GET",
                "description", "Orders of one customer, newer version.",
                "sql", "SELECT 'v1.10' AS version, '${customer}' AS customer"));
        registerService(Map.of(
                "serviceName", "orders",
                "serviceVersion", "1.9",
                "serviceType", "GET",
                "sql", "SELECT 'v1.9' AS version, '${customer}' AS customer"));
        registerService(Map.of(
                "serviceName", "typed",
                "serviceVersion", "1",
                "serviceType", "GET",
                "sql", "SELECT CAST('${n}' AS INTEGER) * 2 AS doubled, DATE '${day}' AS day, ${flag} AS flag",
                "parameters", List.of(
                        Map.of("name", "n", "type", "integer", "description", "How many units."),
                        Map.of("name", "day", "type", "date", "defaultValue", "2026-01-01"),
                        Map.of("name", "flag", "type", "boolean", "defaultValue", "true"))));
        registerService(Map.of(
                "serviceName", "broken",
                "serviceVersion", "1",
                "serviceType", "POST",
                "sql", "SELECT * FROM no_such_table"));
    }

    @AfterAll
    static void tearDownAll() {
        if (instance != null) {
            instance.stop();
        }
    }

    // ---------------------------------------------------------------- 服务工具

    @Test
    void every_service_is_a_tool_with_its_parameters() throws Exception {
        JSONArray tools = listTools();
        JSONObject tool = findTool(tools, "svc_orders_1.0");
        assertNotNull(tool, "service tool missing: " + names(tools));
        assertTrue(tool.getString("description").startsWith("Orders of one customer."));
        JSONObject schema = tool.getJSONObject("inputSchema");
        JSONObject properties = schema.getJSONObject("properties");
        assertEquals(List.of("customer"), schema.getJSONArray("required").toJavaList(String.class),
                "parameters without a default are required");
        assertEquals("10", properties.getJSONObject("limit").getString("default"));
        assertTrue(properties.containsKey("bypass_cache"));
        assertNotNull(tool.getJSONObject("outputSchema"));
        assertNotNull(findTool(tools, "svc_broken_1"));
        assertNotNull(findTool(tools, "call_service"));
    }

    @Test
    void calling_a_service_tool_runs_the_service() throws Exception {
        JSONObject result = callTool("svc_orders_1.0", Map.of("customer", "c42"));
        assertFalse(result.getBooleanValue("isError"), result.toJSONString());
        JSONObject structured = result.getJSONObject("structuredContent");
        assertEquals("orders", structured.getString("service"));
        assertEquals("1.0", structured.getString("version"));
        assertEquals(List.of("customer", "row_limit"), structured.getJSONArray("columns").toJavaList(String.class));
        assertEquals(1, structured.getIntValue("row_count"));
        JSONArray row = structured.getJSONArray("rows").getJSONArray(0);
        assertEquals("c42", row.getString(0));
        assertEquals(10, row.getIntValue(1), "default parameter value is used");
    }

    @Test
    void second_call_is_cached_unless_bypassed() throws Exception {
        callTool("svc_orders_1.0", Map.of("customer", "cache-me"));
        JSONObject again = callTool("svc_orders_1.0", Map.of("customer", "cache-me"));
        assertTrue(again.getJSONObject("structuredContent").getBooleanValue("cached"), again.toJSONString());
        JSONObject fresh = callTool("svc_orders_1.0", Map.of("customer", "cache-me", "bypass_cache", true));
        assertFalse(fresh.getJSONObject("structuredContent").getBooleanValue("cached"), fresh.toJSONString());
    }

    @Test
    void missing_parameter_is_a_tool_error() throws Exception {
        JSONObject result = callTool("svc_orders_1.0", Map.of());
        assertTrue(result.getBooleanValue("isError"), result.toJSONString());
        assertTrue(text(result).contains("customer"), text(result));
    }

    @Test
    void sql_error_is_a_tool_error_not_a_protocol_error() throws Exception {
        JSONObject response = rpc("tools/call", toolParams("svc_broken_1", Map.of()));
        assertNull(response.get("error"), response.toJSONString());
        JSONObject result = response.getJSONObject("result");
        assertTrue(result.getBooleanValue("isError"));
        assertTrue(text(result).contains("no_such_table"), text(result));

        JSONObject sql = rpc("tools/call", toolParams("run_sql", Map.of("sql", "SELECT * FROM no_such_table")));
        assertNull(sql.get("error"), "run_sql SQL errors are tool errors too: " + sql.toJSONString());
        assertTrue(sql.getJSONObject("result").getBooleanValue("isError"));
    }

    @Test
    void unknown_tool_and_bad_arguments_stay_protocol_errors() throws Exception {
        JSONObject unknown = rpc("tools/call", toolParams("no_such_tool", Map.of()));
        assertEquals(-32602, unknown.getJSONObject("error").getIntValue("code"));
        JSONObject noName = rpc("tools/call", toolParams("call_service", Map.of()));
        assertEquals(-32602, noName.getJSONObject("error").getIntValue("code"), noName.toJSONString());
    }

    // ---------------------------------------------------------------- call_service

    @Test
    void call_service_without_version_takes_the_highest() throws Exception {
        JSONObject result = callTool("call_service",
                Map.of("name", "orders", "parameters", Map.of("customer", "c1")));
        assertFalse(result.getBooleanValue("isError"), result.toJSONString());
        JSONObject structured = result.getJSONObject("structuredContent");
        assertEquals("1.10", structured.getString("version"), "1.10 is higher than 1.9 and 1.0");
        assertEquals("v1.10", structured.getJSONArray("rows").getJSONArray(0).getString(0));

        JSONObject pinned = callTool("call_service",
                Map.of("name", "orders", "version", "1.9", "parameters", Map.of("customer", "c1")));
        assertEquals("1.9", pinned.getJSONObject("structuredContent").getString("version"));
    }

    @Test
    void call_service_for_an_unknown_service_is_a_tool_error() throws Exception {
        JSONObject result = callTool("call_service", Map.of("name", "nope"));
        assertTrue(result.getBooleanValue("isError"));
        assertTrue(text(result).contains("list_services"), text(result));
    }

    @Test
    void list_services_marks_required_parameters_and_names_the_tool() throws Exception {
        JSONObject result = callTool("list_services", Map.of());
        JSONObject orders = null;
        for (Object item : result.getJSONObject("structuredContent").getJSONArray("services")) {
            JSONObject service = (JSONObject) item;
            if ("orders".equals(service.getString("name")) && "1.0".equals(service.getString("version"))) {
                orders = service;
            }
        }
        assertNotNull(orders, result.toJSONString());
        assertEquals("svc_orders_1.0", orders.getString("tool"));
        JSONArray parameters = orders.getJSONArray("parameters");
        assertEquals("customer", parameters.getJSONObject(0).getString("name"));
        assertTrue(parameters.getJSONObject(0).getBooleanValue("required"));
        assertEquals("limit", parameters.getJSONObject(1).getString("name"));
        assertFalse(parameters.getJSONObject(1).getBooleanValue("required"));
        assertEquals("10", parameters.getJSONObject(1).getString("default"));
    }

    // ---------------------------------------------------------------- handler: service:

    @Test
    void custom_tool_bound_to_a_service() throws Exception {
        JSONObject registered = post("/mcp/registerMCPTool", JSON.toJSONString(Map.of(
                "name", "customer_orders",
                "description", "Orders for a customer.",
                "handler", "service:orders@1.0")));
        assertEquals(0, registered.getIntValue("retCode"), registered.toJSONString());

        JSONObject tool = findTool(listTools(), "customer_orders");
        assertNotNull(tool);
        assertEquals(List.of("customer"),
                tool.getJSONObject("inputSchema").getJSONArray("required").toJavaList(String.class),
                "schema is generated from the service when none is given");
        assertFalse(tool.getString("description").contains("only echoes"));

        JSONObject result = callTool("customer_orders", Map.of("customer", "bound"));
        assertFalse(result.getBooleanValue("isError"), result.toJSONString());
        assertEquals("bound", result.getJSONObject("structuredContent").getJSONArray("rows").getJSONArray(0).getString(0));

        // 保存/导出写回 handler，且不写出生成的 schema
        String dump = send("/mcp/dumpMCPTool", null).body();
        assertTrue(dump.contains("service:orders@1.0"), dump);
    }

    @Test
    void binding_to_a_missing_service_is_rejected() throws Exception {
        JSONObject registered = post("/mcp/registerMCPTool", JSON.toJSONString(Map.of(
                "name", "ghost",
                "description", "Bound to nothing.",
                "handler", "service:not_there")));
        assertEquals(-1, registered.getIntValue("retCode"));
        assertTrue(registered.getString("retMsg").contains("not_there"), registered.toJSONString());

        JSONObject unknownHandler = post("/mcp/registerMCPTool", JSON.toJSONString(Map.of(
                "name", "weird",
                "description", "Unknown handler kind.",
                "handler", "shell:rm")));
        assertEquals(-1, unknownHandler.getIntValue("retCode"));
    }

    // ---------------------------------------------------------------- 协议细节

    @Test
    void notification_gets_202_without_body() throws Exception {
        HttpResponse<String> response = send("/mcp", JSON.toJSONString(Map.of(
                "jsonrpc", "2.0", "method", "notifications/initialized")));
        assertEquals(202, response.statusCode());
        assertEquals("", response.body());
    }

    @Test
    void legacy_ping_answers_empty_result() throws Exception {
        JSONObject response = JSON.parseObject(send("/mcp", JSON.toJSONString(Map.of(
                "jsonrpc", "2.0", "id", 9, "method", "ping"))).body());
        assertNull(response.get("error"), response.toJSONString());
        assertNotNull(response.getJSONObject("result"));
    }

    @Test
    void service_call_is_recorded_in_api_history() throws Exception {
        callTool("svc_orders_1.0", Map.of("customer", "history", "bypass_cache", true));
        long deadline = System.currentTimeMillis() + 15_000;
        while (true) {
            JSONObject result = callTool("run_sql", Map.of("sql",
                    "SELECT COUNT(*) FROM " + DBInstance.SYSTEM_CATALOG + ".main.API_HISTORY "
                            + "WHERE ClientIP = 'mcp' AND Path = '/api/1.0/orders' AND RetCode = 200"));
            JSONArray rows = result.getJSONObject("structuredContent").getJSONArray("rows");
            if (rows.getJSONArray(0).getLongValue(0) >= 1) {
                return;
            }
            assertTrue(System.currentTimeMillis() < deadline, "no mcp row in API_HISTORY: " + result.toJSONString());
            Thread.sleep(200);
        }
    }

    // ---------------------------------------------------------------- 参数类型与说明

    @Test
    void typed_parameters_shape_the_schema() throws Exception {
        JSONObject tool = findTool(listTools(), "svc_typed_1");
        assertNotNull(tool);
        JSONObject properties = tool.getJSONObject("inputSchema").getJSONObject("properties");
        assertEquals("integer", properties.getJSONObject("n").getString("type"));
        assertEquals("How many units.", properties.getJSONObject("n").getString("description"));
        assertEquals("string", properties.getJSONObject("day").getString("type"));
        assertEquals("date", properties.getJSONObject("day").getString("format"));
        assertEquals("2026-01-01", properties.getJSONObject("day").getString("default"));
        assertEquals("boolean", properties.getJSONObject("flag").getString("type"));
        assertEquals(Boolean.TRUE, properties.getJSONObject("flag").get("default"));
        assertEquals(List.of("n"), tool.getJSONObject("inputSchema").getJSONArray("required").toJavaList(String.class));
    }

    @Test
    void typed_arguments_are_checked_on_every_path() throws Exception {
        JSONObject ok = callTool("svc_typed_1", Map.of("n", 21));
        assertFalse(ok.getBooleanValue("isError"), ok.toJSONString());
        assertEquals(42, ok.getJSONObject("structuredContent").getJSONArray("rows").getJSONArray(0).getIntValue(0));

        JSONObject bad = callTool("svc_typed_1", Map.of("n", "21; DROP TABLE x"));
        assertTrue(bad.getBooleanValue("isError"), bad.toJSONString());
        assertTrue(text(bad).contains("Invalid parameter n"), text(bad));

        JSONObject badDate = callTool("svc_typed_1", Map.of("n", 1, "day", "yesterday"));
        assertTrue(text(badDate).contains("Invalid parameter day"), text(badDate));

        // HTTP 调用同样检查
        HttpResponse<String> http = client.send(HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/api/1/typed?n=abc")).GET().build(), HttpResponse.BodyHandlers.ofString());
        JSONObject body = JSON.parseObject(http.body());
        assertEquals(-1, body.getIntValue("retCode"), http.body());
        assertTrue(body.getString("retMsg").contains("must be an integer"), http.body());
    }

    @Test
    void bad_type_declarations_are_rejected_at_registration() throws Exception {
        JSONObject unknownType = post("/api/registerService", JSON.toJSONString(Map.of(
                "serviceName", "badtype", "serviceVersion", "1", "serviceType", "GET",
                "sql", "SELECT '${a}'",
                "parameters", List.of(Map.of("name", "a", "type", "int")))));
        assertEquals(-1, unknownType.getIntValue("retCode"), unknownType.toJSONString());
        assertTrue(unknownType.getString("retMsg").contains("type of parameter a"), unknownType.toJSONString());

        JSONObject badDefault = post("/api/registerService", JSON.toJSONString(Map.of(
                "serviceName", "baddefault", "serviceVersion", "1", "serviceType", "GET",
                "sql", "SELECT '${a}'",
                "parameters", List.of(Map.of("name", "a", "type", "integer", "defaultValue", "")))));
        assertEquals(-1, badDefault.getIntValue("retCode"), badDefault.toJSONString());
    }

    @Test
    void declarations_survive_the_service_list_and_dump() throws Exception {
        String list = client.send(HttpRequest.newBuilder().uri(URI.create(baseUrl + "/api/listRegisteredService"))
                .GET().build(), HttpResponse.BodyHandlers.ofString()).body();
        String dump = send("/api/dumpRegisteredService", null).body();
        for (String text : List.of(list, dump)) {
            assertTrue(text.contains("\"How many units.\""), text);
            assertTrue(text.contains("\"type\":\"integer\""), text);
        }
        JSONObject services = callTool("list_services", Map.of()).getJSONObject("structuredContent");
        for (Object item : services.getJSONArray("services")) {
            JSONObject service = (JSONObject) item;
            if ("typed".equals(service.getString("name"))) {
                JSONObject n = service.getJSONArray("parameters").getJSONObject(0);
                assertEquals("integer", n.getString("type"));
                assertEquals("How many units.", n.getString("description"));
                return;
            }
        }
        throw new AssertionError("typed service missing from list_services");
    }

    // ---------------------------------------------------------------- run_sql 行数上限

    @Test
    void run_sql_returns_1000_rows_by_default() throws Exception {
        JSONObject capped = callTool("run_sql", Map.of("sql", "SELECT * FROM range(1500)"))
                .getJSONObject("structuredContent");
        assertEquals(1000, capped.getIntValue("row_count"));
        assertTrue(capped.getBooleanValue("truncated"));

        JSONObject all = callTool("run_sql", Map.of("sql", "SELECT * FROM range(1500)", "max_rows", 0))
                .getJSONObject("structuredContent");
        assertEquals(1500, all.getIntValue("row_count"));
        assertFalse(all.getBooleanValue("truncated"));

        JSONObject tool = findTool(listTools(), "run_sql");
        assertTrue(tool.getString("description").contains("At most 1000 rows"), tool.getString("description"));
    }

    // ---------------------------------------------------------------- 工具函数

    private static void registerService(Map<String, Object> service) throws Exception {
        JSONObject response = post("/api/registerService", JSON.toJSONString(service));
        assertEquals(0, response.getIntValue("retCode"), "registerService failed: " + response);
    }

    private static HttpResponse<String> send(String path, String body) throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + path))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .POST(body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body))
                .build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private static JSONObject post(String path, String body) throws Exception {
        HttpResponse<String> response = send(path, body);
        assertEquals(200, response.statusCode(), "POST " + path + " -> " + response.body());
        return JSON.parseObject(response.body());
    }

    private static JSONObject rpc(String method, JSONObject params) throws Exception {
        JSONObject request = new JSONObject();
        request.put("jsonrpc", "2.0");
        request.put("id", 1);
        request.put("method", method);
        JSONObject meta = new JSONObject();
        meta.put("io.modelcontextprotocol/protocolVersion", "2026-07-28");
        params.put("_meta", meta);
        request.put("params", params);
        return post("/mcp", request.toJSONString());
    }

    private static JSONObject toolParams(String name, Map<String, ?> arguments) {
        JSONObject params = new JSONObject();
        params.put("name", name);
        params.put("arguments", new JSONObject(arguments));
        return params;
    }

    private static JSONObject callTool(String name, Map<String, ?> arguments) throws Exception {
        JSONObject response = rpc("tools/call", toolParams(name, arguments));
        assertNull(response.get("error"), name + " -> " + response.toJSONString());
        return response.getJSONObject("result");
    }

    private static JSONArray listTools() throws Exception {
        return rpc("tools/list", new JSONObject()).getJSONObject("result").getJSONArray("tools");
    }

    private static JSONObject findTool(JSONArray tools, String name) {
        for (int i = 0; i < tools.size(); i++) {
            if (name.equals(tools.getJSONObject(i).getString("name"))) {
                return tools.getJSONObject(i);
            }
        }
        return null;
    }

    private static List<String> names(JSONArray tools) {
        return tools.stream().map(t -> ((JSONObject) t).getString("name")).toList();
    }

    private static String text(JSONObject result) {
        return result.getJSONArray("content").getJSONObject(0).getString("text");
    }
}
