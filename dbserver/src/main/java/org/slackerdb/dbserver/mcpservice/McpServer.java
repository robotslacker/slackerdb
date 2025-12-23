package org.slackerdb.dbserver.mcpservice;

import ch.qos.logback.classic.Logger;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.javalin.Javalin;
import io.javalin.websocket.WsContext;
import org.slackerdb.dbserver.server.DBInstance;
import org.eclipse.jetty.websocket.api.exceptions.WebSocketTimeoutException;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Function;

/**
 * A minimal MCP (Model Context Protocol) server implementation.
 * Provides SSE for streaming, JSON-RPC over HTTP for tools and resources.
 */
public class McpServer {

    private final Map<String, Tool> tools = new ConcurrentHashMap<>();
    private final Map<String, Resource> resources = new ConcurrentHashMap<>();
    private final Map<String, Service> services = new ConcurrentHashMap<>();
    private final ObjectMapper mapper = new ObjectMapper();
    private final ExecutorService executor = Executors.newCachedThreadPool();
    private final Logger logger;
    private final String mcpConfigPath;
    private final String mcpLlmServer;
    private final Javalin managementApp;
    private final Object saveLock = new Object();
    
    // Conversation history management
    private final Map<String, ConversationSession> conversationSessions = new ConcurrentHashMap<>();
    private static final int MAX_HISTORY_MESSAGES = 20; // Maximum number of messages to keep in history
    private static final long SESSION_TIMEOUT_MS = 30 * 60 * 1000; // 30 minutes session timeout

    public McpServer(
            DBInstance dbInstance,
            Javalin managementApp,
            Logger logger
    ) {
        this.logger = logger;
        this.managementApp = managementApp;
        this.mcpConfigPath = dbInstance.serverConfiguration.getMcpConfig();
        this.mcpLlmServer = dbInstance.serverConfiguration.getMcpLlmServer();
    }

