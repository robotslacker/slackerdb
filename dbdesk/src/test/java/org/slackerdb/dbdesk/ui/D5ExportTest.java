package org.slackerdb.dbdesk.ui;

import com.google.gson.JsonObject;
import com.microsoft.playwright.Browser;
import com.microsoft.playwright.CDPSession;
import com.microsoft.playwright.Download;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.options.BoundingBox;
import com.microsoft.playwright.options.Margin;
import com.microsoft.playwright.options.Media;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * D5 验收：导出与打印（docs/DBDESK-PRACTICAL-PLAN.md 4.6）——每类组件导出可打开、A4 横向打印不截断；
 * 以及从 S0/S4 原型迁移过来的覆盖：10 万行导出、浏览态不可拖动、窄屏单列、Aura 样式不受影响、缩放、
 * 单组件刷新的开与关。
 *
 * <p>前提同 D2：{@code docs/dbdesk-samples} 的样例服务已注册（含 {@code desk_big}）。只在 {@code -Ddbdesk.ui.url}
 * 时运行；导出的 SVG / xlsx / PDF 与打印页写到 {@code -Ddbdesk.d5.out}（缺省 target/d5），供人工查看。</p>
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfSystemProperty(named = "dbdesk.ui.url", matches = ".+")
@Timeout(value = 300, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class D5ExportTest {

    private static final String BASE = System.getProperty("dbdesk.ui.url", "").replaceAll("/+$", "");
    private static final Path OUT = Path.of(System.getProperty("dbdesk.d5.out", "target/d5"));
    private static final Path SAMPLE = locateSample();
    private static final String PORTAL_DASH = "document.querySelector('#portal-dashboard')";
    private static final String DESIGN_DASH = "document.querySelector('#dashboard-designer')";

    /** 样例 13 个组件之后追加一张 14 行高的表：比一页还高，打印时这一页缩小行高而不是被切开。 */
    private static final String TALL = """
            {"id":"tall","type":"table","title":"Tall table","layout":{"x":0,"y":19,"w":12,"h":14},
             "source":{"service":"desk_big","version":"1.0","params":{"n":"500"}},"options":{"pageSize":100}}""";

    private Playwright playwright;
    private Browser browser;
    private final List<String> consoleErrors = new CopyOnWriteArrayList<>();

    @BeforeAll
    void launch() throws IOException {
        Files.createDirectories(OUT);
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

    private static Path locateSample() {
        for (Path p : List.of(Path.of("docs/dbdesk-samples/all-widgets.json"), Path.of("../docs/dbdesk-samples/all-widgets.json"))) {
            if (Files.exists(p)) {
                return p;
            }
        }
        return Path.of("../docs/dbdesk-samples/all-widgets.json");
    }

    // ------------------------------------------------------------ 辅助

    private Page open(String path, int width, int height) {
        Page page = browser.newContext(new Browser.NewContextOptions().setViewportSize(width, height).setAcceptDownloads(true))
                .newPage();
        page.setDefaultTimeout(60_000);
        UiTestSupport.useEnglish(page);
        page.onConsoleMessage(message -> {
            if ("error".equalsIgnoreCase(message.type()) && !message.text().startsWith("Failed to load resource")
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
    private static Map<String, Map<String, Object>> stats(Page page, String dash) {
        Map<String, Object> raw = (Map<String, Object>) page.evaluate("() => " + dash + ".getStats()");
        Map<String, Map<String, Object>> result = new java.util.LinkedHashMap<>();
        raw.forEach((k, v) -> result.put(k, (Map<String, Object>) v));
        return result;
    }

    private static int num(Map<String, Object> stat, String key) {
        Object v = stat.get(key);
        return v instanceof Number n ? n.intValue() : -1;
    }

    private static boolean allRendered(Page page, String dash, int count) {
        Map<String, Map<String, Object>> s = stats(page, dash);
        return s.size() == count && s.values().stream().allMatch(w -> Boolean.TRUE.equals(w.get("rendered")));
    }

    /** 新建仪表板并用"定义 JSON"写入组件、保存；返回设计器页。 */
    private Page createDashboard(String name, String widgetsJson, int count) {
        Page editor = open("/dashboards", 1700, 1050);
        editor.locator("#dashboard-new").click();
        editor.waitForSelector("#dashboard-designer .dd-toolbar");
        editor.locator("#dashboard-name input").fill(name);
        editor.locator("#dashboard-json").click();
        editor.locator("#dashboard-json-text textarea").fill(widgetsJson);
        editor.locator("#dashboard-json-apply").click();
        waitUntil(count + " widgets in editor", 30_000, () -> allRendered(editor, DESIGN_DASH, count));
        editor.locator("#dashboard-save").click();
        waitUntil("saved", 10_000, () -> editor.locator("#dashboard-dirty").textContent().isBlank());
        return editor;
    }

    /** 把仪表板挂到一个新门户上并发布，返回发布路径。 */
    private String publish(String dashboardName) {
        String path = "d5-" + UUID.randomUUID().toString().substring(0, 6);
        Page admin = open("/portals", 1500, 950);
        String ids = admin.locator("#portal-dashboard-ids").textContent();
        Matcher m = Pattern.compile("(\\S+)  " + Pattern.quote(dashboardName)).matcher(ids);
        assertTrue(m.find(), ids);
        admin.locator("#portal-new").click();
        waitUntil("portal created", 10_000, () -> admin.locator("#portal-name input").inputValue().length() > 0);
        admin.locator("#portal-menu textarea").fill("[{\"label\":\"Overview\",\"dashboardId\":\"" + m.group(1) + "\"}]");
        admin.locator("#portal-save").click();
        admin.locator("#portal-publish-path input").fill(path);
        admin.locator("#portal-publish").click();
        waitUntil("published", 10_000, () -> admin.locator("#portal-link").isVisible());
        admin.context().close();
        return path;
    }

    private String withTall() throws IOException {
        String widgets = Files.readString(SAMPLE, StandardCharsets.UTF_8).strip();
        return widgets.substring(0, widgets.lastIndexOf(']')) + "," + TALL + "]";
    }

    private static Map<String, String> readZip(Path file) throws IOException {
        Map<String, String> parts = new HashMap<>();
        try (ZipInputStream zip = new ZipInputStream(Files.newInputStream(file))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                parts.put(entry.getName(), new String(zip.readAllBytes(), StandardCharsets.UTF_8));
            }
        }
        return parts;
    }

    private static int count(String text, String regex) {
        Matcher m = Pattern.compile(regex).matcher(text);
        int n = 0;
        while (m.find()) {
            n++;
        }
        return n;
    }

    private static int sheetRows(Path xlsx) throws IOException {
        String sheet = readZip(xlsx).get("xl/worksheets/sheet1.xml");
        assertTrue(sheet != null, "xlsx has a worksheet: " + xlsx);
        return count(sheet, "<row[ >]");
    }

    /** 拖拽走 CDP 原始鼠标事件（见 D3DesignerTest：page.mouse() 的拖放拦截在 light DOM 下会挂住）。 */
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

    /** 打开门户页，等组件出图后用筛选器选 East：导出应是联动后的数据（所见即所得）。 */
    private Page openLinkedPortal(String path) {
        Page page = open(path, 1600, 1000);
        page.waitForSelector("#portal-dashboard .grid-stack-item");
        waitUntil("rendered", 30_000, () -> allRendered(page, PORTAL_DASH, 13));
        page.locator("[data-widget-id=filter_region] select").selectOption("East");
        waitUntil("bar_sales filtered", 5_000, () -> num(stats(page, PORTAL_DASH).get("bar_sales"), "viewRows") == 24);
        return page;
    }

    // ------------------------------------------------------------ 验收

    @Test
    void everyWidgetTypeExportsAFileThatOpens() throws IOException {
        String name = "D5 export " + UUID.randomUUID().toString().substring(0, 6);
        createDashboard(name, Files.readString(SAMPLE, StandardCharsets.UTF_8), 13).context().close();
        consoleErrors.clear();
        String path = "/p/" + publish(name);
        Page page = openLinkedPortal(path);
        Map<String, Map<String, Object>> stats = stats(page, PORTAL_DASH);
        Map<String, String> types = new HashMap<>();
        page.locator("#portal-dashboard .grid-stack-item").all()
                .forEach(item -> types.put(item.getAttribute("data-widget-id"), item.getAttribute("data-widget-type")));
        int svgs = 0;
        int sheets = 0;
        int downloads = 0;
        for (String id : stats.keySet()) {
            // Chrome 限制同一标签页连续自动下载的次数（第 11 次起不再下载）；导航会重置计数
            if (downloads >= 8) {
                page.context().close();
                page = openLinkedPortal(path);
                downloads = 0;
            }
            Page current = page;
            Locator item = page.locator("#portal-dashboard [data-widget-id=" + id + "]");
            String type = types.get(id);
            Locator svgButton = item.locator("button[data-action=svg]");
            Locator xlsxButton = item.locator("button[data-action=xlsx]");
            if ("filter".equals(type)) {
                assertEquals(0, svgButton.count() + xlsxButton.count(), "filters export nothing");
                continue;
            }
            assertEquals("table".equals(type) ? 0 : 1, svgButton.count(), id + " SVG button");
            if (svgButton.count() == 1) {
                Download download = current.waitForDownload(svgButton::click);
                Path file = OUT.resolve(id + ".svg");
                download.saveAs(file);
                String svg = Files.readString(file, StandardCharsets.UTF_8);
                assertTrue(svg.startsWith("<svg"), id + ": " + svg.substring(0, Math.min(60, svg.length())));
                assertFalse(svg.contains("<image"), id + ": vector, no embedded bitmap");
                assertEquals(Boolean.TRUE, current.evaluate("s => !new DOMParser().parseFromString(s, 'image/svg+xml')"
                        + ".querySelector('parsererror')", svg), id + " SVG parses");
                svgs++;
                downloads++;
            }
            assertEquals(1, xlsxButton.count(), id + " XLSX button");
            Download download = current.waitForDownload(xlsxButton::click);
            Path file = OUT.resolve(id + ".xlsx");
            download.saveAs(file);
            assertEquals(num(stats.get(id), "viewRows") + 1, sheetRows(file), id + ": header + linked rows");
            sheets++;
            downloads++;
        }
        assertEquals(10, svgs, "2 KPI + bar, line, pie, scatter, 2 tree, 2 custom");
        assertEquals(11, sheets, "everything but the 2 filters");
        assertEquals(25, sheetRows(OUT.resolve("bar_sales.xlsx")), "East only: 24 rows + header");
        String bar = Files.readString(OUT.resolve("bar_sales.svg"), StandardCharsets.UTF_8);
        assertTrue(bar.contains(">East<") && !bar.contains(">West<"), "categories are SVG text, linked to East only");
        assertTrue(consoleErrors.isEmpty(), "console errors: " + consoleErrors);
    }

    @Test
    void hundredThousandRowsReachTheBrowserAndExport() throws IOException {
        String widgets = """
                [{"id":"big","type":"table","title":"100k rows","layout":{"x":0,"y":0,"w":8,"h":5},
                  "source":{"service":"desk_big","version":"1.0"},"options":{"maxRows":0}},
                 {"id":"count","type":"kpi","title":"Row count","layout":{"x":8,"y":0,"w":4,"h":2},
                  "source":{"service":"desk_big","version":"1.0"},"mapping":{"value":"id"},
                  "options":{"aggregate":"count","maxRows":0}}]""";
        consoleErrors.clear();
        Page page = createDashboard("D5 big " + UUID.randomUUID().toString().substring(0, 6), widgets, 2);
        assertEquals(100_000, num(stats(page, DESIGN_DASH).get("big"), "rows"));
        assertEquals("100,000", page.locator("#dashboard-designer [data-widget-id=count] .dd-kpi-value").textContent());
        assertEquals(1, ((Number) page.evaluate("() => " + DESIGN_DASH + ".getRequestCount()")).intValue(), "merged");
        String[] result = new String[1];
        Download download = page.waitForDownload(() ->
                result[0] = (String) page.evaluate("() => " + DESIGN_DASH + ".exportExcel('big')"));
        Path file = OUT.resolve("big-100k.xlsx");
        download.saveAs(file);
        System.out.println("[D5] 100k rows xlsx: " + result[0] + " file=" + Files.size(file));
        assertEquals(100_001, sheetRows(file));
        assertTrue(consoleErrors.isEmpty(), "console errors: " + consoleErrors);
    }

    @Test
    void printPagesNeverCutAWidget() throws IOException {
        String name = "D5 print " + UUID.randomUUID().toString().substring(0, 6);
        createDashboard(name, withTall(), 14).context().close();
        consoleErrors.clear();
        Page page = open("/p/" + publish(name), 1600, 1000);
        page.waitForSelector("#portal-dashboard .grid-stack-item");
        waitUntil("rendered", 30_000, () -> allRendered(page, PORTAL_DASH, 14));
        page.locator("[data-widget-id=filter_region] select").selectOption("East");
        waitUntil("linked", 5_000, () -> num(stats(page, PORTAL_DASH).get("bar_sales"), "viewRows") == 24);
        page.evaluate("() => " + PORTAL_DASH + ".whenSettled(5000)");

        String html = (String) page.evaluate("() => " + PORTAL_DASH + ".buildPrintHtml('D5 打印')");
        int expectedPages = ((Number) page.evaluate("() => " + PORTAL_DASH + ".printPageCount()")).intValue();
        assertEquals(4, expectedPages, "rows 0–6 | 6–15 | 15–19 | the 14-row table on its own page");
        Files.writeString(OUT.resolve("print.html"), html, StandardCharsets.UTF_8);

        Page print = browser.newPage();
        print.emulateMedia(new Page.EmulateMediaOptions().setMedia(Media.PRINT));
        print.setContent(html);
        print.waitForFunction("() => Array.from(document.images).every(i => i.complete && i.naturalWidth > 0)");
        assertEquals(expectedPages, ((Number) print.evaluate("() => document.querySelectorAll('section.page').length")).intValue());
        assertEquals(14, ((Number) print.evaluate("() => document.querySelectorAll('.cell').length")).intValue(), "all widgets");
        assertEquals(10, ((Number) print.evaluate("() => document.images.length")).intValue(), "SVG widgets as images");
        // 页内不溢出、每个格子内容不溢出（表格只打印放得下的行）
        String overflow = (String) print.evaluate("""
                () => [...document.querySelectorAll('section.page, .grid, .cell')]
                    .filter(e => e.scrollHeight > e.clientHeight + 1)
                    .map(e => e.className + ':' + e.scrollHeight + '>' + e.clientHeight).join(', ')""");
        assertEquals("", overflow, "nothing overflows its page or cell");
        String header = print.locator("header").innerText();
        assertTrue(header.contains("D5 打印") && header.contains("Printed") && header.contains("region = East"), header);
        assertTrue(print.locator(".cell.filter").first().innerText().contains("East"), "filter prints its value");
        String tall = print.locator(".cell.table").last().innerText();
        // desk_big 也有 region 列：联动后 500 行剩 125 行；页脚写明打印了其中哪几行
        assertTrue(Pattern.compile("1–\\d+ of 125").matcher(tall).find(), "table footer: " + tall);

        print.setViewportSize(1100, 800);
        print.screenshot(new Page.ScreenshotOptions().setPath(OUT.resolve("print.png")).setFullPage(true));
        Path pdf = OUT.resolve("print.pdf");
        print.pdf(new Page.PdfOptions().setPath(pdf).setPreferCSSPageSize(true).setPrintBackground(true)
                .setMargin(new Margin().setTop("0").setBottom("0").setLeft("0").setRight("0")));
        String raw = new String(Files.readAllBytes(pdf), StandardCharsets.ISO_8859_1);
        assertEquals(expectedPages, count(raw, "/Type\\s*/Page[^s]"), "one PDF page per print page, no spill-over");
        print.close();

        // 门户页上的打印按钮：隐藏 iframe 打印后自行移除（headless 下不弹对话框）
        page.locator("#portal-print").click();
        page.waitForTimeout(2_000);
        assertEquals(0, ((Number) page.evaluate("() => document.querySelectorAll('body > iframe').length")).intValue());
        assertTrue(consoleErrors.isEmpty(), "console errors: " + consoleErrors);
    }

    /** 从 S0 迁移：浏览态拖不动、窄屏单列且不回写布局、Aura 样式不受影响；D5 新增窄饼图改用图例。 */
    @Test
    void viewModeIsStaticAndNarrowScreensStack() {
        String name = "D5 view " + UUID.randomUUID().toString().substring(0, 6);
        Page editor = createDashboard(name, readSample(), 13);
        String saved = (String) editor.evaluate("() => " + DESIGN_DASH + ".getLayout()");
        editor.context().close();
        consoleErrors.clear();
        Page page = open("/p/" + publish(name), 1600, 1000);
        page.waitForSelector("#portal-dashboard .grid-stack-item");
        waitUntil("rendered", 30_000, () -> allRendered(page, PORTAL_DASH, 13));
        assertFalse(page.locator("#portal-dashboard .dd-toolbar").isVisible(), "no palette");
        assertTrue(page.locator("#portal-print").isVisible());
        String layout = (String) page.evaluate("() => " + PORTAL_DASH + ".getLayout()");
        assertEquals(saved, layout);

        drag(page, page.locator("#portal-dashboard [data-widget-id=bar_sales] .dd-head"), 0, 400);
        page.waitForTimeout(800);
        assertEquals(layout, page.evaluate("() => " + PORTAL_DASH + ".getLayout()"), "view mode does not move");

        // 饼图：4 列宽在 1600 px 下约 440 px，外侧标签放不下 → 图例给名称；2400 px 下画外侧标签
        assertEquals(Boolean.TRUE, stats(page, PORTAL_DASH).get("pie_category").get("compact"));
        page.setViewportSize(2400, 1000);
        waitUntil("pie wide", 5_000, () -> Boolean.FALSE.equals(stats(page, PORTAL_DASH).get("pie_category").get("compact")));
        page.setViewportSize(1200, 1000);
        waitUntil("pie compact", 5_000, () -> Boolean.TRUE.equals(stats(page, PORTAL_DASH).get("pie_category").get("compact")));
        page.evaluate("() => " + PORTAL_DASH + ".whenSettled(5000)");
        page.screenshot(new Page.ScreenshotOptions().setPath(OUT.resolve("portal-1200.png")).setFullPage(true));
        String pieSvg = (String) page.evaluate("() => " + PORTAL_DASH + ".exportSvg('pie_category')");
        assertFalse(pieSvg.contains("…") || pieSvg.contains("..."), "no truncated labels in a narrow pie");

        page.setViewportSize(700, 1000);
        waitUntil("one column", 5_000, () -> {
            Map<String, Map<String, Object>> s = stats(page, PORTAL_DASH);
            int kpi = num(s.get("kpi_revenue"), "width");
            return Math.abs(kpi - num(s.get("bar_sales"), "width")) < 4 && Math.abs(kpi - num(s.get("table_products"), "width")) < 4;
        });
        page.waitForTimeout(800);
        assertEquals(layout, page.evaluate("() => " + PORTAL_DASH + ".getLayout()"), "narrow reflow keeps the 12-column layout");
        assertEquals(3, ((Number) page.evaluate("() => " + PORTAL_DASH + ".printPageCount()")).intValue(),
                "printing from a narrow screen still uses the 12-column layout");

        // Aura 主题不被挤掉：构造式样式表数量、按钮字体与未发布页一致
        String probe = "() => [document.adoptedStyleSheets.length, "
                + "getComputedStyle(document.querySelector('vaadin-button')).fontFamily].join('|')";
        String withDashboard = String.valueOf(page.evaluate(probe));
        List<String> errors = List.copyOf(consoleErrors);
        Page baseline = open("/p/not-published-" + UUID.randomUUID().toString().substring(0, 4), 1600, 1000);
        baseline.waitForSelector("#portal-unpublished");
        baseline.evaluate("() => document.body.appendChild(document.createElement('vaadin-button'))");
        assertEquals(String.valueOf(baseline.evaluate(probe)), withDashboard, "Aura styles unaffected");
        assertTrue(errors.isEmpty(), "console errors: " + errors);
    }

    /** 从 S0 迁移：设计器里缩放组件图表跟着变、单组件自动刷新可开可关。 */
    @Test
    void resizeAndPerWidgetRefreshInTheDesigner() {
        String widgets = """
                [{"id":"bar","type":"bar","title":"By region","layout":{"x":0,"y":0,"w":8,"h":4},
                  "source":{"service":"desk_sales","version":"1.0"},"mapping":{"x":"region","y":"amount"}},
                 {"id":"total","type":"kpi","title":"Total","layout":{"x":8,"y":0,"w":4,"h":2},
                  "source":{"service":"desk_kpi","version":"1.0"},"mapping":{"value":"revenue"}}]""";
        consoleErrors.clear();
        Page page = createDashboard("D5 designer " + UUID.randomUUID().toString().substring(0, 6), widgets, 2);
        Locator bar = page.locator("#dashboard-designer [data-widget-id=bar]");

        int before = num(stats(page, DESIGN_DASH).get("bar"), "canvasWidth");
        bar.hover(); // GridStack 桌面端悬停才显示缩放手柄
        drag(page, bar.locator(".ui-resizable-se"), -300, 0);
        waitUntil("bar canvas narrower", 5_000, () -> num(stats(page, DESIGN_DASH).get("bar"), "canvasWidth") < before - 100);
        waitUntil("dirty", 5_000, () -> !page.locator("#dashboard-dirty").textContent().isBlank());

        assertEquals(1, num(stats(page, DESIGN_DASH).get("total"), "fetches"));
        page.locator("#dashboard-designer [data-widget-id=total] .dd-title").click();
        page.waitForSelector("#widget-title");
        Locator section = page.locator("#widget-section-refresh");
        if (section.getAttribute("opened") == null) {
            section.locator("vaadin-details-summary").click();
        }
        Locator refresh = page.locator("#widget-refresh input");
        refresh.fill("1");
        refresh.press("Enter");
        waitUntil("refreshing every second", 8_000, () -> num(stats(page, DESIGN_DASH).get("total"), "fetches") >= 4);
        assertEquals(1, num(stats(page, DESIGN_DASH).get("bar"), "fetches"), "other widgets keep their own setting");

        // 改值后抽屉重绘，刷新段重新折叠
        section = page.locator("#widget-section-refresh");
        if (section.getAttribute("opened") == null) {
            section.locator("vaadin-details-summary").click();
        }
        refresh = page.locator("#widget-refresh input");
        refresh.fill("0");
        refresh.press("Enter");
        page.waitForTimeout(1_500);
        int stopped = num(stats(page, DESIGN_DASH).get("total"), "fetches");
        page.waitForTimeout(3_000);
        assertEquals(stopped, num(stats(page, DESIGN_DASH).get("total"), "fetches"), "turned off: no more fetches");
        assertTrue(consoleErrors.isEmpty(), "console errors: " + consoleErrors);
    }

    private static String readSample() {
        try {
            return Files.readString(SAMPLE, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
