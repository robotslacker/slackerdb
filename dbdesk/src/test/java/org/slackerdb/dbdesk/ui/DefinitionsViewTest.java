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

import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M5：定义存储页（文件后端）—— 展示当前后端与四类条数；文件后端下迁移按钮应禁用。
 *
 * <p>服务端后端的迁移路径由 `ServerDefinitionBackendTest` 与端到端实测覆盖（见 m5-verification-report）。</p>
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfSystemProperty(named = "dbdesk.ui.url", matches = ".+")
class DefinitionsViewTest {

    private static final String URL = System.getProperty("dbdesk.ui.url").replaceAll("/+$", "") + "/definitions";

    private Playwright playwright;
    private Browser browser;
    private Page page;
    private final CopyOnWriteArrayList<String> consoleErrors = new CopyOnWriteArrayList<>();

    @BeforeAll
    void launchBrowser() {
        playwright = UiTestSupport.createPlaywright();
        browser = UiTestSupport.launchBrowser(playwright);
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
    void openPage() {
        consoleErrors.clear();
        page = browser.newContext(new Browser.NewContextOptions()
                .setViewportSize(1600, 1000)).newPage();
        page.setDefaultTimeout(60_000);
        page.onConsoleMessage(message -> {
            if ("error".equalsIgnoreCase(message.type()) && !message.text().startsWith("Failed to load resource")) {
                consoleErrors.add(message.text());
            }
        });
        page.navigate(URL);
    }

    @Test
    void showsBackendAndCounts() {
        page.waitForFunction("() => { const el = document.querySelector('#definitions-backend');"
                        + " return !!el && el.textContent.length > 0; }",
                null, new Page.WaitForFunctionOptions().setTimeout(60_000));

        String backend = page.locator("#definitions-backend").textContent();
        int rows = ((Number) page.evaluate(
                "() => document.querySelectorAll('#definitions-grid vaadin-grid-cell-content').length")).intValue();
        boolean migrateEnabled = (Boolean) page.evaluate(
                "() => !document.querySelector('#definitions-migrate').disabled");

        System.out.printf("[M5] backend='%s' | gridCells=%d | migrateEnabled=%s%n",
                backend, rows, migrateEnabled);

        assertTrue(backend.contains("file") || backend.contains("server"),
                "应显示当前后端，实际：" + backend);
        assertTrue(rows >= 8, "四行统计（类型/后端条数/本地条数）至少 8 个单元格，实际：" + rows);
        // 默认（无 -Ddbdesk.management.url）是文件后端：没有迁移目标，按钮应禁用
        assertTrue(backend.contains("file") ? !migrateEnabled : migrateEnabled,
                "文件后端下迁移按钮应禁用，实际 enabled=" + migrateEnabled);
        assertTrue(consoleErrors.isEmpty(), "浏览器控制台出现 error：" + consoleErrors);
    }
}
