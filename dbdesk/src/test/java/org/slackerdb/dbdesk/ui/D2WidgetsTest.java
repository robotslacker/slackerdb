package org.slackerdb.dbdesk.ui;

import com.microsoft.playwright.Browser;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * D2 验收：用样例服务搭一个含全部组件的仪表板（{@code docs/dbdesk-samples/all-widgets.json}），
 * 在门户浏览态逐个检查渲染结果、请求合并、导出与打印页。
 *
 * <p>前提：dbserver 已执行 {@code docs/dbdesk-samples/register-samples.sh}，dbDesk 以
 * {@code --dbdesk.data.endpoint} 指向它。只在 {@code -Ddbdesk.ui.url} 时运行；截图写到
 * {@code -Ddbdesk.d2.out}（缺省 target/d2）。</p>
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfSystemProperty(named = "dbdesk.ui.url", matches = ".+")
@Timeout(value = 240, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class D2WidgetsTest {

    private static final String BASE = System.getProperty("dbdesk.ui.url", "").replaceAll("/+$", "");
    private static final Path SAMPLE = Path.of("..", "docs", "dbdesk-samples", "all-widgets.json");
    private static final Path OUT = Path.of(System.getProperty("dbdesk.d2.out", "target/d2"));
    private static final String DASH = "document.querySelector('#portal-dashboard')";

    private Playwright playwright;
    private Browser browser;
    private final List<String> consoleErrors = new CopyOnWriteArrayList<>();

    @BeforeAll
    void launch() {
        playwright = UiTestSupport.createPlaywright();
        browser = UiTestSupport.launchBrowser(playwright);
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
        Page page = browser.newContext(new Browser.NewContextOptions().setViewportSize(1600, 1000)).newPage();
        page.setDefaultTimeout(30_000);
        UiTestSupport.useEnglish(page);
        page.onConsoleMessage(message -> {
            if ("error".equalsIgnoreCase(message.type())
                    && !message.text().startsWith("Failed to load resource")
                    && !message.text().contains("Permissions policy violation: unload")) {
                consoleErrors.add(message.text());
            }
        });
        page.navigate(BASE + path);
        return page;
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

    @SuppressWarnings("unchecked")
    private static Map<String, Map<String, Object>> stats(Page page) {
        Map<String, Object> raw = (Map<String, Object>) page.evaluate("() => " + DASH + ".getStats()");
        Map<String, Map<String, Object>> result = new java.util.LinkedHashMap<>();
        raw.forEach((k, v) -> result.put(k, (Map<String, Object>) v));
        return result;
    }

    @Test
    void allWidgetsRenderInViewMode() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 6);
        String widgets = Files.readString(SAMPLE, StandardCharsets.UTF_8);

        // 1. 建仪表板，用"定义 JSON"写入全部组件
        Page editor = open("/dashboards");
        editor.locator("#dashboard-new").click();
        editor.waitForSelector("#dashboard-designer .dd-toolbar");
        String name = "D2 all widgets " + suffix;
        editor.locator("#dashboard-name input").fill(name);
        editor.locator("#dashboard-save").click();
        waitUntil("renamed", 10_000, () -> editor.locator("#dashboard-status").textContent().contains(name));
        editor.locator("#dashboard-json").click();
        editor.locator("#dashboard-json-text textarea").fill(widgets);
        editor.locator("#dashboard-json-apply").click();
        waitUntil("13 widgets in editor", 20_000,
                () -> editor.locator("#dashboard-designer .grid-stack-item").count() == 13);
        assertEquals(9, editor.locator("#dashboard-designer .dd-palette-item").count(), "组件面板列出 9 种组件");

        // 2. 门户发布后浏览态打开
        Page admin = open("/portals");
        String ids = admin.locator("#portal-dashboard-ids").textContent();
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(\\S+)  " + java.util.regex.Pattern.quote(name)).matcher(ids);
        assertTrue(m.find(), ids);
        admin.locator("#portal-new").click();
        waitUntil("portal created", 10_000, () -> admin.locator("#portal-name input").inputValue().length() > 0);
        admin.locator("#portal-menu textarea").fill("[{\"label\":\"All widgets\",\"dashboardId\":\"" + m.group(1) + "\"}]");
        admin.locator("#portal-save").click();
        admin.locator("#portal-publish-path input").fill("d2-" + suffix);
        admin.locator("#portal-publish").click();
        waitUntil("published", 10_000, () -> admin.locator("#portal-link").isVisible());

        consoleErrors.clear();
        Page page = open("/p/d2-" + suffix);
        page.waitForSelector("#portal-dashboard .grid-stack-item");
        waitUntil("all widgets rendered", 30_000, () -> stats(page).values().stream()
                .allMatch(s -> Boolean.TRUE.equals(s.get("rendered")) || s.get("lastError") != null || s.get("mappingError") != null));
        Map<String, Map<String, Object>> stats = stats(page);
        assertEquals(13, stats.size());
        stats.forEach((id, s) -> {
            assertEquals(null, s.get("lastError"), id + " fetch error");
            assertEquals(null, s.get("mappingError"), id + " mapping error");
            assertEquals(Boolean.TRUE, s.get("rendered"), id + " rendered");
        });
        // 7 个不同的服务+参数组合；desk_products 被 5 个组件引用、desk_kpi 被 2 个引用，只各发一次
        assertEquals(7, ((Number) page.evaluate("() => " + DASH + ".getRequestCount()")).intValue(), "请求合并");

        for (String chart : List.of("bar_sales", "line_daily", "pie_category", "scatter_products", "tree_org",
                "treemap_paths", "custom_gauge", "custom_top")) {
            assertTrue(((Number) stats.get(chart).get("canvasWidth")).intValue() > 100, chart + " has a canvas");
        }
        assertEquals("¥1,234,568", page.locator("[data-widget-id=kpi_revenue] .dd-kpi-value").textContent());
        assertTrue(page.locator("[data-widget-id=kpi_revenue] .dd-kpi-compare").textContent().contains("▲ 12.2%"));
        assertEquals("60", page.locator("[data-widget-id=kpi_products] .dd-kpi-value").textContent());
        assertEquals(10, page.locator("[data-widget-id=table_products] tbody tr").count());
        assertTrue(page.locator("[data-widget-id=table_products] .dd-pager").textContent().contains("1–10 of 60"));
        assertEquals(5, page.locator("[data-widget-id=filter_region] option").count(), "(all) + 4 regions pooled from desk_sales");
        assertEquals(3, page.locator("[data-widget-id=filter_category] input[type=checkbox]").count());

        // 表格排序：点 Qty 两次 → 降序，第一行是最大值
        page.locator("[data-widget-id=table_products] th[data-field=qty]").click();
        page.locator("[data-widget-id=table_products] th[data-field=qty]").click();
        List<String> qty = page.locator("[data-widget-id=table_products] tbody tr td:nth-child(4)").allTextContents();
        assertTrue(Integer.parseInt(qty.get(0)) >= Integer.parseInt(qty.get(1)), qty.toString());

        // 3. 导出：能出 SVG 的都出得来；打印页含表格
        for (String id : List.of("kpi_revenue", "bar_sales", "pie_category", "tree_org", "treemap_paths", "custom_gauge")) {
            String svg = (String) page.evaluate("id => " + DASH + ".exportSvg(id)", id);
            assertTrue(svg.startsWith("<svg"), id + " svg");
        }
        assertEquals("", page.evaluate("() => " + DASH + ".exportSvg('table_products')"));
        String print = (String) page.evaluate("() => " + DASH + ".buildPrintHtml('D2')");
        assertTrue(print.contains("<table"), "打印页含表格");
        assertEquals(10, print.split("<img ", -1).length - 1, "10 张图：13 个组件减去表格与 2 个筛选器");

        page.evaluate("() => " + DASH + ".whenSettled(5000)");
        Files.createDirectories(OUT);
        page.screenshot(new Page.ScreenshotOptions().setPath(OUT.resolve("d2-all-widgets.png")).setFullPage(true));
        assertFalse(page.locator("#portal-dashboard .dd-toolbar").isVisible());
        assertTrue(consoleErrors.isEmpty(), "console errors: " + consoleErrors);
    }

    @Test
    void mappingErrorsAndFetchErrorsStayInsideTheWidget() {
        String suffix = UUID.randomUUID().toString().substring(0, 6);
        Page editor = open("/dashboards");
        editor.locator("#dashboard-new").click();
        editor.waitForSelector("#dashboard-designer .dd-toolbar");
        editor.locator("#dashboard-name input").fill("D2 errors " + suffix);
        editor.locator("#dashboard-save").click();
        editor.locator("#dashboard-json").click();
        editor.locator("#dashboard-json-text textarea").fill("["
                + "{\"id\":\"bad_field\",\"type\":\"bar\",\"layout\":{\"x\":0,\"y\":0,\"w\":6,\"h\":3},"
                + "\"source\":{\"service\":\"desk_sales\",\"version\":\"1.0\"},\"mapping\":{\"x\":\"regionX\",\"y\":\"amount\"}},"
                + "{\"id\":\"no_service\",\"type\":\"line\",\"layout\":{\"x\":6,\"y\":0,\"w\":6,\"h\":3},"
                + "\"source\":{\"service\":\"desk_missing\",\"version\":\"1.0\"},\"mapping\":{\"x\":\"a\",\"y\":\"b\"}},"
                + "{\"id\":\"ok\",\"type\":\"kpi\",\"layout\":{\"x\":0,\"y\":3,\"w\":3,\"h\":2},"
                + "\"source\":{\"service\":\"desk_kpi\",\"version\":\"1.0\"},\"mapping\":{\"value\":\"revenue\"}}]");
        editor.locator("#dashboard-json-apply").click();
        waitUntil("three widgets", 20_000, () -> editor.locator("#dashboard-designer .grid-stack-item").count() == 3);
        waitUntil("errors shown", 20_000, () -> editor.locator("#dashboard-designer .dd-mapping-error").count() == 2);
        assertTrue(editor.locator("[data-widget-id=bad_field] .dd-message").textContent().contains("regionX"));
        assertTrue(editor.locator("[data-widget-id=no_service] .dd-error-badge").count() == 1);
        assertTrue(editor.locator("[data-widget-id=ok] .dd-kpi-value").textContent().startsWith("1,234,567"));

        // 非法 JSON 不落盘，留在对话框里提示
        editor.locator("#dashboard-json").click();
        editor.locator("#dashboard-json-text textarea").fill("[{\"type\":\"bar\"}]");
        editor.locator("#dashboard-json-apply").click();
        waitUntil("validation message", 10_000,
                () -> editor.locator("#dashboard-json-error").textContent().contains("id"));
    }
}
