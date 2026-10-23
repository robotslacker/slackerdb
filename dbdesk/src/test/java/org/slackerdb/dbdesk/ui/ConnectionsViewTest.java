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

import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 连接配置页的浏览器验收：新建 → 保存 → 出现在列表 → 删除（测试自清理，不留脏数据）。
 *
 * <pre>
 *   mvn -Pdbdesk -pl dbdesk test "-Ddbdesk.ui.url=http://127.0.0.1:8090/" "-Dtest=ConnectionsViewTest"
 * </pre>
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfSystemProperty(named = "dbdesk.ui.url", matches = ".+")
class ConnectionsViewTest {

    private static final String BASE = System.getProperty("dbdesk.ui.url").replaceAll("/+$", "");
    private static final String TEST_NAME = "it-test-" + System.currentTimeMillis();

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
                .setViewportSize(1400, 900)).newPage();
        page.setDefaultTimeout(30_000);
        page.onConsoleMessage(message -> {
            if ("error".equalsIgnoreCase(message.type()) && !message.text().startsWith("Failed to load resource")) {
                consoleErrors.add(message.text());
            }
        });
        page.navigate(BASE + "/connections");
    }

    @Test
    void savesAndDeletesAConnection() throws Exception {
        page.waitForSelector("#profile-save", new Page.WaitForSelectorOptions().setTimeout(30_000));

        page.fill("#profile-name input", TEST_NAME);
        page.fill("#profile-jdbc input", "jdbc:postgresql://127.0.0.1:4409/m0");
        page.fill("#profile-management input", "http://127.0.0.1:8409");
        page.click("#profile-save");

        page.waitForFunction("() => document.querySelector('#profile-status').textContent.startsWith('已保存')",
                null, new Page.WaitForFunctionOptions().setTimeout(30_000));
        String saved = page.locator("#profile-status").textContent();
        assertTrue(page.locator("#profile-grid").textContent().contains(TEST_NAME),
                "保存后列表里应出现该连接");

        Files.createDirectories(Paths.get("target"));
        page.screenshot(new Page.ScreenshotOptions()
                .setPath(Paths.get("target", "m1-connections.png")).setFullPage(true));

        // 自清理：删掉测试连接，避免污染 ~/.dbdesk/connections.json
        page.fill("#profile-name input", TEST_NAME);
        page.click("#profile-delete");
        page.waitForFunction("() => document.querySelector('#profile-status').textContent.startsWith('已删除')",
                null, new Page.WaitForFunctionOptions().setTimeout(30_000));
        String deleted = page.locator("#profile-status").textContent();

        System.out.printf("[M1] connections saved='%s' | deleted='%s' | console errors=%d%n",
                saved, deleted, consoleErrors.size());

        assertTrue(saved.contains("已保存"), "保存状态应成功，实际：" + saved);
        assertTrue(deleted.contains("已删除"), "删除状态应成功，实际：" + deleted);
        assertTrue(consoleErrors.isEmpty(), "浏览器控制台出现 error：" + consoleErrors);
    }
}
