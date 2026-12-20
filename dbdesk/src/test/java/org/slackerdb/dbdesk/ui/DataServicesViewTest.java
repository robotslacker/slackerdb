package org.slackerdb.dbdesk.ui;

import com.microsoft.playwright.Browser;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.options.WaitForSelectorState;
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
 * 数据服务页的完整流程：注册（含表单校验与参数识别）、试调用、修改、复制为新版本、查找、注销、
 * 保存到服务端、加载 JSON。截图在 {@code target/data-services/}，手册的插图取自这里。
 *
 * <p>需要 dbserver（pgwire 4409、管理口 8409，{@code data_service_schema} 指向一个已存在的目录）
 * 和 dbDesk（{@code -Ddbdesk.ui.url}）。管理口地址可用 {@code -Ddbdesk.management.url} 改。</p>
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfSystemProperty(named = "dbdesk.ui.url", matches = ".+")
class DataServicesViewTest {

    private static final String BASE = System.getProperty("dbdesk.ui.url").replaceAll("/+$", "");
    private static final String MANAGEMENT = System.getProperty("dbdesk.management.url", "http://127.0.0.1:8409")
            .replaceAll("/+$", "");
    private static final Path OUT = Path.of("target", "data-services");
    private static final String NAME = "sales_by_region";
    private static final String SQL = "SELECT region, sum(amount) AS amount\n"
            + "FROM (VALUES ('East', 120), ('North', 80), ('South', 95), ('West', 60), ('East', 40)) t(region, amount)\n"
            + "WHERE amount >= ${min_amount}\n"
            + "GROUP BY region";

    private Playwright playwright;
    private Browser browser;
    private final List<String> consoleErrors = new CopyOnWriteArrayList<>();

