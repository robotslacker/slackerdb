package org.slackerdb.dbdesk.ui;

import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * D8 验收：运行期完全离线 —— 浏览器只访问 dbDesk 自己，不碰任何外部地址（CDN、字体、统计）。
 *
 * <p>做法：浏览器上下文拦截所有请求，主机不是 dbDesk 所在主机的一律中止并记下；然后走一遍
 * 连接 → SQL 控制台（执行、补全）→ 仪表板设计器（全部 13 个样例组件出图）→ 门户发布与浏览 → 打印页。
 * 最后断言没有外部请求、浏览器控制台没有错误。</p>
 *
 * <p>前提同 {@link D2WidgetsTest} 与 {@link SqlConsoleTest}：样例服务已注册，
 * {@code -Ddbdesk.ui.url}、{@code -Ddbdesk.it.url}、{@code -Ddbdesk.management.url}。
 * 测试机在断网环境下跑这个用例即为"运行期离线"的验证（见 docs/DBDESK-TEST-GUIDE.md）。</p>
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfSystemProperty(named = "dbdesk.ui.url", matches = ".+")
class D8OfflineTest {

    private static final String BASE = System.getProperty("dbdesk.ui.url").replaceAll("/+$", "");
    private static final String JDBC_URL = System.getProperty("dbdesk.it.url", "jdbc:postgresql://127.0.0.1:4409/m0");
    private static final Path SAMPLE = Path.of("..", "docs", "dbdesk-samples", "all-widgets.json");
    private static final String DASH = "document.querySelector('#portal-dashboard')";

    private Playwright playwright;
    private Browser browser;
    private BrowserContext context;
    private final List<String> external = new CopyOnWriteArrayList<>();
    private final List<String> consoleErrors = new CopyOnWriteArrayList<>();

    @BeforeAll
    void launch() {
        playwright = UiTestSupport.createPlaywright();
        browser = UiTestSupport.launchBrowser(playwright);
        context = browser.newContext(new Browser.NewContextOptions().setViewportSize(1600, 1000));
        String host = URI.create(BASE).getHost();
        context.route("**/*", route -> {
            String url = route.request().url();
            String target = url.startsWith("http") ? URI.create(url).getHost() : host;
            if (host.equalsIgnoreCase(target)) {
                route.resume();
            } else {
                external.add(url);
                route.abort();
            }
        });
    }

    @AfterAll
    void close() {
        if (browser != null) {
            browser.close();
        }
        if (playwright != null) {
            playwright.close();
        }
    }

    private Page open(String path) {
        Page page = context.newPage();
        page.setDefaultTimeout(30_000);
        page.onConsoleMessage(message -> {
            if ("error".equalsIgnoreCase(message.type())
                    && !message.text().startsWith("Failed to load resource")
                    && !message.text().contains("Permissions policy violation: unload")) {
                consoleErrors.add(message.text());
            }
        });
        UiTestSupport.useEnglish(page);
        page.navigate(BASE + path);
        return page;
    }

