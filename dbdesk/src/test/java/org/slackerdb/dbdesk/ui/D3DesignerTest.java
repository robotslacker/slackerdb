package org.slackerdb.dbdesk.ui;

import com.google.gson.JsonObject;
import com.microsoft.playwright.Browser;
import com.microsoft.playwright.CDPSession;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.options.BoundingBox;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * D3 验收：只用拖拽与表单（不写 JSON）搭出一个仪表板——拖入组件、选服务、填参数、试取数、
 * 映射字段、改样式/类型/刷新、复制/删除、保存后重开仍在；未保存时切换/离开有提示。
 *
 * <p>前提同 D2：dbserver 已注册样例服务（docs/dbdesk-samples），dbDesk 以 {@code --dbdesk.data.endpoint}
 * 指向它。只在 {@code -Ddbdesk.ui.url} 时运行；截图写到 {@code -Ddbdesk.d3.out}（缺省 target/d3）。</p>
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfSystemProperty(named = "dbdesk.ui.url", matches = ".+")
@Timeout(value = 300, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class D3DesignerTest {

    private static final String BASE = System.getProperty("dbdesk.ui.url", "").replaceAll("/+$", "");
    private static final Path OUT = Path.of(System.getProperty("dbdesk.d3.out", "target/d3"));
    private static final String DASH = "document.querySelector('#dashboard-designer')";

    private Playwright playwright;
    private Browser browser;
    private final List<String> consoleErrors = new CopyOnWriteArrayList<>();
    /** 超时截图用：最近打开的页面。 */
    private static volatile Page lastPage;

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
        Page page = browser.newContext(new Browser.NewContextOptions().setViewportSize(1700, 1050)).newPage();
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
        lastPage = page;
        return page;
    }

    private static void waitUntil(String what, long millis, BooleanSupplier condition) {
        long deadline = System.currentTimeMillis() + millis;
        while (System.currentTimeMillis() < deadline) {
            try {
                if (condition.getAsBoolean()) {
                    return;
                }
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (RuntimeException ignored) {
                // 元素正在重建：下一轮再看
            }
        }
        Page page = lastPage;
        if (page != null) {
            page.screenshot(new Page.ScreenshotOptions().setPath(OUT.resolve("timeout.png")));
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

    private static int num(Map<String, Object> stat, String key) {
        Object v = stat == null ? null : stat.get(key);
        return v instanceof Number n ? n.intValue() : -1;
    }

    // ------------------------------------------------------------ 操作

    /** 与 S0 相同：拖拽走 CDP 原始鼠标事件（page.mouse 在拖入时会挂住）。 */
    private static void drag(Page page, Locator from, double toX, double toY) {
        BoundingBox box = from.boundingBox();
        double x = box.x + box.width / 2;
        double y = box.y + Math.min(box.height / 2, 10);
        CDPSession cdp = page.context().newCDPSession(page);
        mouse(cdp, "mouseMoved", x, y, 0);
        mouse(cdp, "mousePressed", x, y, 1);
        for (int i = 1; i <= 20; i++) {
            mouse(cdp, "mouseMoved", x + (toX - x) * i / 20, y + (toY - y) * i / 20, 1);
            page.waitForTimeout(30);
        }
        mouse(cdp, "mouseReleased", toX, toY, 0);
        cdp.detach();
    }

    private static void mouse(CDPSession cdp, String type, double x, double y, int buttons) {
        JsonObject params = new JsonObject();
        params.addProperty("type", type);
        params.addProperty("x", x);
        params.addProperty("y", y);
        params.addProperty("button", "mouseMoved".equals(type) && buttons == 0 ? "none" : "left");
        params.addProperty("buttons", buttons);
        params.addProperty("clickCount", 1);
        cdp.send("Input.dispatchMouseEvent", params);
    }

    /** 从组件面板拖一个组件到画布上（相对画布左上角的位置），返回新组件 id。 */
    private static String dragIn(Page page, String type, double gridX, double gridY) {
        java.util.Set<String> before = stats(page).keySet();
        BoundingBox grid = page.locator("#dashboard-designer .dd-grid").boundingBox();
        drag(page, page.locator("#dashboard-designer .dd-palette-item[data-type=" + type + "]"),
                grid.x + gridX, grid.y + gridY);
        waitUntil(type + " dropped", 10_000, () -> stats(page).size() == before.size() + 1);
        String id = stats(page).keySet().stream().filter(k -> !before.contains(k)).findFirst().orElseThrow();
        waitUntil("editor opened for " + id, 10_000, () -> page.locator("#widget-editor").isVisible()
                && page.locator("#widget-editor h4").textContent().endsWith(" " + id));
        assertEquals(type, stats(page).get(id).get("type"));
        return id;
    }

    /**
     * Vaadin ComboBox：输入过滤后点选含 text 的项，确认选中（值出现在输入框里）；
     * 过滤结果刷新时点击可能落空，最多重试 3 次。
     */
    private static void pick(Page page, String comboId, String filter, String itemText) {
        Locator input = page.locator("#" + comboId + " input");
        for (int attempt = 0; attempt < 3; attempt++) {
            input.click();
            input.fill(filter);
            Locator item = page.locator("vaadin-combo-box-item:visible")
                    .filter(new Locator.FilterOptions().setHasText(itemText)).first();
            item.waitFor();
            page.waitForTimeout(150);
            item.click();
            try {
                waitUntil(comboId + " = " + itemText, 3_000, () ->
                        page.locator("#" + comboId).getAttribute("opened") == null
                                && page.locator("#" + comboId + " input").inputValue().contains(itemText));
                return;
            } catch (AssertionError retry) {
                input.press("Escape");
            }
        }
        throw new AssertionError("could not pick " + itemText + " in " + comboId);
    }

    private static void pickMulti(Page page, String comboId, String... items) {
        Locator input = page.locator("#" + comboId + " input");
        for (String text : items) {
            input.click();
            input.fill(text);
            page.locator("vaadin-multi-select-combo-box-item:visible")
                    .filter(new Locator.FilterOptions().setHasText(text)).first().click();
            input.press("Escape");
        }
    }

    private static void openSection(Page page, String id) {
        Locator section = page.locator("#" + id);
        if (section.getAttribute("opened") == null) {
            section.locator("vaadin-details-summary").click();
        }
    }

    private static void selectOption(Page page, String selectId, String text) {
        page.locator("#" + selectId).click();
        page.locator("vaadin-select-item").filter(new Locator.FilterOptions().setHasText(text)).first().click();
    }

    private static boolean rendered(Page page, String id, int rows) {
        Map<String, Object> s = stats(page).get(id);
        return s != null && Boolean.TRUE.equals(s.get("rendered")) && num(s, "rows") == rows
                && s.get("lastError") == null && s.get("mappingError") == null;
    }

    private static String bodyText(Page page, String id) {
        return page.locator("#dashboard-designer [data-widget-id=" + id + "]").innerText();
    }

    // ------------------------------------------------------------ 验收

    @Test
    void buildDashboardWithFormsOnly() {
        String suffix = UUID.randomUUID().toString().substring(0, 6);
        String name = "D3 designer " + suffix;
        Page page = open("/dashboards");
        page.locator("#dashboard-new").click();
        page.waitForSelector("#dashboard-designer .dd-toolbar");
        page.locator("#dashboard-name input").fill(name);
        page.locator("#dashboard-name input").press("Tab");
        waitUntil("dirty after rename", 5_000, () -> !page.locator("#dashboard-dirty").textContent().isBlank());

        // 1. 柱状图：选服务 → 试取数自动执行 → 映射 x、y、series → 堆叠
        String bar = dragIn(page, "bar", 40, 40);
        page.locator("#widget-title input").fill("Sales by month");
        page.locator("#widget-title input").press("Tab");
        assertTrue(page.locator("#widget-missing").textContent().contains("Category"), "必填映射提示");
        pick(page, "widget-service", "desk_sales", "desk_sales");
        waitUntil("preview", 15_000, () -> page.locator("#widget-preview-info").isVisible());
        assertTrue(page.locator("#widget-preview-info").textContent().startsWith("96 rows, 4 columns"),
                page.locator("#widget-preview-info").textContent());
        assertEquals(20, ((Number) page.evaluate(
                "() => document.querySelector('#widget-preview-grid').size")).intValue());
        pick(page, "widget-role-x", "month", "month");
        pickMulti(page, "widget-role-y", "amount");
        pick(page, "widget-role-series", "region", "region");
        waitUntil("bar rendered", 15_000, () -> rendered(page, bar, 96));
        assertEquals("", page.locator("#widget-missing").textContent());
        assertEquals("Sales by month", stats(page).get(bar).get("title"));
        int barInstance = num(stats(page).get(bar), "instance");
        openSection(page, "widget-section-style");
        page.locator("#widget-option-stack").click();
        selectOption(page, "widget-option-aggregate", "Average");
        page.waitForTimeout(800);
        waitUntil("bar re-rendered", 10_000, () -> rendered(page, bar, 96));
        assertEquals(barInstance, num(stats(page).get(bar), "instance"), "改样式不重建 ECharts 实例");

        // 2. 改类型为折线：映射保留
        selectOption(page, "widget-type", "Line chart");
        waitUntil("line rendered", 15_000, () -> "line".equals(stats(page).get(bar).get("type")) && rendered(page, bar, 96));

        // 3. 参数化服务：表格 + desk_top，参数 n=5
        String table = dragIn(page, "table", 40, 420);
        pick(page, "widget-service", "desk_top", "desk_top");
        waitUntil("preview top", 15_000, () -> page.locator("#widget-preview-info").textContent().startsWith("10 rows"));
        page.locator("#widget-param-n input").fill("5");
        page.locator("#widget-param-n input").press("Tab");
        page.locator("#widget-preview").click();
        waitUntil("preview 5 rows", 15_000, () -> page.locator("#widget-preview-info").textContent().startsWith("5 rows"));
        waitUntil("table rendered", 15_000, () -> rendered(page, table, 5));
        pickMulti(page, "widget-role-columns", "qty", "product");
        waitUntil("table columns", 10_000, () -> bodyText(page, table).contains("product"));
        String tableText = bodyText(page, table);
        assertTrue(tableText.indexOf("product") < tableText.indexOf("qty"), "列按数据顺序：" + tableText);

        // 4. KPI：数值格式与对比
        String kpi = dragIn(page, "kpi", 900, 40);
        pick(page, "widget-service", "desk_kpi", "desk_kpi");
        waitUntil("kpi preview", 15_000, () -> page.locator("#widget-preview-info").isVisible());
        pick(page, "widget-role-value", "revenue", "revenue");
        pick(page, "widget-role-compare", "last_year", "last_year");
        pick(page, "widget-role-label", "label", "label");
        openSection(page, "widget-section-style");
        page.locator("#widget-option-format-digits input").fill("0");
        page.locator("#widget-option-format-prefix input").fill("¥");
        page.locator("#widget-option-format-prefix input").press("Tab");
        waitUntil("kpi text", 15_000, () -> bodyText(page, kpi).contains("¥1,234,568") && bodyText(page, kpi).contains("12.2%"));

        // 5. 刷新间隔、联动（只保存）、复制、删除
        openSection(page, "widget-section-refresh");
        pick(page, "widget-refresh", "30", "30");
        String copy;
        int beforeDuplicate = stats(page).size();
        page.locator("#widget-duplicate").click();
        waitUntil("duplicated", 10_000, () -> stats(page).size() == beforeDuplicate + 1);
        Matcher m = Pattern.compile("(w\\d+)").matcher(page.locator("#widget-editor h4").textContent());
        assertTrue(m.find());
        copy = m.group(1);
        assertFalse(copy.equals(kpi));
        waitUntil("copy rendered", 15_000, () -> bodyText(page, copy).contains("¥1,234,568"));
        page.locator("#widget-delete").click();
        waitUntil("deleted", 10_000, () -> !stats(page).containsKey(copy));
        assertFalse(page.locator("#widget-editor").isVisible());

        // 6. 自定义 Option 只在高级里写 JSON（D3 验收允许）：此处只检查非法 JSON 不生效
        page.locator("#dashboard-designer [data-widget-id=" + bar + "] .dd-head").click();
        waitUntil("bar editor", 5_000, () -> page.locator("#widget-editor h4").textContent().contains(bar));
        openSection(page, "widget-section-advanced");
        page.locator("#widget-json-optionOverride textarea").fill("{oops");
        page.locator("#widget-json-optionOverride-apply").click();
        waitUntil("json error", 5_000, () -> !page.locator("#widget-json-optionOverride-error").textContent().isBlank());

        page.screenshot(new Page.ScreenshotOptions().setPath(OUT.resolve("designer.png")));

        // 7. 未保存提示：新建仪表板前弹出确认，取消后留在原处
        page.locator("#dashboard-new").click();
        page.waitForSelector("#dashboard-discard-cancel");
        page.locator("#dashboard-discard-cancel").click();
        assertEquals(name, page.locator("#dashboard-name input").inputValue());

        // 8. 保存 → 新开页面重开：组件、映射、格式都在
        page.locator("#dashboard-save").click();
        waitUntil("saved", 10_000, () -> page.locator("#dashboard-dirty").textContent().isBlank()
                && page.locator("#dashboard-status").textContent().contains(name));
        Page again = open("/dashboards");
        again.locator("#dashboard-filter input").fill(suffix);
        again.locator("#dashboard-filter input").press("Enter");
        waitUntil("filtered", 10_000, () -> again.locator("#dashboard-list").getByText(name).isVisible());
        again.locator("#dashboard-list").getByText(name).click();
        again.waitForSelector("#dashboard-designer .grid-stack-item");
        waitUntil("reopened", 30_000, () -> rendered(again, bar, 96) && rendered(again, table, 5)
                && stats(again).size() == 3 && bodyText(again, kpi).contains("¥1,234,568"));
        assertEquals("line", stats(again).get(bar).get("type"));

        // 9. 离开页面时提示
        again.locator("#dashboard-designer [data-widget-id=" + kpi + "] .dd-head").click();
        again.locator("#widget-title input").fill("Revenue");
        again.locator("#widget-title input").press("Tab");
        waitUntil("dirty", 5_000, () -> !again.locator("#dashboard-dirty").textContent().isBlank());
        // 未连接实例时侧边导航是禁用的：用一个普通站内链接触发路由（Flow 会拦截同源链接）
        again.evaluate("() => { const a = document.createElement('a'); a.id = 'd3-leave'; a.href = 'portals';"
                + " a.textContent = 'leave'; document.body.appendChild(a); }");
        again.locator("#d3-leave").dispatchEvent("click");
        try {
            waitUntil("guard reacted", 10_000, () -> again.locator("#dashboard-discard-cancel").isVisible()
                    || again.url().endsWith("/portals"));
        } catch (AssertionError ignored) {
            // 截图后由下面的断言报告
        }
        again.screenshot(new Page.ScreenshotOptions().setPath(OUT.resolve("leave-guard.png")));
        assertTrue(again.locator("#dashboard-discard-cancel").isVisible(), "no confirm; url=" + again.url());
        again.locator("#dashboard-discard-confirm").click();
        try {
            waitUntil("left page", 10_000, () -> again.locator("#portal-new").isVisible());
            waitUntil("url updated", 5_000, () -> again.url().endsWith("/portals"));
        } finally {
            again.screenshot(new Page.ScreenshotOptions().setPath(OUT.resolve("after-leave.png")));
        }

        assertTrue(consoleErrors.isEmpty(), "console errors: " + consoleErrors);
    }

    @Test
    void badEndpointShowsServiceListError() {
        Page page = open("/dashboards");
        page.locator("#dashboard-new").click();
        page.waitForSelector("#dashboard-designer .dd-toolbar");
        page.locator("#dashboard-endpoint input").fill("http://127.0.0.1:1");
        page.locator("#dashboard-endpoint input").press("Tab");
        String id = dragIn(page, "pie", 40, 40);
        assertTrue(page.locator("#widget-editor").textContent().contains("Could not list services"),
                page.locator("#widget-editor").textContent());
        assertTrue(stats(page).containsKey(id));
        // 放弃：删除这个仪表板，避免测试数据堆积
        page.locator("#dashboard-delete").click();
        page.locator("#dashboard-delete-confirm").click();
        waitUntil("deleted", 10_000, () -> page.locator("#dashboard-status").textContent().contains("Deleted"));
    }
}