    public void run() throws Exception {
        // Example tool: Echo
        ObjectMapper localMapper = new ObjectMapper();
        addTool("echo", "Echo back the input text",
                localMapper.createObjectNode().put("type", "object").set("properties",
                        localMapper.createObjectNode().set("text", localMapper.createObjectNode().put("type", "string"))),
                arguments -> Map.of("echo", arguments.get("text")),
                "example");

        // Example resource: a simple text file
        addResource("file:///example.txt", "Example File",
                "A simple text file for demonstration", "text/plain",
                "Hello, MCP!", "example");

        // Example service: query_inventory (as provided in the task)
        addService("query_inventory", "查询仓库库存水平，可以按仓库ID和产品ID过滤",
                "database",
                Arrays.asList(
                    "获取实时库存数据",
                    "按仓库查询库存",
                    "按产品查询库存",
                    "生成库存报表"
                ),
                Arrays.asList(
                    "用户想知道某个仓库的库存情况",
                    "用户需要检查特定产品的库存量",
                    "用户要生成库存统计报告"
                ),
                Arrays.asList(
                    new ServiceParameter("warehouseId", "string", true, "仓库标识符，如 'WH001'、'WH002'"),
                    new ServiceParameter("productId", "string", false, "产品标识符，用于过滤特定产品")
                ),
                Arrays.asList(
                    new ServiceExample("仓库WH001的库存情况如何？", Map.of("warehouseId", "WH001")),
                    new ServiceExample("产品P123在主要仓库的库存量是多少？", Map.of("productId", "P123", "warehouseId", "main"))
                ));

        // SSE endpoint for MCP protocol
        this.managementApp.sse("/sse", client -> {
            try {
                client.sendEvent("message", mapper.writeValueAsString(Map.of(
                    "jsonrpc", "2.0",
                    "id", 1,
                    "result", Map.of(
                        "protocolVersion", "2024-11-05",
                        "capabilities", Map.of()
                    )
                )));
            } catch (Exception e) {
                logger.warn("SSE error: ", e);
            }
        });

        // JSON-RPC over HTTP endpoint for MCP
        this.managementApp.post("/jsonrpc", ctx -> {
            JsonNode request;
            try {
                request = mapper.readTree(ctx.body());
            } catch (Exception e) {
                // Parse error
                ctx.result(mapper.writeValueAsString(Map.of(
                    "jsonrpc", "2.0",
                    "error", Map.of("code", -32700, "message", "Parse error: " + e.getMessage())
                )));
                return;
            }

            // Validate jsonrpc version
            JsonNode jsonrpcNode = request.get("jsonrpc");
            if (jsonrpcNode == null || !"2.0".equals(jsonrpcNode.asText())) {
                ctx.result(mapper.writeValueAsString(Map.of(
                    "jsonrpc", "2.0",
                    "error", Map.of("code", -32600, "message", "Invalid Request: jsonrpc must be exactly '2.0'")
                )));
                return;
            }

            // Validate method
            JsonNode methodNode = request.get("method");
            if (methodNode == null || !methodNode.isTextual()) {
                ctx.result(mapper.writeValueAsString(Map.of(
                    "jsonrpc", "2.0",
                    "error", Map.of("code", -32600, "message", "Invalid Request: method must be a string")
                )));
                return;
            }
            String method = methodNode.asText();

            JsonNode params = request.get("params");
            JsonNode id = request.get("id"); // may be null, number, string, etc.

            if ("tools/list".equals(method)) {
                List<Map<String, Object>> toolList = new ArrayList<>();
                for (Tool tool : tools.values()) {
                    toolList.add(Map.of(
                        "name", tool.name,
                        "description", tool.description,
                        "inputSchema", tool.inputSchema,
                        "category", tool.category
                    ));
                }
                ctx.result(mapper.writeValueAsString(Map.of(
                    "jsonrpc", "2.0",
                    "id", id,
                    "result", Map.of("tools", toolList)
                )));
            } else if ("tools/call".equals(method)) {
                // Validate params
                if (params == null || !params.isObject()) {
                    ctx.result(mapper.writeValueAsString(Map.of(
                        "jsonrpc", "2.0",
                        "id", id,
                        "error", Map.of("code", -32600, "message", "Invalid Request: params must be an object")
                    )));
                    return;
                }
                JsonNode nameNode = params.get("name");
                JsonNode argumentsNode = params.get("arguments");
                if (nameNode == null || !nameNode.isTextual()) {
                    ctx.result(mapper.writeValueAsString(Map.of(
                        "jsonrpc", "2.0",
                        "id", id,
                        "error", Map.of("code", -32600, "message", "Invalid Request: params.name must be a string")
                    )));
                    return;
                }
                String toolName = nameNode.asText();
                Tool tool = tools.get(toolName);
                if (tool == null) {
                    ctx.result(mapper.writeValueAsString(Map.of(
                        "jsonrpc", "2.0",
                        "id", id,
                        "error", Map.of("code", -32601, "message", "Tool not found")
                    )));
                    return;
                }
                Map<String, Object> argsMap;
                if (argumentsNode == null || argumentsNode.isNull()) {
                    argsMap = Map.of();
                } else {
                    try {
                        argsMap = mapper.convertValue(argumentsNode, new TypeReference<>() {});
                    } catch (Exception e) {
                        ctx.result(mapper.writeValueAsString(Map.of(
                            "jsonrpc", "2.0",
                            "id", id,
                            "error", Map.of("code", -32602, "message", "Invalid params: arguments must be a valid object")
                        )));
                        return;
                    }
                }
                CompletableFuture<Object> future = CompletableFuture.supplyAsync(() -> tool.handler.apply(argsMap), executor);
                Object result;
                try {
                    result = future.get();
                } catch (Exception e) {
                    ctx.result(mapper.writeValueAsString(Map.of(
                        "jsonrpc", "2.0",
                        "id", id,
                        "error", Map.of("code", -32603, "message", "Internal error: " + e.getMessage())
                    )));
                    return;
                }
                ctx.result(mapper.writeValueAsString(Map.of(
                    "jsonrpc", "2.0",
                    "id", id,
                    "result", result
                )));
            } else if ("resources/list".equals(method)) {
                List<Map<String, Object>> resourceList = new ArrayList<>();
                for (Resource res : resources.values()) {
                    resourceList.add(Map.of(
                        "uri", res.uri,
                        "name", res.name,
                        "description", res.description,
                        "mimeType", res.mimeType,
                        "category", res.category
                    ));
                }
                ctx.result(mapper.writeValueAsString(Map.of(
                    "jsonrpc", "2.0",
                    "id", id,
                    "result", Map.of("resources", resourceList)
                )));
            } else if ("resources/read".equals(method)) {
                // Validate params
                if (params == null || !params.isObject()) {
                    ctx.result(mapper.writeValueAsString(Map.of(
                        "jsonrpc", "2.0",
                        "id", id,
                        "error", Map.of("code", -32600, "message", "Invalid Request: params must be an object")
                    )));
                    return;
                }
                JsonNode uriNode = params.get("uri");
                if (uriNode == null || !uriNode.isTextual()) {
                    ctx.result(mapper.writeValueAsString(Map.of(
                        "jsonrpc", "2.0",
                        "id", id,
                        "error", Map.of("code", -32600, "message", "Invalid Request: params.uri must be a string")
                    )));
                    return;
                }
                String uri = uriNode.asText();
                Resource res = resources.get(uri);
                if (res == null) {
                    ctx.result(mapper.writeValueAsString(Map.of(
                        "jsonrpc", "2.0",
                        "id", id,
                        "error", Map.of("code", -32601, "message", "Resource not found")
                    )));
                    return;
                }
                ctx.result(mapper.writeValueAsString(Map.of(
                    "jsonrpc", "2.0",
                    "id", id,
                    "result", Map.of("contents", res.contents)
                )));
            } else if ("services/list".equals(method)) {
                List<Map<String, Object>> serviceList = new ArrayList<>();
                for (Service service : services.values()) {
                    Map<String, Object> serviceObj = new HashMap<>();
                    serviceObj.put("name", service.name);
                    serviceObj.put("description", service.description);
                    if (service.category != null) {
                        serviceObj.put("category", service.category);
                    }
                    serviceObj.put("capabilities", service.capabilities);
                    serviceObj.put("use_cases", service.useCases);
                    
                    // Convert parameters
                    List<Map<String, Object>> paramList = new ArrayList<>();
                    for (ServiceParameter param : service.parameters) {
                        Map<String, Object> paramObj = new HashMap<>();
                        paramObj.put("name", param.name);
                        paramObj.put("type", param.type);
                        paramObj.put("required", param.required);
                        paramObj.put("description", param.description);
                        paramList.add(paramObj);
                    }
                    serviceObj.put("parameters", paramList);
                    
                    // Convert examples
                    List<Map<String, Object>> exampleList = new ArrayList<>();
                    for (ServiceExample ex : service.examples) {
                        Map<String, Object> exampleObj = new HashMap<>();
                        exampleObj.put("user_query", ex.userQuery);
                        exampleObj.put("parameters", ex.parameters);
                        exampleList.add(exampleObj);
                    }
                    serviceObj.put("examples", exampleList);
                    
                    serviceList.add(serviceObj);
                }
                ctx.result(mapper.writeValueAsString(Map.of(
                    "jsonrpc", "2.0",
                    "id", id,
                    "result", Map.of("services", serviceList)
                )));
            } else {
                ctx.result(mapper.writeValueAsString(Map.of(
                    "jsonrpc", "2.0",
                    "id", id,
                    "error", Map.of("code", -32601, "message", "Method not found")
                )));
            }
        });

        // Register MCP Tool endpoint
        this.managementApp.post("/mcp/registerMCPTool", ctx -> {
            try {
                JsonNode body = mapper.readTree(ctx.body());
                String name = body.get("name").asText();
                String description = body.get("description").asText();
                JsonNode inputSchema = body.get("inputSchema");
                String category = body.has("category") ? body.get("category").asText() : null;
                if (name == null || name.trim().isEmpty()) {
                    ctx.result(mapper.writeValueAsString(Map.of(
                        "retCode", -1,
                        "retMsg", "Rejected. name is missed."
                    )));
                    return;
                }
                if (description == null || description.trim().isEmpty()) {
                    ctx.result(mapper.writeValueAsString(Map.of(
                        "retCode", -1,
                        "retMsg", "Rejected. description is missed."
                    )));
                    return;
                }
                if (inputSchema == null || inputSchema.isNull()) {
                    ctx.result(mapper.writeValueAsString(Map.of(
                        "retCode", -1,
                        "retMsg", "Rejected. inputSchema is missed."
                    )));
                    return;
                }
                if (tools.containsKey(name)) {
                    ctx.result(mapper.writeValueAsString(Map.of(
                        "retCode", -1,
                        "retMsg", "Rejected. [" + name + "] is already registered."
                    )));
                    return;
                }
                // For simplicity, we create a dummy handler that returns the input arguments
                Function<Map<String, Object>, Object> handler = arguments -> Map.of(
                    "status", "registered",
                    "tool", name,
                    "arguments", arguments
                );
                addTool(name, description, inputSchema, handler, category);
                ctx.result(mapper.writeValueAsString(Map.of(
                    "retCode", 0,
                    "retMsg", "Tool registered successfully"
                )));
            } catch (Exception e) {
                logger.error("[MCP] Failed to register tool", e);
                ctx.result(mapper.writeValueAsString(Map.of(
                    "retCode", -1,
                    "retMsg", "Failed to register tool: " + e.getMessage()
                )));
            }
        });

        // Unregister MCP Tool endpoint
        this.managementApp.post("/mcp/unregisterMCPTool", ctx -> {
            try {
                JsonNode body = mapper.readTree(ctx.body());
                String name = body.get("name").asText();
                if (name == null || name.trim().isEmpty()) {
                    ctx.result(mapper.writeValueAsString(Map.of(
                        "retCode", -1,
                        "retMsg", "Rejected. name is missed."
                    )));
                    return;
                }
                if (tools.containsKey(name)) {
                    tools.remove(name);
                    ctx.result(mapper.writeValueAsString(Map.of(
                        "retCode", 0,
                        "retMsg", "Tool unregistered successfully"
                    )));
                } else {
                    ctx.result(mapper.writeValueAsString(Map.of(
                        "retCode", -1,
                        "retMsg", "Rejected. [" + name + "] is not registered."
                    )));
                }
            } catch (Exception e) {
                logger.error("[MCP] Failed to unregister tool", e);
                ctx.result(mapper.writeValueAsString(Map.of(
                    "retCode", -1,
                    "retMsg", "Failed to unregister tool: " + e.getMessage()
                )));
            }
        });

        // Register MCP Resource endpoint
        this.managementApp.post("/mcp/registerMCPResource", ctx -> {
            try {
                JsonNode body = mapper.readTree(ctx.body());
                String uri = body.get("uri").asText();
                String name = body.get("name").asText();
                String description = body.get("description").asText();
                String mimeType = body.get("mimeType").asText();
                Object contents = body.get("contents");
                String category = body.has("category") ? body.get("category").asText() : null;
                if (uri == null || uri.trim().isEmpty()) {
                    ctx.result(mapper.writeValueAsString(Map.of(
                        "retCode", -1,
                        "retMsg", "Rejected. uri is missed."
                    )));
                    return;
                }
                if (name == null || name.trim().isEmpty()) {
                    ctx.result(mapper.writeValueAsString(Map.of(
                        "retCode", -1,
                        "retMsg", "Rejected. name is missed."
                    )));
                    return;
                }
                if (description == null || description.trim().isEmpty()) {
                    ctx.result(mapper.writeValueAsString(Map.of(
                        "retCode", -1,
                        "retMsg", "Rejected. description is missed."
                    )));
                    return;
                }
                if (mimeType == null || mimeType.trim().isEmpty()) {
                    ctx.result(mapper.writeValueAsString(Map.of(
                        "retCode", -1,
                        "retMsg", "Rejected. mimeType is missed."
                    )));
                    return;
                }
                if (contents == null) {
                    ctx.result(mapper.writeValueAsString(Map.of(
                        "retCode", -1,
                        "retMsg", "Rejected. contents is missed."
                    )));
                    return;
                }
                if (resources.containsKey(uri)) {
                    ctx.result(mapper.writeValueAsString(Map.of(
                        "retCode", -1,
                        "retMsg", "Rejected. [" + uri + "] is already registered."
                    )));
                    return;
                }
                addResource(uri, name, description, mimeType, contents, category);
                ctx.result(mapper.writeValueAsString(Map.of(
                    "retCode", 0,
                    "retMsg", "Resource registered successfully"
                )));
            } catch (Exception e) {
                logger.error("[MCP] Failed to register resource", e);
                ctx.result(mapper.writeValueAsString(Map.of(
                    "retCode", -1,
                    "retMsg", "Failed to register resource: " + e.getMessage()
                )));
            }
        });

        // Unregister MCP Resource endpoint
        this.managementApp.post("/mcp/unregisterMCPResource", ctx -> {
            try {
                JsonNode body = mapper.readTree(ctx.body());
                String uri = body.get("uri").asText();
                if (uri == null || uri.trim().isEmpty()) {
                    ctx.result(mapper.writeValueAsString(Map.of(
                        "retCode", -1,
                        "retMsg", "Rejected. uri is missed."
                    )));
                    return;
                }
                if (resources.containsKey(uri)) {
                    resources.remove(uri);
                    ctx.result(mapper.writeValueAsString(Map.of(
                        "retCode", 0,
                        "retMsg", "Resource unregistered successfully"
                    )));
                } else {
                    ctx.result(mapper.writeValueAsString(Map.of(
                        "retCode", -1,
                        "retMsg", "Rejected. [" + uri + "] is not registered."
                    )));
                }
            } catch (Exception e) {
                logger.error("[MCP] Failed to unregister resource", e);
                ctx.result(mapper.writeValueAsString(Map.of(
                    "retCode", -1,
                    "retMsg", "Failed to unregister resource: " + e.getMessage()
                )));
            }
        });

        // Load MCP Tool definitions from JSON
        this.managementApp.post("/mcp/loadMCPTool", ctx -> {
            try {
                JsonNode body = mapper.readTree(ctx.body());
                if (body.isArray()) {
                    for (JsonNode toolDef : body) {
                        String name = toolDef.get("name").asText();
                        String description = toolDef.get("description").asText();
                        JsonNode inputSchema = toolDef.get("inputSchema");
                        String category = toolDef.has("category") ? toolDef.get("category").asText() : null;
                        if (name == null || name.trim().isEmpty() || description == null || description.trim().isEmpty() || inputSchema == null) {
                            logger.warn("[MCP] Skipping invalid tool definition: missing required fields");
                            continue;
                        }
                        if (tools.containsKey(name)) {
                            logger.warn("[MCP] Tool already exists, skipping: {}", name);
                            continue;
                        }
                        // Use dummy handler as in registerMCPTool
                        Function<Map<String, Object>, Object> handler = arguments -> Map.of(
                            "status", "loaded",
                            "tool", name,
                            "arguments", arguments
                        );
                        addTool(name, description, inputSchema, handler, category);
                    }
                } else {
                    // Single object
                    String name = body.get("name").asText();
                    String description = body.get("description").asText();
                    JsonNode inputSchema = body.get("inputSchema");
                    String category = body.has("category") ? body.get("category").asText() : null;
                    if (name == null || name.trim().isEmpty() || description == null || description.trim().isEmpty() || inputSchema == null) {
                        ctx.result(mapper.writeValueAsString(Map.of(
                            "retCode", -1,
                            "retMsg", "Rejected. Missing required fields."
                        )));
                        return;
                    }
                    if (tools.containsKey(name)) {
                        ctx.result(mapper.writeValueAsString(Map.of(
                            "retCode", -1,
                            "retMsg", "Rejected. [" + name + "] is already registered."
                        )));
                        return;
                    }
                    Function<Map<String, Object>, Object> handler = arguments -> Map.of(
                        "status", "loaded",
                        "tool", name,
                        "arguments", arguments
                    );
                    addTool(name, description, inputSchema, handler, category);
                }
                ctx.result(mapper.writeValueAsString(Map.of(
                    "retCode", 0,
                    "retMsg", "Tools loaded successfully"
                )));
            } catch (Exception e) {
                logger.error("[MCP] Failed to load tools", e);
                ctx.result(mapper.writeValueAsString(Map.of(
                    "retCode", -1,
                    "retMsg", "Failed to load tools: " + e.getMessage()
                )));
            }
        });

        // Save MCP Tool definitions to file
        this.managementApp.post("/mcp/saveMCPTool", ctx -> {
            try {
                if (mcpConfigPath == null || mcpConfigPath.trim().isEmpty()) {
                    ctx.result(mapper.writeValueAsString(Map.of(
                        "retCode", -1,
                        "retMsg", "Rejected. mcpConfigPath is not configured."
                    )));
                    return;
                }
                File configFile = new File(mcpConfigPath);
                if (configFile.isFile()) {
                    // Single file: read existing config, update tools, keep resources
                    synchronized (saveLock) {
                        JsonNode config = readConfigFile(configFile);
                        ObjectNode configObj = (ObjectNode) config;
                        configObj.set("tools", generateToolDefinitionsJsonArray());
                        // keep existing resources if any
                        String json = mapper.writerWithDefaultPrettyPrinter().writeValueAsString(configObj);
                        Files.write(configFile.toPath(), json.getBytes());
                        logger.info("[MCP] Saved {} tools to {}", tools.size(), configFile.getAbsolutePath());
                    }
                    ctx.result(mapper.writeValueAsString(Map.of(
                        "retCode", 0,
                        "retMsg", "Tools saved successfully",
                        "savedPath", configFile.getAbsolutePath()
                    )));
                } else if (configFile.isDirectory()) {
                    // Directory: group by category, each category a file named <category>.service
                    Map<String, JsonNode> byCategory = generateToolDefinitionsByCategory();
                    int totalFiles = 0;
                    int totalTools = 0;
                    for (Map.Entry<String, JsonNode> entry : byCategory.entrySet()) {
                        String category = entry.getKey();
                        JsonNode toolsArray = entry.getValue();
                        updateToolsInCategoryFile(configFile, category, toolsArray);
                        totalFiles++;
                        totalTools += toolsArray.size();
                        logger.debug("[MCP] Updated tools in category '{}' with {} tools", category, toolsArray.size());
                    }
                    logger.info("[MCP] Saved {} tools ({} categories) to directory {}", totalTools, totalFiles, configFile.getAbsolutePath());
                    ctx.result(mapper.writeValueAsString(Map.of(
                        "retCode", 0,
                        "retMsg", "Tools saved successfully",
                        "savedPath", configFile.getAbsolutePath(),
                        "categories", totalFiles,
                        "tools", totalTools
                    )));
                } else {
                    // Path does not exist, try to create as a file
                    if (configFile.getParentFile() != null && !configFile.getParentFile().exists()) {
                        var ignored = configFile.getParentFile().mkdirs();
                    }
                    // New file: write both tools and empty resources
                    ObjectNode configObj = mapper.createObjectNode();
                    configObj.set("tools", generateToolDefinitionsJsonArray());
                    configObj.set("resources", mapper.createArrayNode());
                    String json = mapper.writerWithDefaultPrettyPrinter().writeValueAsString(configObj);
                    Files.write(configFile.toPath(), json.getBytes());
                    logger.info("[MCP] Created new file and saved {} tools to {}", tools.size(), configFile.getAbsolutePath());
                    ctx.result(mapper.writeValueAsString(Map.of(
                        "retCode", 0,
                        "retMsg", "Tools saved successfully (new file created)",
                        "savedPath", configFile.getAbsolutePath()
                    )));
                }
            } catch (Exception e) {
                logger.error("[MCP] Failed to save tools", e);
                ctx.result(mapper.writeValueAsString(Map.of(
                    "retCode", -1,
                    "retMsg", "Failed to save tools: " + e.getMessage()
                )));
            }
        });

        // Dump MCP Tool definitions as JSON (download)
        this.managementApp.post("/mcp/dumpMCPTool", ctx -> {
            try {
                String json = dumpToolsAsJson();
                ctx.header("Content-Type", "application/json");
                ctx.header("Content-Disposition", "attachment; filename=\"mcp_tools.json\"");
                ctx.result(json);
                logger.info("[MCP] Dumped {} tools for download", tools.size());
            } catch (Exception e) {
                logger.error("[MCP] Failed to dump tools", e);
                ctx.result(mapper.writeValueAsString(Map.of(
                    "retCode", -1,
                    "retMsg", "Failed to generate JSON: " + e.getMessage()
                )));
            }
        });

        // Load MCP Resource definitions from JSON
        this.managementApp.post("/mcp/loadMCPResource", ctx -> {
            try {
                JsonNode body = mapper.readTree(ctx.body());
                if (body.isArray()) {
                    for (JsonNode resDef : body) {
                        String uri = resDef.get("uri").asText();
                        String name = resDef.get("name").asText();
                        String description = resDef.get("description").asText();
                        String mimeType = resDef.get("mimeType").asText();
                        Object contents = resDef.get("contents");
                        String category = resDef.has("category") ? resDef.get("category").asText() : null;
                        if (uri == null || uri.trim().isEmpty() || name == null || name.trim().isEmpty() ||
                                description == null || description.trim().isEmpty() || mimeType == null || mimeType.trim().isEmpty() || contents == null) {
                            logger.warn("[MCP] Skipping invalid resource definition: missing required fields");
                            continue;
                        }
                        if (resources.containsKey(uri)) {
                            logger.warn("[MCP] Resource already exists, skipping: {}", uri);
                            continue;
                        }
                        addResource(uri, name, description, mimeType, contents, category);
                    }
                } else {
                    // Single object
                    String uri = body.get("uri").asText();
                    String name = body.get("name").asText();
                    String description = body.get("description").asText();
                    String mimeType = body.get("mimeType").asText();
                    Object contents = body.get("contents");
                    String category = body.has("category") ? body.get("category").asText() : null;
                    if (uri == null || uri.trim().isEmpty() || name == null || name.trim().isEmpty() ||
                            description == null || description.trim().isEmpty() || mimeType == null || mimeType.trim().isEmpty() || contents == null) {
                        ctx.result(mapper.writeValueAsString(Map.of(
                            "retCode", -1,
                            "retMsg", "Rejected. Missing required fields."
                        )));
                        return;
                    }
                    if (resources.containsKey(uri)) {
                        ctx.result(mapper.writeValueAsString(Map.of(
                            "retCode", -1,
                            "retMsg", "Rejected. [" + uri + "] is already registered."
                        )));
                        return;
                    }
                    addResource(uri, name, description, mimeType, contents, category);
                }
                ctx.result(mapper.writeValueAsString(Map.of(
                    "retCode", 0,
                    "retMsg", "Resources loaded successfully"
                )));
            } catch (Exception e) {
                logger.error("[MCP] Failed to load resources", e);
                ctx.result(mapper.writeValueAsString(Map.of(
                    "retCode", -1,
                    "retMsg", "Failed to load resources: " + e.getMessage()
                )));
            }
        });

        // Save MCP Resource definitions to file (saveMCPSource)
        this.managementApp.post("/mcp/saveMCPSource", ctx -> {
            try {
                if (mcpConfigPath == null || mcpConfigPath.trim().isEmpty()) {
                    ctx.result(mapper.writeValueAsString(Map.of(
                        "retCode", -1,
                        "retMsg", "Rejected. mcpConfigPath is not configured."
                    )));
                    return;
                }
                File configFile = new File(mcpConfigPath);
                if (configFile.isFile()) {
                    // Single file: read existing config, update resources, keep tools
                    synchronized (saveLock) {
                        JsonNode config = readConfigFile(configFile);
                        ObjectNode configObj = (ObjectNode) config;
                        configObj.set("resources", generateResourceDefinitionsJsonArray());
                        // keep existing tools if any
                        String json = mapper.writerWithDefaultPrettyPrinter().writeValueAsString(configObj);
                        Files.write(configFile.toPath(), json.getBytes());
                        logger.info("[MCP] Saved {} resources to {}", resources.size(), configFile.getAbsolutePath());
                    }
                    ctx.result(mapper.writeValueAsString(Map.of(
                        "retCode", 0,
                        "retMsg", "Resources saved successfully",
                        "savedPath", configFile.getAbsolutePath()
                    )));
                } else if (configFile.isDirectory()) {
                    // Directory: group by category, each category a file named <category>.service
                    Map<String, JsonNode> byCategory = generateResourceDefinitionsByCategory();
                    int totalFiles = 0;
                    int totalResources = 0;
                    for (Map.Entry<String, JsonNode> entry : byCategory.entrySet()) {
                        String category = entry.getKey();
                        JsonNode resourcesArray = entry.getValue();
                        updateResourcesInCategoryFile(configFile, category, resourcesArray);
                        totalFiles++;
                        totalResources += resourcesArray.size();
                        logger.debug("[MCP] Updated resources in category '{}' with {} resources", category, resourcesArray.size());
                    }
                    logger.info("[MCP] Saved {} resources ({} categories) to directory {}", totalResources, totalFiles, configFile.getAbsolutePath());
                    ctx.result(mapper.writeValueAsString(Map.of(
                        "retCode", 0,
                        "retMsg", "Resources saved successfully",
                        "savedPath", configFile.getAbsolutePath(),
                        "categories", totalFiles,
                        "resources", totalResources
                    )));
                } else {
                    // Path does not exist, try to create as a file
                    if (configFile.getParentFile() != null && !configFile.getParentFile().exists()) {
                        var ignored = configFile.getParentFile().mkdirs();
                    }
                    // New file: write both resources and empty tools
                    ObjectNode configObj = mapper.createObjectNode();
                    configObj.set("tools", mapper.createArrayNode());
                    configObj.set("resources", generateResourceDefinitionsJsonArray());
                    String json = mapper.writerWithDefaultPrettyPrinter().writeValueAsString(configObj);
                    Files.write(configFile.toPath(), json.getBytes());
                    logger.info("[MCP] Created new file and saved {} resources to {}", resources.size(), configFile.getAbsolutePath());
                    ctx.result(mapper.writeValueAsString(Map.of(
                        "retCode", 0,
                        "retMsg", "Resources saved successfully (new file created)",
                        "savedPath", configFile.getAbsolutePath()
                    )));
                }
            } catch (Exception e) {
                logger.error("[MCP] Failed to save resources", e);
                ctx.result(mapper.writeValueAsString(Map.of(
                    "retCode", -1,
                    "retMsg", "Failed to save resources: " + e.getMessage()
                )));
            }
        });

        // Dump MCP Resource definitions as JSON (dumpMCPSource)
        this.managementApp.post("/mcp/dumpMCPSource", ctx -> {
            try {
                String json = dumpResourcesAsJson();
                ctx.header("Content-Type", "application/json");
                ctx.header("Content-Disposition", "attachment; filename=\"mcp_resources.json\"");
                ctx.result(json);
                logger.info("[MCP] Dumped {} resources for download", resources.size());
            } catch (Exception e) {
                logger.error("[MCP] Failed to dump resources", e);
                ctx.result(mapper.writeValueAsString(Map.of(
                    "retCode", -1,
                    "retMsg", "Failed to generate JSON: " + e.getMessage()
                )));
            }
        });

        // Register MCP Service endpoint
        this.managementApp.post("/mcp/registerMCPService", ctx -> {
            try {
                JsonNode body = mapper.readTree(ctx.body());
                String name = body.get("name").asText();
                String description = body.get("description").asText();
                String category = body.has("category") ? body.get("category").asText() : null;
                
                // Parse capabilities
                List<String> capabilities = new ArrayList<>();
                JsonNode capabilitiesNode = body.get("capabilities");
                if (capabilitiesNode != null && capabilitiesNode.isArray()) {
                    for (JsonNode cap : capabilitiesNode) {
                        capabilities.add(cap.asText());
                    }
                }
                
                // Parse use cases
                List<String> useCases = new ArrayList<>();
                JsonNode useCasesNode = body.get("use_cases");
                if (useCasesNode != null && useCasesNode.isArray()) {
                    for (JsonNode uc : useCasesNode) {
                        useCases.add(uc.asText());
                    }
                }
                
                // Parse parameters
                List<ServiceParameter> parameters = new ArrayList<>();
                JsonNode parametersNode = body.get("parameters");
                if (parametersNode != null && parametersNode.isArray()) {
                    for (JsonNode param : parametersNode) {
                        String paramName = param.get("name").asText();
                        String paramType = param.get("type").asText();
                        boolean paramRequired = param.has("required") ? param.get("required").asBoolean() : false;
                        String paramDescription = param.has("description") ? param.get("description").asText() : "";
                        parameters.add(new ServiceParameter(paramName, paramType, paramRequired, paramDescription));
                    }
                }
                
                // Parse examples
                List<ServiceExample> examples = new ArrayList<>();
                JsonNode examplesNode = body.get("examples");
                if (examplesNode != null && examplesNode.isArray()) {
                    for (JsonNode ex : examplesNode) {
                        String userQuery = ex.get("user_query").asText();
                        Map<String, Object> params = mapper.convertValue(ex.get("parameters"), new TypeReference<Map<String, Object>>() {});
                        examples.add(new ServiceExample(userQuery, params));
                    }
                }
                
                if (name == null || name.trim().isEmpty()) {
                    ctx.result(mapper.writeValueAsString(Map.of(
                        "retCode", -1,
                        "retMsg", "Rejected. name is missed."
                    )));
                    return;
                }
                if (description == null || description.trim().isEmpty()) {
                    ctx.result(mapper.writeValueAsString(Map.of(
                        "retCode", -1,
                        "retMsg", "Rejected. description is missed."
                    )));
                    return;
                }
                if (services.containsKey(name)) {
                    ctx.result(mapper.writeValueAsString(Map.of(
                        "retCode", -1,
                        "retMsg", "Rejected. [" + name + "] is already registered."
                    )));
                    return;
                }
                
                addService(name, description, category, capabilities, useCases, parameters, examples);
                ctx.result(mapper.writeValueAsString(Map.of(
                    "retCode", 0,
                    "retMsg", "Service registered successfully"
                )));
            } catch (Exception e) {
                logger.error("[MCP] Failed to register service", e);
                ctx.result(mapper.writeValueAsString(Map.of(
                    "retCode", -1,
                    "retMsg", "Failed to register service: " + e.getMessage()
                )));
            }
        });

        // Unregister MCP Service endpoint
        this.managementApp.post("/mcp/unregisterMCPService", ctx -> {
            try {
                JsonNode body = mapper.readTree(ctx.body());
                String name = body.get("name").asText();
                if (name == null || name.trim().isEmpty()) {
                    ctx.result(mapper.writeValueAsString(Map.of(
                        "retCode", -1,
                        "retMsg", "Rejected. name is missed."
                    )));
                    return;
                }
                if (services.containsKey(name)) {
                    services.remove(name);
                    ctx.result(mapper.writeValueAsString(Map.of(
                        "retCode", 0,
                        "retMsg", "Service unregistered successfully"
                    )));
                } else {
                    ctx.result(mapper.writeValueAsString(Map.of(
                        "retCode", -1,
                        "retMsg", "Rejected. [" + name + "] is not registered."
                    )));
                }
            } catch (Exception e) {
                logger.error("[MCP] Failed to unregister service", e);
                ctx.result(mapper.writeValueAsString(Map.of(
                    "retCode", -1,
                    "retMsg", "Failed to unregister service: " + e.getMessage()
                )));
            }
        });

        // Load MCP Service definitions from JSON
        this.managementApp.post("/mcp/loadMCPService", ctx -> {
            try {
                JsonNode body = mapper.readTree(ctx.body());
                if (body.isArray()) {
                    for (JsonNode serviceDef : body) {
                        String name = serviceDef.get("name").asText();
                        String description = serviceDef.get("description").asText();
                        String category = serviceDef.has("category") ? serviceDef.get("category").asText() : null;
                        
                        // Parse capabilities
                        List<String> capabilities = new ArrayList<>();
                        JsonNode capabilitiesNode = serviceDef.get("capabilities");
                        if (capabilitiesNode != null && capabilitiesNode.isArray()) {
                            for (JsonNode cap : capabilitiesNode) {
                                capabilities.add(cap.asText());
                            }
                        }
                        
                        // Parse use cases
                        List<String> useCases = new ArrayList<>();
                        JsonNode useCasesNode = serviceDef.get("use_cases");
                        if (useCasesNode != null && useCasesNode.isArray()) {
                            for (JsonNode uc : useCasesNode) {
                                useCases.add(uc.asText());
                            }
                        }
                        
                        // Parse parameters
                        List<ServiceParameter> parameters = new ArrayList<>();
                        JsonNode parametersNode = serviceDef.get("parameters");
                        if (parametersNode != null && parametersNode.isArray()) {
                            for (JsonNode param : parametersNode) {
                                String paramName = param.get("name").asText();
                                String paramType = param.get("type").asText();
                                boolean paramRequired = param.has("required") ? param.get("required").asBoolean() : false;
                                String paramDescription = param.has("description") ? param.get("description").asText() : "";
                                parameters.add(new ServiceParameter(paramName, paramType, paramRequired, paramDescription));
                            }
                        }
                        
                        // Parse examples
                        List<ServiceExample> examples = new ArrayList<>();
                        JsonNode examplesNode = serviceDef.get("examples");
                        if (examplesNode != null && examplesNode.isArray()) {
                            for (JsonNode ex : examplesNode) {
                                String userQuery = ex.get("user_query").asText();
                                Map<String, Object> params = mapper.convertValue(ex.get("parameters"), new TypeReference<Map<String, Object>>() {});
                                examples.add(new ServiceExample(userQuery, params));
                            }
                        }
                        
                        if (name == null || name.trim().isEmpty() || description == null || description.trim().isEmpty()) {
                            logger.warn("[MCP] Skipping invalid service definition: missing required fields");
                            continue;
                        }
                        if (services.containsKey(name)) {
                            logger.warn("[MCP] Service already exists, skipping: {}", name);
                            continue;
                        }
                        
                        addService(name, description, category, capabilities, useCases, parameters, examples);
                    }
                } else {
                    // Single object
                    String name = body.get("name").asText();
                    String description = body.get("description").asText();
                    String category = body.has("category") ? body.get("category").asText() : null;
                    
                    // Parse capabilities
                    List<String> capabilities = new ArrayList<>();
                    JsonNode capabilitiesNode = body.get("capabilities");
                    if (capabilitiesNode != null && capabilitiesNode.isArray()) {
                        for (JsonNode cap : capabilitiesNode) {
                            capabilities.add(cap.asText());
                        }
                    }
                    
                    // Parse use cases
                    List<String> useCases = new ArrayList<>();
                    JsonNode useCasesNode = body.get("use_cases");
                    if (useCasesNode != null && useCasesNode.isArray()) {
                        for (JsonNode uc : useCasesNode) {
                            useCases.add(uc.asText());
                        }
                    }
                    
                    // Parse parameters
                    List<ServiceParameter> parameters = new ArrayList<>();
                    JsonNode parametersNode = body.get("parameters");
                    if (parametersNode != null && parametersNode.isArray()) {
                        for (JsonNode param : parametersNode) {
                            String paramName = param.get("name").asText();
                            String paramType = param.get("type").asText();
                            boolean paramRequired = param.has("required") ? param.get("required").asBoolean() : false;
                            String paramDescription = param.has("description") ? param.get("description").asText() : "";
                            parameters.add(new ServiceParameter(paramName, paramType, paramRequired, paramDescription));
                        }
                    }
                    
                    // Parse examples
                    List<ServiceExample> examples = new ArrayList<>();
                    JsonNode examplesNode = body.get("examples");
                    if (examplesNode != null && examplesNode.isArray()) {
                        for (JsonNode ex : examplesNode) {
                            String userQuery = ex.get("user_query").asText();
                            Map<String, Object> params = mapper.convertValue(ex.get("parameters"), new TypeReference<Map<String, Object>>() {});
                            examples.add(new ServiceExample(userQuery, params));
                        }
                    }
                    
                    if (name == null || name.trim().isEmpty() || description == null || description.trim().isEmpty()) {
                        ctx.result(mapper.writeValueAsString(Map.of(
                            "retCode", -1,
                            "retMsg", "Rejected. Missing required fields."
                        )));
                        return;
                    }
                    if (services.containsKey(name)) {
                        ctx.result(mapper.writeValueAsString(Map.of(
                            "retCode", -1,
                            "retMsg", "Rejected. [" + name + "] is already registered."
                        )));
                        return;
                    }
                    
                    addService(name, description, category, capabilities, useCases, parameters, examples);
                }
                ctx.result(mapper.writeValueAsString(Map.of(
                    "retCode", 0,
                    "retMsg", "Services loaded successfully"
                )));
            } catch (Exception e) {
                logger.error("[MCP] Failed to load services", e);
                ctx.result(mapper.writeValueAsString(Map.of(
                    "retCode", -1,
                    "retMsg", "Failed to load services: " + e.getMessage()
                )));
            }
        });

        // Save MCP Service definitions to file
        this.managementApp.post("/mcp/saveMCPService", ctx -> {
            try {
                if (mcpConfigPath == null || mcpConfigPath.trim().isEmpty()) {
                    ctx.result(mapper.writeValueAsString(Map.of(
                        "retCode", -1,
                        "retMsg", "Rejected. mcpConfigPath is not configured."
                    )));
                    return;
                }
                File configFile = new File(mcpConfigPath);
                if (configFile.isFile()) {
                    // Single file: read existing config, update services, keep tools and resources
                    synchronized (saveLock) {
                        JsonNode config = readConfigFile(configFile);
                        ObjectNode configObj = (ObjectNode) config;
                        configObj.set("services", generateServiceDefinitionsJsonArray());
                        // keep existing tools and resources if any
                        String json = mapper.writerWithDefaultPrettyPrinter().writeValueAsString(configObj);
                        Files.write(configFile.toPath(), json.getBytes());
                        logger.info("[MCP] Saved {} services to {}", services.size(), configFile.getAbsolutePath());
                    }
                    ctx.result(mapper.writeValueAsString(Map.of(
                        "retCode", 0,
                        "retMsg", "Services saved successfully",
                        "savedPath", configFile.getAbsolutePath()
                    )));
                } else if (configFile.isDirectory()) {
                    // Directory: group by category, each category a file named <category>.service
                    Map<String, JsonNode> byCategory = generateServiceDefinitionsByCategory();
                    int totalFiles = 0;
                    int totalServices = 0;
                    for (Map.Entry<String, JsonNode> entry : byCategory.entrySet()) {
                        String category = entry.getKey();
                        JsonNode servicesArray = entry.getValue();
                        updateServicesInCategoryFile(configFile, category, servicesArray);
                        totalFiles++;
                        totalServices += servicesArray.size();
                        logger.debug("[MCP] Updated services in category '{}' with {} services", category, servicesArray.size());
                    }
                    logger.info("[MCP] Saved {} services ({} categories) to directory {}", totalServices, totalFiles, configFile.getAbsolutePath());
                    ctx.result(mapper.writeValueAsString(Map.of(
                        "retCode", 0,
                        "retMsg", "Services saved successfully",
                        "savedPath", configFile.getAbsolutePath(),
                        "categories", totalFiles,
                        "services", totalServices
                    )));
                } else {
                    // Path does not exist, try to create as a file
                    if (configFile.getParentFile() != null && !configFile.getParentFile().exists()) {
                        var ignored = configFile.getParentFile().mkdirs();
                    }
                    // New file: write services, empty tools and resources
                    ObjectNode configObj = mapper.createObjectNode();
                    configObj.set("tools", mapper.createArrayNode());
                    configObj.set("resources", mapper.createArrayNode());
                    configObj.set("services", generateServiceDefinitionsJsonArray());
                    String json = mapper.writerWithDefaultPrettyPrinter().writeValueAsString(configObj);
                    Files.write(configFile.toPath(), json.getBytes());
                    logger.info("[MCP] Created new file and saved {} services to {}", services.size(), configFile.getAbsolutePath());
                    ctx.result(mapper.writeValueAsString(Map.of(
                        "retCode", 0,
                        "retMsg", "Services saved successfully (new file created)",
                        "savedPath", configFile.getAbsolutePath()
                    )));
                }
            } catch (Exception e) {
                logger.error("[MCP] Failed to save services", e);
                ctx.result(mapper.writeValueAsString(Map.of(
                    "retCode", -1,
                    "retMsg", "Failed to save services: " + e.getMessage()
                )));
            }
        });

        // Dump MCP Service definitions as JSON (download)
        this.managementApp.post("/mcp/dumpMCPService", ctx -> {
            try {
                String json = dumpServicesAsJson();
                ctx.header("Content-Type", "application/json");
                ctx.header("Content-Disposition", "attachment; filename=\"mcp_services.json\"");
                ctx.result(json);
                logger.info("[MCP] Dumped {} services for download", services.size());
            } catch (Exception e) {
                logger.error("[MCP] Failed to dump services", e);
                ctx.result(mapper.writeValueAsString(Map.of(
                    "retCode", -1,
                    "retMsg", "Failed to generate JSON: " + e.getMessage()
                )));
            }
        });

        // WebSocket AI Chat endpoint - only enabled when mcp_llm_server is configured
        if (mcpLlmServer != null && !mcpLlmServer.trim().isEmpty()) {
            logger.info("[MCP] AI Chat WebSocket endpoint enabled at /aichat, LLM server: {}", mcpLlmServer);
            this.managementApp.ws("/aichat", ws -> {
                ws.onConnect(ctx -> {
                    String sid = UUID.randomUUID().toString();
                    ctx.attribute("sessionId", sid);
                    logger.debug("[MCP] AI Chat WebSocket connected: {}", sid);
                    ctx.send("{\"type\": \"connected\", \"message\": \"AI Chat WebSocket connected. Send your messages in JSON format.\"}");
                });

                ws.onMessage(ctx -> {
                    try {
                        String sessionId = (String) ctx.attribute("sessionId");
                        if (sessionId == null) {
                            sessionId = UUID.randomUUID().toString();
                            ctx.attribute("sessionId", sessionId);
                        }
                        
                        String message = ctx.message();
                        logger.debug("[MCP] AI Chat received message from session {}: {}", sessionId, message);
                        
                        // Parse the incoming message
                        JsonNode messageNode = mapper.readTree(message);
                        String messageType = messageNode.has("type") ? messageNode.get("type").asText() : "chat";
                        String content = messageNode.has("content") ? messageNode.get("content").asText() : "";
                        
                        if ("chat".equals(messageType) && !content.trim().isEmpty()) {
                            // Add user message to conversation history
                            addMessageToHistory(sessionId, "user", content);
                            
                            // Process the chat message with LLM
                            processChatMessage(ctx, sessionId, content);
                        } else if ("clear_history".equals(messageType)) {
                            // Clear conversation history for this session
                            clearConversationHistory(sessionId);
                            ctx.send("{\"type\": \"info\", \"message\": \"Conversation history cleared.\"}");
                        } else if ("get_history".equals(messageType)) {
                            // Return current conversation history
                            List<Map<String, String>> history = getConversationHistory(sessionId);
                            ctx.send(mapper.writeValueAsString(Map.of(
                                "type", "history",
                                "history", history,
                                "sessionId", sessionId
                            )));
                        } else {
                            ctx.send("{\"type\": \"error\", \"message\": \"Invalid message format. Supported types: 'chat', 'clear_history', 'get_history'\"}");
                        }
                    } catch (Exception e) {
                        logger.error("[MCP] AI Chat message processing error", e);
                        try {
                            ctx.send("{\"type\": \"error\", \"message\": \"Failed to process message: " + e.getMessage() + "\"}");
                        } catch (Exception ignored) {}
                    }
                });

                ws.onClose(ctx ->
                        logger.debug("[MCP] AI Chat WebSocket disconnected: {}",
                        Objects.requireNonNull(ctx.attribute("sessionId")).toString()));

                ws.onError(ctx -> {
                    Throwable error = ctx.error();
                    // 检查是否是WebSocket空闲超时错误
                    if (error instanceof org.eclipse.jetty.websocket.api.exceptions.WebSocketTimeoutException) {
                        // 如果是空闲超时错误，记录为调试信息而不是错误
                        logger.debug("[MCP] AI Chat WebSocket idle timeout (connection closed due to inactivity): {}", error.getMessage());
                    } else {
                        // 其他错误仍然记录为错误
                        logger.error("[MCP] AI Chat WebSocket error:", error);
                    }
                });
            });
        } else {
            logger.info("[MCP] AI Chat WebSocket endpoint disabled (no mcp_llm_server configured)");
        }
    }

