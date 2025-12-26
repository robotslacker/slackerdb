package org.slackerdb.dbserver.test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;
import java.util.TimeZone;

import org.slackerdb.dbserver.configuration.ServerConfiguration;
import org.slackerdb.dbserver.server.DBInstance;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Integration tests for SimpleMcpServer MCP endpoints.
 * Starts an embedded server on a random port before all tests.
 */
public class MCPTest {
    private static final ObjectMapper mapper = new ObjectMapper();
    private static final HttpClient client = HttpClient.newHttpClient();

    static int dbPort;
    static int dbPortX;
    static String baseUrl;
    static DBInstance dbInstance ;

    @BeforeAll
    static void initAll() throws Exception {
        // 强制使用UTC时区，以避免时区问题在PG和后端数据库中不一致的行为
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));

        // 修改默认的db启动端口
        ServerConfiguration serverConfiguration = new ServerConfiguration();
        serverConfiguration.setPort(0);
        serverConfiguration.setPortX(0);
        serverConfiguration.setData("mem");
        serverConfiguration.setLog_level("INFO");
        serverConfiguration.setSqlHistory("OFF");
        serverConfiguration.setDataServiceHistory("ON");
        dbPort = serverConfiguration.getPort();
        dbPortX  = serverConfiguration.getPortX();

        // 初始化数据库
        dbInstance = new DBInstance(serverConfiguration);
        dbInstance.start();

        baseUrl = "http://127.0.0.1:" + dbPortX;

        assert dbInstance.instanceState.equalsIgnoreCase("RUNNING");
        System.out.println("TEST:: Server started successful ...");

        // 注册测试所需的工具、资源和服务
        // 服务器启动时不会带有任何示例，所有需要用到的tool、resource均需要在测试准备的时候通过registertool、registerresource等添加
        registerTestTools();
        registerTestResources();
        registerTestServices();
    }

    private static void registerTestTools() throws Exception {
        // Register echo tool
        Map<String, Object> echoTool = Map.of(
            "name", "echo",
            "description", "Echo back the input text",
            "inputSchema", Map.of(
                "type", "object",
                "properties", Map.of(
                    "text", Map.of(
                        "type", "string",
                        "description", "The text to echo back"
                    )
                ),
                "required", java.util.List.of("text")
            ),
            "category", "utility"
        );
        
        String requestBody = mapper.writeValueAsString(echoTool);
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/mcp/registerMCPTool"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(requestBody))
                .build();
        
        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode());
        
        JsonNode resp = mapper.readTree(response.body());
        assertEquals(0, resp.get("retCode").asInt());
        assertEquals("Tool registered successfully", resp.get("retMsg").asText());
        
        System.out.println("TEST:: Registered echo tool");
    }
    
    private static void registerTestResources() throws Exception {
        // Register example.txt resource
        Map<String, Object> exampleResource = Map.of(
            "uri", "file:///example.txt",
            "name", "Example File",
            "description", "A simple text file for demonstration",
            "mimeType", "text/plain",
            "contents", "Hello, MCP!",
            "category", "example"
        );
        
        String requestBody = mapper.writeValueAsString(exampleResource);
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/mcp/registerMCPResource"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(requestBody))
                .build();
        
        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode());
        
        JsonNode resp = mapper.readTree(response.body());
        assertEquals(0, resp.get("retCode").asInt());
        assertEquals("Resource registered successfully", resp.get("retMsg").asText());
        
        System.out.println("TEST:: Registered example.txt resource");
    }
    
    private static void registerTestServices() throws Exception {
        // Register query_inventory service
        Map<String, Object> queryInventoryService = Map.of(
            "name", "query_inventory",
            "version", "1.0",
            "method", "GET",
            "description", "查询仓库库存水平，可以按仓库ID和产品ID过滤",
            "category", "database",
            "capabilities", java.util.List.of("query", "filter", "aggregate", "report"),
            "use_cases", java.util.List.of("inventory_check", "stock_analysis", "reorder_planning"),
            "parameters", java.util.List.of(
                Map.of("name", "warehouse_id", "type", "string", "required", false, "description", "仓库ID"),
                Map.of("name", "product_id", "type", "string", "required", false, "description", "产品ID")
            ),
            "examples", java.util.List.of(
                Map.of("user_query", "查看仓库A的库存", "parameters", Map.of("warehouse_id", "A")),
                Map.of("user_query", "查看产品P123在所有仓库的库存", "parameters", Map.of("product_id", "P123"))
            )
        );
        
        String requestBody = mapper.writeValueAsString(queryInventoryService);
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/mcp/registerMCPService"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(requestBody))
                .build();
        
        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode());
        
        JsonNode resp = mapper.readTree(response.body());
        assertEquals(0, resp.get("retCode").asInt());
        assertEquals("Service registered successfully", resp.get("retMsg").asText());
        
        System.out.println("TEST:: Registered query_inventory service");
    }

    @AfterAll
    static void tearDownAll() {
        System.out.println("TEST:: Will shutdown server ...");
        System.out.println("TEST:: Active sessions : " +  dbInstance.activeSessions);
        dbInstance.stop();
        System.out.println("TEST:: Server stopped successful.");
        assert dbInstance.instanceState.equalsIgnoreCase("IDLE");
    }

    @Test
    void testToolsList() throws Exception {
        String requestBody = mapper.writeValueAsString(Map.of(
                "jsonrpc", "2.0",
                "id", 1,
                "method", "tools/list"
        ));

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/jsonrpc"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(requestBody))
                .build();

        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode());

        JsonNode resp = mapper.readTree(response.body());
        assertEquals("2.0", resp.get("jsonrpc").asText());
        assertEquals(1, resp.get("id").asInt());
        assertTrue(resp.has("result"));
        JsonNode tools = resp.get("result").get("tools");
        assertTrue(tools.isArray());
        // At least the echo tool should be present
        boolean foundEcho = false;
        for (JsonNode tool : tools) {
            if ("echo".equals(tool.get("name").asText())) {
                foundEcho = true;
                assertEquals("Echo back the input text", tool.get("description").asText());
                assertTrue(tool.has("inputSchema"));
                break;
            }
        }
        assertTrue(foundEcho, "Echo tool not found in tools/list");
    }

    @Test
    void testToolsCall() throws Exception {
        String requestBody = mapper.writeValueAsString(Map.of(
                "jsonrpc", "2.0",
                "id", 2,
                "method", "tools/call",
                "params", Map.of(
                        "name", "echo",
                        "arguments", Map.of("text", "Hello MCP")
                )
        ));

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/jsonrpc"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(requestBody))
                .build();

        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode());

        JsonNode resp = mapper.readTree(response.body());
        assertEquals("2.0", resp.get("jsonrpc").asText());
        assertEquals(2, resp.get("id").asInt());
        assertTrue(resp.has("result"));
        JsonNode result = resp.get("result");
        
        // 默认工具处理程序返回格式: {"status":"registered","tool":"echo","arguments":{"text":"Hello MCP"}}
        // 检查是否包含预期的结构
        assertTrue(result.has("status"));
        assertEquals("registered", result.get("status").asText());
        assertTrue(result.has("tool"));
        assertEquals("echo", result.get("tool").asText());
        assertTrue(result.has("arguments"));
        JsonNode arguments = result.get("arguments");
        assertTrue(arguments.has("text"));
        assertEquals("Hello MCP", arguments.get("text").asText());
    }

    @Test
    void testResourcesList() throws Exception {
        String requestBody = mapper.writeValueAsString(Map.of(
                "jsonrpc", "2.0",
                "id", 3,
                "method", "resources/list"
        ));

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/jsonrpc"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(requestBody))
                .build();

        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode());

        JsonNode resp = mapper.readTree(response.body());
        assertEquals("2.0", resp.get("jsonrpc").asText());
        assertEquals(3, resp.get("id").asInt());
        assertTrue(resp.has("result"));
        JsonNode resources = resp.get("result").get("resources");
        assertTrue(resources.isArray());
        boolean foundExample = false;
        for (JsonNode res : resources) {
            if ("file:///example.txt".equals(res.get("uri").asText())) {
                foundExample = true;
                assertEquals("Example File", res.get("name").asText());
                assertEquals("A simple text file for demonstration", res.get("description").asText());
                assertEquals("text/plain", res.get("mimeType").asText());
                break;
            }
        }
        assertTrue(foundExample, "Example resource not found in resources/list");
    }

    @Test
    void testResourcesRead() throws Exception {
        String requestBody = mapper.writeValueAsString(Map.of(
                "jsonrpc", "2.0",
                "id", 4,
                "method", "resources/read",
                "params", Map.of("uri", "file:///example.txt")
        ));

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/jsonrpc"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(requestBody))
                .build();

        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode());

        JsonNode resp = mapper.readTree(response.body());
        assertEquals("2.0", resp.get("jsonrpc").asText());
        assertEquals(4, resp.get("id").asInt());
        assertTrue(resp.has("result"));
        JsonNode contents = resp.get("result").get("contents");
        assertEquals("Hello, MCP!", contents.asText());
    }

    @Test
    void testInvalidToolCall() throws Exception {
        String requestBody = mapper.writeValueAsString(Map.of(
                "jsonrpc", "2.0",
                "id", 5,
                "method", "tools/call",
                "params", Map.of(
                        "name", "nonexistent",
                        "arguments", Map.of()
                )
        ));

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/jsonrpc"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(requestBody))
                .build();

        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode()); // JSON-RPC error still returns 200

        JsonNode resp = mapper.readTree(response.body());
        assertEquals("2.0", resp.get("jsonrpc").asText());
        assertEquals(5, resp.get("id").asInt());
        assertTrue(resp.has("error"));
        assertEquals(-32601, resp.get("error").get("code").asInt());
        assertEquals("Tool not found", resp.get("error").get("message").asText());
    }

    @Test
    void testInvalidMethod() throws Exception {
        String requestBody = mapper.writeValueAsString(Map.of(
                "jsonrpc", "2.0",
                "id", 6,
                "method", "unknown.method"
        ));

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/jsonrpc"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(requestBody))
                .build();

        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode());

        JsonNode resp = mapper.readTree(response.body());
        assertEquals("2.0", resp.get("jsonrpc").asText());
        assertEquals(6, resp.get("id").asInt());
        assertTrue(resp.has("error"));
        assertEquals(-32601, resp.get("error").get("code").asInt());
        assertEquals("Method not found", resp.get("error").get("message").asText());
    }

    @Test
    void testServicesList() throws Exception {
        String requestBody = mapper.writeValueAsString(Map.of(
                "jsonrpc", "2.0",
                "id", 7,
                "method", "services/list"
        ));

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/jsonrpc"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(requestBody))
                .build();

        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode());

        JsonNode resp = mapper.readTree(response.body());
        assertEquals("2.0", resp.get("jsonrpc").asText());
        assertEquals(7, resp.get("id").asInt());
        assertTrue(resp.has("result"));
        JsonNode services = resp.get("result").get("services");
        assertTrue(services.isArray());
        
        // Check for the example query_inventory service
        boolean foundQueryInventory = false;
        for (JsonNode service : services) {
            if ("query_inventory".equals(service.get("name").asText())) {
                foundQueryInventory = true;
                assertEquals("查询仓库库存水平，可以按仓库ID和产品ID过滤", service.get("description").asText());
                assertEquals("database", service.get("category").asText());
                
                // Check capabilities
                JsonNode capabilities = service.get("capabilities");
                assertTrue(capabilities.isArray());
                assertEquals(4, capabilities.size());
                
                // Check parameters
                JsonNode parameters = service.get("parameters");
                assertTrue(parameters.isArray());
                assertEquals(2, parameters.size());
                
                // Check examples
                JsonNode examples = service.get("examples");
                assertTrue(examples.isArray());
                assertEquals(2, examples.size());
                break;
            }
        }
        assertTrue(foundQueryInventory, "query_inventory service not found in services/list");
    }

    @Test
    void testRegisterMCPService() throws Exception {
        // Register a new service via HTTP API
        Map<String, Object> serviceDef = Map.of(
                "name", "test_service",
                "version", "1.0",
                "method", "GET",
                "description", "A test service for unit testing",
                "category", "test",
                "capabilities", java.util.List.of("test capability 1", "test capability 2"),
                "use_cases", java.util.List.of("test use case 1", "test use case 2"),
                "parameters", java.util.List.of(
                        Map.of("name", "param1", "type", "string", "required", true, "description", "First parameter"),
                        Map.of("name", "param2", "type", "number", "required", false, "description", "Second parameter")
                ),
            "examples", java.util.List.of(
                Map.of("user_query", "How to use test service?", "parameters", Map.of("param1", "value1"))
            )
        );

        String requestBody = mapper.writeValueAsString(serviceDef);
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/mcp/registerMCPService"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(requestBody))
                .build();

        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode());

        JsonNode resp = mapper.readTree(response.body());
        assertEquals(0, resp.get("retCode").asInt());
        assertEquals("Service registered successfully", resp.get("retMsg").asText());

        // Verify the service is now listed
        String listRequestBody = mapper.writeValueAsString(Map.of(
                "jsonrpc", "2.0",
                "id", 8,
                "method", "services/list"
        ));

        HttpRequest listRequest = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/jsonrpc"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(listRequestBody))
                .build();

        HttpResponse<String> listResponse = client.send(listRequest, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, listResponse.statusCode());

        JsonNode listResp = mapper.readTree(listResponse.body());
        JsonNode services = listResp.get("result").get("services");
        boolean foundTestService = false;
        for (JsonNode service : services) {
            if ("test_service".equals(service.get("name").asText())) {
                foundTestService = true;
                assertEquals("A test service for unit testing", service.get("description").asText());
                assertEquals("test", service.get("category").asText());
                break;
            }
        }
        assertTrue(foundTestService, "test_service not found after registration");
    }

    @Test
    void testUnregisterMCPService() throws Exception {
        // First register a service
        Map<String, Object> serviceDef = Map.of(
                "name", "temp_service",
                "version", "1.0",
                "method", "GET",
                "description", "Temporary service for unregister test",
                "category", "temp",
                "capabilities", java.util.List.of("temp capability"),
                "use_cases", java.util.List.of("temp use case"),
                "parameters", java.util.List.of(),
                "examples", java.util.List.of()
        );

        String registerBody = mapper.writeValueAsString(serviceDef);
        HttpRequest registerRequest = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/mcp/registerMCPService"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(registerBody))
                .build();

        HttpResponse<String> registerResponse = client.send(registerRequest, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, registerResponse.statusCode());

        // Now unregister it
        String unregisterBody = mapper.writeValueAsString(Map.of("name", "temp_service"));
        HttpRequest unregisterRequest = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/mcp/unregisterMCPService"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(unregisterBody))
                .build();

        HttpResponse<String> unregisterResponse = client.send(unregisterRequest, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, unregisterResponse.statusCode());

        JsonNode unregisterResp = mapper.readTree(unregisterResponse.body());
        assertEquals(0, unregisterResp.get("retCode").asInt());
        assertEquals("Service unregistered successfully", unregisterResp.get("retMsg").asText());

        // Verify the service is no longer listed
        String listRequestBody = mapper.writeValueAsString(Map.of(
                "jsonrpc", "2.0",
                "id", 9,
                "method", "services/list"
        ));

        HttpRequest listRequest = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/jsonrpc"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(listRequestBody))
                .build();

        HttpResponse<String> listResponse = client.send(listRequest, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, listResponse.statusCode());

        JsonNode listResp = mapper.readTree(listResponse.body());
        JsonNode services = listResp.get("result").get("services");
        boolean foundTempService = false;
        for (JsonNode service : services) {
            if ("temp_service".equals(service.get("name").asText())) {
                foundTempService = true;
                break;
            }
        }
        assertFalse(foundTempService, "temp_service should not be found after unregistration");
    }
}
