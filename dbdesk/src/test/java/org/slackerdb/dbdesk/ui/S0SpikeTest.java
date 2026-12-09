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

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * S0：Vaadin 路线验证（见 docs/DBDESK-PRACTICAL-PLAN.md 第 5 章）。
 *
 * <p>前提：dbDesk 以 {@code --dbdesk.data.endpoint} 指向一台注册了 {@code sales}、{@code big}
 * 两个演示服务的 dbserver（脚本见 docs/DBDESK-SPIKE-RESULTS.md）。只在 {@code -Ddbdesk.ui.url} 时运行。</p>
 *
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfSystemProperty(named = "dbdesk.ui.url", matches = ".+")
@Timeout(value = 240, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class S0SpikeTest {

    private static final String BASE = System.getProperty("dbdesk.ui.url", "").replaceAll("/+$", "");
    private static final String STATS = "() => document.querySelector('#s0-dashboard').getStats()";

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
        consoleErrors.clear();
        Page page = browser.newContext(new Browser.NewContextOptions().setViewportSize(1600, 1000)).newPage();
        page.setDefaultTimeout(30_000);
        page.onConsoleMessage(message -> {
            // Chrome 对 Vaadin 自身 unload 监听的策略提示、favicon 404 与本原型无关
            if ("error".equalsIgnoreCase(message.type())
                    && !message.text().startsWith("Failed to load resource")
                    && !message.text().contains("Permissions policy violation: unload")) {
                consoleErrors.add(message.text());
            }
        });
        page.navigate(BASE + path);
        return page;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Map<String, Object>> stats(Page page) {
        return (Map<String, Map<String, Object>>) page.evaluate(STATS);
    }

    private static int num(Map<String, Object> stat, String key) {
        return ((Number) stat.get(key)).intValue();
    }

    private static void waitUntil(String what, long millis, BooleanSupplier condition) {
        long deadline = System.currentTimeMillis() + millis;
        while (System.currentTimeMillis() < deadline) {
            try {
                if (condition.getAsBoolean()) {
                    return;
                }
            } catch (RuntimeException ignored) {
                // 元素尚未就绪
            }
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        throw new AssertionError("timed out waiting for: " + what);
    }

    /**
     * 拖拽一律走 CDP 的 Input.dispatchMouseEvent（与真实鼠标同一条输入通路）。
     * 不用 page.mouse()：Playwright 在按键按下后的 move 里会做"拖放拦截"，
     * light DOM 下从组件面板拖入时它会一直等不到结果而挂住（S0 实测；改用原始输入事件后正常）。
     */
    private static void drag(Page page, Locator from, double dx, double dy) {
        BoundingBox box = from.boundingBox();
        double x = box.x + box.width / 2;
        double y = box.y + Math.min(box.height / 2, 10);
        CDPSession cdp = page.context().newCDPSession(page);
        mouse(cdp, "mouseMoved", x, y, 0);
        mouse(cdp, "mousePressed", x, y, 1);
        for (int i = 1; i <= 20; i++) {
            mouse(cdp, "mouseMoved", x + dx * i / 20, y + dy * i / 20, 1);
            page.waitForTimeout(30);
        }
        mouse(cdp, "mouseReleased", x + dx, y + dy, 0);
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

    private static Locator widget(Page page, String id) {
        return page.locator("#s0-dashboard [data-widget-id=" + id + "]");
    }

    private static Page waitRendered(Page page, int widgets) {
        waitUntil(widgets + " widgets with data", 30_000, () -> {
            Map<String, Map<String, Object>> stats = stats(page);
            return stats.size() == widgets && stats.values().stream().allMatch(s -> num(s, "rows") > 0);
        });
        return page;
    }

    // ------------------------------------------------------------ S0-1 / S0-2

    @Test
    void gridstackRendersLightDom() {
        gridstackRendersAndStylesApply("light");
    }

    @Test
    void gridstackRendersShadowDom() {
        gridstackRendersAndStylesApply("shadow");
    }

    private void gridstackRendersAndStylesApply(String dom) {
        Page page = waitRendered(open("/s0-designer?dom=" + dom), 4);
        Map<String, Map<String, Object>> stats = stats(page);
        assertEquals(100_000, num(stats.get("w3"), "rows"), "10 万行经代理到达浏览器");
        assertTrue(num(stats.get("w1"), "canvasWidth") > 200, "w1 图表有尺寸: " + stats.get("w1"));
        assertEquals("absolute", widget(page, "w1").evaluate("e => getComputedStyle(e).position"),
                "GridStack 样式生效");
        // Aura 主题不被挤掉：构造式样式表数量、按钮样式与没有仪表板的页面一致
        String probe = "() => [document.adoptedStyleSheets.length, "
                + "getComputedStyle(document.querySelector('vaadin-button')).fontFamily].join('|')";
        String withDashboard = String.valueOf(page.evaluate(probe));
        List<String> errors = List.copyOf(consoleErrors);
        Page baseline = open("/p/other");
        baseline.waitForSelector("#portal-unpublished");
        baseline.evaluate("() => document.body.appendChild(document.createElement('vaadin-button'))");
        assertEquals(String.valueOf(baseline.evaluate(probe)), withDashboard, "Aura 样式不受影响");
        assertTrue(errors.isEmpty(), "console errors: " + errors);
    }

    @Test
    void dragResizeAndDragInLightDom() {
        dragResizeAndDragInReachJava("light");
    }

    @Test
    void dragResizeAndDragInShadowDom() {
        dragResizeAndDragInReachJava("shadow");
    }

    private void dragResizeAndDragInReachJava(String dom) {
        Page page = waitRendered(open("/s0-designer?dom=" + dom), 4);

        // 拖动 w1 到下方
        drag(page, widget(page, "w1").locator(".dd-head"), 0, 520);
        waitUntil("layout save after move", 5_000,
                () -> !"0".equals(page.locator("#s0-layout-saves").textContent()));
        String afterMove = page.locator("#s0-last-layout").textContent();
        assertTrue(afterMove.contains("\"id\":\"w1\""), afterMove);

        // 缩放 w2，图表跟着变窄
        int before = num(stats(page).get("w2"), "canvasWidth");
        widget(page, "w2").hover();  // GridStack 桌面端默认悬停才显示缩放手柄
        drag(page, widget(page, "w2").locator(".ui-resizable-se"), -300, 0);
        waitUntil("w2 canvas narrower", 5_000, () -> num(stats(page).get("w2"), "canvasWidth") < before - 100);

        // 从组件面板拖入新组件
        Locator grid = page.locator("#s0-dashboard .dd-grid");
        BoundingBox gridBox = grid.boundingBox();
        Locator palette = page.locator("#s0-dashboard .dd-palette-item[data-type=kpi]");
        BoundingBox paletteBox = palette.boundingBox();
        drag(page, palette, gridBox.x + gridBox.width - 200 - paletteBox.x,
                gridBox.y + gridBox.height - 40 - paletteBox.y);
        waitUntil("5 widgets in Java model", 5_000,
                () -> "5".equals(page.locator("#s0-widget-count").textContent()));
        waitUntil("5 widgets in browser", 5_000, () -> stats(page).size() == 5);
        assertTrue(consoleErrors.isEmpty(), "console errors: " + consoleErrors);
    }

    @Test
    void incrementalUpdateKeepsChartInstances() {
        Page page = waitRendered(open("/s0-designer"), 4);
        Map<String, Map<String, Object>> before = stats(page);

        widget(page, "w1").locator(".dd-head").click();
        waitUntil("w1 selected", 5_000, () -> "w1".equals(page.locator("#s0-selected").textContent()));
        page.locator("#s0-title input").fill("Renamed by Java");
        page.locator("#s0-apply").click();
        waitUntil("title updated", 5_000,
                () -> "Renamed by Java".equals(stats(page).get("w1").get("title")));

        Map<String, Map<String, Object>> after = stats(page);
        for (String id : List.of("w1", "w2")) {
            assertEquals(num(before.get(id), "instance"), num(after.get(id), "instance"),
                    id + " 的 ECharts 实例不应重建");
        }

        // 对照组：整体重设定义会重建所有实例
        page.locator("#s0-reload").click();
        waitUntil("instances rebuilt", 5_000,
                () -> num(stats(page).get("w2"), "instance") != num(after.get("w2"), "instance"));
        assertEquals("Renamed by Java", stats(page).get("w1").get("title"), "Java 模型保存了新标题");
    }

    @Test
    void perWidgetRefreshCanBeTurnedOnAndOff() {
        Page page = waitRendered(open("/s0-designer"), 4);
        int w4 = num(stats(page).get("w4"), "fetches");
        waitUntil("w4 refreshes every 2s", 8_000, () -> num(stats(page).get("w4"), "fetches") >= w4 + 2);
        assertEquals(1, num(stats(page).get("w1"), "fetches"), "w1 未开刷新，只取一次");

        widget(page, "w1").locator(".dd-head").click();
        waitUntil("w1 selected", 5_000, () -> "w1".equals(page.locator("#s0-selected").textContent()));
        page.locator("#s0-refresh input").fill("1");
        page.locator("#s0-apply").click();
        waitUntil("w1 refreshes", 6_000, () -> num(stats(page).get("w1"), "fetches") >= 4);

        page.locator("#s0-refresh input").fill("0");
        page.locator("#s0-apply").click();
        page.waitForTimeout(1_500);
        int stopped = num(stats(page).get("w1"), "fetches");
        page.waitForTimeout(3_000);
        assertEquals(stopped, num(stats(page).get("w1"), "fetches"), "关闭后不再刷新");
    }

    @Test
    void viewModeIsStaticAndNarrowScreenIsOneColumn() {
        Page page = waitRendered(open("/s0-designer"), 4);
        page.locator("#s0-mode").click();
        waitUntil("palette hidden", 5_000, () -> !page.locator("#s0-dashboard .dd-toolbar").isVisible());
        drag(page, widget(page, "w1").locator(".dd-head"), 0, 400);
        page.waitForTimeout(1_500);
        assertEquals("0", page.locator("#s0-layout-saves").textContent(), "浏览态拖不动");

        page.setViewportSize(700, 1000);
        waitUntil("one column", 5_000, () -> {
            Map<String, Map<String, Object>> stats = stats(page);
            int w1 = num(stats.get("w1"), "width");
            int w2 = num(stats.get("w2"), "width");
            return Math.abs(w1 - w2) < 4 && num(stats.get("w3"), "width") == w1;
        });
        page.waitForTimeout(1_000);
        assertEquals("0", page.locator("#s0-layout-saves").textContent(), "窄屏重排不回写布局");
    }

    // ------------------------------------------------------------ S0-4

    // 门户（菜单、未发布、重启恢复）的端到端测试在 D1 起移到 D1PortalTest，走真实门户模型。
}
