package org.slackerdb.dbdesk.ui;

import com.microsoft.playwright.Browser;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * AI 助手页（{@code /aichat}）：连上、提问、由数据服务回答、缺参数时追问、没有合适的服务时说明、清空、断开。
 * 截图在 {@code target/ai-chat/}。
 *
 * <p>环境与 {@link McpViewTest} 相同：dbserver（pgwire 4409、管理口 8409）和 dbDesk（{@code -Ddbdesk.ui.url}），
 * 另外 dbserver 要带 {@code --mcp-llm-server ollama:127.0.0.1:<端口>:fake}，端口取 {@code -Ddbdesk.ui.llm.port}
 * （默认 11499）。那个端口上的"大模型"由本测试自己起：一个按问题关键字作答的 OpenAI 兼容假服务，
 * 所以不需要真模型，回答也是确定的。</p>
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfSystemProperty(named = "dbdesk.ui.url", matches = ".+")
class AiChatViewTest {

    private static final String BASE = System.getProperty("dbdesk.ui.url").replaceAll("/+$", "");
    private static final String MANAGEMENT = System.getProperty("dbdesk.management.url", "http://127.0.0.1:8409")
            .replaceAll("/+$", "");
    private static final int LLM_PORT = Integer.getInteger("dbdesk.ui.llm.port", 11499);
    private static final Path OUT = Path.of("target", "ai-chat");
    private static final String SERVICE = "ai_region_sales";

    private final ObjectMapper json = new ObjectMapper();
    private final List<String> consoleErrors = new CopyOnWriteArrayList<>();
    private Playwright playwright;
    private Browser browser;
    private HttpServer llm;

    @BeforeAll
    void launch() throws Exception {
        Files.createDirectories(OUT);
        startFakeLlm();
        post("/api/unRegisterService", "{\"serviceName\":\"" + SERVICE
                + "\",\"serviceVersion\":\"1.0\",\"serviceType\":\"GET\"}");
        String registered = post("/api/registerService", "{\"serviceName\":\"" + SERVICE + "\","
                + "\"serviceVersion\":\"1.0\",\"serviceType\":\"GET\","
                + "\"description\":\"Sales total of one region.\","
                + "\"parameters\":[{\"name\":\"region\",\"type\":\"string\",\"description\":\"Region, e.g. East.\"}],"
                + "\"sql\":\"SELECT region, sum(amount) AS amount FROM (VALUES ('East', 120), ('West', 60), ('East', 40))"
                + " t(region, amount) WHERE region = '${region}' GROUP BY region\"}");
        assertTrue(registered.contains("\"retCode\":0"), registered);
        playwright = UiTestSupport.createPlaywright();
        browser = UiTestSupport.launchBrowser(playwright);
    }

    @AfterAll
    void close() throws Exception {
        post("/api/unRegisterService", "{\"serviceName\":\"" + SERVICE
                + "\",\"serviceVersion\":\"1.0\",\"serviceType\":\"GET\"}");
        if (browser != null) {
            browser.close();
        }
        if (playwright != null) {
            playwright.close();
        }
        if (llm != null) {
            llm.stop(0);
        }
    }

