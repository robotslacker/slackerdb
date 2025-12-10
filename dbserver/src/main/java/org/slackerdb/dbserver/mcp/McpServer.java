package org.slackerdb.dbserver.mcp;

import ch.qos.logback.classic.Logger;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.javalin.Javalin;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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
    private final ObjectMapper mapper = new ObjectMapper();
    private final ExecutorService executor = Executors.newCachedThreadPool();
    private final Logger logger;
    private final String mcpConfigPath;

    public McpServer(Logger logger) {
        this(logger, "");
    }

    public McpServer(Logger logger, String mcpConfigPath) {
        this.logger = logger;
        this.mcpConfigPath = mcpConfigPath;
    }

    public void run(Javalin app, Connection conn) throws Exception {

        // Example tool: Echo
        ObjectMapper localMapper = new ObjectMapper();
        addTool("echo", "Echo back the input text",
                localMapper.createObjectNode().put("type", "object").set("properties",
                        localMapper.createObjectNode().set("text", localMapper.createObjectNode().put("type", "string"))),
                arguments -> Map.of("echo", arguments.get("text")));

        // Example resource: a simple text file
        addResource("file:///example.txt", "Example File",
                "A simple text file for demonstration", "text/plain",
                "Hello, MCP!");

        // SSE endpoint for MCP protocol
        app.sse("/sse", client -> {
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
                e.printStackTrace();
            }
        });

        // JSON-RPC over HTTP endpoint for MCP
        app.post("/jsonrpc", ctx -> {
            JsonNode request = mapper.readTree(ctx.body());
            String method = request.get("method").asText();
            JsonNode params = request.get("params");
            JsonNode id = request.get("id");

            if ("tools/list".equals(method)) {
                List<Map<String, Object>> toolList = new ArrayList<>();
                for (Tool tool : tools.values()) {
                    toolList.add(Map.of(
                        "name", tool.name,
                        "description", tool.description,
                        "inputSchema", tool.inputSchema
                    ));
                }
                ctx.result(mapper.writeValueAsString(Map.of(
                    "jsonrpc", "2.0",
                    "id", id,
                    "result", Map.of("tools", toolList)
                )));
            } else if ("tools/call".equals(method)) {
                String toolName = params.get("name").asText();
                JsonNode arguments = params.get("arguments");
                Tool tool = tools.get(toolName);
                if (tool == null) {
                    ctx.result(mapper.writeValueAsString(Map.of(
                        "jsonrpc", "2.0",
                        "id", id,
                        "error", Map.of("code", -32601, "message", "Tool not found")
                    )));
                    return;
                }
                Map<String, Object> argsMap = mapper.convertValue(arguments, new TypeReference<>() {});
                CompletableFuture<Object> future = CompletableFuture.supplyAsync(() -> tool.handler.apply(argsMap), executor);
                Object result = future.get();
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
                        "mimeType", res.mimeType
                    ));
                }
                ctx.result(mapper.writeValueAsString(Map.of(
                    "jsonrpc", "2.0",
                    "id", id,
                    "result", Map.of("resources", resourceList)
                )));
            } else if ("resources/read".equals(method)) {
                String uri = params.get("uri").asText();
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
            } else {
                ctx.result(mapper.writeValueAsString(Map.of(
                    "jsonrpc", "2.0",
                    "id", id,
                    "error", Map.of("code", -32601, "message", "Method not found")
                )));
            }
        });

        // Register MCP Tool endpoint
        app.post("/mcp/registerMCPTool", ctx -> {
            try {
                JsonNode body = mapper.readTree(ctx.body());
                String name = body.get("name").asText();
                String description = body.get("description").asText();
                JsonNode inputSchema = body.get("inputSchema");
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
                addTool(name, description, inputSchema, handler);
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
        app.post("/mcp/unregisterMCPTool", ctx -> {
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
        app.post("/mcp/registerMCPResource", ctx -> {
            try {
                JsonNode body = mapper.readTree(ctx.body());
                String uri = body.get("uri").asText();
                String name = body.get("name").asText();
                String description = body.get("description").asText();
                String mimeType = body.get("mimeType").asText();
                Object contents = body.get("contents");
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
                addResource(uri, name, description, mimeType, contents);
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
        app.post("/mcp/unregisterMCPResource", ctx -> {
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
    }

    public void addTool(String name, String description, JsonNode inputSchema, Function<Map<String,Object>, Object> handler) {
        tools.put(name, new Tool(name, description, inputSchema, handler));
    }

    public void addResource(String uri, String name, String description, String mimeType, Object contents) {
        resources.put(uri, new Resource(uri, name, description, mimeType, contents));
    }


    private static class Tool {
        final String name;
        final String description;
        final JsonNode inputSchema;
        final Function<Map<String,Object>, Object> handler;

        Tool(String name, String description, JsonNode inputSchema, Function<Map<String,Object>, Object> handler) {
            this.name = name;
            this.description = description;
            this.inputSchema = inputSchema;
            this.handler = handler;
        }
    }

    private static class Resource {
        final String uri;
        final String name;
        final String description;
        final String mimeType;
        final Object contents;

        Resource(String uri, String name, String description, String mimeType, Object contents) {
            this.uri = uri;
            this.name = name;
            this.description = description;
            this.mimeType = mimeType;
            this.contents = contents;
        }
    }
}
