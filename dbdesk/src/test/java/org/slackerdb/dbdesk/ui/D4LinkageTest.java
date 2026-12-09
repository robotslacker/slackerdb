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
 * D4 验收：联动与刷新（docs/DBDESK-PRACTICAL-PLAN.md 4.4 / 4.5 逐条）。
 *
 * <p>前提同 D2：样例服务已注册。只在 {@code -Ddbdesk.ui.url} 时运行；截图写到 {@code -Ddbdesk.d4.out}（缺省 target/d4）。
 * desk_sales 共 96 行：4 个区域 × 12 个月 × 2 个渠道，每个区域 24 行、每个渠道 48 行。</p>
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfSystemProperty(named = "dbdesk.ui.url", matches = ".+")
@Timeout(value = 240, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class D4LinkageTest {

    private static final String BASE = System.getProperty("dbdesk.ui.url", "").replaceAll("/+$", "");
    private static final Path OUT = Path.of(System.getProperty("dbdesk.d4.out", "target/d4"));
    private static final String DASH = "document.querySelector('#dashboard-designer')";

    private static final String WIDGETS = """
            [
             {"id":"bar","type":"bar","title":"By region","layout":{"x":0,"y":0,"w":6,"h":4},
              "source":{"service":"desk_sales","version":"1.0"},"mapping":{"x":"region","y":"amount"}},
             {"id":"pie","type":"pie","title":"By channel (no listen)","layout":{"x":6,"y":0,"w":3,"h":4},
              "source":{"service":"desk_sales","version":"1.0"},"mapping":{"name":"channel","value":"amount"},
              "linkage":{"listen":false}},
             {"id":"chan","type":"filter","title":"Channel","layout":{"x":9,"y":0,"w":3,"h":2},"mapping":{"field":"channel"}},
             {"id":"total","type":"kpi","title":"Total","layout":{"x":9,"y":2,"w":3,"h":2},
              "source":{"service":"desk_sales","version":"1.0"},"mapping":{"value":"amount"},"options":{"aggregate":"sum"}},
             {"id":"rows","type":"table","title":"Rows","layout":{"x":0,"y":4,"w":6,"h":5},
              "source":{"service":"desk_sales","version":"1.0"},"mapping":{"columns":["region","month","channel","amount"]},
              "refreshSeconds":2},
             {"id":"small","type":"table","title":"First 10","layout":{"x":6,"y":4,"w":3,"h":5},
              "source":{"service":"desk_sales","version":"1.0"},"options":{"maxRows":10}},
             {"id":"alias","type":"kpi","title":"Alias","layout":{"x":9,"y":4,"w":3,"h":2},
              "source":{"service":"desk_top","version":"1.0"},"mapping":{"value":"qty"},"options":{"aggregate":"count"},
              "linkage":{"fields":{"region":"product"}}},
             {"id":"other","type":"kpi","title":"Unrelated","layout":{"x":9,"y":6,"w":3,"h":2},
              "source":{"service":"desk_kpi","version":"1.0"},"mapping":{"value":"revenue"}}
            ]""";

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

    private static void waitUntil(String what, long millis, BooleanSupplier condition) {
        long deadline = System.currentTimeMillis() + millis;
        while (System.currentTimeMillis() < deadline) {
            try {
                if (condition.getAsBoolean()) {
                    return;
                }
                Thread.sleep(150);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (RuntimeException ignored) {
                // 重绘中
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

    private static int viewRows(Page page, String id) {
        return ((Number) stats(page).get(id).get("viewRows")).intValue();
    }

    private static int fetches(Page page, String id) {
        return ((Number) stats(page).get(id).get("fetches")).intValue();
    }

    private static int requests(Page page) {
        return ((Number) page.evaluate("() => " + DASH + ".getRequestCount()")).intValue();
    }

    private static String linkage(Page page) {
        return String.valueOf(page.evaluate("() => " + DASH + ".getLinkage()"));
    }

    @SuppressWarnings("unchecked")
    private static void clickItem(Page page, String id, int series, int index, boolean additive) {
        Map<String, Object> point = (Map<String, Object>) page.evaluate(
                "([id, s, i]) => " + DASH + ".itemPoint(id, s, i)", List.of(id, series, index));
        assertTrue(point != null, "no layout for " + id + "[" + index + "]");
        double x = ((Number) point.get("x")).doubleValue();
        double y = ((Number) point.get("y")).doubleValue();
        if (additive) {
            page.keyboard().down("ControlOrMeta");
        }
        page.mouse().click(x, y);
        if (additive) {
            page.keyboard().up("ControlOrMeta");
        }
    }

    private static String text(Page page, String id) {
        return page.locator("#dashboard-designer [data-widget-id=" + id + "]").innerText();
    }

    private Page openDashboard() {
        Page page = browser.newContext(new Browser.NewContextOptions().setViewportSize(1700, 1100)).newPage();
        page.setDefaultTimeout(30_000);
        UiTestSupport.useEnglish(page);
        page.onConsoleMessage(message -> {
            if ("error".equalsIgnoreCase(message.type()) && !message.text().startsWith("Failed to load resource")
                    && !message.text().contains("Permissions policy violation: unload")) {
                consoleErrors.add(message.text());
            }
        });
        page.navigate(BASE + "/dashboards");
        page.locator("#dashboard-new").click();
        page.waitForSelector("#dashboard-designer .dd-toolbar");
        page.locator("#dashboard-name input").fill("D4 linkage " + UUID.randomUUID().toString().substring(0, 6));
        page.locator("#dashboard-json").click();
        page.locator("#dashboard-json-text textarea").fill(WIDGETS);
        page.locator("#dashboard-json-apply").click();
        waitUntil("all widgets loaded", 30_000, () -> {
            Map<String, Map<String, Object>> s = stats(page);
            return s.size() == 8 && s.values().stream().allMatch(w -> Boolean.TRUE.equals(w.get("rendered")));
        });
        page.evaluate("() => " + DASH + ".whenSettled(5000)");
        return page;
    }

    @Test
    void linkageFiltersCachedRowsWithoutRefetching() {
        Page page = openDashboard();
        page.evaluate("() => " + DASH + ".setRefreshPaused(true)"); // 这一项不测刷新：避免中途重取
        int before = requests(page);
        assertEquals(96, viewRows(page, "rows"));
        assertEquals("[]", linkage(page));

        // 1. 点击柱 East：其他含 region 的组件过滤，发出者不过滤只高亮
        clickItem(page, "bar", 0, 0, false);
        waitUntil("filtered by East", 5_000, () -> viewRows(page, "rows") == 24);
        assertTrue(linkage(page).contains("\"field\":\"region\""), linkage(page));
        assertEquals(96, viewRows(page, "bar"), "source is not filtered");
        assertEquals(96, viewRows(page, "pie"), "listen=false");
        assertEquals(1, viewRows(page, "other"), "no region column: untouched");
        assertEquals(24, viewRows(page, "total"));
        assertTrue(text(page, "rows").contains("24 of 96 rows"), text(page, "rows"));
        assertEquals(1, page.locator("#dashboard-designer .dd-chip").count());
        assertTrue(page.locator("#dashboard-designer .dd-chip").innerText().contains("region = East"));
        assertEquals(before, requests(page), "linkage never refetches");

        // 2. Ctrl+点击第二根柱：多选
        clickItem(page, "bar", 0, 1, true);
        waitUntil("two regions", 5_000, () -> viewRows(page, "rows") == 48);
        // 3. 再次单击已选中的唯一项会取消；先单击 East 变成只选 East，再单击取消
        clickItem(page, "bar", 0, 0, false);
        waitUntil("East only", 5_000, () -> viewRows(page, "rows") == 24);
        clickItem(page, "bar", 0, 0, false);
        waitUntil("cleared by second click", 5_000, () -> viewRows(page, "rows") == 96);
        assertEquals("[]", linkage(page));

        // 4. 表格单元格发出选择；筛选器控件跟着同步；表格自身不被 channel 过滤
        clickItem(page, "bar", 0, 0, false);
        waitUntil("East again", 5_000, () -> viewRows(page, "rows") == 24);
        page.locator("#dashboard-designer [data-widget-id=rows] td[data-f=channel]").first().click();
        waitUntil("channel selected", 5_000, () -> linkage(page).contains("\"field\":\"channel\""));
        String channel = page.locator("#dashboard-designer [data-widget-id=rows] td.dd-hl").first().innerText();
        assertEquals(24, viewRows(page, "rows"), "the table that emitted channel is only filtered by region");
        assertEquals(12, viewRows(page, "total"), "region AND channel");
        assertTrue(page.locator("#dashboard-designer [data-widget-id=rows] tr.dd-dim").count() > 0, "other rows dimmed");
        String shown = String.valueOf(page.evaluate(
                "() => { const s = document.querySelector('#dashboard-designer [data-widget-id=chan] select');"
                        + " return s.options[s.selectedIndex].text; }"));
        assertEquals(channel, shown, "filter control follows the selection");

        // 5. 筛选器接管同一字段（覆盖旧选择）
        String otherChannel = "Online".equals(channel) ? "Store" : "Online";
        page.locator("#dashboard-designer [data-widget-id=chan] select").selectOption(new com.microsoft.playwright.options.SelectOption().setLabel(otherChannel));
        waitUntil("filter took over", 5_000, () -> linkage(page).contains("\"source\":\"chan\""));
        assertEquals(12, viewRows(page, "rows"), "now the table is filtered by channel too");
        assertEquals(2, page.locator("#dashboard-designer .dd-chip").count());

        // 6. 字段对应：alias 把 region 映射到 product 列（desk_top 里没有 East → 0 行）
        assertEquals(0, viewRows(page, "alias"));

        // 7. 截断的组件在联动时提示可能不完整
        assertEquals(10, ((Number) stats(page).get("small").get("rows")).intValue());
        String badge = page.locator("#dashboard-designer [data-widget-id=small] .dd-badge").getAttribute("title");
        assertTrue(badge.contains("linked results may be incomplete"), badge);

        page.screenshot(new Page.ScreenshotOptions().setPath(OUT.resolve("linkage.png")));

        // 8. 去掉一个选择、清除全部
        page.locator("#dashboard-designer .dd-chip[data-field=region] button").click();
        waitUntil("region removed", 5_000, () -> viewRows(page, "rows") == 48);
        page.locator("#dashboard-designer .dd-clear-linkage").click();
        waitUntil("all cleared", 5_000, () -> viewRows(page, "rows") == 96 && viewRows(page, "alias") == 10);
        assertEquals("", page.locator("#dashboard-designer [data-widget-id=chan] select").inputValue().replace("-1", ""));
        assertEquals(before, requests(page), "still no refetch");

        // 9. 饼图点击也发出（pie 不接收，但能发出）
        clickItem(page, "pie", 0, 0, false);
        waitUntil("pie emitted", 5_000, () -> viewRows(page, "rows") == 48);
        assertTrue(consoleErrors.isEmpty(), "console errors: " + consoleErrors);
    }

    @Test
    void refreshKeepsSelectionAndCanBePaused() {
        Page page = openDashboard();
        clickItem(page, "bar", 0, 2, false);
        waitUntil("filtered", 5_000, () -> viewRows(page, "rows") == 24);

        // 自动刷新后选择保留、在新数据上重新过滤
        int fetched = fetches(page, "rows");
        waitUntil("auto refresh ran", 10_000, () -> fetches(page, "rows") >= fetched + 2);
        assertEquals(24, viewRows(page, "rows"));
        assertTrue(linkage(page).contains("region"));

        // 暂停全部刷新：不再取数；恢复：立即补刷
        page.locator("#dashboard-designer .dd-pause-refresh").click();
        assertTrue((Boolean) page.evaluate("() => " + DASH + ".isRefreshPaused()"));
        assertTrue(page.locator("#dashboard-designer .dd-linkbar").innerText().contains("Auto refresh paused"));
        int paused = fetches(page, "rows");
        page.waitForTimeout(5_000);
        assertEquals(paused, fetches(page, "rows"), "no fetch while paused");
        page.locator("#dashboard-designer .dd-pause-refresh").click();
        waitUntil("resumed with an immediate fetch", 3_000, () -> fetches(page, "rows") > paused);
        assertEquals(24, viewRows(page, "rows"));

        assertTrue(consoleErrors.isEmpty(), "console errors: " + consoleErrors);
    }
}
