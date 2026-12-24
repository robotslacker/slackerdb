package org.slackerdb.dbdesk.ui;

import com.microsoft.playwright.Browser;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * MCP 页：客户端配置片段、工具的来源与实现、注册绑定数据服务的工具、内置工具不能注销。
 * 截图在 {@code target/mcp/}，手册的插图取自这里。
 *
 * <p>与 {@link DataServicesViewTest} 用同一套环境：dbserver（pgwire 4409、管理口 8409）
 * 和 dbDesk（{@code -Ddbdesk.ui.url}）。</p>
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfSystemProperty(named = "dbdesk.ui.url", matches = ".+")
class McpViewTest {

    private static final String BASE = System.getProperty("dbdesk.ui.url").replaceAll("/+$", "");
    private static final String MANAGEMENT = System.getProperty("dbdesk.management.url", "http://127.0.0.1:8409")
            .replaceAll("/+$", "");
    private static final Path OUT = Path.of("target", "mcp");
    private static final String SERVICE = "region_sales";
    private static final String TOOL = "sales_for_region";

    private Playwright playwright;
    private Browser browser;
    private final List<String> consoleErrors = new CopyOnWriteArrayList<>();

    @BeforeAll
    void launch() throws Exception {
        Files.createDirectories(OUT);
        playwright = UiTestSupport.createPlaywright();
        browser = UiTestSupport.launchBrowser(playwright);
        post("/mcp/unregisterMCPTool", "{\"name\":\"" + TOOL + "\"}");
        post("/api/unRegisterService", "{\"serviceName\":\"" + SERVICE
                + "\",\"serviceVersion\":\"1.0\",\"serviceType\":\"GET\"}");
        String registered = post("/api/registerService", "{\"serviceName\":\"" + SERVICE + "\","
                + "\"serviceVersion\":\"1.0\",\"serviceType\":\"GET\","
                + "\"description\":\"Sales total of one region.\","
                + "\"sql\":\"SELECT region, sum(amount) AS amount FROM (VALUES ('East', 120), ('West', 60), ('East', 40))"
                + " t(region, amount) WHERE region = '${region}' GROUP BY region\"}");
        assertTrue(registered.contains("\"retCode\":0"), registered);
    }

    @AfterAll
    void close() throws Exception {
        post("/mcp/unregisterMCPTool", "{\"name\":\"" + TOOL + "\"}");
        post("/api/unRegisterService", "{\"serviceName\":\"" + SERVICE
                + "\",\"serviceVersion\":\"1.0\",\"serviceType\":\"GET\"}");
        if (browser != null) {
            browser.close();
        }
        if (playwright != null) {
            playwright.close();
        }
    }