    /**
     * Generate a JSON array of all registered tool definitions.
     */
    private JsonNode generateToolDefinitionsJsonArray() {
        List<Map<String, Object>> toolList = new ArrayList<>();
        for (Tool tool : tools.values()) {
            Map<String, Object> toolObj = new HashMap<>();
            toolObj.put("name", tool.name);
            toolObj.put("description", tool.description);
            toolObj.put("inputSchema", tool.inputSchema);
            if (tool.category != null) {
                toolObj.put("category", tool.category);
            }
            toolList.add(toolObj);
        }
        return mapper.valueToTree(toolList);
    }

    /**
     * Group tool definitions by category.
     * @return Map where key is category (or "uncategorized" if null), value is JSON array of tools in that category.
     */
    private Map<String, JsonNode> generateToolDefinitionsByCategory() {
        Map<String, List<Map<String, Object>>> grouped = new HashMap<>();
        for (Tool tool : tools.values()) {
            String category = tool.category != null ? tool.category : "uncategorized";
            Map<String, Object> toolObj = new HashMap<>();
            toolObj.put("name", tool.name);
            toolObj.put("description", tool.description);
            toolObj.put("inputSchema", tool.inputSchema);
            if (tool.category != null) {
                toolObj.put("category", tool.category);
            }
            grouped.computeIfAbsent(category, k -> new ArrayList<>()).add(toolObj);
        }
        Map<String, JsonNode> result = new HashMap<>();
        for (Map.Entry<String, List<Map<String, Object>>> entry : grouped.entrySet()) {
            result.put(entry.getKey(), mapper.valueToTree(entry.getValue()));
        }
        return result;
    }

