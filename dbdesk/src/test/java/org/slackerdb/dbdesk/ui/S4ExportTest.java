package org.slackerdb.dbdesk.ui;

import com.microsoft.playwright.Browser;
import com.microsoft.playwright.Download;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.options.Margin;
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
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * S4：导出与打印验证（见 docs/DBDESK-PRACTICAL-PLAN.md 第 5 章）。前提同 {@link S0SpikeTest}。
 *
 * <p>产物（SVG、xlsx、PDF）写到 {@code -Ddbdesk.s4.out}（默认 java.io.tmpdir），供人工查看。</p>
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfSystemProperty(named = "dbdesk.ui.url", matches = ".+")
@Timeout(value = 240, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class S4ExportTest {

    private static final String BASE = System.getProperty("dbdesk.ui.url", "").replaceAll("/+$", "");
    private static final Path OUT = Path.of(System.getProperty("dbdesk.s4.out", System.getProperty("java.io.tmpdir")));
    private static final String DASH = "document.querySelector('#s0-dashboard')";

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

    private Page open(String path, int widgets) {
        consoleErrors.clear();
        Page page = browser.newContext(new Browser.NewContextOptions()
                .setViewportSize(1600, 1000).setAcceptDownloads(true)).newPage();
        page.setDefaultTimeout(60_000);
        page.onConsoleMessage(message -> {
            if ("error".equalsIgnoreCase(message.type())
                    && !message.text().startsWith("Failed to load resource")
                    && !message.text().contains("Permissions policy violation: unload")) {
                consoleErrors.add(message.text());
            }
        });
        page.navigate(BASE + path);
        page.waitForFunction("n => { const d = " + DASH + "; if (!d || !d.getStats) return false;"
                + " const s = Object.values(d.getStats()); return s.length === n && s.every(x => x.rows > 0); }", widgets);
        return page;
    }

    @Test
    void svgExportIsSelfContainedAndKeepsChinese() throws IOException {
        Page page = open("/s0-designer", 4);
        page.locator("#s0-dashboard [data-widget-id=w1] .dd-title").click();
        page.waitForFunction("() => document.querySelector('#s0-selected').textContent === 'w1'");
        page.locator("#s0-title input").fill("销售额（按区域）");
        page.locator("#s0-apply").click();
        page.waitForFunction("() => " + DASH + ".getStats().w1.title === '销售额（按区域）'");

        String bar = (String) page.evaluate("() => " + DASH + ".exportSvg('w1')");
        assertTrue(bar.startsWith("<svg"), bar.substring(0, Math.min(80, bar.length())));
        assertTrue(bar.contains("销售额（按区域）"), "标题中文保留");
        assertTrue(bar.contains("East") && bar.contains("West"), "类目在 SVG 文本里（矢量，不是位图）");
        assertTrue(!bar.contains("<image"), "不含嵌入位图");
        assertEquals(Boolean.TRUE, page.evaluate("s => !new DOMParser().parseFromString(s, 'image/svg+xml')"
                + ".querySelector('parsererror')", bar), "SVG 可被解析");
        Files.writeString(OUT.resolve("s4-bar.svg"), bar, StandardCharsets.UTF_8);

        String kpi = (String) page.evaluate("() => " + DASH + ".exportSvg('w4')");
        assertTrue(kpi.startsWith("<svg") && kpi.contains("Total amount"), kpi);
        Files.writeString(OUT.resolve("s4-kpi.svg"), kpi, StandardCharsets.UTF_8);

        // 组件上的 SVG 按钮触发真实下载
        Download download = page.waitForDownload(() ->
                page.locator("#s0-dashboard [data-widget-id=w2] button[data-action=svg]").click());
        assertTrue(download.suggestedFilename().endsWith(".svg"), download.suggestedFilename());
        download.saveAs(OUT.resolve("s4-download-" + download.suggestedFilename()));
        assertTrue(consoleErrors.isEmpty(), "console errors: " + consoleErrors);
    }

    @Test
    void excelExport() throws IOException {
        Page page = open("/s0-designer", 4);
        String[] result = new String[1];
        Download download = page.waitForDownload(() ->
                result[0] = (String) page.evaluate("() => " + DASH + ".exportExcel('w3')"));
        Path big = OUT.resolve("s4-write-excel-file.xlsx");
        download.saveAs(big);
        int rows = countSheetRows(big);
        System.out.println("[S4] write-excel-file 100k rows: " + result[0] + " file=" + Files.size(big) + " sheetRows=" + rows);
        assertEquals(100_001, rows, "表头 + 10 万行");
        // 小表：中文、数字类型
        String[] stats = new String[1];
        Download small = page.waitForDownload(() ->
                stats[0] = (String) page.evaluate("() => " + DASH + ".exportExcel('w1')"));
        Path file = OUT.resolve("s4-small.xlsx");
        small.saveAs(file);
        Map<String, String> parts = readZip(file);
        String sheet = parts.get("xl/worksheets/sheet1.xml");
        assertTrue(sheet != null && sheet.contains("<row"), "有工作表");
        assertTrue(consoleErrors.isEmpty(), "console errors: " + consoleErrors);
    }

    @Test
    void printPageSpansPagesWithoutCuttingWidgets() throws IOException {
        Page page = open("/s0-designer?many=1", 12);
        String html = (String) page.evaluate("() => " + DASH + ".buildPrintHtml('S4 打印测试')");
        Files.writeString(OUT.resolve("s4-print.html"), html, StandardCharsets.UTF_8);

        Page print = browser.newPage();
        print.setContent(html);
        print.waitForFunction("() => Array.from(document.images).every(i => i.complete && i.naturalWidth > 0)");
        assertEquals(12, ((Number) print.evaluate("() => document.images.length")).intValue());
        Path pdf = OUT.resolve("s4-print.pdf");
        print.pdf(new Page.PdfOptions().setPath(pdf).setPreferCSSPageSize(true).setPrintBackground(true)
                .setMargin(new Margin().setTop("0").setBottom("0").setLeft("0").setRight("0")));
        String raw = new String(Files.readAllBytes(pdf), StandardCharsets.ISO_8859_1);
        Matcher pages = Pattern.compile("/Type\\s*/Page[^s]").matcher(raw);
        int count = 0;
        while (pages.find()) {
            count++;
        }
        System.out.println("[S4] print PDF pages=" + count + " bytes=" + Files.size(pdf));
        assertTrue(count >= 2, "12 个组件应跨页: " + count);

        // 真实按钮：隐藏 iframe 打印后自行移除，不报错（headless 下打印对话框不弹出）
        page.locator("#s0-print").click();
        page.waitForTimeout(2_000);
        assertEquals(0, ((Number) page.evaluate("() => document.querySelectorAll('body > iframe').length")).intValue());
        assertTrue(consoleErrors.isEmpty(), "console errors: " + consoleErrors);
    }

    private static int countSheetRows(Path xlsx) throws IOException {
        String sheet = readZip(xlsx).get("xl/worksheets/sheet1.xml");
        Matcher rows = Pattern.compile("<row[ >]").matcher(sheet);
        int count = 0;
        while (rows.find()) {
            count++;
        }
        return count;
    }

    private static Map<String, String> readZip(Path file) throws IOException {
        Map<String, String> parts = new java.util.HashMap<>();
        try (ZipInputStream zip = new ZipInputStream(Files.newInputStream(file))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                parts.put(entry.getName(), new String(zip.readAllBytes(), StandardCharsets.UTF_8));
            }
        }
        return parts;
    }
}