    /**
     * 假模型：选服务的请求按问题关键字回 JSON；整理结果的请求回"汇总："加上收到的服务结果，
     * 这样页面上能直接看到服务真的被调用了、结果是什么。
     */
    private void startFakeLlm() throws Exception {
        llm = HttpServer.create(new InetSocketAddress("127.0.0.1", LLM_PORT), 0);
        llm.createContext("/v1/chat/completions", exchange -> {
            JsonNode request = json.readTree(exchange.getRequestBody().readAllBytes());
            String system = request.path("messages").path(0).path("content").asText();
            String user = request.path("messages").path(1).path("content").asText();
            String answer;
            if (system.startsWith("You select")) {
                String query = json.readTree(user).path("userQuery").asText();
                if (query.contains("天气")) {
                    answer = "{\"service_name\":\"\",\"parameters\":{},\"summary\":true,\"userLanguage\":\"Chinese\"}";
                } else if (query.contains("East")) {
                    answer = "{\"service_name\":\"" + SERVICE + "\",\"parameters\":{\"region\":\"East\"},"
                            + "\"summary\":true,\"userLanguage\":\"Chinese\"}";
                } else {
                    answer = "{\"service_name\":\"" + SERVICE + "\",\"parameters\":{\"region\":\"\"},"
                            + "\"summary\":true,\"userLanguage\":\"Chinese\"}";
                }
            } else {
                String result = user.substring(user.indexOf("Service result"));
                answer = "汇总：" + result.substring(result.indexOf('{'), result.indexOf("\n\nRules")).trim();
            }
            byte[] bytes = json.writeValueAsBytes(Map.of("choices",
                    List.of(Map.of("message", Map.of("role", "assistant", "content", answer)))));
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        llm.start();
    }

    @Test
    void chatAnswersFromDataServices() {
        Page page = browser.newContext(new Browser.NewContextOptions().setViewportSize(1440, 900)).newPage();
        page.setDefaultTimeout(30_000);
        page.onConsoleMessage(message -> {
            if ("error".equalsIgnoreCase(message.type()) && !message.text().startsWith("Failed to load resource")
                    && !message.text().contains("Permissions policy violation: unload")) {
                consoleErrors.add(message.text());
            }
        });
        UiTestSupport.useChinese(page);
        connectServer(page);
        page.navigate(BASE + "/ai-chat");
        page.waitForSelector("#ai-chat-status");
        // 服务端配了 mcp_llm_server，页面是可用状态
        waitText(page, "#ai-chat-messages", "点击「连接」");

        // 1. 连上 /aichat
        page.click("#ai-chat-connect");
        waitText(page, "#ai-chat-status", "已连接");
        // 连上时的提示跟随界面语言，不再显示服务端的英文原文
        waitText(page, "#ai-chat-messages", "已连接，可以开始提问。");
        assertTrue(!page.locator("#ai-chat-messages").textContent().contains("AI chat connected"),
                "connect message is localized");

        // 2. 参数齐全：调用数据服务，模型整理后的回答里带着服务结果（East = 120 + 40）
        ask(page, "East 区域的销售额是多少？");
        waitText(page, "#ai-chat-messages", "汇总：");
        waitText(page, "#ai-chat-messages", "160");

        // 3. 缺必填参数：追问，并说明缺哪个
        ask(page, "某个区域的销售额是多少？");
        waitText(page, "#ai-chat-messages", "还缺：region");

        // 4. 没有合适的服务：说明，并列出已注册的服务
        ask(page, "明天天气怎么样？");
        waitText(page, "#ai-chat-messages", "没有找到能回答这个问题的数据服务");
        waitText(page, "#ai-chat-messages", SERVICE + "@1.0");
        shoot(page, "chat.png");

        // 5. 清空：本地消息清掉，服务端已确认的参数也清掉
        page.click("#ai-chat-clear");
        waitText(page, "#ai-chat-messages", "已清空对话，之前确认的服务和参数也已清除。");
        assertTrue(!page.locator("#ai-chat-messages").textContent().contains("Conversation history cleaned"),
                "clear message is localized");
        assertTrue(!page.locator("#ai-chat-messages").textContent().contains("已清空本地消息"),
                "connected: one clear message, not a local one plus the server's");
        assertTrue(!page.locator("#ai-chat-messages").textContent().contains("160"), "messages are cleared");

        // 6. 断开
        page.click("#ai-chat-disconnect");
        waitText(page, "#ai-chat-status", "已断开");

        assertEquals(List.of(), consoleErrors, "browser console errors");
    }

    private static void ask(Page page, String question) {
        page.fill("#ai-chat-input textarea, #ai-chat-input input", question);
        page.click("#ai-chat-send");
        waitText(page, "#ai-chat-messages", question);
    }

    private static void connectServer(Page page) {
        page.navigate(BASE + "/main");
        page.click("#connect-server");
        page.fill("#connect-alias input", "ai-test");
        page.fill("#connect-host input", "127.0.0.1");
        page.fill("#connect-db-port input", "4409");
        page.fill("#connect-mgmt-port input", "8409");
        page.fill("#connect-database input", System.getProperty("dbdesk.it.database", "memory"));
        page.click("#connect-submit");
        page.waitForFunction("() => document.querySelector('#connection-status')"
                + " && document.querySelector('#connection-status').textContent.includes('ai-test')");
    }

    private static void shoot(Page page, String file) {
        page.waitForTimeout(400);
        page.screenshot(new Page.ScreenshotOptions().setPath(OUT.resolve(file)));
    }

    private static void waitText(Page page, String selector, String text) {
        try {
            page.waitForFunction("([s, t]) => { const e = document.querySelector(s); return e && e.textContent.includes(t); }",
                    List.of(selector, text), new Page.WaitForFunctionOptions().setTimeout(20_000));
        } catch (RuntimeException e) {
            page.screenshot(new Page.ScreenshotOptions().setPath(OUT.resolve("timeout.png")));
            String seen = (String) page.evaluate("() => ['#ai-chat-status', '#ai-chat-messages']"
                    + ".map(s => s + '=' + (document.querySelector(s) ? document.querySelector(s).textContent : '-')).join(' ; ')");
            throw new AssertionError("waiting for [" + text + "] in " + selector + "; page shows: " + seen, e);
        }
    }

    private static String post(String path, String body) throws Exception {
        return HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(MANAGEMENT + path))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                        .build(),
                HttpResponse.BodyHandlers.ofString()).body();
    }
}