    @Test
    void toolsPage() throws Exception {
        Page page = browser.newContext(new Browser.NewContextOptions().setViewportSize(1440, 900)).newPage();
        page.setDefaultTimeout(30_000);
        page.onConsoleMessage(message -> {
            if (UiTestSupport.isPageError(message)) {
                consoleErrors.add(message.text());
            }
        });
        UiTestSupport.useChinese(page);
        connect(page);
        page.navigate(BASE + "/mcp");
        page.waitForSelector("#mcp-tools-grid");
        waitText(page, "#mcp-tools-status", "共");

        // 0. 只有"工具"和"资源"两个标签页：旧的"服务"页（MCP 服务注册表）已去掉
        List<String> tabs = page.locator("#mcp-tabs vaadin-tab").allTextContents().stream().map(String::trim).toList();
        assertEquals(List.of("工具", "资源"), tabs);

        // 1. 每个数据服务一个工具，来源与实现都列出来
        String svcTool = "svc_" + SERVICE + "_1.0";
        waitText(page, "#mcp-tools-grid", svcTool);
        waitText(page, "#mcp-tools-grid", "service:" + SERVICE + "@1.0");
        waitText(page, "#mcp-tools-grid", "内置");
        waitText(page, "#mcp-tools-grid", "builtin:run_sql");

        // 2. 客户端配置片段给出本实例的地址
        page.click("#mcp-client vaadin-details-summary");
        String snippet = page.locator("#mcp-client-config textarea").inputValue();
        assertTrue(snippet.contains("name: '@deepseek-ai/dsh-mcp-client'"), snippet);
        assertTrue(snippet.contains("url: '" + MANAGEMENT + "/mcp'"), snippet);
        assertTrue(snippet.contains("\"url\": \"" + MANAGEMENT + "/mcp\""), snippet);
        shoot(page, "client.png", 900);
        page.click("#mcp-client vaadin-details-summary");

        // 3. 注册一个绑定数据服务的工具：默认就是"调用数据服务"，Input Schema 留空
        page.click("#mcp-tools-register");
        page.waitForSelector("#mcp-tool-name");
        page.fill("#mcp-tool-name input", TOOL);
        page.fill("#mcp-tool-category input", "sales");
        page.fill("#mcp-tool-description textarea", "Sales total of one region; pass region, e.g. East.");
        page.click("#mcp-tool-submit");
        waitText(page, "#mcp-tool-dialog-status", "请选择数据服务");
        // 不带版本的一项（调用时取最高版本）排在各版本前面
        // 列表只渲染可见的那几项：服务多时（例如注册了 dbdesk-samples）目标排在下面根本不在 DOM 里，先输入名字筛出来
        page.click("#mcp-tool-target input");
        page.locator("#mcp-tool-target input").pressSequentially(SERVICE + "@1.0");
        page.locator("vaadin-combo-box-item").filter(new com.microsoft.playwright.Locator.FilterOptions()
                .setHasText(SERVICE + "@1.0")).first().click();
        page.waitForFunction("() => document.querySelector('#mcp-tool-target input').value === '" + SERVICE + "@1.0'");
        // 选中服务后，之前的"请选择数据服务"提示随之清掉（服务端往返之后）
        page.waitForFunction("() => document.querySelector('#mcp-tool-dialog-status').textContent === ''");
        shoot(page, "register.png", 900);
        page.click("#mcp-tool-submit");
        waitText(page, "#mcp-tools-status", "已注册");
        waitText(page, "#mcp-tools-grid", TOOL);
        shoot(page, "tools.png", 900);

        // 4. 注册的工具真能调到服务，schema 按服务参数生成
        String list = rpc("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\","
                + "\"params\":{\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\"2026-07-28\"}}}");
        assertTrue(list.contains("\"name\":\"" + TOOL + "\""), list);
        String call = rpc("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\",\"params\":{\"name\":\"" + TOOL
                + "\",\"arguments\":{\"region\":\"East\"},"
                + "\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\"2026-07-28\"}}}");
        assertTrue(call.contains("\"isError\":false") && call.contains("160"), call);

        // 5. 内置工具不能注销，页面直接说明
        page.locator("#mcp-tools-grid vaadin-grid-cell-content").filter(
                new com.microsoft.playwright.Locator.FilterOptions().setHasText("run_sql")).first().click();
        page.click("#mcp-tools-unregister");
        waitText(page, "#mcp-tools-status", "不能注销");

        // 6. 注销刚注册的工具
        page.locator("#mcp-tools-grid vaadin-grid-cell-content").filter(
                new com.microsoft.playwright.Locator.FilterOptions().setHasText(TOOL)).first().click();
        page.click("#mcp-tools-unregister");
        page.locator("vaadin-confirm-dialog-overlay vaadin-button[slot='confirm-button'], "
                + "vaadin-confirm-dialog vaadin-button[slot='confirm-button']").first().click();
        waitText(page, "#mcp-tools-status", "已注销");

        assertEquals(List.of(), consoleErrors, "browser console errors");
    }

    private static void connect(Page page) {
        page.navigate(BASE + "/main");
        page.click("#connect-server");
        page.fill("#connect-alias input", "mcp-test");
        page.fill("#connect-host input", "127.0.0.1");
        page.fill("#connect-db-port input", "4409");
        page.fill("#connect-mgmt-port input", "8409");
        page.fill("#connect-database input", System.getProperty("dbdesk.it.database", "memory"));
        page.click("#connect-submit");
        page.waitForFunction("() => document.querySelector('#connection-status')"
                + " && document.querySelector('#connection-status').textContent.includes('mcp-test')");
    }

    private static void shoot(Page page, String file, int height) {
        page.setViewportSize(1440, height);
        page.waitForTimeout(400);
        page.screenshot(new Page.ScreenshotOptions().setPath(OUT.resolve(file)));
        page.setViewportSize(1440, 900);
    }

    private static void waitText(Page page, String selector, String text) {
        try {
            page.waitForFunction("([s, t]) => { const e = document.querySelector(s); return e && e.textContent.includes(t); }",
                    List.of(selector, text), new Page.WaitForFunctionOptions().setTimeout(15_000));
        } catch (RuntimeException e) {
            page.screenshot(new Page.ScreenshotOptions().setPath(OUT.resolve("timeout.png")));
            String seen = (String) page.evaluate("() => ['#mcp-tools-status', '#mcp-tool-dialog-status']"
                    + ".map(s => s + '=' + (document.querySelector(s) ? document.querySelector(s).textContent : '-')).join(' ; ')");
            throw new AssertionError("waiting for [" + text + "] in " + selector + "; page shows: " + seen, e);
        }
    }

    private static String rpc(String body) throws Exception {
        return post("/mcp", body);
    }

    private static String post(String path, String body) throws Exception {
        return HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(MANAGEMENT + path))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                        .build(),
                HttpResponse.BodyHandlers.ofString()).body();
    }
}