    /**
     * Dump all tools as a JSON string.
     */
    private String dumpToolsAsJson() throws IOException {
        return mapper.writerWithDefaultPrettyPrinter().writeValueAsString(generateToolDefinitionsJsonArray());
    }

    /**
     * Generate a JSON array of all registered resource definitions.
     */
    private JsonNode generateResourceDefinitionsJsonArray() {
        List<Map<String, Object>> resourceList = new ArrayList<>();
        for (Resource res : resources.values()) {
            Map<String, Object> resObj = new HashMap<>();
            resObj.put("uri", res.uri);
            resObj.put("name", res.name);
            resObj.put("description", res.description);
            resObj.put("mimeType", res.mimeType);
            resObj.put("contents", res.contents);
            if (res.category != null) {
                resObj.put("category", res.category);
            }
            resourceList.add(resObj);
        }
        return mapper.valueToTree(resourceList);
    }

    /**
     * Group resource definitions by category.
     * @return Map where key is category (or "uncategorized" if null), value is JSON array of resources in that category.
     */
    private Map<String, JsonNode> generateResourceDefinitionsByCategory() {
        Map<String, List<Map<String, Object>>> grouped = new HashMap<>();
        for (Resource res : resources.values()) {
            String category = res.category != null ? res.category : "uncategorized";
            Map<String, Object> resObj = new HashMap<>();
            resObj.put("uri", res.uri);
            resObj.put("name", res.name);
            resObj.put("description", res.description);
            resObj.put("mimeType", res.mimeType);
            resObj.put("contents", res.contents);
            if (res.category != null) {
                resObj.put("category", res.category);
            }
            grouped.computeIfAbsent(category, k -> new ArrayList<>()).add(resObj);
        }
        Map<String, JsonNode> result = new HashMap<>();
        for (Map.Entry<String, List<Map<String, Object>>> entry : grouped.entrySet()) {
            result.put(entry.getKey(), mapper.valueToTree(entry.getValue()));
        }
        return result;
    }

