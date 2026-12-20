package org.slackerdb.dbserver.test;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.slackerdb.dbserver.configuration.ServerConfiguration;
import org.slackerdb.dbserver.server.DBInstance;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code /aichat} 直接用已注册的数据服务（docs/MCP-PLAN.md 第二步）。
 *
 * <p>大模型换成一个本地的 OpenAI 兼容假服务：选服务的请求按问题里的关键字回一段 JSON，
 * 整理结果的请求回 {@code SUMMARY:} 加上收到的结果，这样能看清服务端把什么交给了模型、又拿回了什么。</p>
 */
public class AiChatServiceTest {

    private static final HttpClient client = HttpClient.newHttpClient();
    private static final List<String> llmRequests = new CopyOnWriteArrayList<>();
    private static HttpServer llm;
    private static DBInstance instance;
    private static int portX;

    @BeforeAll
    static void initAll() throws Exception {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
        llm = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        llm.createContext("/v1/chat/completions", exchange -> {
            String request = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            llmRequests.add(request);
            JSONObject body = JSON.parseObject(request);
            String system = body.getJSONArray("messages").getJSONObject(0).getString("content");
            String user = body.getJSONArray("messages").getJSONObject(1).getString("content");
            String answer;
            if (system.startsWith("You select")) {
                String query = JSON.parseObject(user).getString("userQuery");
                if (query.contains("weather")) {
                    answer = "{\"service_name\":\"\",\"parameters\":{},\"summary\":true,\"userLanguage\":\"English\"}";
                } else if (query.contains("someone")) {
                    answer = "{\"service_name\":\"customer\",\"parameters\":{\"name\":\"\"},\"summary\":true,"
                            + "\"userLanguage\":\"English\"}";
                } else if (query.contains("raw")) {
                    answer = "```json\n{\"service_name\":\"customer\",\"service_version\":\"1\","
                            + "\"parameters\":{\"name\":\"Ann\"},\"summary\":false,\"userLanguage\":\"English\"}\n```";
                } else {
                    answer = "{\"service_name\":\"customer\",\"parameters\":{\"name\":\"Ann\"},\"summary\":true,"
                            + "\"userLanguage\":\"English\"}";
                }
            } else {
                answer = "SUMMARY: " + user;
            }
            byte[] bytes = JSON.toJSONString(Map.of("choices",
                    List.of(Map.of("message", Map.of("role", "assistant", "content", answer)))))
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        llm.start();

        ServerConfiguration configuration = new ServerConfiguration();
        configuration.setPort(0);
        configuration.setPortX(0);
        configuration.setData("mem");
        configuration.setLog_level("INFO");
        configuration.setSqlHistory("OFF");
        configuration.setDataServiceHistory("OFF");
        configuration.setMcpLlmServer("ollama:127.0.0.1:" + llm.getAddress().getPort() + ":fake-model:latest");
        instance = new DBInstance(configuration);
        instance.start();
        portX = configuration.getPortX();

        JSONObject registered = JSON.parseObject(client.send(HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + portX + "/api/registerService"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.toJSONString(Map.of(
                        "serviceName", "customer",
                        "serviceVersion", "1",
                        "serviceType", "GET",
                        "description", "Age of a customer by name.",
                        "sql", "SELECT '${name}' AS name, 42 AS age",
                        "parameters", List.of(Map.of("name", "name", "type", "string",
                                "description", "Customer name."))))))
                .build(), HttpResponse.BodyHandlers.ofString()).body());
        assertEquals(0, registered.getIntValue("retCode"), registered.toJSONString());
    }

    @AfterAll
    static void tearDownAll() {
        if (instance != null) {
            instance.stop();
        }
        if (llm != null) {
            llm.stop(0);
        }
    }

    @Test
    void question_runs_the_chosen_data_service_and_summarizes() throws Exception {
        String answer = ask("How old is Ann?");
        assertTrue(answer.startsWith("SUMMARY: "), answer);
        assertTrue(answer.contains("Ann") && answer.contains("42"), "the service result reaches the summary: " + answer);
        // 交给模型的服务清单来自数据服务：带说明和参数的类型、说明
        String selection = llmRequests.stream().filter(r -> r.contains("You select")).findFirst().orElseThrow();
        assertTrue(selection.contains("Age of a customer by name.") && selection.contains("Customer name."), selection);
    }

