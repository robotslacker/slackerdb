package org.slackerdb.dbserver.service;

import ch.qos.logback.classic.Logger;
import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.alibaba.fastjson2.JSONWriter;
import io.javalin.Javalin;
import io.javalin.websocket.WsContext;
import org.eclipse.jetty.websocket.api.exceptions.WebSocketTimeoutException;
import org.slackerdb.common.exceptions.ServerException;

import java.io.EOFException;
import java.io.IOException;
import java.net.SocketException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.channels.ClosedChannelException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * {@code /aichat}：用自然语言调用数据服务的 WebSocket 端点（dbDesk 的 AI 助手页、dbproxy 的转发都用它）。
 *
 * <p>流程：把已注册的数据服务（名字、版本、说明、参数的类型与说明）交给大模型，让它选一个服务并抽取参数；
 * 必填参数齐了就在进程内调用该服务（{@link APIService#callService}，与 {@code /api} 同一段执行逻辑），
 * 再按需让大模型把结果整理成一段话。模型不写 SQL，只能在已注册的服务里选。</p>
 *
 * <p>它不是 MCP：MCP 客户端自己带模型，直接调用数据服务工具；这里是服务器替没有 MCP 客户端的用户调用模型。
 * 以前它用一份单独的"MCP 服务"注册表，和数据服务重复、MCP 客户端也看不到，已经去掉。</p>
 *
 * <p>大模型接口只支持 OpenAI 兼容的 {@code /v1/chat/completions}：{@code openai}（https，DeepSeek 等同样走它）
 * 与 {@code ollama}（http）。配置写错时启动就报错，而不是等到第一次对话。</p>
 */
public final class AiChatService {

    /** 解析后的 {@code mcp_llm_server}。 */
    record LlmEndpoint(String backend, String url, String model, String key) {
    }

    private static final String MESSAGE_FORMAT = "<backend>:<host>:<port>:<model>, backend openai or ollama";

    private final APIService apiService;
    private final LlmEndpoint endpoint;
    private final Logger logger;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final ExecutorService executor = new ThreadPoolExecutor(2, 16, 60L, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(1000), new ThreadPoolExecutor.CallerRunsPolicy());
    private final Map<WsContext, Long> connections = new ConcurrentHashMap<>();
    private final ScheduledExecutorService heartbeat = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "aichat-heartbeat");
        thread.setDaemon(true);
        return thread;
    });
    private final AtomicBoolean heartbeatStarted = new AtomicBoolean(false);

    /**
     * @throws ServerException {@code mcp_llm_server} 格式不对、后端不认识，或 {@code openai} 没配 {@code mcp_llm_key}
     */
    public AiChatService(APIService apiService, String llmServer, String llmKey, Logger logger) {
        this.apiService = apiService;
        this.endpoint = parseEndpoint(llmServer, llmKey);
        this.logger = logger;
    }

    /** 解析 {@code <后端>:<主机>:<端口>:<模型>}；模型名里可以有冒号（如 {@code qwen3:8b}）。 */
    static LlmEndpoint parseEndpoint(String llmServer, String llmKey) {
        String[] parts = llmServer == null ? new String[0] : llmServer.trim().split(":", 4);
        if (parts.length < 4 || parts[1].isBlank() || parts[3].isBlank()) {
            throw new ServerException("Invalid mcp_llm_server [" + llmServer + "]: expected " + MESSAGE_FORMAT + ".");
        }
        String backend = parts[0].trim().toLowerCase(Locale.ROOT);
        String host = parts[1].trim();
        String port = parts[2].trim();
        if (!port.matches("\\d{1,5}")) {
            throw new ServerException("Invalid mcp_llm_server [" + llmServer + "]: port must be a number.");
        }
        String key = llmKey == null || llmKey.isBlank() ? null : llmKey.trim();
        String url = switch (backend) {
            case "ollama" -> "http://" + host + ":" + port + "/v1/chat/completions";
            case "openai" -> {
                if (key == null) {
                    throw new ServerException("mcp_llm_server uses openai, which needs mcp_llm_key.");
                }
                yield "https://" + host + ("443".equals(port) ? "" : ":" + port) + "/v1/chat/completions";
            }
            default -> throw new ServerException("Invalid mcp_llm_server [" + llmServer + "]: backend [" + parts[0]
                    + "] is not supported; use openai (any OpenAI-compatible API) or ollama.");
        };
        return new LlmEndpoint(backend, url, parts[3].trim(), key);
    }

    /** 测试用：把大模型地址换成本地的假服务。 */
    AiChatService(APIService apiService, LlmEndpoint endpoint, Logger logger) {
        this.apiService = apiService;
        this.endpoint = endpoint;
        this.logger = logger;
    }

    public void register(Javalin managementApp) {
        logger.info("[SERVER][AI CHAT    ] Chat server listening on websocket /aichat, llm {} model {}.",
                endpoint.url(), endpoint.model());
        managementApp.unsafe.routes.ws("/aichat", ws -> {
            ws.onConnect(ctx -> {
                ctx.attribute("sessionId", UUID.randomUUID().toString());
                connections.put(ctx, System.currentTimeMillis());
                startHeartbeat();
                send(ctx, Map.of("type", "connected",
                        "message", "AI Chat WebSocket connected. Send your messages in JSON format."));
            });
            ws.onMessage(ctx -> {
                String message = ctx.message();
                if ("ping".equals(message)) {
                    ctx.send("pong");
                    return;
                }
                try {
                    JSONObject node = JSON.parseObject(message);
                    String type = node.containsKey("type") ? node.getString("type") : "chat";
                    String content = node.containsKey("content") ? node.getString("content") : "";
                    if ("chat".equals(type) && content != null && !content.isBlank()) {
                        executor.execute(() -> chat(ctx, content));
                    } else if ("clear_history".equals(type)) {
                        ctx.attribute("confirmedInfo", null);
                        ctx.attribute("previousCandidateService", "");
                        send(ctx, Map.of("type", "info", "message", "Conversation history cleaned."));
                    } else {
                        send(ctx, Map.of("type", "error",
                                "message", "Invalid message format. Supported types: 'chat', 'clear_history'"));
                    }
                } catch (RuntimeException e) {
                    logger.warn("[SERVER][AI CHAT    ] invalid message: {}", e.getMessage());
                    send(ctx, Map.of("type", "error", "message", "Failed to process message: " + e.getMessage()));
                }
            });
            ws.onClose(ctx -> connections.remove(ctx));
            ws.onError(ctx -> {
                connections.remove(ctx);
                Throwable error = ctx.error();
                if (error instanceof WebSocketTimeoutException || isConnectionInterruption(error)) {
                    logger.trace("[SERVER][AI CHAT    ] connection closed: {}", error == null ? "" : error.getMessage());
                } else {
                    logger.error("[SERVER][AI CHAT    ] WebSocket error:", error);
                }
            });
        });
    }

    public void shutdown() {
        executor.shutdown();
        heartbeat.shutdownNow();
    }

    // ------------------------------------------------------------ 一轮对话

    private void chat(WsContext ctx, String userMessage) {
        try {
            List<Map<String, Object>> services = apiService.describeRegisteredServices();
            JSONObject userPrompt = new JSONObject();
            userPrompt.put("userQuery", userMessage);
            Object confirmed = ctx.attribute("confirmedInfo");
            userPrompt.put("confirmedInfo", confirmed == null ? "" : confirmed);
            Object previous = ctx.attribute("previousCandidateService");
            userPrompt.put("previousCandidateService", previous == null ? "" : previous);

            String answer = complete(systemPrompt(services), userPrompt.toJSONString());
            JSONObject choice;
            try {
                choice = JSON.parseObject(stripCodeFence(answer));
            } catch (RuntimeException e) {
                logger.warn("[SERVER][AI CHAT    ] LLM answer is not JSON, returned as is: {}", e.getMessage());
                respond(ctx, answer);
                return;
            }
            String serviceName = choice.getString("service_name");
            String version = choice.getString("service_version");
            JSONObject parameters = choice.getJSONObject("parameters");
            boolean chinese = "Chinese".equalsIgnoreCase(choice.getString("userLanguage"));

            Map<String, Object> service = serviceName == null || serviceName.isBlank()
                    ? null : findService(services, serviceName, version);
            if (service == null) {
                respond(ctx, chinese
                        ? "没有找到能回答这个问题的数据服务。已注册的服务：" + serviceNames(services)
                        : "No registered data service can answer this. Registered services: " + serviceNames(services));
                return;
            }
            ctx.attribute("previousCandidateService", serviceName);

            // 只把非空值当作已确认；缺的必填参数（没有默认值）要用户补充
            Map<String, String> values = new LinkedHashMap<>();
            if (parameters != null) {
                for (String key : parameters.keySet()) {
                    String value = parameters.getString(key);
                    if (value != null && !value.isBlank()) {
                        values.put(key, value);
                    }
                }
            }
            if (!values.isEmpty()) {
                ctx.attribute("confirmedInfo", new HashMap<>(values));
            }
            List<String> missing = missingRequired(service, values);
            if (!missing.isEmpty()) {
                respond(ctx, chinese
                        ? "需要补充信息才能查询。\n候选服务：" + serviceName + "\n已知参数：" + JSON.toJSONString(values)
                                + "\n还缺：" + String.join("、", missing)
                        : "More information is needed.\nCandidate service: " + serviceName + "\nKnown parameters: "
                                + JSON.toJSONString(values) + "\nMissing: " + String.join(", ", missing));
                return;
            }

            APIService.ServiceCallResult call = apiService.callService(serviceName,
                    String.valueOf(service.get("version")), values, false, null);
            JSONObject body = call.body() == null ? new JSONObject() : call.body();
            if (call.status() != 200 || body.getIntValue("retCode", -1) != 0) {
                String reason = body.getString("retMsg");
                respond(ctx, (chinese ? "调用服务 " : "Calling service ") + serviceName + (chinese ? " 失败：" : " failed: ")
                        + (reason == null ? "HTTP " + call.status() : reason));
                return;
            }
            String result = JSON.toJSONString(body.get("data") == null ? body : body.get("data"));
            if (!Boolean.FALSE.equals(choice.getBoolean("summary"))) {
                try {
                    result = complete(SUMMARY_SYSTEM_PROMPT,
                            SUMMARY_PROMPT.replace("${userQuery}", userMessage).replace("${serviceResult}", result));
                } catch (Exception e) {
                    logger.warn("[SERVER][AI CHAT    ] summary failed, returning the raw result: {}", e.getMessage());
                }
            }
            respond(ctx, result);
        } catch (Exception e) {
            if (isConnectionInterruption(e)) {
                logger.trace("[SERVER][AI CHAT    ] connection closed while answering");
                return;
            }
            logger.error("[SERVER][AI CHAT    ] chat failed.", e);
            send(ctx, Map.of("type", "error", "message", "Failed to get response from AI: " + e.getMessage()));
        }
    }

    private static Map<String, Object> findService(List<Map<String, Object>> services, String name, String version) {
        Map<String, Object> best = null;
        for (Map<String, Object> service : services) {
            if (!name.equals(service.get("name"))) {
                continue;
            }
            String candidate = String.valueOf(service.get("version"));
            if (version != null && !version.isBlank() && version.equals(candidate)) {
                return service;
            }
            if (best == null || APIService.compareVersions(candidate, String.valueOf(best.get("version"))) > 0) {
                best = service;
            }
        }
        return best;
    }

    @SuppressWarnings("unchecked")
    private static List<String> missingRequired(Map<String, Object> service, Map<String, String> values) {
        List<String> missing = new ArrayList<>();
        if (service.get("parameters") instanceof List<?> parameters) {
            for (Object item : parameters) {
                Map<String, Object> parameter = (Map<String, Object>) item;
                String name = String.valueOf(parameter.get("name"));
                if (Boolean.TRUE.equals(parameter.get("required")) && !values.containsKey(name)) {
                    missing.add(name);
                }
            }
        }
        return missing;
    }

    private static String serviceNames(List<Map<String, Object>> services) {
        List<String> names = new ArrayList<>();
        for (Map<String, Object> service : services) {
            names.add(service.get("name") + "@" + service.get("version"));
        }
        return names.isEmpty() ? "-" : String.join(", ", names);
    }

    /** 模型有时把 JSON 包在 ```json 代码块里。 */
    static String stripCodeFence(String text) {
        String trimmed = text == null ? "" : text.trim();
        if (trimmed.startsWith("```")) {
            int firstLine = trimmed.indexOf('\n');
            int end = trimmed.lastIndexOf("```");
            if (firstLine > 0 && end > firstLine) {
                return trimmed.substring(firstLine + 1, end).trim();
            }
        }
        return trimmed;
    }

    // ------------------------------------------------------------ 大模型

    /** 调一次 {@code /v1/chat/completions}，返回第一条回答的文本。 */
    String complete(String systemPrompt, String userMessage) throws IOException, InterruptedException {
        Map<String, Object> body = new HashMap<>();
        body.put("model", endpoint.model());
        body.put("messages", List.of(
                Map.of("role", "system", "content", systemPrompt),
                Map.of("role", "user", "content", userMessage)));
        body.put("max_tokens", 2000);
        body.put("temperature", 0.3);
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(endpoint.url()))
                .timeout(Duration.ofMinutes(3))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.toJSONString(body)));
        if (endpoint.key() != null) {
            request.header("Authorization", "Bearer " + endpoint.key());
        }
        HttpResponse<String> response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new IOException("LLM request to " + endpoint.url() + " failed with status " + response.statusCode()
                    + ": " + response.body());
        }
        JSONArray choices = JSON.parseObject(response.body()).getJSONArray("choices");
        if (choices != null && !choices.isEmpty()) {
            JSONObject message = choices.getJSONObject(0).getJSONObject("message");
            if (message != null && message.getString("content") != null) {
                return message.getString("content").trim();
            }
        }
        throw new IOException("LLM response from " + endpoint.url() + " has no message content.");
    }

    static String systemPrompt(List<Map<String, Object>> services) {
        return SELECT_PROMPT.replace("${servicesInfo}", JSON.toJSONString(services, JSONWriter.Feature.PrettyFormat));
    }

    private static final String SELECT_PROMPT = """
            You select a data service for the user's question and extract its parameters.

            Available services (JSON). Each has name, version, method, description and parameters; each parameter has
            name, type, required, and may have default and description:
            ${servicesInfo}

            The user message is JSON:
            {
              "userQuery": "...",
              "confirmedInfo": {...} or "" (parameters confirmed earlier; keep them unless the user changes them),
              "previousCandidateService": "..." or "" (the service chosen last turn, for reference)
            }

            Rules:
            1. Choose the single service that best answers userQuery. If none can, leave service_name empty.
            2. Fill parameters from userQuery and confirmedInfo. Leave a parameter empty if you are not sure.
               Write values in the parameter's type: integer and number as digits, boolean as true or false,
               date as YYYY-MM-DD.
            3. summary is false only when the user asks for raw data; otherwise true.
            4. userLanguage is "Chinese" for Chinese input, otherwise "English".
            5. Answer with one JSON object only, no explanation and no markdown:
            {
              "service_name": "name or empty",
              "service_version": "version or empty",
              "parameters": {"param": "value or empty"},
              "summary": true,
              "userLanguage": "Chinese" or "English"
            }
            """;

    private static final String SUMMARY_SYSTEM_PROMPT =
            "You turn the result of a data service into a short natural-language answer.";

    private static final String SUMMARY_PROMPT = """
            User question:
            "${userQuery}"

            Service result (JSON; columnNames, columnTypes and dataset rows, or affectedRows):
            ${serviceResult}

            Rules:
            - Use only what is in the result; do not add or guess anything.
            - If the dataset is empty, say that nothing was found.
            - Summarize several rows clearly and briefly.
            - Answer in the language of the user's question.
            """;

    // ------------------------------------------------------------ WebSocket

    private void respond(WsContext ctx, String content) {
        send(ctx, Map.of("type", "response", "content", content, "timestamp", System.currentTimeMillis()));
    }

    private void send(WsContext ctx, Map<String, Object> message) {
        try {
            ctx.send(JSON.toJSONString(message));
        } catch (Exception e) {
            if (!isConnectionInterruption(e)) {
                logger.warn("[SERVER][AI CHAT    ] send failed: {}", e.getMessage());
            }
        }
    }

    private void startHeartbeat() {
        if (heartbeatStarted.compareAndSet(false, true)) {
            heartbeat.scheduleAtFixedRate(() -> connections.keySet().removeIf(ctx -> {
                try {
                    ctx.sendPing();
                    return false;
                } catch (Exception e) {
                    return true;
                }
            }), 10, 10, TimeUnit.SECONDS);
        }
    }

    private static boolean isConnectionInterruption(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof ClosedChannelException || cause instanceof EOFException) {
                return true;
            }
            String message = cause.getMessage();
            if ((cause instanceof SocketException || cause instanceof IOException) && message != null) {
                String lower = message.toLowerCase(Locale.ROOT);
                if (lower.contains("closed") || lower.contains("reset") || lower.contains("broken pipe")
                        || lower.contains("connection abort") || lower.contains("idle timeout")) {
                    return true;
                }
            }
        }
        return false;
    }
}