    /**
     * Dump all resources as a JSON string.
     */
    private String dumpResourcesAsJson() throws IOException {
        return mapper.writerWithDefaultPrettyPrinter().writeValueAsString(generateResourceDefinitionsJsonArray());
    }

    /**
     * Generate a JSON array of all registered service definitions.
     */
    private JsonNode generateServiceDefinitionsJsonArray() {
        List<Map<String, Object>> serviceList = new ArrayList<>();
        for (Service service : services.values()) {
            Map<String, Object> serviceObj = new HashMap<>();
            serviceObj.put("name", service.name);
            serviceObj.put("description", service.description);
            if (service.category != null) {
                serviceObj.put("category", service.category);
            }
            serviceObj.put("capabilities", service.capabilities);
            serviceObj.put("use_cases", service.useCases);
            
            // Convert parameters
            List<Map<String, Object>> paramList = new ArrayList<>();
            for (ServiceParameter param : service.parameters) {
                Map<String, Object> paramObj = new HashMap<>();
                paramObj.put("name", param.name);
                paramObj.put("type", param.type);
                paramObj.put("required", param.required);
                paramObj.put("description", param.description);
                paramList.add(paramObj);
            }
            serviceObj.put("parameters", paramList);
            
            // Convert examples
            List<Map<String, Object>> exampleList = new ArrayList<>();
            for (ServiceExample ex : service.examples) {
                Map<String, Object> exampleObj = new HashMap<>();
                exampleObj.put("user_query", ex.userQuery);
                exampleObj.put("parameters", ex.parameters);
                exampleList.add(exampleObj);
            }
            serviceObj.put("examples", exampleList);
            
            serviceList.add(serviceObj);
        }
        return mapper.valueToTree(serviceList);
    }