    @BeforeAll
    void launch() throws Exception {
        Files.createDirectories(OUT);
        playwright = UiTestSupport.createPlaywright();
        browser = UiTestSupport.launchBrowser(playwright);
        // 上一次运行留下的服务先清掉，便于重复执行
        for (String version : List.of("1.0", "1.1")) {
            unregister(NAME, version);
        }
        unregister("loaded_from_file", "1.0");
        // 另放一个无关的服务：查找那一步要看到"匹配数 / 总数"，不能依赖服务端恰好已有别的服务
        unregister("unrelated_demo", "1.0");
        HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(MANAGEMENT + "/api/registerService"))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("{\"serviceName\":\"unrelated_demo\","
                                + "\"serviceVersion\":\"1.0\",\"serviceType\":\"GET\",\"sql\":\"SELECT 1\"}",
                                StandardCharsets.UTF_8))
                        .build(),
                HttpResponse.BodyHandlers.discarding());
    }

    @AfterAll
    void close() throws Exception {
        unregister("unrelated_demo", "1.0");
        if (browser != null) {
            browser.close();
        }
        if (playwright != null) {
            playwright.close();
        }
    }

    @Test
    void fullWorkflow() throws Exception {
        Page page = browser.newContext(new Browser.NewContextOptions().setViewportSize(1440, 900)).newPage();
        page.setDefaultTimeout(30_000);
        page.onConsoleMessage(message -> {
            // 与 D4/D5 相同：Chrome 对 Vaadin 的 unload 监听报的策略提示，与本页无关
            if ("error".equalsIgnoreCase(message.type()) && !message.text().startsWith("Failed to load resource")
                    && !message.text().contains("Permissions policy violation: unload")) {
                consoleErrors.add(message.text());
            }
        });
        UiTestSupport.useChinese(page);
        connect(page);
        page.navigate(BASE + "/data-services");
        page.waitForSelector("#data-service-grid");
        // 列表加载完：服务端可能已有服务（"共 N 个"），也可能一个都没有
        page.waitForFunction("() => { const e = document.querySelector('#data-service-status');"
                + " return e && (e.textContent.includes('共') || e.textContent.includes('没有已注册')); }");
        assertTrue(page.locator("#data-service-edit").isDisabled(), "未选中时修改按钮应置灰");

        // 1. 注册：先填一个服务端会静默当成 0 的缓存时长，表单要当场拦下
        page.click("#data-service-register");
        page.waitForSelector("#data-service-name");
        page.fill("#data-service-name input", NAME);
        page.fill("#data-service-version input", "1.0");
        page.fill("#data-service-category input", "sales");
        page.fill("#data-service-sql textarea", SQL);
        page.fill("#data-service-snapshot-limit input", "5m");
        page.click("#data-service-submit");
        waitText(page, "#data-service-dialog-status", "缓存时长");
        page.fill("#data-service-snapshot-limit input", "5 minutes");
        page.fill("#data-service-filter textarea", "amount > 50 ORDER BY amount DESC");
        page.fill("#data-service-description textarea", "各区域销售额");
        page.click("#data-service-detect-parameters");
        waitValue(page, "#data-service-parameters textarea", "min_amount");
        String parameters = page.locator("#data-service-parameters textarea").inputValue()
                .replace("\"defaultValue\" : \"\"", "\"defaultValue\" : \"0\"");
        page.fill("#data-service-parameters textarea", parameters);
        shoot(page, "register.png", 1240);
        page.click("#data-service-submit");
        waitStatus(page, "已注册");
        selectRow(page, NAME, "1.0");
        page.evaluate("() => { const g = document.getElementById('data-service-grid'); g.$.table.scrollLeft = 0; }");
        shoot(page, "list.png", 900);

        // 2. 试调用：参数取默认值 0 时 4 个区域都大于 50；100 只剩 East；90 剩 East 和 South
        page.click("#data-service-test");
        page.waitForSelector("#data-service-test-run");
        String curl = page.locator("#data-service-test-curl input").inputValue();
        assertTrue(curl.contains("/api/1.0/" + NAME) && curl.contains("snapshotLimit: 0"), curl);
        page.click("#data-service-test-run");
        waitText(page, "#data-service-test-info", "4 行");
        page.fill("#data-service-test-param-min_amount input", "100");
        page.click("#data-service-test-run");
        waitText(page, "#data-service-test-info", "1 行");
        page.fill("#data-service-test-param-min_amount input", "90");
        page.click("#data-service-test-run");
        waitText(page, "#data-service-test-info", "2 行");
        shoot(page, "test-call.png", 900);
        page.keyboard().press("Escape");
        page.waitForSelector("#data-service-test-dialog",
                new Page.WaitForSelectorOptions().setState(WaitForSelectorState.DETACHED));

        // 3. 修改：名称/版本/类型只读，描述改了以后列表跟着变
        selectRow(page, NAME, "1.0");
        page.click("#data-service-edit");
        page.waitForSelector("#data-service-name");
        assertTrue(page.locator("#data-service-name input").isEditable() == false, "修改时服务名应只读");
        assertEquals("5 minutes", page.locator("#data-service-snapshot-limit input").inputValue());
        page.fill("#data-service-description textarea", "各区域销售额（大于 50）");
        page.click("#data-service-submit");
        waitStatus(page, "已修改");
        assertEquals("各区域销售额（大于 50）", listedDescription(NAME, "1.0"));

        // 4. 复制为新版本：版本建议为 1.1
        selectRow(page, NAME, "1.0");
        page.click("#data-service-copy");
        page.waitForSelector("#data-service-version");
        assertEquals("1.1", page.locator("#data-service-version input").inputValue());
        page.click("#data-service-submit");
        waitStatus(page, "已注册");

        // 5. 查找
        page.fill("#data-service-search input", "sales_by");
        page.locator("#data-service-search input").press("Enter");
        waitStatus(page, "2 / 共");

        // 6. 注销 1.1
        selectRow(page, NAME, "1.1");
        page.click("#data-service-unregister");
        page.waitForSelector("vaadin-confirm-dialog vaadin-button[slot='confirm-button']");
        page.screenshot(new Page.ScreenshotOptions().setPath(OUT.resolve("unregister.png")));
        page.click("vaadin-confirm-dialog vaadin-button[slot='confirm-button']");
        waitStatus(page, "已注销");
        page.fill("#data-service-search input", "");
        page.locator("#data-service-search input").press("Enter");

        // 7. 保存到服务端：data_service_schema 是目录时按分类写 <分类>.service
        page.click("#data-service-save");
        waitStatus(page, "已保存");

        // 8. 加载 JSON：一条重复、一条新的，状态里报告数量与跳过原因
        Path file = OUT.resolve("load.json");
        Files.writeString(file, """
                [
                  {"serviceName":"sales_by_region","serviceVersion":"1.0","serviceType":"GET","sql":"select 1"},
                  {"serviceName":"loaded_from_file","serviceVersion":"1.0","serviceType":"GET","sql":"select 42 AS answer"}
                ]""");
        page.click("#data-service-load");
        page.locator("#data-service-upload input[type=file]").setInputFiles(file);
        waitStatus(page, "已加载 1 个服务，跳过 1 个");
        page.screenshot(new Page.ScreenshotOptions().setPath(OUT.resolve("loaded.png")));

        assertTrue(consoleErrors.isEmpty(), "浏览器控制台出现 error：" + consoleErrors);
    }

    // ------------------------------------------------------------ 辅助

    /** 按给定高度截整页（对话框较长时加高，免得被截断），截完恢复 900。 */
    private static void shoot(Page page, String file, int height) {
        page.setViewportSize(1440, height);
        page.waitForTimeout(400);
        page.screenshot(new Page.ScreenshotOptions().setPath(OUT.resolve(file)));
        page.setViewportSize(1440, 900);
    }

    private static void connect(Page page) {
        page.navigate(BASE + "/main");
        page.click("#connect-server");
        page.fill("#connect-alias input", "ds-test");
        page.fill("#connect-host input", "127.0.0.1");
        page.fill("#connect-db-port input", "4409");
        page.fill("#connect-mgmt-port input", "8409");
        page.fill("#connect-database input", System.getProperty("dbdesk.it.database", "memory"));
        page.click("#connect-submit");
        page.waitForFunction("() => document.querySelector('#connection-status')"
                + " && document.querySelector('#connection-status').textContent.includes('ds-test')");
    }

    private static void waitStatus(Page page, String text) {
        waitText(page, "#data-service-status", text);
    }

    private static void waitText(Page page, String selector, String text) {
        try {
            page.waitForFunction("([s, t]) => { const e = document.querySelector(s); return e && e.textContent.includes(t); }",
                    List.of(selector, text), new Page.WaitForFunctionOptions().setTimeout(15_000));
        } catch (RuntimeException e) {
            page.screenshot(new Page.ScreenshotOptions().setPath(OUT.resolve("timeout.png")));
            String seen = (String) page.evaluate("() => ['#data-service-status', '#data-service-dialog-status',"
                    + " '#data-service-test-info', '#data-service-test-error']"
                    + ".map(s => s + '=' + (document.querySelector(s) ? document.querySelector(s).textContent : '-')).join(' ; ')");
            throw new AssertionError("waiting for [" + text + "] in " + selector + "; page shows: " + seen, e);
        }
    }

    private static void waitValue(Page page, String selector, String text) {
        page.waitForFunction("([s, t]) => { const e = document.querySelector(s); return e && e.value.includes(t); }",
                List.of(selector, text));
    }

    /** 点击调用路径那一格选中整行：路径 /api/<版本>/<名称> 对每个服务唯一，不依赖 Grid 的单元格顺序。 */
    private static void selectRow(Page page, String name, String version) {
        String path = "/api/" + version + "/" + name;
        Locator cell = page.locator("#data-service-grid vaadin-grid-cell-content",
                new Page.LocatorOptions().setHasText(path)).first();
        cell.waitFor();
        cell.click();
        page.waitForFunction("() => !document.querySelector('#data-service-edit').hasAttribute('disabled')");
    }

    private static String listedDescription(String name, String version) throws Exception {
        String body = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create(MANAGEMENT + "/api/listRegisteredService")).GET().build(),
                HttpResponse.BodyHandlers.ofString()).body();
        for (tools.jackson.databind.JsonNode item : new tools.jackson.databind.ObjectMapper().readTree(body)) {
            if (name.equals(item.path("serviceName").asString()) && version.equals(item.path("serviceVersion").asString())) {
                return item.path("description").asString();
            }
        }
        return null;
    }

    private static void unregister(String name, String version) throws Exception {
        HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(MANAGEMENT + "/api/unRegisterService"))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("{\"serviceName\":\"" + name
                                + "\",\"serviceVersion\":\"" + version + "\",\"serviceType\":\"GET\"}",
                                StandardCharsets.UTF_8))
                        .build(),
                HttpResponse.BodyHandlers.discarding());
    }
}
