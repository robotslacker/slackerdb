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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.slackerdb.common.exceptions.ServerException;
import org.slackerdb.dbserver.configuration.ServerConfiguration;
import org.slackerdb.dbserver.server.DBInstance;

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
    static void initAll() throws ServerException {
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
        assertEquals("Hello MCP", result.get("echo").asText());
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
        assertTrue(!foundTempService, "temp_service should not be found after unregistration");
    }
}