    /**
     * Group service definitions by category.
     * @return Map where key is category (or "uncategorized" if null), value is JSON array of services in that category.
     */
    private Map<String, JsonNode> generateServiceDefinitionsByCategory() {
        Map<String, List<Map<String, Object>>> grouped = new HashMap<>();
        for (Service service : services.values()) {
            String category = service.category != null ? service.category : "uncategorized";
            Map<String, Object> serviceObj = new HashMap<>();
            serviceObj.put("name", service.name);
            serviceObj.put("description", service.description);
            if (service.category != null) {
                serviceObj.put("category", service.category);
            }
            serviceObj.put("capabilities", service.capabilities);
            serviceObj.put("use_cases", service.useCases);
            
            // Convert parameters
            List<Map<String, Object>> paramList = new ArrayList<>();
            for (ServiceParameter param : service.parameters) {
                Map<String, Object> paramObj = new HashMap<>();
                paramObj.put("name", param.name);
                paramObj.put("type", param.type);
                paramObj.put("required", param.required);
                paramObj.put("description", param.description);
                paramList.add(paramObj);
            }
            serviceObj.put("parameters", paramList);
            
            // Convert examples
            List<Map<String, Object>> exampleList = new ArrayList<>();
            for (ServiceExample ex : service.examples) {
                Map<String, Object> exampleObj = new HashMap<>();
                exampleObj.put("user_query", ex.userQuery);
                exampleObj.put("parameters", ex.parameters);
                exampleList.add(exampleObj);
            }
            serviceObj.put("examples", exampleList);
            
            grouped.computeIfAbsent(category, k -> new ArrayList<>()).add(serviceObj);
        }
        Map<String, JsonNode> result = new HashMap<>();
        for (Map.Entry<String, List<Map<String, Object>>> entry : grouped.entrySet()) {
            result.put(entry.getKey(), mapper.valueToTree(entry.getValue()));
        }
        return result;
    }

    /**
     * Dump all services as a JSON string.
     */
    private String dumpServicesAsJson() throws IOException {
        return mapper.writerWithDefaultPrettyPrinter().writeValueAsString(generateServiceDefinitionsJsonArray());
    }

    /**
     * Read existing config file (if exists) and return a JsonNode representing the whole config.
     * The config is expected to be a JSON object with optional "tools" and "resources" fields.
     * If the file does not exist or is invalid, returns an empty object.
     */
    private JsonNode readConfigFile(File configFile) {
        if (!configFile.exists() || configFile.length() == 0) {
            return mapper.createObjectNode();
        }
        try {
            JsonNode root = mapper.readTree(configFile);
            if (root.isObject()) {
                return root;
            } else if (root.isArray()) {
                // Legacy format: assume it's an array of tools (or resources?)
                // We'll treat it as tools array and wrap into an object.
                ObjectNode obj = mapper.createObjectNode();
                obj.set("tools", root);
                return obj;
            } else {
                logger.warn("[MCP] Config file has unexpected format, treating as empty");
                return mapper.createObjectNode();
            }
        } catch (Exception e) {
            logger.warn("[MCP] Failed to parse config file, treating as empty", e);
            return mapper.createObjectNode();
        }
    }

    /**
     * Update the tools section in a category .service file.
     * Reads existing file (if any), merges tools, keeps resources unchanged.
     * Writes back as a JSON object with "tools" and "resources" fields.
     */
    private void updateToolsInCategoryFile(File configDir, String category, JsonNode newTools) throws IOException {
        String safeCategory = category.replaceAll("[\\\\/:*?\"<>|]", "_");
        String fileName = safeCategory + ".service";
        File targetFile = new File(configDir, fileName);
        JsonNode root = readConfigFile(targetFile);
        ObjectNode rootObj;
        if (root.isObject()) {
            rootObj = (ObjectNode) root;
        } else {
            // If root is array or something else, treat as empty object
            rootObj = mapper.createObjectNode();
        }
        rootObj.set("tools", newTools);
        // Ensure resources field exists (if missing, create empty array)
        if (!rootObj.has("resources")) {
            rootObj.set("resources", mapper.createArrayNode());
        }
        String json = mapper.writerWithDefaultPrettyPrinter().writeValueAsString(rootObj);
        Files.write(targetFile.toPath(), json.getBytes());
        logger.debug("[MCP] Updated tools in category '{}' to {}", category, targetFile.getAbsolutePath());
    }

    /**
     * Update the resources section in a category .service file.
     */
    private void updateResourcesInCategoryFile(File configDir, String category, JsonNode newResources) throws IOException {
        String safeCategory = category.replaceAll("[\\\\/:*?\"<>|]", "_");
        String fileName = safeCategory + ".service";
        File targetFile = new File(configDir, fileName);
        JsonNode root = readConfigFile(targetFile);
        ObjectNode rootObj;
        if (root.isObject()) {
            rootObj = (ObjectNode) root;
        } else {
            rootObj = mapper.createObjectNode();
        }
        rootObj.set("resources", newResources);
        if (!rootObj.has("tools")) {
            rootObj.set("tools", mapper.createArrayNode());
        }
        String json = mapper.writerWithDefaultPrettyPrinter().writeValueAsString(rootObj);
        Files.write(targetFile.toPath(), json.getBytes());
        logger.debug("[MCP] Updated resources in category '{}' to {}", category, targetFile.getAbsolutePath());
    }