    @Test
    void everyPageWorksWithoutLeavingTheHost() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 6);

        // 1. 连接 + SQL 控制台：执行、补全
        Page sql = open("/main");
        connect(sql);
        sql.navigate(BASE + "/sql");
        sql.waitForSelector("#run-button");
        sql.evaluate("() => { document.querySelector('sql-editor').sql = 'select 42 as answer'; }");
        sql.click("#run-button");
        sql.waitForFunction("() => document.querySelector('#result-grid').textContent.includes('42')");
        sql.evaluate("() => { const ed = document.querySelector('sql-editor'); ed.sql = 'sel';"
                + " ed.view.dispatch({ selection: { anchor: 3 } }); ed.view.focus(); }");
        sql.keyboard().press("Control+Space");
        sql.waitForSelector("sql-editor .cm-tooltip-autocomplete");

        // 2. 仪表板：全部样例组件
        Page editor = open("/dashboards");
        editor.locator("#dashboard-new").click();
        editor.waitForSelector("#dashboard-designer .dd-toolbar");
        String name = "D8 offline " + suffix;
        editor.locator("#dashboard-name input").fill(name);
        editor.locator("#dashboard-save").click();
        waitUntil("renamed", 10_000, () -> editor.locator("#dashboard-status").textContent().contains(name));
        editor.locator("#dashboard-json").click();
        editor.locator("#dashboard-json-text textarea").fill(Files.readString(SAMPLE, StandardCharsets.UTF_8));
        editor.locator("#dashboard-json-apply").click();
        waitUntil("13 widgets", 20_000, () -> editor.locator("#dashboard-designer .grid-stack-item").count() == 13);
        String dashboardId = UiTestSupport.openDashboardId(editor);

        // 3. 门户发布 + 浏览态全部出图
        Page admin = open("/portals");
        admin.locator("#portal-new").click();
        waitUntil("portal created", 10_000, () -> admin.locator("#portal-name input").inputValue().length() > 0);
        UiTestSupport.setPortalMenuJson(admin, "[{\"label\":\"Offline\",\"dashboardId\":\"" + dashboardId + "\"}]");
        admin.locator("#portal-publish-path input").fill("d8-" + suffix);
        admin.locator("#portal-publish").click();
        waitUntil("published", 10_000, () -> admin.locator("#portal-link").isVisible());

        Page portal = open("/p/d8-" + suffix);
        portal.waitForSelector("#portal-dashboard .grid-stack-item");
        waitUntil("all widgets rendered", 30_000, () -> {
            @SuppressWarnings("unchecked")
            Map<String, Map<String, Object>> stats = (Map<String, Map<String, Object>>) portal.evaluate("() => " + DASH + ".getStats()");
            return stats.size() == 13 && stats.values().stream().allMatch(s -> Boolean.TRUE.equals(s.get("rendered")));
        });

        // 4. 打印页（独立文档，样式与图都内联）
        Object pages = portal.evaluate("() => " + DASH + ".printPageCount()");
        assertTrue(((Number) pages).intValue() >= 1, "print pages: " + pages);

        assertEquals(List.of(), external, "requests that left the dbDesk host");

        // 自检：拦截确实生效（否则上面的"零外部请求"没有意义）
        portal.evaluate("() => fetch('https://cdn.example.invalid/probe.js').catch(() => null)");
        waitUntil("probe intercepted", 5_000, () -> external.stream().anyMatch(u -> u.contains("cdn.example.invalid")));
        assertTrue(consoleErrors.isEmpty(), "browser console errors: " + consoleErrors);
    }

    private void connect(Page page) {
        page.waitForSelector("#connect-server");
        page.click("#connect-server");
        page.waitForSelector("#connect-alias");
        String rest = JDBC_URL.substring("jdbc:postgresql://".length()).replaceAll("\\?.*$", "");
        int slash = rest.indexOf('/');
        String hostPort = rest.substring(0, slash);
        int colon = hostPort.lastIndexOf(':');
        String management = System.getProperty("dbdesk.management.url", "http://127.0.0.1:8409");
        page.fill("#connect-alias input", "ui-d8-test");
        page.fill("#connect-host input", hostPort.substring(0, colon));
        page.fill("#connect-db-port input", hostPort.substring(colon + 1));
        page.fill("#connect-mgmt-port input", management.substring(management.lastIndexOf(':') + 1).replaceAll("/.*$", ""));
        page.fill("#connect-database input", rest.substring(slash + 1));
        page.click("#connect-submit");
        page.waitForFunction("() => document.querySelector('#connection-status')"
                + " && document.querySelector('#connection-status').textContent.includes('ui-d8-test')");
    }

    private static void waitUntil(String what, long millis, BooleanSupplier condition) {
        long deadline = System.currentTimeMillis() + millis;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        throw new AssertionError("timed out: " + what);
    }
}
