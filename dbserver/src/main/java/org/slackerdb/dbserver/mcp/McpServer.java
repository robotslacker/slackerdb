package org.slackerdb.dbserver.mcp;

import ch.qos.logback.classic.Logger;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.javalin.Javalin;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Function;
import java.nio.file.Files;
import java.nio.file.Path;
import java.io.IOException;
import org.slackerdb.common.utils.Sleeper;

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
    private MCPServerMonitorThread monitorThread;

    public McpServer(Logger logger) {
        this(logger, "");
    }

    public McpServer(Logger logger, String mcpConfigPath) {
        this.logger = logger;
        this.mcpConfigPath = mcpConfigPath;
    }

    public void run(Javalin app, Connection conn) throws Exception {
        // 启动监控线程（如果配置了mcp_config路径）
        if (mcpConfigPath != null && !mcpConfigPath.isEmpty() && monitorThread == null) {
            monitorThread = new MCPServerMonitorThread(mcpConfigPath);
            monitorThread.start();
            logger.info("[MCP] Started monitoring mcp_config at {}", mcpConfigPath);
        }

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
    }

    public void addTool(String name, String description, JsonNode inputSchema, Function<Map<String,Object>, Object> handler) {
        tools.put(name, new Tool(name, description, inputSchema, handler));
    }

    public void addResource(String uri, String name, String description, String mimeType, Object contents) {
        resources.put(uri, new Resource(uri, name, description, mimeType, contents));
    }

    private class MCPServerMonitorThread extends Thread {
        private final Map<String, Long> lastModifiedMap = new HashMap<>();
        private final String mcpConfigPath;

        MCPServerMonitorThread(String mcpConfigPath) {
            this.mcpConfigPath = mcpConfigPath;
        }

        private boolean hasChanged(String path) {
            if (path == null || path.isEmpty()) {
                return false;
            }
            Path filePath = Path.of(path);
            if (!Files.exists(filePath)) {
                // 路径不存在，无法监视
                return false;
            }
            long lastModified;
            try {
                if (Files.isDirectory(filePath)) {
                    // 获取目录及其所有子目录中任何文件的最后修改时间
                    try (var stream = Files.walk(filePath)) {
                        lastModified = stream
                                .filter(Files::isRegularFile)
                                .mapToLong(p -> {
                                    try {
                                        return Files.getLastModifiedTime(p).toMillis();
                                    } catch (IOException e) {
                                        return 0L;
                                    }
                                })
                                .max()
                                .orElse(0L);
                    }
                } else {
                    lastModified = Files.getLastModifiedTime(filePath).toMillis();
                }
            } catch (IOException e) {
                logger.warn("[MCP] Failed to check modification time for {}: {}", path, e.getMessage());
                return false;
            }
            Long previous = lastModifiedMap.get(path);
            if (previous == null) {
                // 第一次看到，存储并返回false（无变化）
                lastModifiedMap.put(path, lastModified);
                return false;
            }
            if (!Objects.equals(previous, lastModified)) {
                lastModifiedMap.put(path, lastModified);
                return true;
            }
            return false;
        }

        @Override
        public void run() {
            // 设置线程名称
            setName("MCP-Monitor");

            // 每10秒钟检测一次变化
            while (!isInterrupted()) {
                if (hasChanged(mcpConfigPath)) {
                    logger.info("[MCP] mcp_config got changed");
                    // 可以触发重新加载配置的逻辑
                }
                try {
                    Sleeper.sleep(10 * 1000);
                } catch (InterruptedException e) {
                    this.interrupt();
                }
            }
        }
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