    /**
     * Update the services section in a category .service file.
     */
    private void updateServicesInCategoryFile(File configDir, String category, JsonNode newServices) throws IOException {
        String safeCategory = category.replaceAll("[\\\\/:*?\"<>|]", "_");
        String fileName = safeCategory + ".service";
        File targetFile = new File(configDir, fileName);
        JsonNode root = readConfigFile(targetFile);
        ObjectNode rootObj;
        if (root.isObject()) {
            rootObj = (ObjectNode) root;
        } else {
            rootObj = mapper.createObjectNode();
        }
        rootObj.set("services", newServices);
        // Ensure tools and resources fields exist
        if (!rootObj.has("tools")) {
            rootObj.set("tools", mapper.createArrayNode());
        }
        if (!rootObj.has("resources")) {
            rootObj.set("resources", mapper.createArrayNode());
        }
        String json = mapper.writerWithDefaultPrettyPrinter().writeValueAsString(rootObj);
        Files.write(targetFile.toPath(), json.getBytes());
        logger.debug("[MCP] Updated services in category '{}' to {}", category, targetFile.getAbsolutePath());
    }

    public void addTool(String name, String description, JsonNode inputSchema, Function<Map<String,Object>, Object> handler, String category) {
        tools.put(name, new Tool(name, description, inputSchema, handler, category));
    }

    public void addResource(String uri, String name, String description, String mimeType, Object contents, String category) {
        resources.put(uri, new Resource(uri, name, description, mimeType, contents, category));
    }

    public void addService(String name, String description, String category, List<String> capabilities,
                           List<String> useCases, List<ServiceParameter> parameters, List<ServiceExample> examples) {
        services.put(name, new Service(name, description, category, capabilities, useCases, parameters, examples));
    }

    /**
     * Process chat message by calling the configured LLM server with conversation history.
     */
    private void processChatMessage(WsContext ctx, String sessionId, String userMessage) {
        CompletableFuture.runAsync(() -> {
            try {
                // Parse mcp_llm_server configuration: <service>:<ip>:<port>:<model>
                // Model name may contain colons (e.g., "qwen2.5:1.5b"), so we split only first three colons
                String[] parts = mcpLlmServer.split(":", 4);
                if (parts.length < 4) {
                    ctx.send("{\"type\": \"error\", \"message\": \"Invalid mcp_llm_server configuration format. Expected <service>:<ip>:<port>:<model>\"}");
                    return;
                }
                
                String service = parts[0];
                String host = parts[1];
                String port = parts[2];
                String model = parts[3];
                
                logger.debug("[MCP] Calling LLM server for session {}: {}://{}:{}, model: {}",
                            sessionId, service, host, port, model);
                
                // Get conversation history for context
                List<Map<String, String>> conversationHistory = getConversationHistory(sessionId);
                
                // For now, we'll implement a simple HTTP-based LLM call
                // This is a placeholder implementation that should be adapted based on the actual LLM API
                String llmResponse = callLlmApiWithHistory(service, host, port, model, userMessage, conversationHistory);
                
                // Add AI response to conversation history
                addMessageToHistory(sessionId, "assistant", llmResponse);
                
                // Send response back to client
                String responseJson = mapper.writeValueAsString(Map.of(
                    "type", "response",
                    "content", llmResponse,
                    "timestamp", System.currentTimeMillis(),
                    "sessionId", sessionId
                ));
                ctx.send(responseJson);
                
            } catch (Exception e) {
                // Check if this is a ClosedChannelException (connection closed during send)
                Throwable cause = e;
                boolean isClosedChannel = false;
                while (cause != null) {
                    if (cause instanceof java.nio.channels.ClosedChannelException) {
                        isClosedChannel = true;
                        break;
                    }
                    cause = cause.getCause();
                }
                
                if (isClosedChannel) {
                    // Just log at debug level, don't send error to client (connection already closed)
                    logger.debug("[MCP] Connection closed while sending response to AI chat for session {}", sessionId);
                } else {
                    logger.error("[MCP] Failed to process chat message for session {}", sessionId, e);
                    try {
                        ctx.send("{\"type\": \"error\", \"message\": \"Failed to get response from AI: " + e.getMessage() + "\"}");
                    } catch (Exception ignored) {}
                }
            }
        }, executor);
    }
    
    /**
     * Generate service information string for the prompt.
     */
    private String generateServicesInfo() {
        if (services.isEmpty()) {
            return "No services available.";
        }
        
        StringBuilder sb = new StringBuilder();
        for (Service service : services.values()) {
            sb.append("- ").append(service.name()).append(": ").append(service.description()).append("\n");
            sb.append("  Capabilities: ").append(String.join(", ", service.capabilities())).append("\n");
            sb.append("  Use cases: ").append(String.join(", ", service.useCases())).append("\n");
            
            // Add parameters
            if (!service.parameters().isEmpty()) {
                sb.append("  Parameters:\n");
                for (ServiceParameter param : service.parameters()) {
                    sb.append("    * ").append(param.name()).append(" (").append(param.type()).append(")");
                    if (param.required()) {
                        sb.append(" [required]");
                    }
                    sb.append(": ").append(param.description()).append("\n");
                }
            }
            
            // Add examples
            if (!service.examples().isEmpty()) {
                sb.append("  Examples:\n");
                for (ServiceExample ex : service.examples()) {
                    sb.append("    * User query: \"").append(ex.userQuery()).append("\"\n");
                    sb.append("      Parameters: ").append(ex.parameters()).append("\n");
                }
            }
            sb.append("\n");
        }
        return sb.toString();
    }
    
    /**
     * Generate the system prompt with service information.
     */
    private String generateSystemPrompt(String servicesInfo, String language, String userQuery) {
        return String.format(
            "You are an intelligent service routing decision-maker. Based on the user query and available service information, decide whether to call a service.\n\n" +
            "Available service information:\n" +
            "%s\n" +
            "Answer language: %s\n" +
            "User query: \"%s\"\n\n" +
            "1. What is the user's query intent?\n\n" +
            "2. Is there a service that can meet this need?\n\n" +
            "3. If a service needs to be called, which service? What are the parameters?\n\n" +
            "4. If no service needs to be called, what is the direct answer?\n\n" +
            "Please return the decision result in JSON format:\n" +
            "{\n" +
            "\t\"decision\": \"call_service\" | \"direct_answer\" | \"need_clarification\",\n" +
            "\t\"reasoning\": \"Decision reasoning and analysis process\",\n" +
            "\t\"service_name\": \"Service name if a service needs to be called\",\n" +
            "\t\"parameters\": {\"param1\": \"value1\", ...},\n" +
            "\t\"confidence\": Confidence level between 0.0 and 1.0,\n" +
            "\t\"direct_answer\": \"The answer content if given directly\"\n" +
            "}\n\n" +
            "Note:\n" +
            "- The service is invoked only when it can accurately provide the information the user needs.\n" +
            "- For greetings, small talk, and general knowledge questions, answer directly.\n" +
            "- If information is insufficient to determine the answer, request clarification from the user.\n" +
            "- Answer strictly according to the language requirements in the prompt.",
            servicesInfo, language, userQuery
        );
    }
    
    /**
     * Generate the system prompt with service information and conversation history context.
     * This enhanced prompt includes conversation history to provide better context for multi-turn conversations.
     */
    private String generateSystemPromptWithHistory(String servicesInfo, String language, String userQuery,
                                                   List<Map<String, String>> conversationHistory) {
        // Build conversation history context
        StringBuilder historyContext = new StringBuilder();
        if (conversationHistory != null && !conversationHistory.isEmpty()) {
            historyContext.append("Previous conversation history (most recent first):\n");
            // Show recent history (last 5 exchanges for context)
            int startIdx = Math.max(0, conversationHistory.size() - 10); // Show up to 10 messages (5 exchanges)
            for (int i = startIdx; i < conversationHistory.size(); i++) {
                Map<String, String> msg = conversationHistory.get(i);
                String role = msg.get("role");
                String content = msg.get("content");
                // Truncate long messages for readability
                String displayContent = content.length() > 200 ? content.substring(0, 200) + "..." : content;
                historyContext.append(String.format("- %s: %s\n", role.equals("user") ? "User" : "Assistant", displayContent));
            }
            historyContext.append("\n");
        } else {
            historyContext.append("No previous conversation history.\n\n");
        }
        
        return String.format(
            "You are an intelligent service routing decision-maker with conversation history awareness. " +
            "You are having a multi-turn conversation with the user. Consider the conversation history when making decisions.\n\n" +
            "Available service information:\n" +
            "%s\n" +
            "Answer language: %s\n" +
            "%s" + // Conversation history context
            "Current user query: \"%s\"\n\n" +
            "Analysis steps:\n" +
            "1. Review the conversation history to understand the context and user's intent.\n" +
            "2. Analyze the current user query in the context of the conversation history.\n" +
            "3. Determine if there is a service that can meet this need, considering the conversation context.\n" +
            "4. If a service needs to be called, which service? What are the parameters?\n" +
            "5. If no service needs to be called, provide a direct answer that continues the conversation naturally.\n" +
            "6. If information is insufficient, ask clarifying questions that reference previous conversation context.\n\n" +
            "Please return the decision result in JSON format:\n" +
            "{\n" +
            "\t\"decision\": \"call_service\" | \"direct_answer\" | \"need_clarification\",\n" +
            "\t\"reasoning\": \"Decision reasoning and analysis process, including how conversation history influenced the decision\",\n" +
            "\t\"service_name\": \"Service name if a service needs to be called\",\n" +
            "\t\"parameters\": {\"param1\": \"value1\", ...},\n" +
            "\t\"confidence\": Confidence level between 0.0 and 1.0,\n" +
            "\t\"direct_answer\": \"The answer content if given directly\",\n" +
            "\t\"clarification_question\": \"Question to ask if more information is needed\"\n" +
            "}\n\n" +
            "Important considerations for multi-turn conversations:\n" +
            "- Maintain consistency with previous responses.\n" +
            "- Reference relevant information from conversation history when appropriate.\n" +
            "- If the user is continuing a previous topic, use the context to provide better responses.\n" +
            "- For follow-up questions, understand what was discussed earlier.\n" +
            "- The service should be invoked only when it can accurately provide the information the user needs.\n" +
            "- For greetings, small talk, and general knowledge questions, answer directly.\n" +
            "- If information is insufficient to determine the answer, request clarification from the user.\n" +
            "- Answer strictly according to the language requirements in the prompt.",
            servicesInfo, language, historyContext.toString(), userQuery
        );
    }
    