    @Test
    void raw_result_when_the_model_turns_summary_off() throws Exception {
        String answer = ask("raw rows for Ann");
        JSONObject data = JSON.parseObject(answer);
        assertEquals(List.of("name", "age"), data.getJSONArray("columnNames").toJavaList(String.class));
        assertEquals(42, data.getJSONArray("dataset").getJSONArray(0).getIntValue(1));
    }

    @Test
    void missing_required_parameter_asks_the_user() throws Exception {
        String answer = ask("How old is someone?");
        assertTrue(answer.contains("Missing: name"), answer);
    }

    @Test
    void no_matching_service_says_so() throws Exception {
        String answer = ask("What is the weather?");
        assertTrue(answer.contains("No registered data service") && answer.contains("customer@1"), answer);
    }

    @Test
    void the_old_mcp_service_endpoints_are_gone() throws Exception {
        for (String path : List.of("/mcp/registerMCPService", "/mcp/unregisterMCPService", "/mcp/loadMCPService",
                "/mcp/saveMCPService", "/mcp/dumpMCPService")) {
            HttpResponse<String> response = client.send(HttpRequest.newBuilder()
                    .uri(URI.create("http://127.0.0.1:" + portX + path))
                    .POST(HttpRequest.BodyPublishers.ofString("{}")).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(404, response.statusCode(), path);
        }
    }

    @Test
    void bad_llm_settings_stop_the_server_from_starting() throws Exception {
        for (String setting : List.of("deepseek:api.deepseek.com:443:deepseek-chat", "ollama:localhost",
                "ollama:localhost:port:model")) {
            ServerConfiguration configuration = new ServerConfiguration();
            configuration.setPort(0);
            configuration.setPortX(0);
            configuration.setData("mem2");
            configuration.setMcpLlmServer(setting);
            DBInstance broken = new DBInstance(configuration);
            try {
                assertThrows(Exception.class, broken::start, setting);
            } finally {
                try {
                    broken.stop();
                } catch (Exception ignored) {
                    // 启动失败后实例可能已经停了
                }
            }
        }
        ServerConfiguration openaiWithoutKey = new ServerConfiguration();
        openaiWithoutKey.setPort(0);
        openaiWithoutKey.setPortX(0);
        openaiWithoutKey.setData("mem3");
        openaiWithoutKey.setMcpLlmServer("openai:api.openai.com:443:gpt-4o");
        DBInstance noKey = new DBInstance(openaiWithoutKey);
        try {
            assertThrows(Exception.class, noKey::start);
        } finally {
            try {
                noKey.stop();
            } catch (Exception ignored) {
                // 同上
            }
        }
    }

    /** 开一条 /aichat 连接，问一句，返回第一条 response 的内容。 */
    private static String ask(String question) throws Exception {
        LinkedBlockingQueue<String> messages = new LinkedBlockingQueue<>();
        WebSocket socket = client.newWebSocketBuilder()
                .buildAsync(URI.create("ws://127.0.0.1:" + portX + "/aichat"), new WebSocket.Listener() {
                    private final StringBuilder buffer = new StringBuilder();

                    @Override
                    public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
                        buffer.append(data);
                        if (last) {
                            messages.add(buffer.toString());
                            buffer.setLength(0);
                        }
                        webSocket.request(1);
                        return CompletableFuture.completedFuture(null);
                    }
                }).get(10, TimeUnit.SECONDS);
        try {
            socket.sendText(JSON.toJSONString(Map.of("type", "chat", "content", question)), true).get();
            long deadline = System.currentTimeMillis() + Duration.ofSeconds(20).toMillis();
            while (System.currentTimeMillis() < deadline) {
                String message = messages.poll(1, TimeUnit.SECONDS);
                if (message == null) {
                    continue;
                }
                JSONObject node = JSON.parseObject(message);
                if ("response".equals(node.getString("type"))) {
                    return node.getString("content");
                }
                if ("error".equals(node.getString("type"))) {
                    throw new AssertionError("aichat error: " + message);
                }
            }
            throw new AssertionError("no response from /aichat for: " + question);
        } finally {
            socket.sendClose(WebSocket.NORMAL_CLOSURE, "").get(5, TimeUnit.SECONDS);
            assertNotNull(socket);
        }
    }
}
