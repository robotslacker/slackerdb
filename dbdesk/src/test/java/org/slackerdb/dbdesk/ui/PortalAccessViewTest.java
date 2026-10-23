package org.slackerdb.dbdesk.ui;

import com.microsoft.playwright.Browser;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M6-3：门户访问日志页 —— 打开一次门户后，日志页应能查到这条访问，并且能按门户过滤。
 *
 * <p>前置数据直接写存储文件（与控制台启动参数一致）；日志文件用
 * {@code -Ddbdesk.portal-access.file} 指到 target 下，避免污染用户目录。</p>
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfSystemProperty(named = "dbdesk.ui.url", matches = ".+")
class PortalAccessViewTest {

    private static final String BASE = System.getProperty("dbdesk.ui.url").replaceAll("/+$", "");
    private static final Path STORE_DIR = Paths.get("target");
    private static final String PORTAL_NAME = "日志门户 " + UUID.randomUUID().toString().substring(0, 6);
    private static final String TOKEN = "aaaaaaaaaaaaaaaaaaaaaaaaaaaa0001";

    private Playwright playwright;
    private Browser browser;
    private Page page;
    private final CopyOnWriteArrayList<String> consoleErrors = new CopyOnWriteArrayList<>();

    @BeforeAll
    void seedStores() throws Exception {
        playwright = UiTestSupport.createPlaywright();
        browser = UiTestSupport.launchBrowser(playwright);

        Files.createDirectories(STORE_DIR);
        Files.writeString(STORE_DIR.resolve("it-datasets.json"), """
                {"version":1,"datasets":[{"id":"ds-al","name":"日志数据集",
                "sql":"select '一月' as month, 10 as amount","jdbcUrl":"jdbc:postgresql://127.0.0.1:4409/m0",
                "updatedAt":"2026-10-23T00:00:00Z","params":[],
                "columns":[{"name":"month","type":"text","role":"dimension"},
                {"name":"amount","type":"number","role":"measure"}]}]}
                """, StandardCharsets.UTF_8);
        Files.writeString(STORE_DIR.resolve("it-charts.json"), """
                {"version":1,"charts":[{"id":"ch-al","name":"日志图","datasetId":"ds-al",
                "type":"bar","x":"month","y":["amount"],"aggregate":"none",
                "updatedAt":"2026-10-23T00:00:00Z"}]}
                """, StandardCharsets.UTF_8);
        Files.writeString(STORE_DIR.resolve("it-dashboards.json"), """
                {"version":1,"dashboards":[{"id":"dash-al","name":"日志看板",
                "updatedAt":"2026-10-23T00:00:00Z","filters":[],
                "cards":[{"chartId":"ch-al","x":0,"y":0,"w":8,"h":5}]}]}
                """, StandardCharsets.UTF_8);
        Files.writeString(STORE_DIR.resolve("it-portals.json"), """
                {"version":1,"portals":[{"id":"p-al","name":"%s","dashboardId":"dash-al","token":"%s",
                "autoRefreshSeconds":0,"updatedAt":"2026-10-23T00:00:00Z",
                "expiresAt":null,"revoked":false}]}
                """.formatted(PORTAL_NAME, TOKEN), StandardCharsets.UTF_8);
    }

    @AfterAll
    void closeBrowser() {
        if (browser != null) {
            browser.close();
        }
        if (playwright != null) {
            playwright.close();
        }
    }

    @BeforeEach
    void newPage() {
        consoleErrors.clear();
        page = browser.newContext(new Browser.NewContextOptions()
                .setViewportSize(1400, 900)).newPage();
        page.setDefaultTimeout(60_000);
        page.onConsoleMessage(message -> {
            if ("error".equalsIgnoreCase(message.type()) && !message.text().startsWith("Failed to load resource")) {
                consoleErrors.add(message.text());
            }
        });
    }

    @Test
    void recordsPortalVisitAndShowsItInLogPage() throws Exception {
        // 1) 打开门户（应产生一条访问日志）
        page.navigate(BASE + "/portal/" + TOKEN);
        page.waitForFunction("() => { const el = document.querySelector('#portal-title');"
                        + " return !!el && el.textContent.length > 0; }",
                null, new Page.WaitForFunctionOptions().setTimeout(60_000));
        String title = page.locator("#portal-title").textContent();
        assertTrue(title.contains("日志看板"), "门户应正常渲染，实际：" + title);

        // 2) 打开日志页：应有这条访问
        page.navigate(BASE + "/portal-access");
        page.waitForFunction("() => { const el = document.querySelector('#access-status');"
                        + " return !!el && el.textContent.length > 0; }",
                null, new Page.WaitForFunctionOptions().setTimeout(60_000));

        String gridText = page.locator("#access-grid").textContent();
        String status = page.locator("#access-status").textContent();
        Files.createDirectories(STORE_DIR);
        page.screenshot(new Page.ScreenshotOptions()
                .setPath(STORE_DIR.resolve("m6-portal-access.png")).setFullPage(true));

        System.out.printf("[M6] access status='%s' | grid has portal=%s | has path=%s%n",
                status, gridText.contains(PORTAL_NAME), gridText.contains("/portal/" + TOKEN));

        assertTrue(gridText.contains(PORTAL_NAME), "日志里应显示门户名，实际：" + gridText);
        assertTrue(gridText.contains("/portal/" + TOKEN), "日志里应显示访问路径，实际：" + gridText);
        assertTrue(consoleErrors.isEmpty(), "浏览器控制台出现 error：" + consoleErrors);
    }
}