    /**
     * Detect language from user query (simplified detection).
     */
    private String detectLanguage(String userQuery) {
        // Simple detection: if contains Chinese characters, use Chinese, otherwise English
        for (char c : userQuery.toCharArray()) {
            if (Character.UnicodeScript.of(c) == Character.UnicodeScript.HAN) {
                return "zh-CN";
            }
        }
        return "en";
    }
    
    /**
     * Call LLM API based on service type with conversation history.
     * This method builds a complete message history including system prompt, conversation history, and current user message.
     */
    private String callLlmApiWithHistory(String service, String host, String port, String model,
                                         String userMessage, List<Map<String, String>> conversationHistory)
                                         throws IOException, InterruptedException {
        // Default implementation for OpenAI-compatible APIs
        // Support both "local" and "localhost" as service types
        if ("openai".equalsIgnoreCase(service) || "local".equalsIgnoreCase(service) || "localhost".equalsIgnoreCase(service)) {
            // Construct URL
            String url = "http://" + host + ":" + port + "/v1/chat/completions";
            
            // Generate services info and system prompt
            String servicesInfo = generateServicesInfo();
            String language = detectLanguage(userMessage);
            String systemPrompt = generateSystemPromptWithHistory(servicesInfo, language, userMessage, conversationHistory);
            
            // Build messages list with system prompt, conversation history, and current user message
            List<Map<String, String>> messages = new ArrayList<>();
            
            // Add system prompt
            messages.add(Map.of("role", "system", "content", systemPrompt));
            
            // Add conversation history (excluding the current user message which will be added separately)
            for (Map<String, String> historyMsg : conversationHistory) {
                // Skip the current user message if it's already in history (it will be added at the end)
                if (!(historyMsg.get("role").equals("user") && historyMsg.get("content").equals(userMessage))) {
                    messages.add(Map.of("role", historyMsg.get("role"), "content", historyMsg.get("content")));
                }
            }
            
            // Add current user message
            messages.add(Map.of("role", "user", "content", userMessage));
            
            // Prepare request body
            Map<String, Object> requestBody = new HashMap<>();
            requestBody.put("model", model);
            requestBody.put("messages", messages);
            requestBody.put("max_tokens", 2000); // Increased for longer responses
            requestBody.put("temperature", 0.3); // Lower temperature for more deterministic routing decisions
            
            String requestBodyJson = mapper.writeValueAsString(requestBody);
            
            // Create HTTP client and request
            HttpClient client = HttpClient.newHttpClient();
            HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(requestBodyJson))
                .build();
            
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
            
            if (response.statusCode() == 200) {
                JsonNode responseJson = mapper.readTree(response.body());
                JsonNode choices = responseJson.get("choices");
                if (choices != null && choices.isArray() && !choices.isEmpty()) {
                    JsonNode message = choices.get(0).get("message");
                    if (message != null && message.has("content")) {
                        return message.get("content").asText();
                    }
                }
                return "No response content found in LLM response";
            } else {
                throw new IOException("LLM API request failed with status: " + response.statusCode() + ", body: " + response.body());
            }
        } else {
            // For other services, return a placeholder response
            return "LLM service '" + service + "' is configured but not yet implemented. User message: " + userMessage;
        }
    }
    
    /**
     * Call LLM API based on service type.
     * This is a simplified implementation that should be extended based on actual LLM API requirements.
     */
    private String callLlmApi(String service, String host, String port, String model, String userMessage) throws IOException, InterruptedException {
        // Default implementation for OpenAI-compatible APIs
        // Support both "local" and "localhost" as service types
        if ("openai".equalsIgnoreCase(service) || "local".equalsIgnoreCase(service) || "localhost".equalsIgnoreCase(service)) {
            // Construct URL
            String url = "http://" + host + ":" + port + "/v1/chat/completions";
            
            // Generate services info and system prompt
            String servicesInfo = generateServicesInfo();
            String language = detectLanguage(userMessage);
            String systemPrompt = generateSystemPrompt(servicesInfo, language, userMessage);
            
            // Prepare request body with system prompt and user message
            Map<String, Object> requestBody = new HashMap<>();
            requestBody.put("model", model);
            requestBody.put("messages", List.of(
                Map.of("role", "system", "content", systemPrompt),
                Map.of("role", "user", "content", userMessage)
            ));
            requestBody.put("max_tokens", 2000); // Increased for longer responses
            requestBody.put("temperature", 0.3); // Lower temperature for more deterministic routing decisions
            
            String requestBodyJson = mapper.writeValueAsString(requestBody);
            
            // Create HTTP client and request
            HttpClient client = HttpClient.newHttpClient();
            HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(requestBodyJson))
                .build();
            
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
            
            if (response.statusCode() == 200) {
                JsonNode responseJson = mapper.readTree(response.body());
                JsonNode choices = responseJson.get("choices");
                if (choices != null && choices.isArray() && !choices.isEmpty()) {
                    JsonNode message = choices.get(0).get("message");
                    if (message != null && message.has("content")) {
                        return message.get("content").asText();
                    }
                }
                return "No response content found in LLM response";
            } else {
                throw new IOException("LLM API request failed with status: " + response.statusCode() + ", body: " + response.body());
            }
        } else {
            // For other services, return a placeholder response
            return "LLM service '" + service + "' is configured but not yet implemented. User message: " + userMessage;
        }
    }

    public void shutdown() {
        executor.shutdown();
        // Clean up expired sessions
        cleanupExpiredSessions();
    }
    
    /**
     * Clean up expired conversation sessions.
     */
    private void cleanupExpiredSessions() {
        long now = System.currentTimeMillis();
        Iterator<Map.Entry<String, ConversationSession>> it = conversationSessions.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, ConversationSession> entry = it.next();
            if (now - entry.getValue().getLastActivityTime() > SESSION_TIMEOUT_MS) {
                it.remove();
                logger.debug("[MCP] Cleaned up expired conversation session: {}", entry.getKey());
            }
        }
    }
    
    /**
     * Get or create a conversation session for the given session ID.
     */
    private ConversationSession getOrCreateSession(String sessionId) {
        return conversationSessions.compute(sessionId, (key, existing) -> {
            if (existing == null || System.currentTimeMillis() - existing.getLastActivityTime() > SESSION_TIMEOUT_MS) {
                logger.debug("[MCP] Creating new conversation session: {}", sessionId);
                return new ConversationSession(sessionId);
            }
            existing.updateActivityTime();
            return existing;
        });
    }
    
    /**
     * Add a message to the conversation history.
     */
    private void addMessageToHistory(String sessionId, String role, String content) {
        ConversationSession session = getOrCreateSession(sessionId);
        session.addMessage(role, content);
        logger.debug("[MCP] Added message to session {}: {}: {}", sessionId, role,
                     content.length() > 50 ? content.substring(0, 50) + "..." : content);
    }
    
    /**
     * Get conversation history for a session.
     */
    private List<Map<String, String>> getConversationHistory(String sessionId) {
        ConversationSession session = conversationSessions.get(sessionId);
        if (session == null) {
            return new ArrayList<>();
        }
        return session.getMessages();
    }
    
    /**
     * Clear conversation history for a session.
     */
    private void clearConversationHistory(String sessionId) {
        conversationSessions.remove(sessionId);
        logger.debug("[MCP] Cleared conversation history for session: {}", sessionId);
    }

    private record Tool(String name, String description, JsonNode inputSchema,
                        Function<Map<String, Object>, Object> handler, String category) {
    }

    private record Resource(String uri, String name, String description, String mimeType, Object contents,
                            String category) {
    }

    private record Service(String name, String description, String category, List<String> capabilities,
                           List<String> useCases, List<ServiceParameter> parameters, List<ServiceExample> examples) {
    }

    private record ServiceParameter(String name, String type, boolean required, String description) {
    }

    private record ServiceExample(String userQuery, Map<String, Object> parameters) {
    }
    
    /**
     * Represents a conversation session with message history.
     */
    private static class ConversationSession {
        private final String sessionId;
        private final List<Map<String, String>> messages;
        private long lastActivityTime;
        
        public ConversationSession(String sessionId) {
            this.sessionId = sessionId;
            this.messages = new ArrayList<>();
            this.lastActivityTime = System.currentTimeMillis();
        }
        
        public void addMessage(String role, String content) {
            // Limit the number of messages to avoid excessive memory usage
            if (messages.size() >= MAX_HISTORY_MESSAGES) {
                messages.remove(0); // Remove oldest message
            }
            messages.add(Map.of("role", role, "content", content));
            updateActivityTime();
        }
        
        public List<Map<String, String>> getMessages() {
            return new ArrayList<>(messages); // Return a copy
        }
        
        public void updateActivityTime() {
            this.lastActivityTime = System.currentTimeMillis();
        }
        
        public long getLastActivityTime() {
            return lastActivityTime;
        }
        
        public String getSessionId() {
            return sessionId;
        }
    }
}
