package org.slackerdb.dbserver.test;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.modern.client.transport.HttpClientMcpTransport;
import io.modelcontextprotocol.spec.McpSchema;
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
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 用官方 MCP Java SDK 当客户端，连真实的 {@code /mcp}。
 *
 * <p>其余 MCP 测试都是手写 JSON-RPC，只能证明"服务器按我们理解的规范回话"；
 * 这里证明真实客户端能握手、列工具、调工具、收到工具错误——两种协议都走一遍：
 * 旧客户端（{@code initialize} 握手，2025-11-25 及以前）和 2026-07-28 的无状态客户端。</p>
 */
public class McpSdkClientTest {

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
        configuration.setDataServiceHistory("OFF");
        instance = new DBInstance(configuration);
        instance.start();
        assertEquals("RUNNING", instance.instanceState.toUpperCase());
        baseUrl = "http://127.0.0.1:" + configuration.getPortX();

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/api/registerService"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.toJSONString(Map.of(
                        "serviceName", "greeting",
                        "serviceVersion", "1",
                        "serviceType", "GET",
                        "description", "Greets someone.",
                        "sql", "SELECT 'hello ' || '${who}' AS greeting"))))
                .build();
        HttpResponse<String> response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(0, JSON.parseObject(response.body()).getIntValue("retCode"), response.body());
    }

    @AfterAll
    static void tearDownAll() {
        if (instance != null) {
            instance.stop();
        }
    }

    @Test
    void legacy_client_handshake_tools_and_errors() {
        HttpClientStreamableHttpTransport transport = HttpClientStreamableHttpTransport.builder(baseUrl)
                .endpoint("/mcp")
                .build();
        try (McpSyncClient client = McpClient.sync(transport).requestTimeout(Duration.ofSeconds(30)).build()) {
            McpSchema.InitializeResult init = client.initialize();
            assertTrue(init.serverInfo().name().startsWith("SlackerDB"), "server name: " + init.serverInfo().name());
            assertNotNull(client.ping(), "ping answers for legacy clients");

            List<String> names = client.listTools().tools().stream().map(McpSchema.Tool::name).toList();
            assertTrue(names.contains("run_sql"), names.toString());
            assertTrue(names.contains("call_service"), names.toString());
            assertTrue(names.contains("svc_greeting_1"), names.toString());

            McpSchema.CallToolResult greeting = client.callTool(
                    new McpSchema.CallToolRequest("svc_greeting_1", Map.of("who", "sdk")));
            assertFalse(Boolean.TRUE.equals(greeting.isError()), greeting.toString());
            assertTrue(text(greeting.content().get(0)).contains("hello sdk"), greeting.toString());

            McpSchema.CallToolResult sql = client.callTool(
                    new McpSchema.CallToolRequest("run_sql", Map.of("sql", "SELECT 41 + 1 AS answer")));
            assertFalse(Boolean.TRUE.equals(sql.isError()), sql.toString());
            assertTrue(text(sql.content().get(0)).contains("42"), sql.toString());

            McpSchema.CallToolResult failed = client.callTool(
                    new McpSchema.CallToolRequest("run_sql", Map.of("sql", "SELECT * FROM no_such_table")));
            assertTrue(Boolean.TRUE.equals(failed.isError()), "SQL errors come back as tool errors: " + failed);
            assertTrue(text(failed.content().get(0)).contains("no_such_table"), failed.toString());
        }
    }

    @Test
    void modern_client_lists_and_calls_tools() {
        HttpClientMcpTransport transport = HttpClientMcpTransport.builder(baseUrl + "/mcp").build();
        io.modelcontextprotocol.modern.client.McpSyncClient client =
                io.modelcontextprotocol.modern.client.McpClient.sync(transport).build();

        assertNotNull(client.discover());

        List<String> names = client.listTools().list().tools().stream()
                .map(io.modelcontextprotocol.modern.McpSchema.Tool::name).toList();
        assertTrue(names.contains("svc_greeting_1"), names.toString());

        io.modelcontextprotocol.modern.McpSchema.CallToolResult greeting =
                client.tool("call_service").arguments(Map.of("name", "greeting", "parameters", Map.of("who", "modern")))
                        .call();
        assertFalse(Boolean.TRUE.equals(greeting.isError()), greeting.toString());
        JSONObject structured = JSONObject.from(greeting.structuredContent());
        assertEquals("hello modern", structured.getJSONArray("rows").getJSONArray(0).getString(0));

        io.modelcontextprotocol.modern.McpSchema.CallToolResult missing =
                client.tool("svc_greeting_1").arguments(Map.of()).call();
        assertTrue(Boolean.TRUE.equals(missing.isError()), "missing parameter is a tool error: " + missing);
    }

    private static String text(Object content) {
        if (content instanceof McpSchema.TextContent textContent) {
            return textContent.text();
        }
        return String.valueOf(content);
    }
}
